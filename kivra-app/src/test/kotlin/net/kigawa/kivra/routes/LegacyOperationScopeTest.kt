package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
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
import kotlin.test.assertTrue
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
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
import net.kigawa.kivra.db.TaskRequestRepository
import net.kigawa.kivra.db.TaskSubmitResult
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.selfdev.SelfDevSettings

/** 旧来 API (`/api/tasks`, `/api/runs`, `/api/admin/runs`, `/api/selfdev/status`) の通常モード scope。 */
class LegacyOperationScopeTest {
    private val identity = TaskApiIdentity { headers -> headers["X-Test-Principal"]?.takeIf { it.isNotBlank() } }

    private fun guard(roles: Map<String, Role>): PermissionGuard {
        val lookup = object : AssigneeLookup {
            override fun accessOf(ownerKey: String): AssigneeAccess? = roles[ownerKey]?.let { AssigneeAccess(it, true) }
        }
        return PermissionGuard(
            PermissionService(PermissionMode.ENFORCE, RolesDefault.NONE, "1:i:ai", "1:i:root", lookup),
        )
    }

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
    fun `task run and view routes apply the selected user activity project scope`() = TestDb().use { db ->
        val projects = ProjectRepository(db.database, Clock.systemUTC())
        val visible = projects.create("Visible", null).projectId
        val outside = projects.create("Outside", null).projectId
        val visibleRun = (db.runs.submitTask("operator", "k-visible", "Visible task", projectId = visible) as TaskSubmitResult.Created).run.runId.value
        val outsideRun = (db.runs.submitTask("operator", "k-outside", "Outside task", projectId = outside) as TaskSubmitResult.Created).run.runId.value

        val userA = "user-a"
        val activities = InMemoryActivityStore()
        activities.put(activity("root", ActivityType.AI))
        activities.put(activity(userA, ActivityType.USER, "root", projectId = visible))
        val members = InMemoryUserActivityMemberStore()
        members.add(ActivityId(userA), "operator", Clock.systemUTC().instant())
        val operations = OperationContextService(
            activities = activities,
            orders = InMemoryOrderStore(),
            tasks = InMemoryTaskStore(),
            userMembers = members,
            grants = InMemoryOperationModeGrantStore(),
            audit = InMemoryOperationAuditStore(),
        )
        val g = guard(mapOf("operator" to Role.ADMIN))
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    configureTaskApiRoutes(db.runs, identity, guard = g, projectRepo = projects, operations = operations)
                    configureRunViewRoutes(db.runs, identity, SelfDevSettings.disabled(), g, projects, operations)
                    configureTaskRequestRoutes(TaskRequestRepository(db.database), db.runs, identity, g, projects, operations)
                    configureOperationApiRoutes(db.runs, db.journal, identity, g, operations)
                }
            }
            fun normalHeaders(builder: io.ktor.client.request.HttpRequestBuilder) {
                builder.header("X-Test-Principal", "operator")
                builder.header("X-Kivra-Operation-Mode", "normal")
                builder.header("X-Acting-Activity", userA)
            }
            val list = client.get("/api/runs") { normalHeaders(this) }
            assertEquals(HttpStatusCode.OK, list.status)
            assertTrue(list.bodyAsText().contains(visibleRun), list.bodyAsText())
            assertFalse(list.bodyAsText().contains(outsideRun), list.bodyAsText())

            assertTrue(client.get("/api/runs/$visibleRun") { normalHeaders(this) }.status == HttpStatusCode.OK)
            val deniedRun = client.get("/api/runs/$outsideRun") { normalHeaders(this) }
            assertEquals(HttpStatusCode.Forbidden, deniedRun.status)
            assertTrue(deniedRun.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedRun.bodyAsText())

            val deniedTask = client.post("/api/tasks") {
                normalHeaders(this)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Nope","idempotencyKey":"nope"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, deniedTask.status)
            assertTrue(deniedTask.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedTask.bodyAsText())

            val deniedComment = client.post("/api/runs/$outsideRun/comments") {
                normalHeaders(this)
                contentType(ContentType.Application.Json)
                setBody("""{"body":"Nope","idempotencyKey":"c-nope"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, deniedComment.status)
            assertTrue(deniedComment.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedComment.bodyAsText())

            val adminList = client.get("/api/admin/runs") { normalHeaders(this) }
            assertEquals(HttpStatusCode.OK, adminList.status)
            assertTrue(adminList.bodyAsText().contains(visibleRun))
            assertFalse(adminList.bodyAsText().contains(outsideRun))
            val deniedAdminRun = client.get("/api/admin/runs/$outsideRun") { normalHeaders(this) }
            assertEquals(HttpStatusCode.Forbidden, deniedAdminRun.status)
            assertTrue(deniedAdminRun.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedAdminRun.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.get("/api/selfdev/status") { normalHeaders(this) }.status)

            // 承認依頼 (TaskRequest) は範囲内 Project だけ。範囲外の一覧・投入は 403。
            val visibleRequest = client.post("/api/projects/$visible/requests") {
                normalHeaders(this)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Visible request","idempotencyKey":"req-vis"}""")
            }
            assertEquals(HttpStatusCode.Created, visibleRequest.status)
            val outsideRequest = client.post("/api/projects/$outside/requests") {
                normalHeaders(this)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Outside request","idempotencyKey":"req-out"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, outsideRequest.status)
            assertTrue(outsideRequest.bodyAsText().contains("FORBIDDEN_SCOPE"), outsideRequest.bodyAsText())
            assertEquals(HttpStatusCode.OK, client.get("/api/projects/$visible/requests") { normalHeaders(this) }.status)
            val outsideList = client.get("/api/projects/$outside/requests") { normalHeaders(this) }
            assertEquals(HttpStatusCode.Forbidden, outsideList.status)
            assertTrue(outsideList.bodyAsText().contains("FORBIDDEN_SCOPE"), outsideList.bodyAsText())

            // Run の操作履歴 (OperationApi) も範囲内 Run だけ。
            assertEquals(HttpStatusCode.OK, client.get("/api/runs/$visibleRun/operations") { normalHeaders(this) }.status)
            val deniedOps = client.get("/api/runs/$outsideRun/operations") { normalHeaders(this) }
            assertEquals(HttpStatusCode.Forbidden, deniedOps.status)
            assertTrue(deniedOps.bodyAsText().contains("FORBIDDEN_SCOPE"), deniedOps.bodyAsText())

            // 特権モードは従来どおり全対象を扱える。
            val token = operations.issuePrivileged("operator").token
            val privilegedList = client.get("/api/runs") {
                header("X-Test-Principal", "operator")
                header("X-Kivra-Operation-Mode", "privileged")
                header("X-Kivra-Privileged-Token", token)
            }
            assertEquals(HttpStatusCode.OK, privilegedList.status)
            assertTrue(privilegedList.bodyAsText().contains(visibleRun))
            assertTrue(privilegedList.bodyAsText().contains(outsideRun))
            val privilegedTask = client.post("/api/tasks") {
                header("X-Test-Principal", "operator")
                header("X-Kivra-Operation-Mode", "privileged")
                header("X-Kivra-Privileged-Token", token)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"Priv task","idempotencyKey":"priv-k"}""")
            }
            assertEquals(HttpStatusCode.Accepted, privilegedTask.status)
        }
    }
}
