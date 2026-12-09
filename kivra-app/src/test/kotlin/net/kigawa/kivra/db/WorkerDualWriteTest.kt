package net.kigawa.kivra.db

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.WorkerKind
import org.jetbrains.exposed.sql.transactions.transaction

private const val ALICE = "5:oidc:alice"
private const val BOB = "3:oidc:bob"
private const val CAROL = "5:oidc:carol"
private const val ROBOT = "5:oidc:robot"

/**
 * The assignee and token writes dual-write the worker store (ADR 0033 stage 2): every assignee has one worker row,
 * role/state changes sync it, member binds move KEYCLOAK_SUB identities, and token issues/revokes move TOKEN
 * identities. A fresh TestDb migrates the full chain (V75 backfills history), so only the new writes are asserted.
 */
class WorkerDualWriteTest {

    @Test
    fun `create seeds a worker, and role and state changes sync it`() {
        TestDb().use { db ->
            val repo = SelfDevAssigneeRepository(db.database)
            val workers = WorkerRepository(db.database)
            val created = repo.create("op", AssigneeRole.OPERATOR, BOB) as AssigneeResult.Moved
            val id = created.value.assigneeId
            assertEquals(WorkerRow(id, WorkerKind.HUMAN, "op", "ACTIVE"), workers.findById(id))

            val toAi = repo.changeRole(id, AssigneeRole.AI, 0, BOB) as AssigneeResult.Moved
            assertEquals(WorkerRow(id, WorkerKind.AI, "op", "ACTIVE"), workers.findById(id))

            repo.setState(id, AssigneeState.DISABLED, toAi.value.version, BOB) as AssigneeResult.Moved
            assertEquals(WorkerRow(id, WorkerKind.AI, "op", "DISABLED"), workers.findById(id))

            val back = repo.changeRole(id, AssigneeRole.APPROVER, toAi.value.version + 1, BOB) as AssigneeResult.Moved
            assertEquals(WorkerKind.HUMAN, workers.findById(id)!!.kind)
            assertEquals("op", back.value.displayName)
        }
    }

    @Test
    fun `bind and unbind move the KEYCLOAK_SUB identity`() {
        TestDb().use { db ->
            val repo = SelfDevAssigneeRepository(db.database)
            val workers = WorkerRepository(db.database)
            val seeded = repo.seedIfAbsent("op", AssigneeRole.OPERATOR, ALICE) as AssigneeResult.Moved
            val id = seeded.value.assigneeId
            assertEquals(id, workers.findIdByOwnerKey(ALICE))

            repo.bindMember(id, CAROL, BOB) as AssigneeResult.Moved
            assertEquals(id, workers.findIdByOwnerKey(CAROL))

            repo.unbindMember(id, CAROL, BOB) as AssigneeResult.Moved
            assertNull(workers.findIdByOwnerKey(CAROL))
            assertEquals(id, workers.findIdByOwnerKey(ALICE))
        }
    }

    @Test
    fun `task submit and approve record workers`() {
        TestDb().use { db ->
            val assignees = SelfDevAssigneeRepository(db.database)
            val operators = SelfDevOperatorRepository(db.database, db.clock)
            val workers = WorkerRepository(db.database)
            val projectId = ProjectRepository(db.database, db.clock).create("p", null).projectId
            val op = (assignees.seedIfAbsent("op", AssigneeRole.OPERATOR, ALICE) as AssigneeResult.Moved).value
            val admin = (assignees.seedIfAbsent("admin", AssigneeRole.ADMIN, BOB) as AssigneeResult.Moved).value

            val submitted = operators.submitTask(ALICE, "idem-1", "t", null, "r", projectId) as SelfDevSubmitResult.Created
            val taskId = submitted.task.taskId
            fun taskWorker(column: String): String? = transaction(db.database) {
                execQuery("SELECT $column FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) }.single()
            }
            assertEquals(op.assigneeId, taskWorker("created_by_worker_id"))
            assertNull(taskWorker("approved_by_worker_id"))

            transaction(db.database) {
                execUpdate("UPDATE selfdev_tasks SET state = 'PENDING_APPROVAL' WHERE task_id = ?", taskId)
            }
            val approved = operators.approveTask(taskId, 0, BOB)
            assertTrue(approved is TaskTransition.Moved, "approveTask: $approved")
            assertEquals(admin.assigneeId, taskWorker("approved_by_worker_id"))
        }
    }

    @Test
    fun `assignments record the assigning worker`() {
        TestDb().use { db ->
            val assignees = SelfDevAssigneeRepository(db.database)
            val orders = SelfDevOrderRepository(db.database)
            val projectId = ProjectRepository(db.database, db.clock).create("p", null).projectId
            val op = (assignees.seedIfAbsent("op", AssigneeRole.OPERATOR, ALICE) as AssigneeResult.Moved).value
            ProjectMemberRepository(db.database, db.clock).put(projectId, op.assigneeId, "OPERATOR")
            val root = orders.createRoot(ALICE, "t", "p", "r", 1, projectId) as CreateRootResult.Created

            val assigned = orders.assignments.assign(root.order.orderId, op.assigneeId, "abcdef123456", orders.workerIdOf(ALICE))
            fun assignedWorker(assignmentId: String): String? = transaction(db.database) {
                execQuery("SELECT assigned_by_worker_id FROM selfdev_order_assignments WHERE assignment_id = ?", assignmentId) { it.getString(1) }.single()
            }
            assertEquals(op.assigneeId, assignedWorker(assigned.assignmentId))

            // Without a worker the old columns stay and the reference is NULL.
            orders.assignments.unassign(root.order.orderId, "abcdef123456")
            val reassigned = orders.assignments.assign(root.order.orderId, op.assigneeId, "abcdef123456")
            assertNull(assignedWorker(reassigned.assignmentId))
        }
    }

    @Test
    fun `AI proposals record the AI worker, and none without a principal`() {
        TestDb().use { db ->
            val assignees = SelfDevAssigneeRepository(db.database)
            val projectId = ProjectRepository(db.database, db.clock).create("p", null).projectId
            val ai = (assignees.seedIfAbsent("ai", AssigneeRole.AI, ROBOT) as AssigneeResult.Moved).value

            val chat = ProjectChatActionRepository(db.database, aiPrincipal = ROBOT)
            val made = chat.proposeByAi(projectId, net.kigawa.kivra.core.chat.ChatActionCode.ORDER_START_CYCLE, "target-1", 0) as AiProposalResult.Created
            fun proposalWorker(actionId: String): String? = transaction(db.database) {
                execQuery("SELECT worker_id FROM project_chat_actions WHERE action_id = ?", actionId) { it.getString(1) }.single()
            }
            assertEquals(ai.assigneeId, proposalWorker(made.actionId))

            val plain = ProjectChatActionRepository(db.database)
            val made2 = plain.proposeByAi(projectId, net.kigawa.kivra.core.chat.ChatActionCode.ORDER_START_CYCLE, "target-2", 0) as AiProposalResult.Created
            assertNull(proposalWorker(made2.actionId))
        }
    }

    @Test
    fun `token issue and revoke move the TOKEN identity, and disable drops it`() {
        TestDb().use { db ->
            val repo = SelfDevAssigneeRepository(db.database)
            val tokens = SelfDevAssigneeTokenRepository(db.database)
            val workers = WorkerRepository(db.database)
            val seeded = repo.seedIfAbsent("ai", AssigneeRole.AI, ROBOT) as AssigneeResult.Moved
            val id = seeded.value.assigneeId

            val issued = tokens.issue(id, 90, ALICE) as TokenResult.Ok
            val hash = transaction(db.database) {
                execQuery("SELECT token_hash FROM selfdev_assignee_tokens WHERE token_id = ?", issued.value.tokenId) { it.getString(1) }.single()
            }
            assertEquals(id, workers.findIdByTokenHash(hash))

            tokens.revoke(issued.value.tokenId, ALICE) as TokenResult.Ok
            assertNull(workers.findIdByTokenHash(hash))

            val second = tokens.issue(id, 90, ALICE) as TokenResult.Ok
            val hash2 = transaction(db.database) {
                execQuery("SELECT token_hash FROM selfdev_assignee_tokens WHERE token_id = ?", second.value.tokenId) { it.getString(1) }.single()
            }
            assertEquals(id, workers.findIdByTokenHash(hash2))
            val current = repo.find(id)!!
            repo.setState(id, AssigneeState.DISABLED, current.version, ALICE) as AssigneeResult.Moved
            assertNull(workers.findIdByTokenHash(hash2))
            assertEquals(WorkerRow(id, WorkerKind.AI, "ai", "DISABLED"), workers.findById(id))
        }
    }
}
