package net.kigawa.kivra.routes

import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
import net.kigawa.kivra.auth.OperatorAuth
import net.kigawa.kivra.auth.OperatorAuthenticator
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.Role
import net.kigawa.kivra.auth.RolesDefault
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.InMemoryOrderStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevAutopilotControlRepository
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.db.SelfDevAssigneeTokenRepository
import net.kigawa.kivra.db.SelfDevMemoryRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.SelfDevSubmitResult
import net.kigawa.kivra.db.MemorySaveResult
import net.kigawa.kivra.db.TaskSubmitResult
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.mcp.McpRateLimiter
import net.kigawa.kivra.selfdev.AutopilotSettings
import net.kigawa.kivra.selfdev.FakeGitHub
import net.kigawa.kivra.selfdev.SelfDevSettings
import net.kigawa.kivra.selfdev.memory.MemoryCandidate
import net.kigawa.kivra.selfdev.memory.MemoryChannel

/** 旧来の selfdev API と Project 配下の selfdev 系 API の通常モード scope。 */
class LegacySelfDevScopeTest {
    private val identity = TaskApiIdentity { headers -> headers["X-Test-Principal"]?.takeIf { it.isNotBlank() } }
    private val principal = "operator"
    private val userA = "user-a"

    private object StubAuth : OperatorAuthenticator {
        override suspend fun authenticate(headers: io.ktor.http.Headers): OperatorAuth = headers["X-Test-Principal"]
            ?.takeIf { it.isNotBlank() }
            ?.let { OperatorAuth.Authenticated(it) } ?: OperatorAuth.Unauthenticated
    }

    private fun guard(): PermissionGuard {
        val lookup = object : AssigneeLookup {
            override fun accessOf(ownerKey: String): AssigneeAccess? =
                if (ownerKey == principal) AssigneeAccess(Role.ADMIN, true) else null
        }
        return PermissionGuard(PermissionService(PermissionMode.ENFORCE, RolesDefault.NONE, "1:i:ai", "1:i:root", lookup))
    }

    private fun enabledAutopilot(): AutopilotSettings = AutopilotSettings.fromEnv(
        mapOf(
            AutopilotSettings.ENV_ENABLED to "true",
            "KIVRA_AGENT_API_ENABLED" to "true",
            "KIVRA_FX_USD_JPY" to "150",
            "KIVRA_FX_AS_OF" to "2026-10-18",
            "KIVRA_SELFDEV_MODEL_REGISTRY_PATH" to "/nonexistent/registry.json",
        ),
        SelfDevSettings.fromEnv(
            mapOf(
                "KIVRA_SELFDEV_ENABLED" to "true",
                "KIVRA_AUTH_MODE" to "oidc-jwt",
                "KIVRA_SELFDEV_GITHUB_TOKEN" to "test-token-not-used",
                "KIVRA_SELFDEV_ANTHROPIC_API_KEY" to "test-key-not-used",
                "KIVRA_SELFDEV_GITHUB_APP_BOT_USER_ID" to "1",
                "KIVRA_SELFDEV_MODEL_REGISTRY_PATH" to "/nonexistent/registry.json",
                "KIVRA_FX_USD_JPY" to "150",
                "KIVRA_FX_AS_OF" to "2026-10-18",
                "KIVRA_SELFDEV_RUNTIME" to "cli",
                "KIVRA_AGENT_API_ENABLED" to "true",
            ),
        ),
    )

    private fun activity(id: String, type: ActivityType, parent: String? = null, projectId: String? = null) = Activity(
        id = ActivityId(id),
        parentId = parent?.let(::ActivityId),
        type = type,
        name = id,
        description = "",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(emptySet())),
        scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
        revision = 0,
        status = ActivityStatus.ACTIVE,
        projectId = projectId,
    )

    @Test
    fun `selfdev routes apply the selected user activity project scope`() = TestDb().use { db ->
        val projects = ProjectRepository(db.database, Clock.systemUTC())
        val visible = projects.create("Visible", null).projectId
        val outside = projects.create("Outside", null).projectId
        val activities = InMemoryActivityStore()
        activities.put(activity("root", ActivityType.AI))
        activities.put(activity(userA, ActivityType.USER, "root", projectId = visible))
        val members = InMemoryUserActivityMemberStore()
        members.add(ActivityId(userA), principal, Clock.systemUTC().instant())
        val operations = OperationContextService(
            activities = activities,
            orders = InMemoryOrderStore(),
            tasks = InMemoryTaskStore(),
            userMembers = members,
            grants = InMemoryOperationModeGrantStore(),
            audit = InMemoryOperationAuditStore(),
        )
        val g = guard()
        val targetRepo = "owner/repo"
        val operatorRepo = SelfDevOperatorRepository(db.database)
        val memoryRepo = SelfDevMemoryRepository(db.database, enabled = true)

        val visibleGoal = assertIs<SelfDevSubmitResult.Created>(
            operatorRepo.submitTask(principal, "goal-visible", "Visible goal", null, targetRepo, visible),
        ).task.taskId
        val outsideGoal = assertIs<SelfDevSubmitResult.Created>(
            operatorRepo.submitTask(principal, "goal-outside", "Outside goal", null, targetRepo, outside),
        ).task.taskId
        val outsideTask = outsideGoal
        val visibleMemory = assertIs<MemorySaveResult.Written>(
            memoryRepo.save(
                MemoryCandidate(
                    kind = "GOAL_TITLE", channel = MemoryChannel.HTTP_OPERATOR, operatorAuthenticated = true,
                    operatorId = principal, goalId = visibleGoal, body = "visible memory",
                ),
            ),
        ).recordId
        val outsideMemory = assertIs<MemorySaveResult.Written>(
            memoryRepo.save(
                MemoryCandidate(
                    kind = "GOAL_TITLE", channel = MemoryChannel.HTTP_OPERATOR, operatorAuthenticated = true,
                    operatorId = principal, goalId = outsideGoal, body = "outside memory",
                ),
            ),
        ).recordId
        val outsideRun = (db.runs.submitTask(principal, "outside-run", "Outside run", selfDev = true, maxActiveSelfDev = 100, projectId = outside) as TaskSubmitResult.Created).run.runId.value

        val autopilot = SelfDevAutopilotRouteDeps(
            operators = StubAuth, autopilot = enabledAutopilot(), targetRepo = targetRepo, operations = operatorRepo,
            projects = projects, control = SelfDevAutopilotControlRepository(db.database), aiPrincipal = "1:i:ai", guard = g,
        )
        val memory = SelfDevMemoryRouteDeps(
            operators = StubAuth, memory = memoryRepo, aiPrincipal = "1:i:ai", projects = projects, guard = g,
        )
        val assignees = SelfDevAssigneeRouteDeps(
            operators = StubAuth, guard = g, assignees = SelfDevAssigneeRepository(db.database),
            tokens = SelfDevAssigneeTokenRepository(db.database), oidcIssuer = "https://kc.example/realms/test",
            projects = projects, writeLimiter = McpRateLimiter(1000),
        )
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    configureSelfDevRoutes(
                        SelfDevRouteDeps(db.runs, identity, RepoRef("owner", "repo"), 100, FakeGitHub(), projects, g, operations),
                    )
                    configureSelfDevAutopilotRoutes(autopilot, operations)
                    configureSelfDevMemoryRoutes(memory, operations)
                    configureSelfDevAssigneeRoutes(assignees, operations)
                }
            }
            suspend fun call(method: HttpMethod, path: String, body: String? = null) = client.request(path) {
                this.method = method
                header("X-Test-Principal", principal)
                header("X-Kivra-Operation-Mode", "normal")
                header("X-Acting-Activity", userA)
                if (body != null || method == HttpMethod.Post) contentType(ContentType.Application.Json)
                body?.let { setBody(it) }
            }
            // SelfDevRoutes: 一覧は範囲内だけ、範囲外の直接参照・投入は 403。
            val submitVisible = call(HttpMethod.Post, "/api/selfdev/tasks", """{"title":"Visible task","idempotencyKey":"vis-k","projectId":"$visible"}""")
            assertEquals(HttpStatusCode.Accepted, submitVisible.status)
            val submitOutside = call(HttpMethod.Post, "/api/selfdev/tasks", """{"title":"Outside task","idempotencyKey":"out-k","projectId":"$outside"}""")
            assertEquals(HttpStatusCode.Forbidden, submitOutside.status)
            assertTrue(submitOutside.bodyAsText().contains("FORBIDDEN_SCOPE"), submitOutside.bodyAsText())
            val runs = call(HttpMethod.Get, "/api/selfdev/runs")
            assertEquals(HttpStatusCode.OK, runs.status)
            val runIds = Json.parseToJsonElement(runs.bodyAsText()).let { it as JsonArray }.map { it.jsonObject.getValue("runId").jsonPrimitive.content }
            assertTrue(runIds.isNotEmpty())
            assertFalse(runIds.contains(outsideRun), "outside run is hidden")
            val deniedRun = call(HttpMethod.Get, "/api/selfdev/runs/$outsideRun")
            assertEquals(HttpStatusCode.Forbidden, deniedRun.status)
            assertTrue(deniedRun.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedRun.bodyAsText())
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Get, "/api/projects/$outside/runs").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/projects/$visible/runs").status)

            // SelfDevAutopilotRoutes: 全体状態・操作は通常モード拒否、Project 配下は範囲内だけ。
            val globalAutopilot = call(HttpMethod.Get, "/api/selfdev/autopilot")
            assertEquals(HttpStatusCode.Forbidden, globalAutopilot.status)
            assertTrue(globalAutopilot.bodyAsText().contains("FORBIDDEN_SCOPE"), globalAutopilot.bodyAsText())
            val pause = call(HttpMethod.Post, "/api/selfdev/autopilot/pause", "{}")
            assertEquals(HttpStatusCode.Forbidden, pause.status)
            assertTrue(pause.bodyAsText().contains("FORBIDDEN_SCOPE"), pause.bodyAsText())
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/projects/$visible/tasks").status)
            assertEquals(HttpStatusCode.Forbidden, call(HttpMethod.Get, "/api/projects/$outside/tasks").status)
            val deniedTaskDetail = call(HttpMethod.Get, "/api/selfdev/tasks/$outsideTask")
            assertEquals(HttpStatusCode.Forbidden, deniedTaskDetail.status)
            assertTrue(deniedTaskDetail.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedTaskDetail.bodyAsText())
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/selfdev/tasks/$visibleGoal").status)
            val submitOutsideTask = call(HttpMethod.Post, "/api/projects/$outside/tasks", """{"title":"Nope","idempotencyKey":"nope-task"}""")
            assertEquals(HttpStatusCode.Forbidden, submitOutsideTask.status)
            assertTrue(submitOutsideTask.bodyAsText().contains("FORBIDDEN_SCOPE"), submitOutsideTask.bodyAsText())

            // SelfDevMemoryRoutes: 一覧は範囲内だけ、範囲外 Project と全体条件削除は 403。
            val list = call(HttpMethod.Get, "/api/selfdev/memory?limit=50")
            assertEquals(HttpStatusCode.OK, list.status)
            val listText = list.bodyAsText()
            assertTrue(listText.contains(visibleMemory), listText)
            assertFalse(listText.contains(outsideMemory), listText)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/projects/$visible/memory?limit=50").status)
            val deniedMemory = call(HttpMethod.Get, "/api/projects/$outside/memory?limit=50")
            assertEquals(HttpStatusCode.Forbidden, deniedMemory.status)
            assertTrue(deniedMemory.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedMemory.bodyAsText())
            val deleteAll = call(HttpMethod.Post, "/api/selfdev/memory/delete-by-condition", "{}")
            assertEquals(HttpStatusCode.Forbidden, deleteAll.status)
            assertTrue(deleteAll.bodyAsText().contains("FORBIDDEN_SCOPE"), deleteAll.bodyAsText())

            // SelfDevAssigneeRoutes: Project 配下は範囲内だけ、全体管理 (メンバー・トークン等) は通常モード拒否。
            // 一覧は範囲内の Project メンバーに絞って返す (範囲外の担当者は出ない)。
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/selfdev/assignees").status)
            assertEquals(HttpStatusCode.OK, call(HttpMethod.Get, "/api/projects/$visible/assignees").status)
            val deniedAssignees = call(HttpMethod.Get, "/api/projects/$outside/assignees")
            assertEquals(HttpStatusCode.Forbidden, deniedAssignees.status)
            assertTrue(deniedAssignees.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedAssignees.bodyAsText())
            val deniedMembers = call(HttpMethod.Get, "/api/selfdev/assignees/01AAAAAAAAAAAAAAAAAAAAAAAA/members")
            assertEquals(HttpStatusCode.Forbidden, deniedMembers.status)
            assertTrue(deniedMembers.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedMembers.bodyAsText())
        }
    }
}
