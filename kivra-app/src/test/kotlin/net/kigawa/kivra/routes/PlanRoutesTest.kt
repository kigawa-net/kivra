package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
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
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.plan.PlanManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbPlanAuditStore
import net.kigawa.kivra.db.DbPlanInvitationStore
import net.kigawa.kivra.db.DbPlanJudgementStore
import net.kigawa.kivra.db.DbPlannerMemoryStore
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.DbPlanRevisionStore
import net.kigawa.kivra.db.DbPlanStore
import net.kigawa.kivra.db.DbPlannerStore
import net.kigawa.kivra.db.DbProjectStore
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.Ulid

private val planIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val PLAN_OPERATOR = "operator@example.com"

class PlanRoutesTest {
    private val clock: Clock = Clock.systemUTC()
    private val json = Json { ignoreUnknownKeys = true }

    private fun ApplicationTestBuilder.setUp(db: TestDb) {
        val activities = DbActivityStore(db.database, clock)
        val projects = DbProjectStore(db.database)
        val plans = PlanManager(
            plans = DbPlanStore(db.database),
            planners = DbPlannerStore(db.database),
            invitations = DbPlanInvitationStore(db.database),
            revisions = DbPlanRevisionStore(db.database),
            projects = projects,
            clock = clock,
            newProjectId = { Ulid.generate(clock) },
            activities = activities,
            audit = DbPlanAuditStore(db.database),
            memories = DbPlannerMemoryStore(db.database),
            judgements = DbPlanJudgementStore(db.database),
        )
        for (id in listOf("act-creator", "act-backend", "act-security")) {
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
        application {
            install(ContentNegotiation) { json() }
            routing { configurePlanRoutes(plans, projects, activities, planIdentity) }
        }
    }

    @Test
    fun `create invite join revise finalize and apply over REST`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"SSO Platform","description":"OIDC"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val planJson = json.parseToJsonElement(created.bodyAsText()).jsonObject
            val planId = planJson["id"]!!.jsonPrimitive.content
            assertEquals("CREATED", planJson["status"]!!.jsonPrimitive.content)
            assertEquals("null", planJson["targetProjectId"]!!.jsonPrimitive.content)

            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            assertEquals(HttpStatusCode.Created, invited.status)
            val invitationId = json.parseToJsonElement(invited.bodyAsText())
                .jsonObject["id"]!!.jsonPrimitive.content

            val accepted = client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                // 承諾は招待された Activity の意思 (docs/design/23)。
                header("X-Acting-Activity", "act-backend")
                contentType(ContentType.Application.Json)
                setBody("""{"role":"backend"}""")
            }
            assertEquals(HttpStatusCode.OK, accepted.status)

            val planners = client.get("/api/plans/$planId/planners") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, planners.status)
            val plannerJson = json.parseToJsonElement(planners.bodyAsText()).jsonArray.single().jsonObject
            val plannerId = plannerJson["id"]!!.jsonPrimitive.content
            val plannerActivityId = plannerJson["activityId"]!!.jsonPrimitive.content

            val revised = client.post("/api/plans/$planId/revisions") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", plannerActivityId)
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {"plannerId":"$plannerId","rationale":"初版","definition":{
                      "name":"SSO Platform","description":"統合認証","parentActivityId":"act-creator",
                      "requirements":[{"title":"OIDC"}],
                      "strategy":"段階移行","completionCriteria":["ログインできる"],"budgetMinor":4000000000
                    }}
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.Created, revised.status)
            val planRevisionId = json.parseToJsonElement(revised.bodyAsText())
                .jsonObject["id"]!!.jsonPrimitive.content

            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/review") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/finalize") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"revisionId":"$planRevisionId"}""")
                }.status,
            )

            val applied = client.post("/api/plans/$planId/apply") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.Created, applied.status)
            val appliedJson = json.parseToJsonElement(applied.bodyAsText()).jsonObject
            val projectId = appliedJson["projectId"]!!.jsonPrimitive.content
            assertEquals("1", appliedJson["revision"]!!.jsonPrimitive.content)
            assertTrue(appliedJson["created"]!!.jsonPrimitive.content.toBoolean())

            // 同じ Plan の再適用は 200 で既存の Project を返す (§19 Idempotency)。
            val again = client.post("/api/plans/$planId/apply") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, again.status)
            assertEquals(
                projectId,
                json.parseToJsonElement(again.bodyAsText()).jsonObject["projectId"]!!.jsonPrimitive.content,
            )

            val revisions = client.get("/api/plan-projects/$projectId/revisions") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, revisions.status)
            assertEquals(1, json.parseToJsonElement(revisions.bodyAsText()).jsonArray.size)

            val plan = client.get("/api/plans/$planId") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            val appliedPlanJson = json.parseToJsonElement(plan.bodyAsText()).jsonObject
            assertEquals("APPLIED", appliedPlanJson["status"]!!.jsonPrimitive.content)
            // 適用済みの Plan は、作られた Project を返す (UI の「作られた Project を開く」がこれを使う)。
            assertEquals(projectId, appliedPlanJson["appliedProjectId"]!!.jsonPrimitive.content)
            val appliedProject = client.get("/api/plan-projects/$projectId") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(
                "act-creator",
                json.parseToJsonElement(appliedProject.bodyAsText()).jsonObject["parentActivityId"]!!.jsonPrimitive.content,
            )
        }
    }

    @Test
    fun `a project without a revision is replanned over REST and gets revision 1`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            // Plan を経ずに作られた既存 Project (Revision なし)。
            val legacy = ProjectRepository(db.database, clock).create("Legacy", "既存")
            val operator = PLAN_OPERATOR
            fun replanBody(name: String, base: String? = null): String {
                val baseJson = base?.let { ""","baseProjectRevisionId":"$it"""" } ?: ""
                return """{"type":"REPLAN","createdBy":"act-creator","name":"$name","description":"",""" +
                    """"targetProjectId":"${legacy.projectId}"$baseJson}"""
            }
            suspend fun replan(name: String, base: String? = null) = client.post("/api/plans") {
                header("X-Auth-Request-Email", operator)
                contentType(ContentType.Application.Json)
                setBody(replanBody(name, base))
            }
            // 基準を省略した REPLAN は作れる。存在しない基準は 409 INVALID_TARGET。
            val created = replan("再計画")
            assertEquals(HttpStatusCode.Created, created.status)
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val badBase = replan("x", base = "no-such")
            assertEquals(HttpStatusCode.Conflict, badBase.status)
            assertEquals("INVALID_TARGET", json.parseToJsonElement(badBase.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content)

            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", operator)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", operator)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerId = json.parseToJsonElement(
                client.get("/api/plans/$planId/planners") { header("X-Auth-Request-Email", operator) }.bodyAsText(),
            ).jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val revised = client.post("/api/plans/$planId/revisions") {
                header("X-Auth-Request-Email", operator)
                header("X-Acting-Activity", "act-backend")
                contentType(ContentType.Application.Json)
                setBody("""{"plannerId":"$plannerId","rationale":"初回","definition":{"name":"Legacy 改訂"}}""")
            }
            assertEquals(HttpStatusCode.Created, revised.status)
            val revisionId = json.parseToJsonElement(revised.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/review") { header("X-Auth-Request-Email", operator) }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/finalize") {
                    header("X-Auth-Request-Email", operator)
                    contentType(ContentType.Application.Json)
                    setBody("""{"revisionId":"$revisionId"}""")
                }.status,
            )
            // REPLAN の適用は 200 (新規作成ではない)。
            val applied = client.post("/api/plans/$planId/apply") { header("X-Auth-Request-Email", operator) }
            assertEquals(HttpStatusCode.OK, applied.status)
            val appliedJson = json.parseToJsonElement(applied.bodyAsText()).jsonObject
            assertEquals(legacy.projectId, appliedJson["projectId"]!!.jsonPrimitive.content)
            assertEquals("1", appliedJson["revision"]!!.jsonPrimitive.content)
            assertEquals("false", appliedJson["created"]!!.jsonPrimitive.content)

            val project = client.get("/api/plan-projects/${legacy.projectId}") {
                header("X-Auth-Request-Email", operator)
            }
            assertEquals(HttpStatusCode.OK, project.status)
            val projectJson = json.parseToJsonElement(project.bodyAsText()).jsonObject
            assertEquals("ACTIVE", projectJson["status"]!!.jsonPrimitive.content)
            assertEquals(appliedJson["projectRevisionId"], projectJson["currentRevisionId"])
            val revisions = client.get("/api/plan-projects/${legacy.projectId}/revisions") {
                header("X-Auth-Request-Email", operator)
            }
            val row = json.parseToJsonElement(revisions.bodyAsText()).jsonArray.single().jsonObject
            assertEquals("1", row["revision"]!!.jsonPrimitive.content)
            assertEquals("null", row["previousRevisionId"]!!.jsonPrimitive.content)
            assertEquals("Legacy 改訂", row["definition"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            // 既存 Project API 側の名前も置き換わる。
            assertEquals("Legacy 改訂", ProjectRepository(db.database, clock).get(legacy.projectId)?.name)

            // Revision を持ったら、基準を省いた REPLAN は 409 REVISION_MISMATCH。
            val stale = replan("もう一度")
            assertEquals(HttpStatusCode.Conflict, stale.status)
            assertEquals("REVISION_MISMATCH", json.parseToJsonElement(stale.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content)
            // 現在 Revision を基準にすれば作れる。
            assertEquals(HttpStatusCode.Created, replan("2 回目", base = appliedJson["projectRevisionId"]!!.jsonPrimitive.content).status)
        }
    }

    @Test
    fun `agreement rule is chosen at creation and checked at finalize`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val operator = PLAN_OPERATOR
            suspend fun createPlan(body: String) = client.post("/api/plans") {
                header("X-Auth-Request-Email", operator)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val created = createPlan(
                """{"type":"CREATE","createdBy":"act-creator","name":"P","description":"","agreementRule":"UNANIMOUS"}""",
            )
            assertEquals(HttpStatusCode.Created, created.status)
            val planJson = json.parseToJsonElement(created.bodyAsText()).jsonObject
            assertEquals("UNANIMOUS", planJson["agreementRule"]!!.jsonPrimitive.content)
            val planId = planJson["id"]!!.jsonPrimitive.content
            // 省略時は既定の RECORD_ONLY。未知のルールは 400。
            val default = createPlan("""{"type":"CREATE","createdBy":"act-creator","name":"D"}""")
            assertEquals(
                "RECORD_ONLY",
                json.parseToJsonElement(default.bodyAsText()).jsonObject["agreementRule"]!!.jsonPrimitive.content,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                createPlan("""{"type":"CREATE","createdBy":"act-creator","name":"X","agreementRule":"WHAT"}""").status,
            )

            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", operator)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", operator)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerId = json.parseToJsonElement(
                client.get("/api/plans/$planId/planners") { header("X-Auth-Request-Email", operator) }.bodyAsText(),
            ).jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val revisionId = json.parseToJsonElement(
                client.post("/api/plans/$planId/revisions") {
                    header("X-Auth-Request-Email", operator)
                    header("X-Acting-Activity", "act-backend")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","rationale":"初版","definition":{"name":"P"}}""")
                }.bodyAsText(),
            ).jsonObject["id"]!!.jsonPrimitive.content
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/review") { header("X-Auth-Request-Email", operator) }.status,
            )
            // 全会一致: 判断が無い間は 409 AGREEMENT_NOT_MET。
            val refused = client.post("/api/plans/$planId/finalize") {
                header("X-Auth-Request-Email", operator)
                contentType(ContentType.Application.Json)
                setBody("""{"revisionId":"$revisionId"}""")
            }
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(
                "AGREEMENT_NOT_MET",
                json.parseToJsonElement(refused.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content,
            )
            // 賛同を記録すると確定できる。
            assertEquals(
                HttpStatusCode.Created,
                client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                    header("X-Auth-Request-Email", operator)
                    header("X-Acting-Activity", "act-backend")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","verdict":"APPROVE"}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/finalize") {
                    header("X-Auth-Request-Email", operator)
                    contentType(ContentType.Application.Json)
                    setBody("""{"revisionId":"$revisionId"}""")
                }.status,
            )
        }
    }

    @Test
    fun `judgements are recorded and summed for a revision`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerJson = json.parseToJsonElement(
                client.get("/api/plans/$planId/planners") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.bodyAsText(),
            ).jsonArray.single().jsonObject
            val plannerId = plannerJson["id"]!!.jsonPrimitive.content
            val revisionId = json.parseToJsonElement(
                client.post("/api/plans/$planId/revisions") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-backend")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","rationale":"初版","definition":{"name":"P"}}""")
                }.bodyAsText(),
            ).jsonObject["id"]!!.jsonPrimitive.content

            // 判断はその Planner の本人操作: ヘッダなしは 400、別 Activity は 403。
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","verdict":"APPROVE"}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-security")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","verdict":"APPROVE"}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-backend")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","verdict":"MAYBE"}""")
                }.status,
            )
            val judged = client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
                contentType(ContentType.Application.Json)
                setBody("""{"plannerId":"$plannerId","verdict":"APPROVE","comment":"範囲は妥当"}""")
            }
            assertEquals(HttpStatusCode.Created, judged.status)
            val judgedJson = json.parseToJsonElement(judged.bodyAsText()).jsonObject
            assertEquals("APPROVE", judgedJson["verdict"]!!.jsonPrimitive.content)
            assertEquals("範囲は妥当", judgedJson["comment"]!!.jsonPrimitive.content)

            // 反対に変えると履歴が残り、集計は最新で数える。
            client.post("/api/plans/$planId/revisions/$revisionId/judgements") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
                contentType(ContentType.Application.Json)
                setBody("""{"plannerId":"$plannerId","verdict":"REJECT"}""")
            }
            val list = client.get("/api/plans/$planId/revisions/$revisionId/judgements") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, list.status)
            val listJson = json.parseToJsonElement(list.bodyAsText()).jsonObject
            val summary = listJson["summary"]!!.jsonObject
            assertEquals(revisionId, summary["revisionId"]!!.jsonPrimitive.content)
            assertEquals(0, summary["approved"]!!.jsonArray.size)
            assertEquals(listOf(plannerId), summary["rejected"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(0, summary["pending"]!!.jsonArray.size)
            assertEquals(2, listJson["judgements"]!!.jsonArray.size)

            // 不明な Revision / Plan は 404。
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/$planId/revisions/no-such/judgements") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/no-such/revisions/$revisionId/judgements") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
        }
    }

    @Test
    fun `planner memory and context are served and memory needs the acting activity`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerId = json.parseToJsonElement(
                client.get("/api/plans/$planId/planners") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.bodyAsText(),
            ).jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content

            // 書き込みはその Planner の本人操作 (docs/design/23): ヘッダなしは 400、別 Activity は 403。
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/plans/$planId/planners/$plannerId/memory") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"content":"論点"}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post("/api/plans/$planId/planners/$plannerId/memory") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-security")
                    contentType(ContentType.Application.Json)
                    setBody("""{"content":"論点"}""")
                }.status,
            )
            val added = client.post("/api/plans/$planId/planners/$plannerId/memory") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
                contentType(ContentType.Application.Json)
                setBody("""{"content":"論点: SSO の範囲"}""")
            }
            assertEquals(HttpStatusCode.Created, added.status)
            assertEquals("論点: SSO の範囲", json.parseToJsonElement(added.bodyAsText()).jsonObject["content"]!!.jsonPrimitive.content)

            val memory = client.get("/api/plans/$planId/planners/$plannerId/memory") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, memory.status)
            val rows = json.parseToJsonElement(memory.bodyAsText()).jsonArray
            assertEquals(1, rows.size)
            assertEquals("論点: SSO の範囲", rows.single().jsonObject["content"]!!.jsonPrimitive.content)

            val context = client.get("/api/plans/$planId/planners/$plannerId/context") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, context.status)
            val contextJson = json.parseToJsonElement(context.bodyAsText()).jsonObject
            assertEquals(planId, contextJson["plan"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals(plannerId, contextJson["planner"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals(1, contextJson["planners"]!!.jsonArray.size)
            assertEquals(1, contextJson["memories"]!!.jsonArray.size)
            assertEquals(0, contextJson["messages"]!!.jsonArray.size)
            assertEquals("null", contextJson["activeRevision"]!!.jsonPrimitive.content)

            // 不明な Planner は 404。
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/$planId/planners/no-such/memory") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/$planId/planners/no-such/context") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.status,
            )
        }
    }

    @Test
    fun `planning costs are recorded and summed per planner`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerId = json.parseToJsonElement(
                client.get("/api/plans/$planId/planners") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.bodyAsText(),
            ).jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content

            val recorded = client.post("/api/plans/$planId/planners/$plannerId/costs") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"amountMinor":600,"currency":"JPY","note":"設計の LLM 呼び出し"}""")
            }
            assertEquals(HttpStatusCode.Created, recorded.status)
            val costJson = json.parseToJsonElement(recorded.bodyAsText()).jsonObject
            assertEquals("600", costJson["amountMinor"]!!.jsonPrimitive.content)
            assertEquals("JPY", costJson["currency"]!!.jsonPrimitive.content)
            assertEquals("LLM", costJson["costType"]!!.jsonPrimitive.content)
            assertEquals(plannerId, costJson["plannerId"]!!.jsonPrimitive.content)
            assertEquals("act-backend", costJson["activityId"]!!.jsonPrimitive.content)

            val costs = client.get("/api/plans/$planId/costs") { header("X-Auth-Request-Email", PLAN_OPERATOR) }
            assertEquals(HttpStatusCode.OK, costs.status)
            val costsJson = json.parseToJsonElement(costs.bodyAsText()).jsonObject
            val plannerTotals = costsJson["planners"]!!.jsonArray.single().jsonObject
            assertEquals(plannerId, plannerTotals["plannerId"]!!.jsonPrimitive.content)
            val totals = plannerTotals["totals"]!!.jsonArray.single().jsonObject
            assertEquals("JPY", totals["currency"]!!.jsonPrimitive.content)
            assertEquals("600", totals["amountMinor"]!!.jsonPrimitive.content)
            assertEquals("1", totals["entries"]!!.jsonPrimitive.content)
            assertEquals("600", costsJson["total"]!!.jsonArray.single().jsonObject["amountMinor"]!!.jsonPrimitive.content)
            assertEquals(1, costsJson["costs"]!!.jsonArray.size)

            // 0 以下・不明な Planner・不明な Plan は拒否。
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/plans/$planId/planners/$plannerId/costs") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"amountMinor":0}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.post("/api/plans/$planId/planners/no-such-planner/costs") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"amountMinor":100}""")
                }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/no-such-plan/costs") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.status,
            )
        }
    }

    @Test
    fun `plan and project audit logs are served with reasons`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":"OIDC 基盤"}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            // 状態変更の理由は監査ログに残る。
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/status") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status":"CANCELLED","reason":"重複した計画"}""")
                }.status,
            )
            val planAudit = client.get("/api/plans/$planId/audit") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, planAudit.status)
            val planEvents = json.parseToJsonElement(planAudit.bodyAsText()).jsonArray
                .map { it.jsonObject }
            assertEquals(
                setOf("PLAN_CREATED", "PLAN_STATUS_CHANGED"),
                planEvents.map { it["action"]!!.jsonPrimitive.content }.toSet(),
            )
            val createdEvent = planEvents.first { it["action"]!!.jsonPrimitive.content == "PLAN_CREATED" }
            assertEquals("OIDC 基盤", createdEvent["reason"]!!.jsonPrimitive.content)
            assertEquals("act-creator", createdEvent["actorActivityId"]!!.jsonPrimitive.content)
            val statusEvent = planEvents.first { it["action"]!!.jsonPrimitive.content == "PLAN_STATUS_CHANGED" }
            assertEquals("重複した計画", statusEvent["reason"]!!.jsonPrimitive.content)
            assertEquals("CREATED→CANCELLED", statusEvent["detail"]!!.jsonPrimitive.content)
            assertEquals("null", statusEvent["actorActivityId"]!!.jsonPrimitive.content)

            // 2 つ目の Plan を最後まで進めて Project を作る。
            val second = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P2","description":""}""")
            }
            val plan2 = json.parseToJsonElement(second.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$plan2/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$plan2/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
            }
            val plannerId = json.parseToJsonElement(
                client.get("/api/plans/$plan2/planners") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.bodyAsText(),
            ).jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content
            val revisionId = json.parseToJsonElement(
                client.post("/api/plans/$plan2/revisions") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-backend")
                    contentType(ContentType.Application.Json)
                    setBody("""{"plannerId":"$plannerId","rationale":"初版の合意","definition":{"name":"P2"}}""")
                }.bodyAsText(),
            ).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$plan2/review") { header("X-Auth-Request-Email", PLAN_OPERATOR) }
            client.post("/api/plans/$plan2/finalize") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"revisionId":"$revisionId"}""")
            }
            val applied = client.post("/api/plans/$plan2/apply") { header("X-Auth-Request-Email", PLAN_OPERATOR) }
            assertEquals(HttpStatusCode.Created, applied.status)
            val projectId = json.parseToJsonElement(applied.bodyAsText()).jsonObject["projectId"]!!.jsonPrimitive.content

            // Project の状態変更 (理由つき) も監査ログに残る。
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plan-projects/$projectId/status") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status":"ACTIVE","reason":"開始"}""")
                }.status,
            )
            val projectAudit = client.get("/api/plan-projects/$projectId/audit") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, projectAudit.status)
            val projectEvents = json.parseToJsonElement(projectAudit.bodyAsText()).jsonArray
                .map { it.jsonObject }
            assertEquals(
                setOf("PROJECT_CREATED", "PROJECT_STATUS_CHANGED"),
                projectEvents.map { it["action"]!!.jsonPrimitive.content }.toSet(),
            )
            val revisedEvent = projectEvents.first { it["action"]!!.jsonPrimitive.content == "PROJECT_CREATED" }
            assertEquals("初版の合意", revisedEvent["reason"]!!.jsonPrimitive.content)
            assertEquals(plan2, revisedEvent["planId"]!!.jsonPrimitive.content)
            val projectStatus = projectEvents.first { it["action"]!!.jsonPrimitive.content == "PROJECT_STATUS_CHANGED" }
            assertEquals("開始", projectStatus["reason"]!!.jsonPrimitive.content)
            assertEquals("CREATED→ACTIVE", projectStatus["detail"]!!.jsonPrimitive.content)
            assertEquals("null", projectStatus["planId"]!!.jsonPrimitive.content)

            // 不明な Plan / Project は 404。
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/no-such-plan/audit") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plan-projects/01J0000000000000000000000Z/audit") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
        }
    }

    @Test
    fun `pending invitations can be revoked and answered invitations cannot`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-security"}""")
            }
            assertEquals(HttpStatusCode.Created, invited.status)
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            // 一度辞退すると応答は終端で、取消は 409 (docs/design/20 §3)。
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/invitations/$invitationId/decline") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-security")
                }.status,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                client.post("/api/plans/$planId/invitations/$invitationId/revoke") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
        }
    }

    @Test
    fun `personal operations need the acting activity header`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            // ヘッダが無ければ 400 (ACTING_REQUIRED)、対象と一致しなければ 403 (ACTING_MISMATCH)。
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-security")
                }.status,
            )
            // 一致すれば通る。承諾は招待された Activity の意思。
            assertEquals(
                HttpStatusCode.OK,
                client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                    header("X-Acting-Activity", "act-backend")
                }.status,
            )
        }
    }

    @Test
    fun `plans and invitations can be filtered per activity`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/plans") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"act-creator","name":"P","description":""}""")
            }
            val planId = json.parseToJsonElement(created.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content

            // 参加中の一覧 (docs/design/21 §2.5)。
            val beforeJoin = client.get("/api/plans?plannerActivityId=act-backend") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, beforeJoin.status)
            assertEquals(0, json.parseToJsonElement(beforeJoin.bodyAsText()).jsonArray.size)

            val invited = client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-backend"}""")
            }
            val invitationId = json.parseToJsonElement(invited.bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
            client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                header("X-Acting-Activity", "act-backend")
            }

            val joined = client.get("/api/plans?plannerActivityId=act-backend") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(1, json.parseToJsonElement(joined.bodyAsText()).jsonArray.size)
            val otherScope = client.get("/api/plans?plannerActivityId=act-security") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(0, json.parseToJsonElement(otherScope.bodyAsText()).jsonArray.size)
            val createdBy = client.get("/api/plans?createdBy=act-creator") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(1, json.parseToJsonElement(createdBy.bodyAsText()).jsonArray.size)

            // 招待待ち (PENDING のみ。承諾済みは pending=false で)。
            val pendingForBackend = client.get("/api/invitations?activityId=act-backend") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            assertEquals(0, json.parseToJsonElement(pendingForBackend.bodyAsText()).jsonArray.size)
            val acceptedForBackend = client.get("/api/invitations?activityId=act-backend&pending=false") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            val acceptedRows = json.parseToJsonElement(acceptedForBackend.bodyAsText()).jsonArray
            assertEquals(1, acceptedRows.size)
            assertEquals(planId, acceptedRows[0].jsonObject["planId"]!!.jsonPrimitive.content)

            client.post("/api/plans/$planId/invitations") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"act-security"}""")
            }
            val pendingForSecurity = client.get("/api/invitations?activityId=act-security") {
                header("X-Auth-Request-Email", PLAN_OPERATOR)
            }
            val pendingRows = json.parseToJsonElement(pendingForSecurity.bodyAsText()).jsonArray
            assertEquals(1, pendingRows.size)
            assertEquals("PENDING", pendingRows[0].jsonObject["status"]!!.jsonPrimitive.content)

            // activityId が無いと 400。
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/api/invitations") { header("X-Auth-Request-Email", PLAN_OPERATOR) }.status,
            )
        }
    }

    @Test
    fun `unauthorized and unknown plans are refused`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/plans").status)
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/plans/plan-missing") {
                    header("X-Auth-Request-Email", PLAN_OPERATOR)
                }.status,
            )
        }
    }
}
