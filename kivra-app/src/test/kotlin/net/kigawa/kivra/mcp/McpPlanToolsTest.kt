package net.kigawa.kivra.mcp

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.oidcOwnerKey
import net.kigawa.kivra.auth.OidcTestTokens
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.plan.PlanManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbPlanInvitationStore
import net.kigawa.kivra.db.DbPlanRevisionStore
import net.kigawa.kivra.db.DbPlanStore
import net.kigawa.kivra.db.DbPlannerStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbProjectStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.Ulid
import net.kigawa.kivra.github.RepoRef
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.routes.OperationContextService
import net.kigawa.kivra.routes.PermissionGuard
import net.kigawa.kivra.routes.legacyPermissionGuard

/**
 * The plan tools on `/mcp`, through the production wiring on H2 with the real repositories and the real JWT verifier.
 * The human operator is `sub-bob`; the AI principal is the owner key of `sub-alice`.
 */
class McpPlanToolsTest {
    private val clock: Clock = Clock.systemUTC()
    private val repo = RepoRef("kigawa-net", "kivra")
    private val aliceOwner = oidcOwnerKey(OidcTestTokens.ISSUER, "sub-alice")!!

    private val readToken get() = McpTestTokens.token(subject = "sub-bob", scope = "${McpTestTokens.READ_SCOPE} $SCOPE_PLAN_READ")
    private val aiToken get() = McpTestTokens.token(subject = "sub-alice", scope = "${McpTestTokens.READ_SCOPE} $SCOPE_PLAN_READ")
    private val writeToken
        get() = McpTestTokens.token(
            subject = "sub-bob",
            scope = "${McpTestTokens.READ_SCOPE} $SCOPE_PLAN_READ $SCOPE_PLAN_WRITE",
        )

    private fun env(plan: Boolean, text: Boolean, writeEnabled: Boolean = false): Map<String, String> = mapOf(
        "KIVRA_AUTH_MODE" to "oidc-jwt",
        "KIVRA_OIDC_ISSUER" to OidcTestTokens.ISSUER,
        "KIVRA_OIDC_AUDIENCE" to OidcTestTokens.AUDIENCE,
        "KIVRA_OIDC_REQUIRED_ROLE" to OidcTestTokens.REQUIRED_ROLE,
        McpSettings.ENV_ENABLED to "true",
        McpSettings.ENV_AUDIENCE to McpTestTokens.MCP_AUDIENCE,
        McpSettings.ENV_ALLOWED_HOSTS to McpTestTokens.HOST,
        McpSettings.ENV_PLAN_ENABLED to plan.toString(),
        McpSettings.ENV_PLAN_TEXT_ENABLED to text.toString(),
        McpSettings.ENV_WRITE_ENABLED to writeEnabled.toString(),
        McpSettings.ENV_WRITE_RATE_PER_MINUTE to "1000",
    )

    private class Fixture(val db: TestDb, val activities: DbActivityStore, val planManager: PlanManager, val projectStore: DbProjectStore)

    private fun fixture(): Fixture {
        val db = TestDb()
        val activities = DbActivityStore(db.database, clock)
        for (id in listOf("act-creator", "act-backend")) {
            activities.put(
                Activity(
                    id = ActivityId(id),
                    parentId = null,
                    type = ActivityType.AI,
                    name = id,
                    description = "",
                    operation = OperationDefinition(kind = "noop"),
                    domainBindPerms = setOf(DomainBindPerm(emptySet())),
                    scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
                    revision = 0,
                    status = ActivityStatus.ACTIVE,
                ),
            )
        }
        val projects = DbProjectStore(db.database)
        val plans = PlanManager(
            plans = DbPlanStore(db.database),
            planners = DbPlannerStore(db.database),
            invitations = DbPlanInvitationStore(db.database),
            revisions = DbPlanRevisionStore(db.database),
            projects = projects,
            clock = clock,
            newProjectId = { Ulid.generate(clock) },
        )
        return Fixture(db, activities, plans, projects)
    }

    private fun deps(
        f: Fixture,
        plan: Boolean = true,
        text: Boolean = false,
        guard: PermissionGuard? = null,
        writeEnabled: Boolean = false,
        operations: OperationContextService? = null,
    ): McpRouteDeps {
        val e = env(plan, text, writeEnabled)
        return buildMcpRouteDeps(
            McpSettings.fromEnv(e), e, f.db.runs, repo,
            jwkProvider = OidcTestTokens.jwks(), guard = guard,
            projects = ProjectRepository(f.db.database, clock),
            plans = if (plan) {
                McpPlanDeps(f.planManager, f.projectStore, f.activities, textEnabled = text, operations = operations)
            } else null,
            operations = operations,
        )!!
    }

    private fun ApplicationTestBuilder.setUp(deps: McpRouteDeps) {
        application {
            install(ContentNegotiation) { json() }
            routing { configureMcpRoutes(deps) }
        }
    }

    private suspend fun ApplicationTestBuilder.rpc(
        body: String,
        token: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Host, McpTestTokens.HOST)
            header(HttpHeaders.Authorization, "Bearer $token")
            extraHeaders.forEach { (name, value) -> header(name, value) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun call(name: String, args: String, id: Int = 1) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$args}}"""

    private suspend fun ApplicationTestBuilder.callTool(name: String, args: String, token: String): JsonObject =
        rpc(call(name, args), token).json()

    private suspend fun ApplicationTestBuilder.listed(token: String): List<String> =
        rpc("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""", token).json()["result"]!!.jsonObject["tools"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun JsonObject.result(): JsonObject = this["result"]!!.jsonObject
    private fun JsonObject.isError(): Boolean = result()["isError"]!!.jsonPrimitive.content.toBoolean()
    private fun JsonObject.structured(): JsonObject = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.errorCode(): String = structured()["reason_code"]!!.jsonPrimitive.content
    private fun JsonObject.rpcErrorCode(): Int = this["error"]!!.jsonObject["code"]!!.jsonPrimitive.content.toInt()

    @Test
    fun `plan tools are registered only while the plan switch is on and the scope is held`() {
        val off = fixture()
        try {
            testApplication {
                setUp(deps(off, plan = false, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                assertTrue(listed(readToken).none { it.startsWith("kivra_plan_") })
            }
        } finally {
            off.db.close()
        }
        val readOnly = fixture()
        try {
            testApplication {
                setUp(deps(readOnly, plan = true, writeEnabled = false, guard = legacyPermissionGuard(aliceOwner)))
                val readList = listed(readToken)
                assertTrue("kivra_plan_list" in readList)
                assertTrue("kivra_plan_get" in readList)
                assertFalse("kivra_plan_create" in readList, "writes need the write switch")
                // A token without the plan read scope sees none of them.
                val otherToken = McpTestTokens.token(subject = "sub-bob", scope = McpTestTokens.READ_SCOPE)
                assertTrue(listed(otherToken).none { it.startsWith("kivra_plan_") })
            }
        } finally {
            readOnly.db.close()
        }
        val writable = fixture()
        try {
            testApplication {
                setUp(deps(writable, plan = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                val writeList = listed(writeToken)
                assertTrue("kivra_plan_create" in writeList)
                assertTrue("kivra_plan_revision_add" in writeList)
                assertTrue("kivra_plan_apply" in writeList)
                // A call without the write scope is refused (insufficient scope).
                val denied = callTool("kivra_plan_create", """{"type":"CREATE","created_by":"act-creator","name":"X"}""", readToken)
                assertTrue(denied.containsKey("error"))
            }
        } finally {
            writable.db.close()
        }
    }

    @Test
    fun `create invite join revise review finalize apply and read back`() {
        val f = fixture()
        try {
            testApplication {
                setUp(deps(f, plan = true, text = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                val created = callTool(
                    "kivra_plan_create",
                    """{"type":"CREATE","created_by":"act-creator","name":"SSO Platform","description":"OIDC"}""",
                    writeToken,
                )
                assertFalse(created.isError(), created.toString())
                val planId = created.structured()["id"]!!.jsonPrimitive.content
                assertEquals("CREATED", created.structured()["status"]!!.jsonPrimitive.content)

                val invited = callTool(
                    "kivra_plan_invite",
                    """{"plan_id":"$planId","activity_id":"act-backend"}""",
                    writeToken,
                )
                assertFalse(invited.isError(), invited.toString())
                val invitationId = invited.structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content

                val accepted = callTool(
                    "kivra_plan_invitation_accept",
                    """{"plan_id":"$planId","invitation_id":"$invitationId","role":"backend"}""",
                    writeToken,
                )
                assertFalse(accepted.isError(), accepted.toString())
                assertEquals("true", accepted.structured()["ok"]!!.jsonPrimitive.content)

                val planners = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                assertFalse(planners.isError(), planners.toString())
                val planner = planners.structured()["planners"]!!.jsonArray.single().jsonObject
                val plannerId = planner["id"]!!.jsonPrimitive.content
                assertEquals("act-backend", planner["activity_id"]!!.jsonPrimitive.content)
                assertEquals("ACTIVE", planner["status"]!!.jsonPrimitive.content)

                // Working memory: written while planning, text-gated in the context read.
                val memoryAdded = callTool(
                    "kivra_plan_memory_add",
                    """{"plan_id":"$planId","planner_id":"$plannerId","content":"論点: OIDC の範囲"}""",
                    writeToken,
                )
                assertFalse(memoryAdded.isError(), memoryAdded.toString())
                assertEquals("true", memoryAdded.structured()["untrusted"]!!.jsonPrimitive.content)
                assertEquals("論点: OIDC の範囲", memoryAdded.structured()["memory"]!!.jsonObject["content"]!!.jsonPrimitive.content)

                val revised = callTool(
                    "kivra_plan_revision_add",
                    """{"plan_id":"$planId","planner_id":"$plannerId","rationale":"初版","definition":{""" +
                        """"name":"SSO Platform","description":"統合認証","requirements":[{"title":"OIDC"}],""" +
                        """"strategy":"段階移行","completionCriteria":["ログインできる"],"budgetMinor":4000000000}}""",
                    writeToken,
                )
                assertFalse(revised.isError(), revised.toString())
                val planRevisionId = revised.structured()["revision"]!!.jsonObject["id"]!!.jsonPrimitive.content

                // Judgements: approve, then change to reject (history keeps both; summary counts the latest). Text is gated.
                val judged = callTool(
                    "kivra_plan_judge",
                    """{"plan_id":"$planId","revision_id":"$planRevisionId","planner_id":"$plannerId","verdict":"APPROVE","comment":"範囲は妥当"}""",
                    writeToken,
                )
                assertFalse(judged.isError(), judged.toString())
                assertEquals("APPROVE", judged.structured()["judgement"]!!.jsonObject["verdict"]!!.jsonPrimitive.content)
                assertEquals("範囲は妥当", judged.structured()["judgement"]!!.jsonObject["comment"]!!.jsonPrimitive.content)
                callTool(
                    "kivra_plan_judge",
                    """{"plan_id":"$planId","revision_id":"$planRevisionId","planner_id":"$plannerId","verdict":"REJECT"}""",
                    writeToken,
                )
                val judgements = callTool(
                    "kivra_plan_judgements",
                    """{"plan_id":"$planId","revision_id":"$planRevisionId"}""",
                    readToken,
                )
                assertFalse(judgements.isError(), judgements.toString())
                val summary = judgements.structured()["summary"]!!.jsonObject
                assertEquals(plannerId, summary["rejected"]!!.jsonArray.single().jsonPrimitive.content)
                assertEquals(0, summary["approved"]!!.jsonArray.size)
                assertEquals(2, judgements.structured()["judgements"]!!.jsonArray.size)
                val aiJudgements = callTool(
                    "kivra_plan_judgements",
                    """{"plan_id":"$planId","revision_id":"$planRevisionId"}""",
                    aiToken,
                )
                assertFalse(aiJudgements.isError(), aiJudgements.toString())
                assertTrue(
                    aiJudgements.structured()["judgements"]!!.jsonArray.none { it.jsonObject.containsKey("comment") },
                )

                assertFalse(
                    callTool("kivra_plan_review", """{"plan_id":"$planId"}""", writeToken).isError(),
                )
                assertFalse(
                    callTool("kivra_plan_finalize", """{"plan_id":"$planId","revision_id":"$planRevisionId"}""", writeToken).isError(),
                )
                val applied = callTool("kivra_plan_apply", """{"plan_id":"$planId"}""", writeToken)
                assertFalse(applied.isError(), applied.toString())
                val projectId = applied.structured()["project_id"]!!.jsonPrimitive.content
                assertEquals("true", applied.structured()["created"]!!.jsonPrimitive.content)
                // Re-applying is idempotent (same project, created=false).
                val again = callTool("kivra_plan_apply", """{"plan_id":"$planId"}""", writeToken)
                assertFalse(again.isError(), again.toString())
                assertEquals(projectId, again.structured()["project_id"]!!.jsonPrimitive.content)
                assertEquals("false", again.structured()["created"]!!.jsonPrimitive.content)

                val got = callTool("kivra_plan_get", """{"id":"$planId"}""", readToken)
                assertFalse(got.isError(), got.toString())
                assertEquals("true", got.structured()["untrusted"]!!.jsonPrimitive.content)
                val planObj = got.structured()["plan"]!!.jsonObject
                assertEquals("APPLIED", planObj["status"]!!.jsonPrimitive.content)
                assertEquals(projectId, planObj["applied_project_id"]!!.jsonPrimitive.content)
                assertEquals("SSO Platform", planObj["name"]!!.jsonPrimitive.content)

                val list = callTool("kivra_plan_list", """{"created_by":"act-creator"}""", readToken)
                assertFalse(list.isError(), list.toString())
                assertEquals(1, list.structured()["plans"]!!.jsonArray.size)

                val revisions = callTool("kivra_plan_revisions", """{"plan_id":"$planId"}""", readToken)
                assertFalse(revisions.isError(), revisions.toString())
                val definition = revisions.structured()["revisions"]!!.jsonArray.single().jsonObject["definition"]!!.jsonObject
                assertEquals(4000000000L, definition["budgetMinor"]!!.jsonPrimitive.content.toLong())
                assertEquals("統合認証", definition["description"]!!.jsonPrimitive.content)

                // Audit events: reasons and details are text-gated like the other reads.
                val audit = callTool("kivra_plan_audit", """{"plan_id":"$planId"}""", readToken)
                assertFalse(audit.isError(), audit.toString())
                assertEquals("true", audit.structured()["untrusted"]!!.jsonPrimitive.content)
                val auditEvents = audit.structured()["events"]!!.jsonArray.map { it.jsonObject }
                assertTrue(auditEvents.any { it["action"]!!.jsonPrimitive.content == "PROJECT_CREATED" })
                val createdAudit = auditEvents.first { it["action"]!!.jsonPrimitive.content == "PROJECT_CREATED" }
                assertEquals("初版", createdAudit["reason"]!!.jsonPrimitive.content)
                assertEquals(projectId, createdAudit["project_id"]!!.jsonPrimitive.content)

                // Planning costs: recorded on the planner's activity, summed per planner, notes are text-gated.
                val plannerIdForCost = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                    .structured()["planners"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
                val costAdded = callTool(
                    "kivra_plan_cost_add",
                    """{"plan_id":"$planId","planner_id":"$plannerIdForCost","amount_minor":600,"note":"設計"}""",
                    writeToken,
                )
                assertFalse(costAdded.isError(), costAdded.toString())
                val costObj = costAdded.structured()["cost"]!!.jsonObject
                assertEquals("600", costObj["amount_minor"]!!.jsonPrimitive.content)
                assertEquals("JPY", costObj["currency"]!!.jsonPrimitive.content)
                assertEquals("設計", costObj["note"]!!.jsonPrimitive.content)
                val costsRead = callTool("kivra_plan_costs", """{"plan_id":"$planId"}""", readToken)
                assertFalse(costsRead.isError(), costsRead.toString())
                assertEquals("600", costsRead.structured()["total"]!!.jsonArray.single().jsonObject["amount_minor"]!!.jsonPrimitive.content)
                assertEquals("設計", costsRead.structured()["costs"]!!.jsonArray.single().jsonObject["note"]!!.jsonPrimitive.content)
                val aiCosts = callTool("kivra_plan_costs", """{"plan_id":"$planId"}""", aiToken)
                assertFalse(aiCosts.isError(), aiCosts.toString())
                assertFalse(aiCosts.structured()["costs"]!!.jsonArray.single().jsonObject.containsKey("note"))

                // Context composes plan / planners / active revision / messages / memories; text is gated.
                val context = callTool(
                    "kivra_plan_context",
                    """{"plan_id":"$planId","planner_id":"$plannerId"}""",
                    readToken,
                )
                assertFalse(context.isError(), context.toString())
                assertTrue(context.structured().containsKey("active_revision"))
                assertEquals(plannerId, context.structured()["planner"]!!.jsonObject["id"]!!.jsonPrimitive.content)
                assertEquals(
                    "論点: OIDC の範囲",
                    context.structured()["memories"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content,
                )
                val aiContext = callTool(
                    "kivra_plan_context",
                    """{"plan_id":"$planId","planner_id":"$plannerId"}""",
                    aiToken,
                )
                assertFalse(aiContext.isError(), aiContext.toString())
                assertFalse(aiContext.structured()["memories"]!!.jsonArray.single().jsonObject.containsKey("content"))
                assertFalse(aiContext.structured().containsKey("untrusted"))

                // The AI principal never receives text, even while the text switch is on.
                val aiAudit = callTool("kivra_plan_audit", """{"plan_id":"$planId"}""", aiToken)
                assertFalse(aiAudit.isError(), aiAudit.toString())
                val aiEvents = aiAudit.structured()["events"]!!.jsonArray.map { it.jsonObject }
                assertTrue(aiEvents.none { it.containsKey("reason") || it.containsKey("detail") })

                val aiGet = callTool("kivra_plan_get", """{"id":"$planId"}""", aiToken)
                assertFalse(aiGet.isError(), aiGet.toString())
                assertFalse(aiGet.structured()["plan"]!!.jsonObject.containsKey("name"))

                // A missing plan is NOT_FOUND and an invalid argument is a JSON-RPC error (-32602).
                val missing = callTool("kivra_plan_get", """{"id":"no-such"}""", readToken)
                assertTrue(missing.isError())
                assertEquals("NOT_FOUND", missing.errorCode())
                val badArgs = callTool("kivra_plan_list", """{"unexpected":1}""", readToken)
                assertEquals(-32602, badArgs.rpcErrorCode())
            }
            testApplication {
                setUp(deps(f, plan = true, text = false, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                val noText = callTool("kivra_plan_list", """{}""", readToken)
                assertFalse(noText.isError(), noText.toString())
                val planObj = noText.structured()["plans"]!!.jsonArray.single().jsonObject
                assertFalse(planObj.containsKey("name"))
                assertFalse(planObj.containsKey("description"))
            }
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a project without a revision is replanned over MCP and gets revision 1`() {
        val f = fixture()
        try {
            testApplication {
                setUp(deps(f, plan = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                // A project made outside any plan (a V38 row: no revision yet).
                val legacyId = ProjectRepository(f.db.database, clock).create("Legacy", null).projectId
                val created = callTool(
                    "kivra_plan_create",
                    """{"type":"REPLAN","created_by":"act-creator","name":"replan","target_project_id":"$legacyId"}""",
                    writeToken,
                )
                assertFalse(created.isError(), created.toString())
                val planId = created.structured()["id"]!!.jsonPrimitive.content
                val got = callTool("kivra_plan_get", """{"id":"$planId"}""", readToken).structured()["plan"]!!.jsonObject
                assertEquals(legacyId, got["target_project_id"]!!.jsonPrimitive.content)
                assertFalse(got.containsKey("base_project_revision_id"))
                // An unknown base revision is INVALID_TARGET.
                val badBase = callTool(
                    "kivra_plan_create",
                    """{"type":"REPLAN","created_by":"act-creator","name":"x","target_project_id":"$legacyId",""" +
                        """"base_project_revision_id":"no-such"}""",
                    writeToken,
                )
                assertEquals("INVALID_TARGET", badBase.errorCode())

                val invitationId = callTool(
                    "kivra_plan_invite", """{"plan_id":"$planId","activity_id":"act-backend"}""", writeToken,
                ).structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool(
                        "kivra_plan_invitation_accept",
                        """{"plan_id":"$planId","invitation_id":"$invitationId","role":"backend"}""",
                        writeToken,
                    ).isError(),
                )
                val plannerId = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                    .structured()["planners"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
                val planRevisionId = callTool(
                    "kivra_plan_revision_add",
                    """{"plan_id":"$planId","planner_id":"$plannerId","rationale":"first",""" +
                        """"definition":{"name":"Legacy revised","requirements":[{"title":"OIDC"}]}}""",
                    writeToken,
                ).structured()["revision"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(callTool("kivra_plan_review", """{"plan_id":"$planId"}""", writeToken).isError())
                assertFalse(
                    callTool("kivra_plan_finalize", """{"plan_id":"$planId","revision_id":"$planRevisionId"}""", writeToken).isError(),
                )
                val applied = callTool("kivra_plan_apply", """{"plan_id":"$planId"}""", writeToken)
                assertFalse(applied.isError(), applied.toString())
                assertEquals(legacyId, applied.structured()["project_id"]!!.jsonPrimitive.content)
                assertEquals("false", applied.structured()["created"]!!.jsonPrimitive.content)
                // The existing row keeps its id and status and now carries revision 1 (previous: none).
                val projectId = net.kigawa.kivra.core.plan.ProjectId(legacyId)
                val project = f.projectStore.get(projectId)
                assertTrue(project != null)
                assertEquals(net.kigawa.kivra.core.plan.ProjectStatus.ACTIVE, project?.status)
                val rows = f.projectStore.revisionsOf(projectId)
                assertEquals(listOf(1L), rows.map { it.revision })
                assertEquals(null, rows.single().previousRevisionId)
                // A later replan must name the current revision: an omitted base is a mismatch.
                val stale = callTool(
                    "kivra_plan_create",
                    """{"type":"REPLAN","created_by":"act-creator","name":"again","target_project_id":"$legacyId"}""",
                    writeToken,
                )
                assertEquals("REVISION_MISMATCH", stale.errorCode())
            }
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `agreement rule is chosen at creation and checked at finalize over MCP`() {
        val f = fixture()
        try {
            testApplication {
                setUp(deps(f, plan = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                val created = callTool(
                    "kivra_plan_create",
                    """{"type":"CREATE","created_by":"act-creator","name":"P","agreement_rule":"MAJORITY"}""",
                    writeToken,
                )
                assertFalse(created.isError(), created.toString())
                val planId = created.structured()["id"]!!.jsonPrimitive.content
                val got = callTool("kivra_plan_get", """{"id":"$planId"}""", readToken).structured()["plan"]!!.jsonObject
                assertEquals("MAJORITY", got["agreement_rule"]!!.jsonPrimitive.content)
                // An unknown rule is a JSON-RPC invalid-params error (-32602).
                val bad = callTool(
                    "kivra_plan_create",
                    """{"type":"CREATE","created_by":"act-creator","name":"P","agreement_rule":"WHAT"}""",
                    writeToken,
                )
                assertEquals(-32602, bad.rpcErrorCode())

                val invitationId = callTool(
                    "kivra_plan_invite", """{"plan_id":"$planId","activity_id":"act-backend"}""", writeToken,
                ).structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool(
                        "kivra_plan_invitation_accept",
                        """{"plan_id":"$planId","invitation_id":"$invitationId","role":"backend"}""",
                        writeToken,
                    ).isError(),
                )
                val plannerId = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                    .structured()["planners"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
                val planRevisionId = callTool(
                    "kivra_plan_revision_add",
                    """{"plan_id":"$planId","planner_id":"$plannerId","rationale":"first",""" +
                        """"definition":{"name":"P","requirements":[{"title":"OIDC"}]}}""",
                    writeToken,
                ).structured()["revision"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(callTool("kivra_plan_review", """{"plan_id":"$planId"}""", writeToken).isError())
                // MAJORITY: with no judgements yet (0 approve, 0 reject) finalize is refused; one approval passes.
                val refused = callTool(
                    "kivra_plan_finalize", """{"plan_id":"$planId","revision_id":"$planRevisionId"}""", writeToken,
                )
                assertTrue(refused.isError())
                assertEquals("AGREEMENT_NOT_MET", refused.errorCode())
                assertFalse(
                    callTool(
                        "kivra_plan_judge",
                        """{"plan_id":"$planId","revision_id":"$planRevisionId","planner_id":"$plannerId","verdict":"APPROVE"}""",
                        writeToken,
                    ).isError(),
                )
                assertFalse(
                    callTool(
                        "kivra_plan_finalize", """{"plan_id":"$planId","revision_id":"$planRevisionId"}""", writeToken,
                    ).isError(),
                )
                val applied = callTool("kivra_plan_apply", """{"plan_id":"$planId"}""", writeToken)
                assertFalse(applied.isError(), applied.toString())
            }
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `invitations can be declined and revoked, and planners can leave or be removed`() {
        val f = fixture()
        try {
            testApplication {
                setUp(deps(f, plan = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner)))
                val planId = callTool(
                    "kivra_plan_create",
                    """{"type":"CREATE","created_by":"act-creator","name":"P"}""",
                    writeToken,
                ).structured()["id"]!!.jsonPrimitive.content
                val declinedId = callTool(
                    "kivra_plan_invite", """{"plan_id":"$planId","activity_id":"act-backend"}""", writeToken,
                ).structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool("kivra_plan_invitation_decline", """{"plan_id":"$planId","invitation_id":"$declinedId"}""", writeToken).isError(),
                )
                val revokeId = callTool(
                    "kivra_plan_invite", """{"plan_id":"$planId","activity_id":"act-backend"}""", writeToken,
                ).structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool("kivra_plan_invitation_revoke", """{"plan_id":"$planId","invitation_id":"$revokeId"}""", writeToken).isError(),
                )
                // An answered invitation cannot be revoked (WRONG_STATUS).
                val again = callTool("kivra_plan_invitation_revoke", """{"plan_id":"$planId","invitation_id":"$declinedId"}""", writeToken)
                assertTrue(again.isError())
                assertEquals("WRONG_STATUS", again.errorCode())

                val invitations = callTool("kivra_plan_invitations", """{"plan_id":"$planId"}""", readToken)
                val statuses = invitations.structured()["invitations"]!!.jsonArray.map { it.jsonObject["status"]!!.jsonPrimitive.content }
                assertEquals(listOf("DECLINED", "REVOKED"), statuses)

                // A planner can leave; the row stays as history (LEFT).
                val inviteId = callTool(
                    "kivra_plan_invite", """{"plan_id":"$planId","activity_id":"act-backend"}""", writeToken,
                ).structured()["invitation"]!!.jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool("kivra_plan_invitation_accept", """{"plan_id":"$planId","invitation_id":"$inviteId"}""", writeToken).isError(),
                )
                val plannerId = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                    .structured()["planners"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
                assertFalse(
                    callTool("kivra_plan_planner_leave", """{"plan_id":"$planId","planner_id":"$plannerId"}""", writeToken).isError(),
                )
                val afterLeave = callTool("kivra_plan_planners", """{"plan_id":"$planId"}""", readToken)
                    .structured()["planners"]!!.jsonArray.single().jsonObject
                assertEquals("LEFT", afterLeave["status"]!!.jsonPrimitive.content)

                // Status changes go through the transition table only.
                val cancelled = callTool(
                    "kivra_plan_status", """{"plan_id":"$planId","status":"CANCELLED"}""", writeToken,
                )
                assertFalse(cancelled.isError(), cancelled.toString())
                val bad = callTool("kivra_plan_status", """{"plan_id":"$planId","status":"PLANNING"}""", writeToken)
                assertTrue(bad.isError())
                assertEquals("WRONG_STATUS", bad.errorCode())
            }
        } finally {
            f.db.close()
        }
    }
    @Test
    fun `plan tools follow the operation context when the headers are present`() {
        val f = fixture()
        try {
            val members = InMemoryUserActivityMemberStore()
            val operations = OperationContextService(
                f.activities, DbOrderStore(f.db.database, clock), DbTaskStore(f.db.database, clock),
                members, InMemoryOperationModeGrantStore(), InMemoryOperationAuditStore(),
            )
            val userOwner = oidcOwnerKey(OidcTestTokens.ISSUER, "sub-bob")!!
            for (id in listOf("act-user", "act-outside")) {
                f.activities.put(
                    Activity(
                        id = ActivityId(id), parentId = null, type = ActivityType.USER, name = id, description = "",
                        operation = OperationDefinition(kind = "noop"), domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
                        revision = 0, status = ActivityStatus.ACTIVE,
                    ),
                )
            }
            operations.addUserMember(ActivityId("act-user"), userOwner)
            testApplication {
                setUp(deps(f, plan = true, writeEnabled = true, guard = legacyPermissionGuard(aliceOwner), operations = operations))
                val normal = mapOf("X-Kivra-Operation-Mode" to "normal", "X-Acting-Activity" to "act-user")
                // ヘッダ無し (LEGACY) は従来どおり別 Activity 名義で作成できる。
                val outsidePlan = rpc(
                    call("kivra_plan_create", """{"type":"CREATE","created_by":"act-outside","name":"outside"}"""),
                    writeToken,
                ).json()
                assertFalse(outsidePlan.isError(), outsidePlan.toString())
                val outsidePlanId = outsidePlan.structured()["id"]!!.jsonPrimitive.content

                // ヘッダ無しなら範囲外の Plan も読める (AI の API トークン経路)。
                assertFalse(
                    rpc(call("kivra_plan_get", """{"id":"$outsidePlanId"}"""), writeToken).json().isError(),
                )

                // 通常モード: 選択中 User Activity が参加していない Plan は読めず、別 Activity 名義でも作成できない。
                val deniedGet = rpc(call("kivra_plan_get", """{"id":"$outsidePlanId"}"""), writeToken, normal).json()
                assertTrue(deniedGet.isError(), deniedGet.toString())
                assertEquals("FORBIDDEN_SCOPE", deniedGet.errorCode())
                val deniedCreate = rpc(
                    call("kivra_plan_create", """{"type":"CREATE","created_by":"act-outside","name":"x"}"""),
                    writeToken, normal,
                ).json()
                assertEquals("FORBIDDEN_SCOPE", deniedCreate.errorCode())
                val ownPlan = rpc(
                    call("kivra_plan_create", """{"type":"CREATE","created_by":"act-user","name":"own"}"""),
                    writeToken, normal,
                ).json()
                assertFalse(ownPlan.isError(), ownPlan.toString())
                val ownPlanId = ownPlan.structured()["id"]!!.jsonPrimitive.content
                val listed = rpc(call("kivra_plan_list", """{}"""), writeToken, normal).json()
                assertFalse(listed.isError(), listed.toString())
                val ids = listed.structured()["plans"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
                assertTrue(ownPlanId in ids && outsidePlanId !in ids, "ids=$ids")
                val deniedInvite = rpc(
                    call(
                        "kivra_plan_invite",
                        """{"plan_id":"$ownPlanId","activity_id":"act-outside"}""",
                    ),
                    writeToken, normal,
                ).json()
                assertEquals("FORBIDDEN_SCOPE", deniedInvite.errorCode())
            }
        } finally {
            f.db.close()
        }
    }

}
