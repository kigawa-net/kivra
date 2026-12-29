package net.kigawa.kivra.routes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityContext
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityOperation
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.ModificationApplier
import net.kigawa.kivra.core.hierarchy.ModificationManager
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.db.DbActivityStore
import net.kigawa.kivra.db.DbHierarchyPrincipalStore
import net.kigawa.kivra.db.DbMessageDeliveryStore
import net.kigawa.kivra.db.DbMessageStore
import net.kigawa.kivra.db.DbModificationRevisionStore
import net.kigawa.kivra.db.DbModificationStore
import net.kigawa.kivra.db.DbOrderStore
import net.kigawa.kivra.db.DbTaskStore
import net.kigawa.kivra.db.TestDb

private val commsIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val OPERATOR = "operator@example.com"

class HierarchyCommsRoutesTest {
    private val clock: Clock = Clock.systemUTC()
    private lateinit var principals: DbHierarchyPrincipalStore

    private fun ApplicationTestBuilder.setUp(db: TestDb, controller: OperationController = OperationController()) {
        val activities = DbActivityStore(db.database, clock)
        val orders = DbOrderStore(db.database, clock)
        val tasks = DbTaskStore(db.database, clock)
        val messages = MessageService(DbMessageStore(db.database, clock), DbMessageDeliveryStore(db.database, clock))
        val modifications = ModificationManager(
            DbModificationStore(db.database, clock),
            DbModificationRevisionStore(db.database, clock),
        )
        principals = DbHierarchyPrincipalStore(db.database, clock)
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureHierarchyCommsRoutes(
                    activities, orders, tasks, messages, modifications,
                    ModificationApplier(
                        activities, orders, modifications, tasks,
                        bindings = net.kigawa.kivra.db.DbBindingStore(db.database, clock),
                        runManager = net.kigawa.kivra.core.hierarchy.TaskRunManager(
                            tasks,
                            net.kigawa.kivra.db.DbTaskRunStore(db.database, clock),
                            net.kigawa.kivra.db.DbArtifactStore(db.database),
                        ),
                        dependencies = net.kigawa.kivra.core.hierarchy.DependencyService(
                            orders,
                            tasks,
                            net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
                            net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
                        ),
                    ),
                    commsIdentity,
                    controller = controller,
                    principalEntities = principals,,
                )
                configureHierarchyRoutes(
                    ActivityManager(activities),
                    OrderManager(activities, orders),
                    TaskManager(orders, tasks),
                    net.kigawa.kivra.core.hierarchy.DependencyService(
                        orders,
                        tasks,
                        net.kigawa.kivra.db.DbOrderDependencyStore(db.database, clock),
                        net.kigawa.kivra.db.DbTaskDependencyStore(db.database, clock),
                    ),
                    commsIdentity,
                    permissions = net.kigawa.kivra.core.hierarchy.PermissionManager(
                        net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                    ),
                    revocations = net.kigawa.kivra.core.hierarchy.RevocationService(
                        net.kigawa.kivra.core.hierarchy.PermissionManager(
                            net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                        ),
                        activities, orders, tasks,
                    ),
                    grants = net.kigawa.kivra.core.hierarchy.GrantService(
                        activities, orders, tasks,
                        net.kigawa.kivra.core.hierarchy.InMemoryBindingStore(),
                    ),
                    taskRuns = net.kigawa.kivra.core.hierarchy.TaskRunManager(
                        tasks,
                        net.kigawa.kivra.db.DbTaskRunStore(db.database, clock),
                        net.kigawa.kivra.db.DbArtifactStore(db.database),
                    ),
                    principalStore = principals,,
                )
            }
        }
        val root = Activity(
            id = ActivityId("root"), parentId = null, type = ActivityType.AI, name = "root", description = "",
            operation = OperationDefinition(kind = "noop"),
            domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
        )
        activities.put(root)
        val child = Activity(
            id = ActivityId("child"), parentId = ActivityId("root"), type = ActivityType.AI, name = "child", description = "",
            operation = OperationDefinition(kind = "noop"),
            domainBindPerms = emptySet(), scopedBindPerms = emptySet(), revision = 0, status = ActivityStatus.ACTIVE,
        )
        activities.put(child)
        orders.put(
            net.kigawa.kivra.core.hierarchy.Order(
                id = net.kigawa.kivra.core.hierarchy.OrderId("o1"), activityId = ActivityId("root"), parentId = null,
                title = "o1", description = "", acceptanceCriteria = emptyList(),
                domainBindPerms = emptySet(), scopedBindPerms = emptySet(),
                revision = 0, status = net.kigawa.kivra.core.hierarchy.OrderStatus.OPEN,
            ),
        )
        tasks.put(
            net.kigawa.kivra.core.hierarchy.Task(
                id = net.kigawa.kivra.core.hierarchy.TaskId("t1"), orderId = net.kigawa.kivra.core.hierarchy.OrderId("o1"),
                parentId = null, title = "t1", description = "", execPerms = emptySet(), revision = 0,
                status = net.kigawa.kivra.core.hierarchy.TaskStatus.PENDING,
            ),
        )
        // The comms routes enforce the claimed sender (§6.2) and approver (§8.3) against these bindings (V86).
        principals.bind(EntityRef.Activity(ActivityId("root")), OPERATOR)
        principals.bind(EntityRef.Activity(ActivityId("child")), OPERATOR)
        // 承認者 (§5.3: Order 直下→親 Order、Task 直下→親 Task / 所属 Order) になる entity も運用者に紐付ける。
        principals.bind(EntityRef.Order(net.kigawa.kivra.core.hierarchy.OrderId("o1")), OPERATOR)
        principals.bind(EntityRef.Task(net.kigawa.kivra.core.hierarchy.TaskId("t1")), OPERATOR)
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `message send follows the topology and lists by recipient`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val forbidden = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"TASK","id":"t1"},"recipient":{"kind":"ACTIVITY","id":"root"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.BadRequest, forbidden.status, "TASK->ACTIVITY is never permitted")

            val sent = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"go"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, sent.status)

            val ghostSender = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"ghost"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.Forbidden, ghostSender.status, "an unbound sender is refused before the topology is read")
            assertEquals("sender_not_bound", ghostSender.json().getValue("error").jsonPrimitive.content)

            val ghostRecipient = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"ghost"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.NotFound, ghostRecipient.status, "unknown recipient is refused")

            val listed = client.get("/api/hierarchy/messages?recipientKind=ACTIVITY&recipientId=child") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val messages = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            assertEquals(1, messages.size)
            assertEquals("go", messages[0].jsonObject.getValue("content").jsonPrimitive.content)
        }
    }

    @Test
    fun `message acknowledge records delivery idempotently`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val sent = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"go"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, sent.status)
            val id = sent.json().getValue("id").jsonPrimitive.content

            val acked = client.post("/api/hierarchy/messages/$id/acknowledge") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, acked.status)
            assertEquals("DELIVERED", acked.json().getValue("status").jsonPrimitive.content)

            val reAcked = client.post("/api/hierarchy/messages/$id/acknowledge") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, reAcked.status, "re-acknowledge is idempotent")

            val unknown = client.post("/api/hierarchy/messages/no-such/acknowledge") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, unknown.status)
        }
    }

    @Test
    fun `reactive activity is notified on message arrival`() = TestDb().use { db ->
        val seen = mutableListOf<String>()
        val recording = object : ActivityOperation {
            override suspend fun execute(context: ActivityContext) = Unit
            override suspend fun onMessage(context: ActivityContext, message: Message) {
                seen.add(message.id.value)
            }
        }
        testApplication {
            setUp(db, OperationController(mapOf("reactive" to recording)))
            val created = client.post("/api/hierarchy/activities") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"name":"reactor","type":"AI","parentId":"root","operationKind":"reactive"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val reactorId = created.json().getValue("id").jsonPrimitive.content

            val sent = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"$reactorId"},"type":"REPORT","content":"go"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, sent.status)
            val id = sent.json().getValue("id").jsonPrimitive.content
            assertEquals(listOf(id), seen)

            // noop 受信者には push しない
            val sent2 = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"go"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, sent2.status)
            assertEquals(1, seen.size)
        }
    }

    @Test
    fun `pending lists unacked and redeliver closes after acknowledge`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val sent = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"go"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, sent.status)
            val id = sent.json().getValue("id").jsonPrimitive.content

            val pending = client.get("/api/hierarchy/messages/pending?recipientKind=ACTIVITY&recipientId=child") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, pending.status)
            assertEquals(1, Json.parseToJsonElement(pending.bodyAsText()).jsonArray.size)

            val redelivered = client.post("/api/hierarchy/messages/$id/redeliver") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, redelivered.status)

            val acked = client.post("/api/hierarchy/messages/$id/acknowledge") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, acked.status)

            val empty = client.get("/api/hierarchy/messages/pending?recipientKind=ACTIVITY&recipientId=child") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, empty.status)
            assertEquals(0, Json.parseToJsonElement(empty.bodyAsText()).jsonArray.size)

            val stale = client.post("/api/hierarchy/messages/$id/redeliver") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.Conflict, stale.status, "delivered messages are not redeliverable")
        }
    }

    @Test
    fun `modification request decide and apply close the loop`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"child","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"description","newValue":"updated","reason":"clarify"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val approver = requested.json().getValue("approver").jsonObject
            assertEquals("root", approver.getValue("id").jsonPrimitive.content, "the parent approves a child self-modification")

            val decided = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"other","approved":true}""")
            }
            assertEquals(HttpStatusCode.Forbidden, decided.status, "only the resolved approver may decide")

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val got = client.get("/api/hierarchy/activities/child") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals("updated", got.json().getValue("description").jsonPrimitive.content)

            val again = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Conflict, again.status, "no double apply")
        }
    }

    @Test
    fun `delete modification removes a leaf task through the flow`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"doomed","orderId":"o1","parentTaskId":"t1"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val childId = created.json().getValue("id").jsonPrimitive.content

            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"TASK","targetId":"$childId","expectedRevision":0,"modificationKind":"DELETE","reason":"drop"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            assertEquals("t1", requested.json().getValue("approver").jsonObject.getValue("id").jsonPrimitive.content)

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"TASK","approverId":"t1","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val gone = client.get("/api/hierarchy/tasks/$childId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.NotFound, gone.status)

            val again = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Conflict, again.status, "no double apply")
        }
    }

    @Test
    fun `create child modification creates a task through the flow`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            // parentId / orderId は要求に含めず、JSON の子定義だけを渡す (2026-12-19 確定)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"TASK","targetId":"t1","expectedRevision":0,"modificationKind":"CREATE_CHILD","newValue":"{\"title\":\"kid\",\"description\":\"sub task\"}","reason":"grow"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            assertEquals("o1", requested.json().getValue("approver").jsonObject.getValue("id").jsonPrimitive.content)

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ORDER","approverId":"o1","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val children = client.get("/api/hierarchy/tasks/t1/children") { header("X-Auth-Request-Email", OPERATOR) }
            assertEquals(HttpStatusCode.OK, children.status)
            val rows = Json.parseToJsonElement(children.bodyAsText()).jsonArray
            assertEquals(1, rows.size)
            val kid = rows[0].jsonObject
            assertEquals("kid", kid.getValue("title").jsonPrimitive.content)
            assertEquals("sub task", kid.getValue("description").jsonPrimitive.content)
            assertEquals("t1", kid.getValue("parentId").jsonPrimitive.content, "the parent id comes from the target")
            assertEquals("o1", kid.getValue("orderId").jsonPrimitive.content, "the order id comes from the target")

            // 適用後は親の revision が進む
            val parent = client.get("/api/hierarchy/tasks/t1") { header("X-Auth-Request-Email", OPERATOR) }
            assertEquals(1, parent.json().getValue("revision").jsonPrimitive.content.toLong())

            val again = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Conflict, again.status, "no double apply")
        }
    }

    @Test
    fun `create child with an unknown key is refused and creates nothing`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"TASK","targetId":"t1","expectedRevision":0,"modificationKind":"CREATE_CHILD","newValue":"{\"title\":\"kid\",\"orderId\":\"hacked\"}","reason":"grow"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ORDER","approverId":"o1","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, applied.status, "unknown keys are refused")

            val children = client.get("/api/hierarchy/tasks/t1/children") { header("X-Auth-Request-Email", OPERATOR) }
            assertEquals(0, Json.parseToJsonElement(children.bodyAsText()).jsonArray.size)
        }
    }

    @Test
    fun `root activity delete cannot even be requested`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"root","expectedRevision":0,"modificationKind":"DELETE","reason":"drop"}""",
                )
            }
            assertEquals(HttpStatusCode.BadRequest, requested.status)
        }
    }

    @Test
    fun `delete with remaining references is refused and keeps the row`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ORDER","targetId":"o1","expectedRevision":0,"modificationKind":"DELETE","reason":"drop"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, applied.status, "o1 still has its task t1")

            val kept = client.get("/api/hierarchy/orders/o1") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, kept.status)
        }
    }

    @Test
    fun `task self-modification resolves the parent task as approver`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val created = client.post("/api/hierarchy/tasks") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"title":"sub","orderId":"o1","parentTaskId":"t1"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val childId = created.json().getValue("id").jsonPrimitive.content

            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"TASK","targetId":"$childId","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"title","newValue":"sub2","reason":"clarify"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val approver = requested.json().getValue("approver").jsonObject
            assertEquals("TASK", approver.getValue("kind").jsonPrimitive.content)
            assertEquals("t1", approver.getValue("id").jsonPrimitive.content, "the parent task approves a child self-modification")

            val denied = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ORDER","approverId":"o1","approved":true}""")
            }
            assertEquals(HttpStatusCode.Forbidden, denied.status, "only the resolved approver may decide")

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"TASK","approverId":"t1","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val got = client.get("/api/hierarchy/tasks/$childId") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals("sub2", got.json().getValue("title").jsonPrimitive.content)
        }
    }

    @Test
    fun `top-level task self-modification resolves the owning order as approver`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"TASK","targetId":"t1","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"title","newValue":"t1b","reason":"clarify"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val approver = requested.json().getValue("approver").jsonObject
            assertEquals("ORDER", approver.getValue("kind").jsonPrimitive.content)
            assertEquals("o1", approver.getValue("id").jsonPrimitive.content, "a top-level task is approved by its order")

            val approved = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ORDER","approverId":"o1","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val got = client.get("/api/hierarchy/tasks/t1") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals("t1b", got.json().getValue("title").jsonPrimitive.content)
        }
    }

    @Test
    fun `root self-modification has no approver to request`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"root","expectedRevision":0,"reason":"noop"}""",
                )
            }
            assertEquals(HttpStatusCode.BadRequest, requested.status)
        }
    }

    @Test
    fun `revision history follows decide and apply`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"child","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"description","newValue":"v2","reason":"doc"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            val revisions = client.get("/api/hierarchy/modifications/$id/revisions") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, revisions.status)
            val rows = Json.parseToJsonElement(revisions.bodyAsText()).jsonArray
            assertEquals(2, rows.size)
            assertEquals("REQUESTED", rows[0].jsonObject.getValue("fromStatus").jsonPrimitive.content)
            assertEquals("APPLIED", rows[1].jsonObject.getValue("toStatus").jsonPrimitive.content)
        }
    }

    @Test
    fun `modification list by target needs both targetKind and targetId`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"child","expectedRevision":0,"reason":"doc"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content

            val missing = client.get("/api/hierarchy/modifications?targetKind=ACTIVITY") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.BadRequest, missing.status, "targetKind without targetId is rejected")

            val listed = client.get("/api/hierarchy/modifications?targetKind=ACTIVITY&targetId=child") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, listed.status)
            val rows = Json.parseToJsonElement(listed.bodyAsText()).jsonArray
            assertEquals(1, rows.size)
            assertEquals(id, rows[0].jsonObject.getValue("id").jsonPrimitive.content)

            val all = client.get("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, all.status, "no params lists all requests")
            val allRows = Json.parseToJsonElement(all.bodyAsText()).jsonArray
            assertEquals(1, allRows.size)
            assertEquals(id, allRows[0].jsonObject.getValue("id").jsonPrimitive.content)

            val other = client.get("/api/hierarchy/modifications?targetKind=ACTIVITY&targetId=root") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals(HttpStatusCode.OK, other.status)
            assertEquals(0, Json.parseToJsonElement(other.bodyAsText()).jsonArray.size)
        }
    }

    @Test
    fun `unbound principal cannot send or approve`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val stranger = "stranger@example.com"
            val sent = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", stranger)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.Forbidden, sent.status, "no binding, no send (fail closed)")
            assertEquals("sender_not_bound", sent.json().getValue("error").jsonPrimitive.content)

            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"child","expectedRevision":0,"reason":"noop"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val decided = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", stranger)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.Forbidden, decided.status, "no binding, no approval (fail closed)")
            assertEquals("approver_not_bound", decided.json().getValue("error").jsonPrimitive.content)
        }
    }

    @Test
    fun `order self-modification rejects then approves on retry`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ORDER","targetId":"o1","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"description","newValue":"v2","reason":"doc"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val approver = requested.json().getValue("approver").jsonObject
            assertEquals("ACTIVITY", approver.getValue("kind").jsonPrimitive.content)
            assertEquals("root", approver.getValue("id").jsonPrimitive.content, "a top-level order is approved by its activity")

            val rejected = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":false}""")
            }
            assertEquals(HttpStatusCode.OK, rejected.status)

            val refusedApply = client.post("/api/hierarchy/modifications/$id/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Conflict, refusedApply.status, "a rejected request is never applied")

            val retry = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ORDER","targetId":"o1","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"description","newValue":"v2","reason":"doc"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, retry.status)
            val retryId = retry.json().getValue("id").jsonPrimitive.content

            val approved = client.post("/api/hierarchy/modifications/$retryId/decide") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.OK, approved.status)

            val applied = client.post("/api/hierarchy/modifications/$retryId/apply") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, applied.status)

            val got = client.get("/api/hierarchy/orders/o1") {
                header("X-Auth-Request-Email", OPERATOR)
            }
            assertEquals("v2", got.json().getValue("description").jsonPrimitive.content)
        }
    }

    @Test
    fun `sender and approver must be a bound entity of the caller`() = TestDb().use { db ->
        testApplication {
            setUp(db)
            // A principal bound to child only: it may send as child, never as root.
            principals.bind(EntityRef.Activity(ActivityId("child")), "child-operator@example.com")

            val asChild = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", "child-operator@example.com")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"child"},"recipient":{"kind":"ACTIVITY","id":"root"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, asChild.status)

            val asRoot = client.post("/api/hierarchy/messages") {
                header("X-Auth-Request-Email", "child-operator@example.com")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"sender":{"kind":"ACTIVITY","id":"root"},"recipient":{"kind":"ACTIVITY","id":"child"},"type":"REPORT","content":"hi"}""",
                )
            }
            assertEquals(HttpStatusCode.Forbidden, asRoot.status, "claiming an unbound sender is refused")

            val requested = client.post("/api/hierarchy/modifications") {
                header("X-Auth-Request-Email", OPERATOR)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"targetKind":"ACTIVITY","targetId":"child","expectedRevision":0,"reason":"noop"}""",
                )
            }
            assertEquals(HttpStatusCode.Created, requested.status)
            val id = requested.json().getValue("id").jsonPrimitive.content
            val decided = client.post("/api/hierarchy/modifications/$id/decide") {
                header("X-Auth-Request-Email", "child-operator@example.com")
                contentType(ContentType.Application.Json)
                setBody("""{"approverKind":"ACTIVITY","approverId":"root","approved":true}""")
            }
            assertEquals(HttpStatusCode.Forbidden, decided.status, "the resolved approver must also be the caller's bound entity")
            assertEquals("approver_not_bound", decided.json().getValue("error").jsonPrimitive.content)
        }
    }
}
