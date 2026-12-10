package net.kigawa.kivra.db

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import net.kigawa.kivra.core.DevelopmentRunState
import net.kigawa.kivra.core.RunCompletionMode
import net.kigawa.kivra.core.WorkerKind
import net.kigawa.kivra.core.autopilot.OrderActor
import net.kigawa.kivra.core.autopilot.StopRequestReason
import org.jetbrains.exposed.sql.transactions.transaction

/**
 * Reads of the worker store and the writers that fill the worker references (ADR 0033 stage 1). The assignee, worker
 * and identity rows are seeded by hand: the assignee-write dual-write lands in stage 2, so no application path makes
 * them yet.
 */
class WorkerRepositoryTest {

    @Test
    fun `lookups resolve bound subjects and miss everything else`() {
        TestDb().use { db ->
            val workers = WorkerRepository(db.database)
            val opId = Ulid.generate()
            val aiId = Ulid.generate()
            val liveHash = "b".repeat(64)
            val revokedHash = "c".repeat(64)
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO selfdev_assignees (assignee_id, display_name, role, state, created_by, created_at, updated_at) " +
                        "VALUES (?, 'op', 'OPERATOR', 'ACTIVE', 'bootstrap', NOW(6), NOW(6)), " +
                        "(?, 'ai', 'AI', 'ACTIVE', 'bootstrap', NOW(6), NOW(6))",
                    opId, aiId,
                )
                execUpdate(
                    "INSERT INTO workers (worker_id, kind, display_name, state, created_at, updated_at) " +
                        "VALUES (?, 'HUMAN', 'op', 'ACTIVE', NOW(6), NOW(6)), (?, 'AI', 'ai', 'ACTIVE', NOW(6), NOW(6))",
                    opId, aiId,
                )
                execUpdate(
                    "INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at) VALUES " +
                        "(?, 'KEYCLOAK_SUB', 'owner-op', NOW(6)), (?, 'KEYCLOAK_SUB', 'owner-ai', NOW(6)), " +
                        "(?, 'TOKEN', ?, NOW(6))",
                    opId, aiId, aiId, liveHash,
                )
            }
            assertEquals(opId, workers.findIdByOwnerKey("owner-op"))
            assertEquals(aiId, workers.findIdByOwnerKey("owner-ai"))
            assertNull(workers.findIdByOwnerKey("owner-ghost"))
            // A TOKEN lookup resolves the live token only; an unknown hash (and a revoked one, which V75 never
            // backfills) resolves to nothing here — and the caller must always re-check selfdev_assignee_tokens anyway.
            assertEquals(aiId, workers.findIdByTokenHash(liveHash))
            assertNull(workers.findIdByTokenHash(revokedHash))
            assertNull(workers.findIdByTokenHash("d".repeat(64)))
            assertEquals(WorkerRow(opId, WorkerKind.HUMAN, "op", "ACTIVE"), workers.findById(opId))
            assertEquals(WorkerRow(aiId, WorkerKind.AI, "ai", "ACTIVE"), workers.findById(aiId))
            assertNull(workers.findById(Ulid.generate()))
        }
    }

    @Test
    fun `stop requests and events record the worker when the key is bound, else NULL`() {
        TestDb().use { db ->
            val orders = SelfDevOrderRepository(db.database)
            val projectId = ProjectRepository(db.database, db.clock).create("p", null).projectId
            val opId = Ulid.generate()
            val adminId = Ulid.generate()
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO selfdev_assignees (assignee_id, display_name, role, state, created_by, created_at, updated_at) " +
                        "VALUES (?, 'op', 'OPERATOR', 'ACTIVE', 'bootstrap', NOW(6), NOW(6)), " +
                        "(?, 'admin', 'ADMIN', 'ACTIVE', 'bootstrap', NOW(6), NOW(6))",
                    opId, adminId,
                )
                execUpdate(
                    "INSERT INTO workers (worker_id, kind, display_name, state, created_at, updated_at) " +
                        "VALUES (?, 'HUMAN', 'op', 'ACTIVE', NOW(6), NOW(6)), (?, 'HUMAN', 'admin', 'ACTIVE', NOW(6), NOW(6))",
                    opId, adminId,
                )
                execUpdate(
                    "INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at) VALUES " +
                        "(?, 'KEYCLOAK_SUB', 'owner-op', NOW(6)), (?, 'KEYCLOAK_SUB', 'owner-admin', NOW(6))",
                    opId, adminId,
                )
            }
            val created = orders.createRoot("owner-op", "t", "p", "r", 1, projectId) as CreateRootResult.Created
            val orderId = created.order.orderId

            val requested = orders.requestStop(orderId, 0, "owner-op", OrderActor.HUMAN, StopRequestReason.OPERATOR_REQUEST) as OrderResult.Moved
            val requestId = requested.value.requestId
            fun stopCol(column: String): String? = transaction(db.database) {
                execQuery("SELECT $column FROM selfdev_order_stop_requests WHERE request_id = ?", requestId) { it.getString(1) }.single()
            }
            fun eventWorker(kind: String, order: String = orderId): String? = transaction(db.database) {
                execQuery("SELECT worker_id FROM selfdev_order_events WHERE order_id = ? AND kind = ? ORDER BY occurred_at", order, kind) {
                    it.getString(1)
                }.single()
            }
            assertEquals(opId, stopCol("requester_worker_id"))
            assertNull(stopCol("decider_worker_id"))
            assertEquals(opId, eventWorker("STOP_REQUESTED"))
            assertEquals(opId, eventWorker("ORDER_CREATED"))

            val digest = orders.stopRequest(requestId)!!.digest
            val approved = orders.approveStop(requestId, "owner-admin", digest)
            assertTrue(approved is OrderResult.Moved, "approveStop: $approved")
            assertEquals(adminId, stopCol("decider_worker_id"))
            assertEquals(adminId, eventWorker("STOPPED"))

            // An unbound key keeps the old columns and leaves the worker references NULL.
            val ghost = orders.createRoot("owner-ghost", "g", "p", "r", 1, projectId) as CreateRootResult.Created
            val ghostRequested = orders.requestStop(ghost.order.orderId, 0, "owner-ghost", OrderActor.HUMAN, StopRequestReason.OPERATOR_REQUEST) as OrderResult.Moved
            val ghostId = ghostRequested.value.requestId
            assertNull(
                transaction(db.database) {
                    execQuery("SELECT requester_worker_id FROM selfdev_order_stop_requests WHERE request_id = ?", ghostId) { it.getString(1) }.single()
                },
            )
            assertNull(eventWorker("STOP_REQUESTED", ghost.order.orderId))
            assertNull(eventWorker("ORDER_CREATED", ghost.order.orderId))
        }
    }

    @Test
    fun `admin run actions record the prefixed actor and the worker`() {
        TestDb().use { db ->
            val assignees = SelfDevAssigneeRepository(db.database)
            val op = (assignees.seedIfAbsent("op", AssigneeRole.OPERATOR, "5:oidc:alice") as AssigneeResult.Moved).value
            val run = db.runs.create("selfdev:task-1", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.forceState(run.runId.value, DevelopmentRunState.UNKNOWN)
            fun auditOf(runId: String, action: String): Pair<String?, String?> = transaction(db.database) {
                execQuery(
                    "SELECT actor, worker_id FROM audit_events WHERE run_id = ? AND action = ? ORDER BY seq",
                    runId, action,
                ) { it.getString(1) to it.getString(2) }.single()
            }

            db.runs.hold(run.runId, "r", "5:oidc:alice")
            assertEquals("human:5:oidc:alice" to op.assigneeId, auditOf(run.runId.value, "RUN_HOLD"))

            val released = db.runs.releaseUnknownSelfDev(run.runId, "5:oidc:alice", "why")
            assertTrue(released is ReleaseResult.Released)
            assertEquals("human:5:oidc:alice" to op.assigneeId, auditOf(run.runId.value, "RUN_RELEASED"))

            // A fixed system actor keeps its text and leaves the worker NULL.
            val run2 = db.runs.create("selfdev:task-2", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.runs.requestCancel(run2.runId, "system:coding-runtime")
            assertEquals("system:coding-runtime" to null, auditOf(run2.runId.value, "RUN_CANCEL_REQUESTED"))
            assertTrue(db.runs.cancelUnowned(run2.runId, "5:oidc:alice"))
            assertEquals("human:5:oidc:alice" to op.assigneeId, auditOf(run2.runId.value, "RUN_TRANSITION"))

            // An unmapped owner key keeps its text with a NULL worker: never relabelled.
            val run3 = db.runs.create("selfdev:task-3", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.runs.hold(run3.runId, "r", "5:oidc:ghost")
            assertEquals("5:oidc:ghost" to null, auditOf(run3.runId.value, "RUN_HOLD"))
        }
    }

    @Test
    fun `holder strings resolve to the system seeds, agents through AGENT_SUB, ghosts to nothing`() {
        TestDb().use { db ->
            val workers = WorkerRepository(db.database)
            // The V77 seeds exist on a full history.
            assertEquals(WorkerRepository.ORCHESTRATOR_WORKER_ID, workers.findHolderWorkerId("orchestrator:1"))
            assertEquals(WorkerRepository.SELFDEV_RUNNER_WORKER_ID, workers.findHolderWorkerId("selfdev-runner"))
            assertNull(workers.findHolderWorkerId("ghost-agent-sub"))
            // findIdByIdentity is the generic choke point the holder resolution uses.
            assertNull(workers.findIdByIdentity("AGENT_SUB", "ghost-agent-sub"))
            val agentId = Ulid.generate()
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO workers (worker_id, kind, display_name, state, created_at, updated_at) " +
                        "VALUES (?, 'AGENT', 'agent', 'ACTIVE', NOW(6), NOW(6))",
                    agentId,
                )
                execUpdate(
                    "INSERT INTO worker_identities (worker_id, identity_kind, subject, created_at) VALUES (?, 'AGENT_SUB', 'agent-sub-1', NOW(6))",
                    agentId,
                )
            }
            assertEquals(agentId, workers.findIdByIdentity("AGENT_SUB", "agent-sub-1"))
            assertEquals(agentId, workers.findHolderWorkerId("agent-sub-1"))
        }
    }

    @Test
    fun `agent registration creates one AGENT worker and reuses it`() {
        TestDb().use { db ->
            val workers = WorkerRepository(db.database)
            val first = assertNotNull(workers.ensureAgentWorker("agent-1"))
            assertEquals(WorkerRow(first, WorkerKind.AGENT, "agent-1", "ACTIVE"), workers.findById(first))
            assertEquals(first, workers.ensureAgentWorker("agent-1"), "the second call reuses the row")
            assertEquals(first, workers.findHolderWorkerId("agent-1"))
            assertEquals(1, db.count("workers", "kind = 'AGENT'"))
        }
    }

    @Test
    fun `holder actors are prefixed and linked, unknown holders stay raw`() {
        TestDb().use { db ->
            fun auditOf(runId: String, action: String): Pair<String?, String?> = transaction(db.database) {
                execQuery(
                    "SELECT actor, worker_id FROM audit_events WHERE run_id = ? AND action = ? ORDER BY seq",
                    runId, action,
                ) { it.getString(1) to it.getString(2) }.single()
            }
            // A system holder: prefixed and linked to the V77 seed.
            val run = db.runs.create("selfdev:task-h1", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.runs.hold(run.runId, "r", "orchestrator:1")
            assertEquals(
                "holder:orchestrator:1" to WorkerRepository.ORCHESTRATOR_WORKER_ID,
                auditOf(run.runId.value, "RUN_HOLD"),
            )
            // The agent-manager wrapper resolves its inner holder.
            val run2 = db.runs.create("selfdev:task-h2", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.runs.requestCancel(run2.runId, "agent-manager:selfdev-runner")
            assertEquals(
                "holder:agent-manager:selfdev-runner" to WorkerRepository.SELFDEV_RUNNER_WORKER_ID,
                auditOf(run2.runId.value, "RUN_CANCEL_REQUESTED"),
            )
            // An unknown holder is never relabelled.
            val run3 = db.runs.create("selfdev:task-h3", "5:oidc:alice", RunCompletionMode.RELEASE)
            db.runs.hold(run3.runId, "r", "ghost-holder")
            assertEquals("ghost-holder" to null, auditOf(run3.runId.value, "RUN_HOLD"))
        }
    }

    @Test
    fun `an old schema without worker artifacts degrades linkage to NULL`() {
        TestDb(::migrateBeforeContract).use { db ->
            val workers = WorkerRepository(db.database)
            // Reads resolve to null without throwing, and the nested lookups do not poison the caller's transaction.
            assertNull(workers.findIdByOwnerKey("owner-op"))
            assertNull(workers.findIdByIdentity("AGENT_SUB", "agent-1"))
            assertNull(workers.findHolderWorkerId("orchestrator:1"))
            assertNull(workers.ensureAgentWorker("agent-1"))
            // Writers keep working: the worker link is lost, everything else is written.
            val projectId = ProjectRepository(db.database, java.time.Clock.systemUTC()).create("Old schema", null).projectId
            val task = SelfDevOperatorRepository(db.database).submitTask("owner-op", "k", "t", null, "r", projectId)
            assertTrue(task is SelfDevSubmitResult.Created, "submit: $task")
            val run = db.runs.create("task-old-schema", "owner-op", RunCompletionMode.RELEASE)
            db.runs.hold(run.runId, "r", "orchestrator:1")
            // The old audit_events has no worker_id column: the actor keeps its raw text, and there is no link to check.
            val actor = transaction(db.database) {
                execQuery("SELECT actor FROM audit_events WHERE run_id = ? AND action = 'RUN_HOLD'", run.runId.value) {
                    it.getString(1)
                }.single()
            }
            assertEquals("orchestrator:1", actor)
            // Leases work without the holder link (the old development_runs has no holder_worker_id column).
            // A separate run: the held one above cannot be acquired by design.
            val run2 = db.runs.create("task-old-schema-2", "owner-op", RunCompletionMode.RELEASE)
            val leases = SqlLeaseStore(db.database, workers = workers)
            val lease = assertNotNull(leases.acquire(run2.runId, "orchestrator:1", java.time.Duration.ofSeconds(30)))
            assertTrue(leases.release(lease))
        }
    }
}
