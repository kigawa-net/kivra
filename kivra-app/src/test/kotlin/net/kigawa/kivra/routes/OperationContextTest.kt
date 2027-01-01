package net.kigawa.kivra.routes

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
import net.kigawa.kivra.auth.KeycloakUserCandidate
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.Role
import net.kigawa.kivra.auth.RolesDefault
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.auth.oidcOwnerKey
import net.kigawa.kivra.auth.resolveTaskApiIdentity
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityManager
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.DependencyService
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.GrantService
import net.kigawa.kivra.core.hierarchy.InMemoryActivityStore
import net.kigawa.kivra.core.hierarchy.InMemoryArtifactStore
import net.kigawa.kivra.core.hierarchy.InMemoryMessageStore
import net.kigawa.kivra.core.hierarchy.InMemoryModificationStore
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.ModificationApplier
import net.kigawa.kivra.core.hierarchy.ModificationManager
import net.kigawa.kivra.core.hierarchy.InMemoryBindingStore
import net.kigawa.kivra.core.hierarchy.InMemoryOrderDependencyStore
import net.kigawa.kivra.core.hierarchy.InMemoryOrderStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskDependencyStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskRunStore
import net.kigawa.kivra.core.hierarchy.InMemoryTaskStore
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.OrderManager
import net.kigawa.kivra.core.hierarchy.PermissionManager
import net.kigawa.kivra.core.hierarchy.RevocationService
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.hierarchy.TaskManager
import net.kigawa.kivra.core.hierarchy.TaskRunManager
import net.kigawa.kivra.core.plan.InMemoryPlanInvitationStore
import net.kigawa.kivra.core.plan.InMemoryPlanRevisionStore
import net.kigawa.kivra.core.plan.InMemoryPlanStore
import net.kigawa.kivra.core.plan.InMemoryPlannerStore
import net.kigawa.kivra.core.plan.InMemoryProjectStore
import net.kigawa.kivra.core.plan.PlanManager
import net.kigawa.kivra.core.plan.Project
import net.kigawa.kivra.core.plan.ProjectId
import net.kigawa.kivra.core.plan.ProjectStatus
import net.kigawa.kivra.core.plan.ProjectStore
import net.kigawa.kivra.db.ProjectFilter
import net.kigawa.kivra.db.SelfDevAssigneeRepository
import net.kigawa.kivra.hierarchy.InMemoryOperationAuditStore
import net.kigawa.kivra.hierarchy.InMemoryOperationModeGrantStore
import net.kigawa.kivra.hierarchy.InMemoryUserActivityMemberStore
import net.kigawa.kivra.mcp.McpRateLimiter

private val opIdentity: TaskApiIdentity = resolveTaskApiIdentity(
    mapOf("KIVRA_AUTH_MODE" to "oauth2-proxy", "KIVRA_RUNTIME_ENV" to "development"),
)!!

private const val ADMIN_OWNER = "operator@example.com"
private const val OPERATOR_OWNER = "viewer@example.com"
private const val ROOT_ID = "root-act"
private const val USER_A = "user-a"
private const val USER_B = "user-b"
private const val USER_C = "user-c"
private const val CHILD_A = "child-a"
private const val CHILD_B = "child-b"
private const val PROJECT_BY_ACTIVITY = "01BBBBBBBBBBBBBBBBBBBBBBBB"
private const val PROJECT_BY_PLAN = "01CCCCCCCCCCCCCCCCCCCCCCCC"
private const val PROJECT_OUTSIDE = "01DDDDDDDDDDDDDDDDDDDDDDDD"

private fun activity(id: String, type: ActivityType, parent: String? = null, status: ActivityStatus = ActivityStatus.ACTIVE) = Activity(
    id = ActivityId(id),
    parentId = parent?.let(::ActivityId),
    type = type,
    name = id,
    description = "",
    operation = OperationDefinition(kind = "noop"),
    domainBindPerms = setOf(DomainBindPerm(emptySet())),
    scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
    revision = 0,
    status = status,
)

private class MutableClock(private var now: Instant = Instant.parse("2026-12-27T00:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
    fun advance(duration: Duration) { now = now.plus(duration) }
}

private class Harness(
    val activities: InMemoryActivityStore = InMemoryActivityStore(),
    val orders: InMemoryOrderStore = InMemoryOrderStore(),
    val tasks: InMemoryTaskStore = InMemoryTaskStore(),
    val members: InMemoryUserActivityMemberStore = InMemoryUserActivityMemberStore(),
    val grantsStore: InMemoryOperationModeGrantStore = InMemoryOperationModeGrantStore(),
    val audit: InMemoryOperationAuditStore = InMemoryOperationAuditStore(),
    val clock: MutableClock = MutableClock(),
    val messages: MessageService = MessageService(InMemoryMessageStore()),
    val modifications: ModificationManager = ModificationManager(InMemoryModificationStore()),
    planProjects: ProjectStore? = null,
) {
    val operations = OperationContextService(
        activities = activities,
        orders = orders,
        tasks = tasks,
        userMembers = members,
        grants = grantsStore,
        audit = audit,
        clock = clock,
        privilegedTtl = Duration.ofMinutes(30),
        planProjects = planProjects,
    )

    init {
        activities.put(activity(ROOT_ID, ActivityType.AI))
        activities.put(activity(USER_A, ActivityType.USER, ROOT_ID))
        activities.put(activity(USER_B, ActivityType.USER, ROOT_ID))
        activities.put(activity(CHILD_A, ActivityType.AI, USER_A))
        activities.put(activity(CHILD_B, ActivityType.AI, USER_B))
        activities.put(activity(USER_C, ActivityType.USER, ROOT_ID))
        members.add(ActivityId(USER_A), ADMIN_OWNER, clock.instant())
        members.add(ActivityId(CHILD_A), ADMIN_OWNER, clock.instant())
        members.add(ActivityId(USER_B), OPERATOR_OWNER, clock.instant())
        members.add(ActivityId(USER_C), ADMIN_OWNER, clock.instant())
    }
}

private fun headers(vararg pairs: Pair<String, String>): Headers = Headers.build {
    pairs.forEach { (k, v) -> append(k, v) }
}

private fun enforceGuard(adminOwner: String = ADMIN_OWNER): PermissionGuard {
    val lookup = object : AssigneeLookup {
        override fun accessOf(ownerKey: String): AssigneeAccess? = when (ownerKey) {
            adminOwner -> AssigneeAccess(Role.ADMIN, active = true, assigneeId = "assignee-admin")
            OPERATOR_OWNER -> AssigneeAccess(Role.OPERATOR, active = true, assigneeId = "assignee-operator")
            else -> null
        }
    }
    return PermissionGuard(
        PermissionService(
            mode = PermissionMode.ENFORCE,
            default = RolesDefault.OPERATOR,
            aiPrincipal = null,
            rootApprover = null,
            assignees = lookup,
        ),
    )
}

class OperationContextTest {
    @Test
    fun `normal mode requires a linked active user activity`() {
        val h = Harness()
        val guard = enforceGuard()
        val ok = h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        )
        assertTrue(ok is OperationResolution.Ok)
        assertEquals(OperationMode.NORMAL, ok.context.mode)
        assertEquals(USER_A, ok.context.actingActivity?.id?.value)

        val missing = h.operations.resolve(ADMIN_OWNER, guard, headers(OPERATION_MODE_HEADER to "normal"))
        assertEquals(OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_required"), missing)

        // 認証ユーザーは ADMIN でも、対応付けの無い User Activity / 別ユーザーの Activity を騙れない。
        val unlinked = h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_B),
        )
        assertEquals(OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden"), unlinked)

        h.activities.put(activity(CHILD_A, ActivityType.AI, USER_A))
        val notUser = h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to CHILD_A),
        )
        assertEquals(OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_forbidden"), notUser)

        val bad = h.operations.resolve(ADMIN_OWNER, guard, headers(OPERATION_MODE_HEADER to "root"))
        assertEquals(OperationResolution.Denied(HttpStatusCode.BadRequest, "invalid_operation_mode"), bad)

        // ENFORCE ではヘッダ無しも通常モードで、主体が無いので fail-closed。
        val noHeader = h.operations.resolve(ADMIN_OWNER, guard, Headers.Empty)
        assertEquals(OperationResolution.Denied(HttpStatusCode.Forbidden, "acting_required"), noHeader)
    }

    @Test
    fun `privileged grant is short lived bound to principal and revocable`() {
        val h = Harness()
        val guard = enforceGuard()
        val issued = h.operations.issuePrivileged(ADMIN_OWNER)
        assertTrue(issued.token.length >= 32)
        assertFalse(issued.toString().contains(issued.token))
        // 保存するのはハッシュだけ。
        assertNotNull(h.grantsStore.find(sha256Hex(issued.token)))
        assertNull(h.grantsStore.find(issued.token))

        val modeHeaders = headers(
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to issued.token,
        )
        val ok = h.operations.resolve(ADMIN_OWNER, guard, modeHeaders)
        assertTrue(ok is OperationResolution.Ok)
        assertEquals(OperationMode.PRIVILEGED, ok.context.mode)
        assertNull(ok.context.actingActivity, "特権モードは User Activity を偽装しない")

        // 別の認証ユーザーは使えない。
        val other = h.operations.resolve(OPERATOR_OWNER, guard, modeHeaders)
        assertEquals(OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid"), other)

        // PRIVILEGED_MODE を持たない利用者はトークンがあっても開始・利用できない。
        val operatorIssued = h.operations.issuePrivileged(OPERATOR_OWNER)
        val operatorHeaders = headers(
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to operatorIssued.token,
        )
        assertEquals(
            OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_forbidden"),
            h.operations.resolve(OPERATOR_OWNER, guard, operatorHeaders),
        )
        assertFalse(h.operations.canStartPrivileged(OPERATOR_OWNER, guard))

        // 終了で失効。
        assertEquals(1, h.operations.stopPrivileged(ADMIN_OWNER, issued.token))
        assertEquals(
            OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid"),
            h.operations.resolve(ADMIN_OWNER, guard, modeHeaders),
        )

        // 期限切れ。
        val second = h.operations.issuePrivileged(ADMIN_OWNER)
        h.clock.advance(Duration.ofMinutes(31))
        assertEquals(
            OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid"),
            h.operations.resolve(
                ADMIN_OWNER,
                guard,
                headers(OPERATION_MODE_HEADER to "privileged", OPERATION_PRIVILEGED_TOKEN_HEADER to second.token),
            ),
        )

        // ログアウト等の全失効。
        val third = h.operations.issuePrivileged(ADMIN_OWNER)
        assertTrue(h.operations.revokeAllPrivileged(ADMIN_OWNER) >= 1)
        assertEquals(
            OperationResolution.Denied(HttpStatusCode.Forbidden, "privileged_token_invalid"),
            h.operations.resolve(
                ADMIN_OWNER,
                guard,
                headers(OPERATION_MODE_HEADER to "privileged", OPERATION_PRIVILEGED_TOKEN_HEADER to third.token),
            ),
        )
    }

    @Test
    fun `normal scope is the subtree of the selected user activity`() {
        val h = Harness()
        val guard = enforceGuard()
        val resolved = h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        ) as OperationResolution.Ok
        val scope = h.operations.scope(resolved.context)
        assertTrue(scope.allowsActivity(ActivityId(USER_A)))
        assertTrue(scope.allowsActivity(ActivityId(CHILD_A)))
        assertFalse(scope.allowsActivity(ActivityId(ROOT_ID)))
        assertFalse(scope.allowsActivity(ActivityId(USER_B)))
        assertFalse(scope.allowsActivity(ActivityId(CHILD_B)))
        // 閲覧はすべての Activity に許す (操作範囲とは別)。
        assertTrue(scope.allowsActivityView(ActivityId(USER_A)))
        assertTrue(scope.allowsActivityView(ActivityId(CHILD_A)))
        assertTrue(scope.allowsActivityView(ActivityId(ROOT_ID)))
        assertTrue(scope.allowsActivityView(ActivityId(USER_B)))
        assertTrue(scope.allowsActivityView(ActivityId(CHILD_B)))
        assertTrue(scope.allowsActivityViewRaw(ROOT_ID))
        assertFalse(scope.allowsActivityViewRaw("bad/id"))
        assertFalse(scope.fullAccess)

        // delegated user-b は user-a の配下を見られない。
        val b = h.operations.resolve(
            OPERATOR_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_B),
        ) as OperationResolution.Ok
        val scopeB = h.operations.scope(b.context)
        assertTrue(scopeB.allowsActivity(ActivityId(CHILD_B)))
        assertFalse(scopeB.allowsActivity(ActivityId(USER_A)))

        // privileged は全対象。
        val grant = h.operations.issuePrivileged(ADMIN_OWNER)
        val privileged = h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "privileged", OPERATION_PRIVILEGED_TOKEN_HEADER to grant.token),
        ) as OperationResolution.Ok
        val full = h.operations.scope(privileged.context)
        assertTrue(full.fullAccess)
        assertTrue(full.allowsActivity(ActivityId(CHILD_B)))
    }

    @Test
    fun `audit records actor mode acting activity and target separately`() {
        val h = Harness()
        val guard = enforceGuard()
        val normal = (h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        ) as OperationResolution.Ok).context
        h.operations.logAudit(normal, "HIERARCHY_ACTIVITY_CREATE", "ACTIVITY/new", "201")
        val grant = h.operations.issuePrivileged(ADMIN_OWNER)
        val privileged = (h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "privileged", OPERATION_PRIVILEGED_TOKEN_HEADER to grant.token),
        ) as OperationResolution.Ok).context
        h.operations.logAudit(privileged, "HIERARCHY_ACTIVITY_CREATE", "ACTIVITY/other", "201")

        val events = h.audit.all()
        assertEquals(2, events.size)
        val expectedRef = SelfDevAssigneeRepository.actorRef(ADMIN_OWNER)
        val n = events[0]
        assertEquals(expectedRef, n.actorRef)
        assertEquals(12, n.actorRef.length)
        assertEquals("NORMAL", n.mode)
        assertEquals(USER_A, n.actingActivityId)
        assertEquals("ACTIVITY/new", n.target)
        val p = events[1]
        assertEquals(expectedRef, p.actorRef)
        assertEquals("PRIVILEGED", p.mode)
        assertNull(p.actingActivityId)
        assertEquals("ACTIVITY/other", p.target)
        // 生の owner key / トークンは監査に入らない。
        assertFalse(events.any { it.detail?.contains(ADMIN_OWNER) == true || it.actingActivityId == grant.token })
    }

    private fun ApplicationTestBuilder.setUpRoutes(h: Harness, guard: PermissionGuard) {
        val bindings = InMemoryBindingStore()
        val permissions = PermissionManager(bindings)
        val revocations = RevocationService(permissions, h.activities, h.orders, h.tasks)
        application {
            install(ContentNegotiation) { json() }
            install(OperationAuditPlugin)
            routing {
                configureHierarchyRoutes(
                    ActivityManager(h.activities, bindings),
                    OrderManager(h.activities, h.orders, bindings),
                    TaskManager(h.orders, h.tasks, bindings),
                    DependencyService(h.orders, h.tasks, InMemoryOrderDependencyStore(), InMemoryTaskDependencyStore()),
                    opIdentity,
                    guard = guard,
                    permissions = permissions,
                    revocations = revocations,
                    grants = GrantService(h.activities, h.orders, h.tasks, bindings),
                    taskRuns = TaskRunManager(h.tasks, InMemoryTaskRunStore(), InMemoryArtifactStore()),
                    operations = h.operations,
                )
                configureHierarchyCommsRoutes(
                    h.activities,
                    h.orders,
                    h.tasks,
                    h.messages,
                    h.modifications,
                    ModificationApplier(h.activities, h.orders, h.modifications, h.tasks),
                    opIdentity,
                    guard,
                    operations = h.operations,
                )
                configureOperationContextRoutes(h.operations, opIdentity, guard)
            }
        }
    }

    private suspend fun HttpResponse.jsonObject(): kotlinx.serialization.json.JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject

    @Test
    fun `routes enforce normal scope privileged override and audit`() = testApplication {
        val h = Harness()
        setUpRoutes(h, enforceGuard())

        // ENFORCE の既定は通常モード。ヘッダ無しは fail-closed。
        val noContext = client.post("/api/hierarchy/activities") {
            header("X-Auth-Request-Email", ADMIN_OWNER)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"x","type":"AI","parentId":"$USER_A"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, noContext.status)
        assertTrue(noContext.bodyAsText().contains("acting_required"))

        val normalHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "normal",
            OPERATION_ACTING_HEADER to USER_A,
        )
        val created = client.post("/api/hierarchy/activities") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"name":"normal-child","type":"AI","parentId":"$USER_A"}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val createdId = created.jsonObject().getValue("id").jsonPrimitive.content

        // 通常モードでも Activity の閲覧は全 Activity に許す (操作範囲は選択中 User Activity の配下のまま)。
        val list = client.get("/api/hierarchy/activities") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, list.status)
        val ids = Json.parseToJsonElement(list.bodyAsText()).let { element ->
            (element as kotlinx.serialization.json.JsonArray).map { it.jsonObject.getValue("id").jsonPrimitive.content }
        }
        assertTrue(USER_A in ids && CHILD_A in ids && createdId in ids)
        assertTrue(ROOT_ID in ids && USER_B in ids && CHILD_B in ids)

        // 範囲外の Activity も閲覧 (詳細・子・割当) はできる。
        val outside = client.get("/api/hierarchy/activities/$USER_B") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, outside.status)
        val outsideChildren = client.get("/api/hierarchy/activities/$USER_B/children") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, outsideChildren.status)
        val outsideBindings = client.get("/api/hierarchy/activities/$USER_B/bindings") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, outsideBindings.status)

        // 範囲外の変更・作成は従来どおり 403。
        val outsideUpdate = client.patch("/api/hierarchy/activities/$USER_B") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"name":"bad-rename","expectedRevision":0}""")
        }
        assertEquals(HttpStatusCode.Forbidden, outsideUpdate.status)
        val outsideCreate = client.post("/api/hierarchy/activities") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"name":"bad","type":"AI","parentId":"$USER_B"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, outsideCreate.status)
        assertTrue(outsideCreate.bodyAsText().contains("FORBIDDEN_SCOPE"))

        // 特権モードの開始は PRIVILEGED_MODE を持つ ADMIN のみ。
        val operatorStart = client.post("/api/operation-context/privileged/start") {
            header("X-Auth-Request-Email", OPERATOR_OWNER)
        }
        assertEquals(HttpStatusCode.Forbidden, operatorStart.status)

        val started = client.post("/api/operation-context/privileged/start") {
            header("X-Auth-Request-Email", ADMIN_OWNER)
        }
        assertEquals(HttpStatusCode.OK, started.status)
        assertTrue(started.headers[HttpHeaders.CacheControl].orEmpty().contains("no-store"))
        val grant = started.jsonObject()
        val token = grant.getValue("token").jsonPrimitive.content
        assertTrue(grant.getValue("expiresInSeconds").jsonPrimitive.content.toLong() > 0)

        val privilegedHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to token,
        )
        // 特権はユーザーの対応付けや通常の対象範囲に縛られない (User Activity を偽装しない)。
        val privilegedCreate = client.post("/api/hierarchy/activities") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"name":"privileged-child","type":"AI","parentId":"$USER_B"}""")
        }
        assertEquals(HttpStatusCode.Created, privilegedCreate.status)
        val privilegedList = client.get("/api/hierarchy/activities") { privilegedHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, privilegedList.status)
        assertTrue(privilegedList.bodyAsText().contains(CHILD_B))
        assertTrue(privilegedList.bodyAsText().contains(ROOT_ID))

        // 終了後は特権トークンが無効になる。
        val stopped = client.post("/api/operation-context/privileged/stop") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.NoContent, stopped.status)
        val afterStop = client.get("/api/hierarchy/activities") { privilegedHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.Forbidden, afterStop.status)

        // 監査: 認証ユーザー・モード・操作主体・対象を区別し、生の owner key は残さない。
        val events = h.audit.all()
        val actor = SelfDevAssigneeRepository.actorRef(ADMIN_OWNER)
        val normalEvent = events.firstOrNull { it.action == "POST /api/hierarchy/activities" && it.mode == "NORMAL" && it.result == "201" }
        assertNotNull(normalEvent, "events=$events")
        assertEquals(actor, normalEvent.actorRef)
        assertEquals(USER_A, normalEvent.actingActivityId)
        val privilegedEvent = events.firstOrNull { it.action == "POST /api/hierarchy/activities" && it.mode == "PRIVILEGED" && it.result == "201" }
        assertNotNull(privilegedEvent)
        assertEquals(actor, privilegedEvent.actorRef)
        assertNull(privilegedEvent.actingActivityId)
        assertTrue(events.any { it.action == "PRIVILEGED_MODE_START" && it.mode == "PRIVILEGED" })
        assertTrue(events.any { it.action == "PRIVILEGED_MODE_STOP" && it.action == "PRIVILEGED_MODE_STOP" })
        assertFalse(events.any { it.actorRef == ADMIN_OWNER || (it.detail?.contains(ADMIN_OWNER) == true) })
    }

    @Test
    fun `plan routes use selected user activity in normal mode and privileged overrides`() = testApplication {
        val h = Harness()
        val guard = enforceGuard()
        val projects = InMemoryProjectStore()
        val plans = PlanManager(
            plans = InMemoryPlanStore(),
            planners = InMemoryPlannerStore(),
            invitations = InMemoryPlanInvitationStore(),
            revisions = InMemoryPlanRevisionStore(),
            projects = projects,
            activities = h.activities,
        )
        application {
            install(ContentNegotiation) { json() }
            routing { configurePlanRoutes(plans, projects, h.activities, opIdentity, guard, h.operations) }
        }
        val normalHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "normal",
            OPERATION_ACTING_HEADER to USER_A,
        )
        val created = client.post("/api/plans") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"type":"CREATE","createdBy":"$USER_A","name":"A plan","description":""}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val planId = created.jsonObject().getValue("id").jsonPrimitive.content

        // 選択中 User Activity 以外を名乗る Plan 作成は拒否。
        val mismatch = client.post("/api/plans") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"type":"CREATE","createdBy":"$USER_B","name":"B plan","description":""}""")
        }
        assertEquals(HttpStatusCode.Forbidden, mismatch.status)
        assertTrue(mismatch.bodyAsText().contains("ACTING_MISMATCH"))

        // 参加していない Plan は通常モードで見えない (ADMIN の認証でも)。
        val otherPlan = client.post("/api/plans") {
            header("X-Auth-Request-Email", OPERATOR_OWNER)
            header(OPERATION_MODE_HEADER, "normal")
            header(OPERATION_ACTING_HEADER, USER_B)
            contentType(ContentType.Application.Json)
            setBody("""{"type":"CREATE","createdBy":"$USER_B","name":"B plan","description":"secret-desc"}""")
        }
        assertEquals(HttpStatusCode.Created, otherPlan.status)
        val otherId = otherPlan.jsonObject().getValue("id").jsonPrimitive.content
        val hidden = client.get("/api/plans/$otherId") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.Forbidden, hidden.status)

        // 通常モードの招待は選択中 User Activity の配下だけ。範囲外の USER_B は拒否する。
        val insideInvite = client.post("/api/plans/$planId/invitations") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"activityId":"$CHILD_A"}""")
        }
        assertEquals(HttpStatusCode.Created, insideInvite.status)
        val forbiddenInvite = client.post("/api/plans/$planId/invitations") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"activityId":"$USER_B"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbiddenInvite.status)
        assertTrue(forbiddenInvite.bodyAsText().contains("forbidden_scope"))

        // 特権モードは任意の Plan を作成・閲覧・招待できる。
        val token = h.operations.issuePrivileged(ADMIN_OWNER).token
        val privilegedHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to token,
        )
        val visible = client.get("/api/plans/$otherId") { privilegedHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, visible.status)
        val privilegedCreate = client.post("/api/plans") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"type":"CREATE","createdBy":"$USER_B","name":"B2 plan","description":""}""")
        }
        assertEquals(HttpStatusCode.Created, privilegedCreate.status)
        val privilegedInvite = client.post("/api/plans/$planId/invitations") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"activityId":"$USER_B"}""")
        }
        assertEquals(HttpStatusCode.Created, privilegedInvite.status)
        assertTrue(privilegedInvite.bodyAsText().contains("A plan"))

        // 招待待ちの Plan 名は、Plan 本体を読めない招待対象者にも最小メタデータとして返る。
        val invitedA = client.post("/api/plans/$otherId/invitations") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"activityId":"$USER_A"}""")
        }
        assertEquals(HttpStatusCode.Created, invitedA.status)
        assertTrue(invitedA.bodyAsText().contains("B plan"))
        val invitationA = invitedA.jsonObject().getValue("id").jsonPrimitive.content

        // USER_A は otherId の Plan 本体 (説明・Definition) は読めない。
        val stillHidden = client.get("/api/plans/$otherId") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.Forbidden, stillHidden.status)
        val pending = client.get("/api/invitations?activityId=$USER_A") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, pending.status)
        val pendingText = pending.bodyAsText()
        assertTrue(pendingText.contains("B plan"), pendingText)
        assertTrue(pendingText.contains(invitationA), pendingText)
        assertFalse(pendingText.contains("secret-desc"), pendingText)
        assertFalse(pendingText.contains("definition"), pendingText)
        val one = client.get("/api/invitations/$invitationA") { normalHeaders.forEach { (k, v) -> header(k, v) } }
        assertEquals(HttpStatusCode.OK, one.status)
        val oneText = one.bodyAsText()
        assertTrue(oneText.contains("B plan"), oneText)
        assertFalse(oneText.contains("secret-desc"), oneText)
        assertFalse(oneText.contains("definition"), oneText)

        // 招待対象者でも Plan 参加者でもない Activity は招待を読めない。
        val outsiderHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "normal",
            OPERATION_ACTING_HEADER to USER_C,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/invitations/$invitationA") { outsiderHeaders.forEach { (k, v) -> header(k, v) } }.status,
        )
    }
    @Test
    fun `normal mode cannot approve a boundary modification with an out of scope approver`() = testApplication {
        val h = Harness()
        setUpRoutes(h, enforceGuard())
        val normalHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "normal",
            OPERATION_ACTING_HEADER to USER_A,
        )
        // 選択中 User Activity 自身の改変要求。承認者は親 Root (通常モードの範囲外)。
        val requested = client.post("/api/hierarchy/modifications") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"targetKind":"ACTIVITY","targetId":"$USER_A","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"name","newValue":"renamed","reason":"test"}""")
        }
        assertEquals(HttpStatusCode.Created, requested.status)
        val requestId = requested.jsonObject().getValue("id").jsonPrimitive.content
        val boundary = client.post("/api/hierarchy/modifications/$requestId/decide") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"approverKind":"ACTIVITY","approverId":"$ROOT_ID","approved":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, boundary.status)
        assertTrue(boundary.bodyAsText().contains("FORBIDDEN_SCOPE"))

        // 範囲内の子 Activity の改変は、範囲内の親 User Activity を承認者として通る。
        val childRequested = client.post("/api/hierarchy/modifications") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"targetKind":"ACTIVITY","targetId":"$CHILD_A","expectedRevision":0,"modificationKind":"UPDATE","targetPath":"name","newValue":"child-renamed","reason":"test"}""")
        }
        assertEquals(HttpStatusCode.Created, childRequested.status)
        val childRequestId = childRequested.jsonObject().getValue("id").jsonPrimitive.content
        val inside = client.post("/api/hierarchy/modifications/$childRequestId/decide") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"approverKind":"ACTIVITY","approverId":"$USER_A","approved":true}""")
        }
        assertEquals(HttpStatusCode.OK, inside.status)

        // 特権モードだけが境界の承認者一致・範囲を管理操作として上書きできる。
        val token = h.operations.issuePrivileged(ADMIN_OWNER).token
        val privileged = client.post("/api/hierarchy/modifications/$requestId/decide") {
            header("X-Auth-Request-Email", ADMIN_OWNER)
            header(OPERATION_MODE_HEADER, "privileged")
            header(OPERATION_PRIVILEGED_TOKEN_HEADER, token)
            contentType(ContentType.Application.Json)
            setBody("""{"approverKind":"ACTIVITY","approverId":"$ROOT_ID","approved":true}""")
        }
        assertEquals(HttpStatusCode.OK, privileged.status)
    }

    @Test
    fun `privileged start requires the effective permission in shadow mode`() = testApplication {
        val h = Harness()
        val guard = PermissionGuard(
            PermissionService(
                mode = PermissionMode.SHADOW,
                default = RolesDefault.OPERATOR,
                aiPrincipal = null,
                rootApprover = null,
                assignees = object : AssigneeLookup {
                    override fun accessOf(ownerKey: String): AssigneeAccess? = null
                },
            ),
        )
        application {
            install(ContentNegotiation) { json() }
            routing { configureOperationContextRoutes(h.operations, opIdentity, guard) }
        }
        val started = client.post("/api/operation-context/privileged/start") {
            header("X-Auth-Request-Email", ADMIN_OWNER)
        }
        // SHADOW の legacy 権限ではなく、トークン利用時と同じ実効権限で判定する。
        assertEquals(HttpStatusCode.Forbidden, started.status)
        assertTrue(h.audit.all().none { it.action == "PRIVILEGED_MODE_START" })
    }

    @Test
    fun `normal scope projects are activity project links and plan projects under the subtree`() {
        val planProjects = InMemoryProjectStore()
        val h = Harness(planProjects = planProjects)
        h.activities.put(activity(USER_A, ActivityType.USER, ROOT_ID).copy(projectId = PROJECT_BY_ACTIVITY))
        planProjects.put(
            Project(
                id = ProjectId(PROJECT_BY_PLAN),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = ActivityId(USER_A),
            ),
        )
        planProjects.put(
            Project(
                id = ProjectId(PROJECT_OUTSIDE),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = ActivityId(USER_B),
            ),
        )
        val guard = enforceGuard()
        val normal = (h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        ) as OperationResolution.Ok).context
        val scope = h.operations.scope(normal)
        assertTrue(scope.allowsProject(PROJECT_BY_ACTIVITY))
        assertTrue(scope.allowsProject(PROJECT_BY_PLAN))
        assertFalse(scope.allowsProject(PROJECT_OUTSIDE))
        assertFalse(scope.allowsProject(null))
        assertEquals(ProjectFilter.Within(setOf(PROJECT_BY_ACTIVITY, PROJECT_BY_PLAN)), scope.projectFilter())
        // Unassigned (project なし) は空の Project 集合と交差しても Unassigned のまま / Within とは交差しない。
        assertEquals(ProjectFilter.Unassigned, ProjectFilter.Unassigned.intersect(ProjectFilter.All))
        assertEquals(ProjectFilter.Unassigned, ProjectFilter.All.intersect(ProjectFilter.Unassigned))
        assertEquals(ProjectFilter.Within(emptySet()), ProjectFilter.Unassigned.intersect(scope.projectFilter()))
        assertEquals(ProjectFilter.Only(PROJECT_BY_ACTIVITY), ProjectFilter.Only(PROJECT_BY_ACTIVITY).intersect(scope.projectFilter()))

        val legacy = OperationContext(ADMIN_OWNER, OperationMode.LEGACY)
        assertTrue(h.operations.scope(legacy).allowsProject(PROJECT_OUTSIDE))
        assertEquals(ProjectFilter.All, h.operations.scope(legacy).projectFilter())

        // Plan の子 Project は自身の parentActivityId が範囲内なら見える。親 Project の parentActivityId は引き継がない。
        val otherStore = InMemoryProjectStore().also {
            it.put(
                Project(
                    id = ProjectId(PROJECT_OUTSIDE),
                    parentId = ProjectId(PROJECT_BY_PLAN),
                    currentRevisionId = null,
                    status = ProjectStatus.ACTIVE,
                    createdAt = h.clock.instant(),
                    updatedAt = h.clock.instant(),
                    parentActivityId = null,
                ),
            )
        }
        val h2 = Harness(planProjects = otherStore)
        val normal2 = (h2.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        ) as OperationResolution.Ok).context
        assertFalse(h2.operations.scope(normal2).allowsProject(PROJECT_OUTSIDE))
    }

    @Test
    fun `root parent projects are shared with every normal user activity`() {
        val planProjects = InMemoryProjectStore()
        val h = Harness(planProjects = planProjects)
        val rootProject = "01EEEEEEEEEEEEEEEEEEEEEEEE"
        val unscopedProject = "01FFFFFFFFFFFFFFFFFFFFFFFF"
        planProjects.put(
            Project(
                id = ProjectId(rootProject),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = ActivityId(ROOT_ID),
            ),
        )
        planProjects.put(
            Project(
                id = ProjectId(unscopedProject),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = null,
            ),
        )
        val guard = enforceGuard()
        val userA = (h.operations.resolve(
            ADMIN_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_A),
        ) as OperationResolution.Ok).context
        val userB = (h.operations.resolve(
            OPERATOR_OWNER,
            guard,
            headers(OPERATION_MODE_HEADER to "normal", OPERATION_ACTING_HEADER to USER_B),
        ) as OperationResolution.Ok).context
        // Root 直下は既存 Project の移行先・共有 Project。どの User Activity の通常モードからも見える。
        assertTrue(h.operations.scope(userA).allowsProject(rootProject))
        assertTrue(h.operations.scope(userB).allowsProject(rootProject))
        // 親 Activity の無い Project は移行前なので見えない (fail-closed)。
        assertFalse(h.operations.scope(userA).allowsProject(unscopedProject))
    }

    @Test
    fun `keycloak user search and add by sub keep owner keys out of responses`() = testApplication {
        val issuer = "https://user.example/realms/kigawa-net"
        val sub = "alice-subject-1"
        val h = Harness()
        val guard = enforceGuard()
        val candidate = KeycloakUserCandidate(sub, "Alice Example", "alice")
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureOperationContextRoutes(
                    h.operations,
                    opIdentity,
                    guard,
                    oidcIssuer = issuer,
                    keycloakUsers = { query, limit -> if (query == "alice") listOf(candidate) else emptyList() },
                    keycloakSearchLimiter = McpRateLimiter(1),
                )
            }
        }
        val admin = "X-Auth-Request-Email" to ADMIN_OWNER
        val adminToken = h.operations.issuePrivileged(ADMIN_OWNER).token
        val privileged = arrayOf(
            admin,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to adminToken,
        )
        // 通常モードは対応付け管理をしない。検索も特権モードだけ。
        val normalSearch = client.get("/api/operation-context/keycloak-users?query=alice") {
            header(admin.first, admin.second)
            header(OPERATION_MODE_HEADER, "normal")
            header(OPERATION_ACTING_HEADER, USER_A)
        }
        assertEquals(HttpStatusCode.Forbidden, normalSearch.status)
        val found = client.get("/api/operation-context/keycloak-users?query=alice") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.OK, found.status)
        val body = found.bodyAsText()
        assertTrue(body.contains("Alice Example"))
        assertTrue(body.contains("alice"))
        assertTrue(body.contains(sub))
        assertFalse(body.contains(issuer), "issuer/owner key must not be returned")
        assertFalse(body.contains("email"), "email must not be returned")
        assertEquals("no-store", found.headers["Cache-Control"])

        // 権限のない利用者は検索できない。
        val forbidden = client.get("/api/operation-context/keycloak-users?query=alice") {
            header("X-Auth-Request-Email", OPERATOR_OWNER)
            header(OPERATION_MODE_HEADER, "privileged")
            header(OPERATION_PRIVILEGED_TOKEN_HEADER, h.operations.issuePrivileged(OPERATOR_OWNER).token)
        }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        // 入力不備は上流を呼ぶ前に 400。
        assertEquals(
            HttpStatusCode.BadRequest,
            client.get("/api/operation-context/keycloak-users?query=") { privileged.forEach { (k, v) -> header(k, v) } }.status,
        )
        assertEquals(
            HttpStatusCode.TooManyRequests,
            client.get("/api/operation-context/keycloak-users?query=alice") { privileged.forEach { (k, v) -> header(k, v) } }.status,
        )

        // 検索結果の sub から owner key を作って対応付ける。応答には memberRef だけが出る。
        val added = client.post("/api/operation-context/activities/$USER_A/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"$sub"}""")
        }
        assertEquals(HttpStatusCode.Created, added.status)
        val expectedRef = SelfDevAssigneeRepository.memberRef(oidcOwnerKey(issuer, sub)!!)
        val list = client.get("/api/operation-context/activities/$USER_A/members") { privileged.forEach { (k, v) -> header(k, v) } }
        val listBody = list.bodyAsText()
        assertTrue(listBody.contains(expectedRef))
        assertFalse(listBody.contains(issuer))
        assertFalse(listBody.contains(sub))
        // 両方指定は 400、issuer 未設定は 503。
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/operation-context/activities/$USER_A/members") {
                privileged.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"principal":"a@example.com","sub":"$sub"}""")
            }.status,
        )
    }

    @Test
    fun `keycloak user search is unavailable when not configured`() = testApplication {
        val h = Harness()
        application {
            install(ContentNegotiation) { json() }
            routing { configureOperationContextRoutes(h.operations, opIdentity, enforceGuard()) }
        }
        val admin = "X-Auth-Request-Email" to ADMIN_OWNER
        // 通常モードでは最初に拒否する。
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/operation-context/keycloak-users?query=alice") {
                header(admin.first, admin.second)
                header(OPERATION_MODE_HEADER, "normal")
                header(OPERATION_ACTING_HEADER, USER_A)
            }.status,
        )
        val privileged = arrayOf(
            admin,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to h.operations.issuePrivileged(ADMIN_OWNER).token,
        )
        val res = client.get("/api/operation-context/keycloak-users?query=alice") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, res.status)
        assertTrue(res.bodyAsText().contains("KEYCLOAK_UNAVAILABLE"))
        // sub 追加も issuer 未設定なら fail-closed。
        val add = client.post("/api/operation-context/activities/$USER_A/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"sub":"alice-subject-1"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, add.status)
    }

    @Test
    fun `activity members are listed and removed by ref without returning owner keys`() = testApplication {
        val h = Harness()
        val guard = enforceGuard()
        setUpRoutes(h, guard)
        val admin = "X-Auth-Request-Email" to ADMIN_OWNER
        val privileged = arrayOf(
            admin,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to h.operations.issuePrivileged(ADMIN_OWNER).token,
        )
        // 通常モードの管理者でも対応付け管理はできない (User Activity を偽装しない管理操作は特権のみ)。
        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/operation-context/activities/$USER_A/members") {
                header(admin.first, admin.second)
                header(OPERATION_MODE_HEADER, "normal")
                header(OPERATION_ACTING_HEADER, USER_A)
            }.status,
        )
        val added = client.post("/api/operation-context/activities/$USER_A/members") {
            privileged.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"principal":"second@example.com"}""")
        }
        assertEquals(HttpStatusCode.Created, added.status)

        val list = client.get("/api/operation-context/activities/$USER_A/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.OK, list.status)
        val text = list.bodyAsText()
        val refs = Json.parseToJsonElement(text).let { element ->
            (element as kotlinx.serialization.json.JsonArray).map { it.jsonObject.getValue("memberRef").jsonPrimitive.content }
        }
        val firstRef = SelfDevAssigneeRepository.memberRef(ADMIN_OWNER)
        val secondRef = SelfDevAssigneeRepository.memberRef("second@example.com")
        assertTrue(firstRef in refs && secondRef in refs, "refs=$refs")
        assertFalse(text.contains(ADMIN_OWNER), "owner key must not be returned")
        assertFalse(text.contains("second@example.com"), "owner key must not be returned")

        // 権限のない OPERATOR は一覧・解除できない。
        val operatorList = client.get("/api/operation-context/activities/$USER_A/members") {
            header("X-Auth-Request-Email", OPERATOR_OWNER)
        }
        assertEquals(HttpStatusCode.Forbidden, operatorList.status)

        val removed = client.delete("/api/operation-context/activities/$USER_A/members/$secondRef") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertEquals(HttpStatusCode.NoContent, removed.status)
        val after = client.get("/api/operation-context/activities/$USER_A/members") {
            privileged.forEach { (k, v) -> header(k, v) }
        }
        assertFalse(after.bodyAsText().contains(secondRef))
        assertEquals(
            HttpStatusCode.NotFound,
            client.delete("/api/operation-context/activities/$USER_A/members/$secondRef") {
                privileged.forEach { (k, v) -> header(k, v) }
            }.status,
        )
        // USER でない Activity は対応付けを持てない。
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/operation-context/activities/$CHILD_A/members") {
                privileged.forEach { (k, v) -> header(k, v) }
            }.status,
        )
    }


    @Test
    fun `plan revisions and apply cannot attach projects outside the selected user activity`() = testApplication {
        val h = Harness()
        val guard = enforceGuard()
        val projects = InMemoryProjectStore()
        projects.put(
            Project(
                id = ProjectId(PROJECT_BY_ACTIVITY),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = ActivityId(USER_A),
            ),
        )
        projects.put(
            Project(
                id = ProjectId(PROJECT_OUTSIDE),
                parentId = null,
                currentRevisionId = null,
                status = ProjectStatus.ACTIVE,
                createdAt = h.clock.instant(),
                updatedAt = h.clock.instant(),
                parentActivityId = ActivityId(USER_B),
            ),
        )
        val plans = PlanManager(
            plans = InMemoryPlanStore(),
            planners = InMemoryPlannerStore(),
            invitations = InMemoryPlanInvitationStore(),
            revisions = InMemoryPlanRevisionStore(),
            projects = projects,
            activities = h.activities,
        )
        application {
            install(ContentNegotiation) { json() }
            routing { configurePlanRoutes(plans, projects, h.activities, opIdentity, guard, h.operations) }
        }
        val normalHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "normal",
            OPERATION_ACTING_HEADER to USER_A,
        )
        val token = h.operations.issuePrivileged(ADMIN_OWNER).token
        val privilegedHeaders = arrayOf(
            "X-Auth-Request-Email" to ADMIN_OWNER,
            OPERATION_MODE_HEADER to "privileged",
            OPERATION_PRIVILEGED_TOKEN_HEADER to token,
        )
        suspend fun createPlanningPlan(name: String): Pair<String, String> {
            val created = client.post("/api/plans") {
                normalHeaders.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"type":"CREATE","createdBy":"$USER_A","name":"$name","description":""}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val planId = created.jsonObject().getValue("id").jsonPrimitive.content
            val invited = client.post("/api/plans/$planId/invitations") {
                normalHeaders.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{"activityId":"$USER_A"}""")
            }
            assertEquals(HttpStatusCode.Created, invited.status)
            val invitationId = invited.jsonObject().getValue("id").jsonPrimitive.content
            val accepted = client.post("/api/plans/$planId/invitations/$invitationId/accept") {
                normalHeaders.forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody("""{}""")
            }
            assertEquals(HttpStatusCode.OK, accepted.status)
            val planners = client.get("/api/plans/$planId/planners") { normalHeaders.forEach { (k, v) -> header(k, v) } }
            assertEquals(HttpStatusCode.OK, planners.status)
            val plannerId = Json.parseToJsonElement(planners.bodyAsText()).let { it as kotlinx.serialization.json.JsonArray }
                .first().jsonObject.getValue("id").jsonPrimitive.content
            return planId to plannerId
        }

        val (planId, plannerId) = createPlanningPlan("Scoped plan")
        suspend fun addRevision(headers: Array<Pair<String, String>>, definition: String): HttpResponse = client.post("/api/plans/$planId/revisions") {
            headers.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"plannerId":"$plannerId","definition":$definition,"rationale":"test"}""")
        }
        // 範囲外の親 Activity / 親 Project を定義に指定した改訂は通常モードで拒否する。
        val badActivity = addRevision(normalHeaders, """{"name":"bad","parentActivityId":"$USER_B"}""")
        assertEquals(HttpStatusCode.Forbidden, badActivity.status)
        assertTrue(badActivity.bodyAsText().contains("forbidden_scope"), badActivity.bodyAsText())
        val badProject = addRevision(normalHeaders, """{"name":"bad","parentProjectId":"$PROJECT_OUTSIDE"}""")
        assertEquals(HttpStatusCode.Forbidden, badProject.status)
        assertTrue(badProject.bodyAsText().contains("forbidden_scope"), badProject.bodyAsText())
        // 範囲内の親 Activity は通る。
        val good = addRevision(normalHeaders, """{"name":"good","parentActivityId":"$USER_A"}""")
        assertEquals(HttpStatusCode.Created, good.status)

        // 特権で範囲外の親を付けた改訂が既にある場合でも、通常モードの apply は範囲外なので拒否する。
        val (plan2, planner2) = createPlanningPlan("Out-of-scope plan")
        val privilegedRevision = client.post("/api/plans/$plan2/revisions") {
            privilegedHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"plannerId":"$planner2","definition":{"name":"bad","parentActivityId":"$USER_B"},"rationale":"test"}""")
        }
        assertEquals(HttpStatusCode.Created, privilegedRevision.status)
        val revisionId = privilegedRevision.jsonObject().getValue("id").jsonPrimitive.content
        val review = client.post("/api/plans/$plan2/review") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{}""")
        }
        assertEquals(HttpStatusCode.OK, review.status)
        val finalize = client.post("/api/plans/$plan2/finalize") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{"revisionId":"$revisionId"}""")
        }
        assertEquals(HttpStatusCode.OK, finalize.status)
        val apply = client.post("/api/plans/$plan2/apply") {
            normalHeaders.forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody("""{}""")
        }
        assertEquals(HttpStatusCode.Forbidden, apply.status)
        assertTrue(apply.bodyAsText().contains("forbidden_scope"), apply.bodyAsText())
        // Project は作られていない。
        assertTrue(projects.all().none { it.id.value != PROJECT_BY_ACTIVITY && it.id.value != PROJECT_OUTSIDE })
        assertTrue(planId.isNotBlank())
    }

}
