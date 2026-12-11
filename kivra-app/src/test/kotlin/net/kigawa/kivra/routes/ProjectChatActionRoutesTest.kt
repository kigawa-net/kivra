package net.kigawa.kivra.routes

import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.kivra.auth.AssigneeAccess
import net.kigawa.kivra.auth.AssigneeLookup
import net.kigawa.kivra.auth.Permission
import net.kigawa.kivra.auth.PermissionMode
import net.kigawa.kivra.auth.PermissionService
import net.kigawa.kivra.auth.Role
import net.kigawa.kivra.auth.RolesDefault
import net.kigawa.kivra.auth.TaskApiIdentity
import net.kigawa.kivra.core.chat.ChatActionCode
import net.kigawa.kivra.core.chat.ChatActionState
import net.kigawa.kivra.core.chat.ChatResultCode
import net.kigawa.kivra.db.AiProposalResult
import net.kigawa.kivra.db.ProjectBackfillRepository
import net.kigawa.kivra.db.ProjectChatActionRepository
import net.kigawa.kivra.db.ProjectChatActionRow
import net.kigawa.kivra.db.ProjectChatRepository
import net.kigawa.kivra.db.ProjectDrainRepository
import net.kigawa.kivra.db.ProjectMemberRepository
import net.kigawa.kivra.db.ProjectRepository
import net.kigawa.kivra.db.SelfDevOperatorRepository
import net.kigawa.kivra.db.SelfDevSubmitResult
import net.kigawa.kivra.db.SelfDevTask
import net.kigawa.kivra.db.TestDb
import net.kigawa.kivra.db.Ulid
import net.kigawa.kivra.db.execUpdate
import net.kigawa.kivra.db.newDbStore
import net.kigawa.kivra.db.utcNow
import net.kigawa.kivra.mcp.safeTaskTitle
import org.jetbrains.exposed.sql.transactions.transaction

private const val PRINCIPAL_HEADER = "X-Test-Principal"
private const val OPERATOR = "1:i:oper"
private const val TARGET = "owner/repo"
private const val ROOT_APPROVER = "1:i:root"
private const val AI_PRINCIPAL = "1:i:ai-agent"

/**
 * The project chat's action proposals (ADR 0023) on H2 with the real repositories. P4c: the order loop is gone, so the
 * rule-based proposer generates nothing (`refresh` only expires leftovers) and the confirm/dismiss routes are deleted.
 * What remains: the expiry of leftover proposals on read, the resolve semantics (a resolution is once, an approval takes
 * its alternative with it, a dismissal hides only itself), the AI proposals, and the chat card rendering (the planner's
 * title as plain text, the fixed reason, never the body).
 */
class ProjectChatActionRoutesTest {
    private val openDbs = mutableListOf<TestDb>()

    @AfterTest
    fun closeDbs() {
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newProject(db: TestDb, name: String): String = ProjectRepository(db.database, Clock.systemUTC()).create(name, null).projectId

    private suspend fun ApplicationTestBuilder.send(method: HttpMethod, path: String, body: String?, principal: String = OPERATOR): HttpResponse =
        client.request(path) {
            this.method = method
            header(PRINCIPAL_HEADER, principal)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    /** A project with a Task that waits for approval (ADR 0023 stage 2): a goal root and its PENDING_APPROVAL child. */
    private data class Waiting(val project: String, val childId: String, val version: Long)

    private fun waitingTask(
        db: TestDb,
        name: String,
        title: String = "Write the docs",
        body: String? = "SECRET-BODY-TEXT",
        version: Long = 2,
        reason: String? = null,
    ): Waiting {
        val project = newProject(db, name)
        val root = assertIs<SelfDevSubmitResult.Created>(
            SelfDevOperatorRepository(db.database).submitTask(OPERATOR, "test:root:$name", "Root $name", null, TARGET, project),
        ).task.taskId
        val child = Ulid.generate()
        insertWaiting(db, child, project, root, title, body, version, reason)
        return Waiting(project, child, version)
    }

    private fun insertWaiting(
        db: TestDb,
        id: String,
        project: String,
        root: String,
        title: String,
        body: String?,
        version: Long,
        reason: String?,
    ) {
        transaction(db.database) {
            val now = utcNow(Clock.systemUTC())
            execUpdate(
                "INSERT INTO selfdev_tasks (task_id, created_by, idempotency_key, title, body, target_repo, state, state_reason, dependencies, " +
                    "requires_approval, revision, attempts, version, created_at, updated_at, project_id, parent_task_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 'PENDING_APPROVAL', ?, '[]', TRUE, 0, 0, ?, ?, ?, ?, ?)",
                id, OPERATOR, "test:wait:$id", title, body, TARGET, reason, version, now, now, project, root,
            )
        }
    }

    private fun setTaskVersion(db: TestDb, taskId: String, version: Long) {
        transaction(db.database) { execUpdate("UPDATE selfdev_tasks SET version = ? WHERE task_id = ?", version, taskId) }
    }

    private fun taskOf(db: TestDb, taskId: String): SelfDevTask = assertNotNull(SelfDevOperatorRepository(db.database).task(taskId))

    private fun TestDb.propose(project: String, code: ChatActionCode, targetId: String, version: Long): String =
        when (val r = ProjectChatActionRepository(database).proposeByAi(project, code, targetId, version)) {
            is AiProposalResult.Created -> r.actionId
            is AiProposalResult.AlreadyOpen -> error("a proposal is already open for $code $targetId")
        }

    private fun ProjectChatActionRepository.proposedWithCode(project: String, code: ChatActionCode): ProjectChatActionRow =
        proposed(project).single { it.code == code.name }

    @Test
    fun `refresh generates nothing and expires the leftover order proposals`() {
        val db = TestDb().also { openDbs += it }
        val repo = ProjectChatActionRepository(db.database)
        val project = newProject(db, "Leftover")
        val actionId = Ulid.generate()
        transaction(db.database) {
            execUpdate(
                "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, expected_version, state, proposed_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)",
                actionId, project, "ORDER_START_CYCLE", "gone-order", 1L, "PROPOSED", utcNow(Clock.systemUTC()),
            )
        }

        assertEquals(0, repo.refresh(project), "the rule-based proposer is retired with the order loop")
        assertTrue(repo.proposed(project).isEmpty())
        val expired = assertNotNull(repo.find(project, actionId))
        assertEquals("EXPIRED", expired.state)
        assertEquals("NO_LONGER_ELIGIBLE", expired.resultCode)
    }

    @Test
    fun `a moved task version expires the proposal with a fixed code`() {
        val db = TestDb().also { openDbs += it }
        val repo = ProjectChatActionRepository(db.database)
        val waiting = waitingTask(db, "Move expiry", version = 7)
        val approve = db.propose(waiting.project, ChatActionCode.TASK_APPROVE, waiting.childId, 7)
        val reject = db.propose(waiting.project, ChatActionCode.TASK_REJECT, waiting.childId, 7)

        // The Task moves on without a new read: both rows expire as moved, and nothing new is proposed.
        setTaskVersion(db, waiting.childId, 8)
        assertEquals(0, repo.refresh(waiting.project))
        assertTrue(repo.proposed(waiting.project).isEmpty())
        for (id in listOf(approve, reject)) {
            assertEquals("VERSION_MOVED", assertNotNull(repo.find(waiting.project, id)).resultCode, id)
        }
        assertEquals("PENDING_APPROVAL", taskOf(db, waiting.childId).state.name)
    }

    @Test
    fun `a failed approval expires its alternative, and the Task keeps waiting`() {
        val db = TestDb().also { openDbs += it }
        val repo = ProjectChatActionRepository(db.database)
        val waiting = waitingTask(db, "Failed approval")
        val approve = db.propose(waiting.project, ChatActionCode.TASK_APPROVE, waiting.childId, waiting.version)
        val reject = db.propose(waiting.project, ChatActionCode.TASK_REJECT, waiting.childId, waiting.version)

        // A refused transition moves no version: the sibling must be expired by the resolution itself.
        assertTrue(repo.resolve(approve, ChatActionState.FAILED, ChatResultCode.TASK_NOT_APPROVABLE, OPERATOR))
        assertEquals("EXPIRED", assertNotNull(repo.find(waiting.project, reject)).state)
        assertEquals("SIBLING_RESOLVED", assertNotNull(repo.find(waiting.project, reject)).resultCode)
        assertEquals("PENDING_APPROVAL", taskOf(db, waiting.childId).state.name)
        assertEquals(0, repo.refresh(waiting.project))
        // A second resolution of the same row is refused: nothing runs twice.
        assertTrue(!repo.resolve(approve, ChatActionState.EXECUTED, "OK", OPERATOR))
    }

    @Test
    fun `a dismissed approval only hides itself, and its alternative stays open`() {
        val db = TestDb().also { openDbs += it }
        val repo = ProjectChatActionRepository(db.database)
        val waiting = waitingTask(db, "Dismiss approval")
        val approve = db.propose(waiting.project, ChatActionCode.TASK_APPROVE, waiting.childId, waiting.version)
        db.propose(waiting.project, ChatActionCode.TASK_REJECT, waiting.childId, waiting.version)

        assertTrue(repo.resolve(approve, ChatActionState.DISMISSED, ChatResultCode.OPERATOR_DISMISSED, OPERATOR))
        assertEquals(listOf("TASK_REJECT"), repo.proposed(waiting.project).map { it.code })
        assertEquals(0, repo.refresh(waiting.project))
        assertEquals("PENDING_APPROVAL", taskOf(db, waiting.childId).state.name)
    }

    /** The roles on: an operator whose role holds no GOAL_WRITE (a VIEWER has READ only). The chat's approval is then hidden. */
    private fun viewerGuard(): PermissionGuard = PermissionGuard(
        PermissionService(
            PermissionMode.ENFORCE,
            RolesDefault.NONE,
            AI_PRINCIPAL,
            ROOT_APPROVER,
            object : AssigneeLookup {
                override fun accessOf(ownerKey: String): AssigneeAccess? =
                    if (ownerKey == OPERATOR) AssigneeAccess(Role.VIEWER, true, "assignee-viewer") else null
            },
        ),
    )

    @Test
    fun `without GOAL_WRITE an approval is not shown to that operator`() {
        val db = TestDb().also { openDbs += it }
        val waiting = waitingTask(db, "No GOAL_WRITE")

        // The chat's visibility is per code: the viewer sees neither code of this project; a global ADMIN sees both.
        val viewer = viewerGuard()
        assertFalse(chatActionVisibleTo(viewer, OPERATOR, waiting.project, ChatActionCode.TASK_APPROVE))
        assertFalse(chatActionVisibleTo(viewer, OPERATOR, waiting.project, ChatActionCode.TASK_REJECT))
        assertFalse(chatActionVisibleTo(viewer, AI_PRINCIPAL, waiting.project, ChatActionCode.TASK_APPROVE))
        val admin = PermissionGuard(
            PermissionService(
                PermissionMode.ENFORCE,
                RolesDefault.NONE,
                AI_PRINCIPAL,
                ROOT_APPROVER,
                object : AssigneeLookup {
                    override fun accessOf(ownerKey: String): AssigneeAccess? =
                        if (ownerKey == OPERATOR) AssigneeAccess(Role.ADMIN, true, "assignee-admin") else null
                },
            ),
        )
        assertTrue(chatActionVisibleTo(admin, OPERATOR, waiting.project, ChatActionCode.TASK_APPROVE))
        assertTrue(chatActionVisibleTo(admin, OPERATOR, waiting.project, ChatActionCode.TASK_REJECT))
    }

    @Test
    fun `each chat action code names its own permission`() {
        assertEquals(Permission.GOAL_WRITE, ChatActionCode.TASK_REPLAN.permission())
        assertEquals(Permission.GOAL_WRITE, ChatActionCode.TASK_APPROVE.permission())
        assertEquals(Permission.GOAL_WRITE, ChatActionCode.TASK_REJECT.permission())
        assertEquals(Permission.ORDER_MANAGE, ChatActionCode.ORDER_START_CYCLE.permission())
        assertEquals(Permission.ORDER_MANAGE, ChatActionCode.ORDER_ABANDON_CYCLE.permission())
    }

    @Test
    fun `the approval permission is GOAL_WRITE for both codes`() {
        assertEquals(Permission.GOAL_WRITE, ChatActionCode.TASK_APPROVE.permission())
        assertEquals(Permission.GOAL_WRITE, ChatActionCode.TASK_REJECT.permission())
    }

    /** The project chat's GET with the proposals in it: the project routes with the chat wired in, as Application does. */
    private fun ApplicationTestBuilder.setUpChat(db: TestDb, guard: PermissionGuard = offPermissionGuard()) {
        val projects = ProjectRepository(db.database, Clock.systemUTC())
        val chatRepo = ProjectChatRepository(db.database, Clock.systemUTC())
        val identity = TaskApiIdentity { headers -> headers[PRINCIPAL_HEADER]?.takeIf { it.isNotBlank() } }
        application {
            install(ContentNegotiation) { json() }
            routing {
                configureProjectRoutes(
                    projects, db.runs, identity, guard,
                    backfill = ProjectBackfillRepository(db.database),
                    members = ProjectMemberRepository(db.database, Clock.systemUTC()),
                    budgets = newDbStore(db, Clock.systemUTC()),
                    drain = ProjectDrainRepository(db.database, newDbStore(db, Clock.systemUTC())),
                    chatRepo = chatRepo,
                    chatActions = ProjectChatActionRepository(db.database),
                )
            }
        }
    }

    @Test
    fun `the chat shows an approval with the planner's title as plain text and the fixed reason, and no body`() = testApplication {
        val db = TestDb().also { openDbs += it }
        setUpChat(db)
        val waiting = waitingTask(db, "Detail", title = "Write the docs", reason = "AUTO_SCOPE_EXCEEDED")
        db.propose(waiting.project, ChatActionCode.TASK_APPROVE, waiting.childId, waiting.version)
        db.propose(waiting.project, ChatActionCode.TASK_REJECT, waiting.childId, waiting.version)
        ProjectChatRepository(db.database, Clock.systemUTC()).createSession(waiting.project, "Chat")

        val text = send(HttpMethod.Get, "/api/projects/${waiting.project}/chat", null).bodyAsText()
        val actions = Json.parseToJsonElement(text).jsonObject["actions"]!!.jsonArray
        val approve = actions.map { it.jsonObject }.single { it["code"]!!.jsonPrimitive.content == "TASK_APPROVE" }
        val detail = approve["detail"]!!.jsonObject
        assertEquals("Write the docs", detail["taskTitle"]!!.jsonPrimitive.content)
        assertEquals("AUTO_SCOPE_EXCEEDED", detail["stateReason"]!!.jsonPrimitive.content)
        assertEquals("自動実行の範囲を超える変更があったため、承認が必要です。", detail["reasonText"]!!.jsonPrimitive.content)
        assertEquals("承認待ちの Task を承認する", approve["label"]!!.jsonPrimitive.content)
        // The body is never returned, and the label stays the server's fixed text (no title in it).
        assertFalse(text.contains("SECRET-BODY-TEXT"))
        assertFalse(approve["label"]!!.jsonPrimitive.content.contains("Write the docs"))
        assertEquals(2, actions.count { it.jsonObject["detail"] != null })
    }

    @Test
    fun `the title sanitizer cuts to 200 code points and marks control or bidi characters`() {
        assertEquals(200, safeTaskTitle("a".repeat(250)).codePointCount(0, safeTaskTitle("a".repeat(250)).length))
        assertEquals("[unsafe title omitted]", safeTaskTitle("ok\u0007"))
        assertEquals("[unsafe title omitted]", safeTaskTitle("x‮y"))
        assertEquals("plain", safeTaskTitle("plain"))
    }

    @Test
    fun `a control or bidi character in the planner's title gets the fixed marker, and a title of the column's 200 is shown whole`() = testApplication {
        val db = TestDb().also { openDbs += it }
        setUpChat(db)
        val bidi = waitingTask(db, "Bidi title", title = "Write‮evil the docs")
        db.propose(bidi.project, ChatActionCode.TASK_APPROVE, bidi.childId, bidi.version)
        ProjectChatRepository(db.database, Clock.systemUTC()).createSession(bidi.project, "Chat")
        val marked = Json.parseToJsonElement(send(HttpMethod.Get, "/api/projects/${bidi.project}/chat", null).bodyAsText())
            .jsonObject["actions"]!!.jsonArray.single { it.jsonObject["code"]!!.jsonPrimitive.content == "TASK_APPROVE" }
            .jsonObject["detail"]!!.jsonObject
        assertEquals("[unsafe title omitted]", marked["taskTitle"]!!.jsonPrimitive.content)

        // The column is VARCHAR(200), so a stored title is at most 200 characters; it is shown whole.
        val long = waitingTask(db, "Long title", title = "a".repeat(200))
        db.propose(long.project, ChatActionCode.TASK_APPROVE, long.childId, long.version)
        ProjectChatRepository(db.database, Clock.systemUTC()).createSession(long.project, "Chat")
        val whole = Json.parseToJsonElement(send(HttpMethod.Get, "/api/projects/${long.project}/chat", null).bodyAsText())
            .jsonObject["actions"]!!.jsonArray.single { it.jsonObject["code"]!!.jsonPrimitive.content == "TASK_APPROVE" }
            .jsonObject["detail"]!!.jsonObject
        assertEquals("a".repeat(200), whole["taskTitle"]!!.jsonPrimitive.content)
    }
}
