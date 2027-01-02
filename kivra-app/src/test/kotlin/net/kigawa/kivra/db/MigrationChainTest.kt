package net.kigawa.kivra.db

import java.nio.file.Files
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import net.kigawa.kivra.core.InvalidTransitionException
import net.kigawa.kivra.core.OperationStatus
import net.kigawa.kivra.core.RunCompletionMode
import net.kigawa.kivra.core.VerifiedEvidenceRef
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationState
import org.jetbrains.exposed.sql.transactions.transaction

private val TTL = Duration.ofSeconds(30)
private val HASH = "a".repeat(64)

/** Migration files on the classpath, by version. They are copied, never edited, when a partial history is built. */
internal val MIGRATION_FILES = mapOf(
    1 to "V1__core_schema.sql",
    2 to "V2__reconciliation_evidence_and_outbox_claim.sql",
    3 to "V3__approvals.sql",
    4 to "V4__evidence_authority_binding.sql",
    5 to "V5__memory_mutation_binding.sql",
    6 to "V6__authority_epoch_fence.sql",
    7 to "V7__pr_merge_binding.sql",
    8 to "V8__authority_epoch_publisher.sql",
    9 to "V9__dev_task_intake.sql",
    10 to "V10__durable_budget_ledger.sql",
    11 to "V11__task_bindings.sql",
    12 to "V12__budget_acknowledgements.sql",
    13 to "V13__request_ledger.sql",
    14 to "V14__coding_attempts.sql",
    15 to "V15__coding_results.sql",
    16 to "V16__coding_attempt_usage.sql",
    17 to "V17__task_body_and_reference.sql",
    18 to "V18__selfdev_autopilot.sql",
    19 to "V19__selfdev_approval.sql",
    20 to "V20__coding_monitor_events.sql",
    21 to "V21__selfdev_memory.sql",
    23 to "V23__selfdev_orders.sql",
    24 to "V24__selfdev_memory_quota_lock.sql",
    25 to "V25__selfdev_order_children.sql",
    26 to "V26__selfdev_order_cycle_budget.sql",
    27 to "V27__selfdev_order_child_stop.sql",
    28 to "V28__selfdev_order_auto_stop.sql",
    29 to "V29__selfdev_order_cycle_spend.sql",
    31 to "V31__selfdev_auto_merge_pause.sql",
    32 to "V32__selfdev_memory_suppress_shadow.sql",
    33 to "V33__selfdev_assignees.sql",
    34 to "V34__selfdev_assignee_tokens.sql",
     35 to "V35__selfdev_ai_approver.sql",
     36 to "V36__session_store.sql",
     37 to "V37__selfdev_llm_stop_judge.sql",
     38 to "V38__projects.sql",
     39 to "V39__selfdev_llm_stop_decider.sql",
     40 to "V40__flatten_tasks.sql",
     41 to "V41__orchestrator_leader_lease.sql",
     42 to "V42__project_scoped_orders_and_assignees.sql",
     43 to "V43__selfdev_multiple_roots.sql",
     44 to "V44__selfdev_task_plan_parent.sql",
 45 to "V45__selfdev_pr_ai_review.sql",
 46 to "V46__selfdev_incident_issues.sql",
    47 to "V47__selfdev_incident_fixes.sql",
    48 to "V48__selfdev_automerge_attempts.sql",
    49 to "V49__order_cycle_on_tasks.sql",
    50 to "V50__project_scope_columns.sql",
    51 to "V51__project_members_repos_budgets.sql",
    52 to "V52__project_scope_not_null.sql",
    53 to "V53__selfdev_order_event_payload.sql",
    54 to "V54__selfdev_stop_pending_per_tree.sql",
    55 to "V55__project_chat.sql",
    56 to "V56__project_chat_actions.sql",
    57 to "V57__project_chat_action_targets.sql",
    58 to "V58__selfdev_order_policy_8000.sql",
    59 to "V59__plan_state_store.sql",
    60 to "V60__selfdev_order_split_proposals.sql",
    61 to "V61__selfdev_order_assignments.sql",
    62 to "V62__task_requests.sql",
    63 to "V63__project_claude_accounts.sql",
    64 to "V64__working_memory.sql",
    65 to "V65__selfdev_post_merge_watch.sql",
    66 to "V66__selfdev_incident_main_ci_red.sql",
    67 to "V67__selfdev_incident_detail.sql",
    68 to "V68__selfdev_incident_fx_expired.sql",
    69 to "V69__fx_rate.sql",
    70 to "V70__selfdev_breaker_auto_resume.sql",
    71 to "V71__claude_accounts.sql",
    72 to "V72__tenant_budget_settings.sql",
    73 to "V73__hierarchy.sql",
    74 to "V74__hierarchy_deps_deliveries_revisions.sql",
    75 to "V75__workers.sql",
    76 to "V76__worker_refs.sql",
    77 to "V77__lease_holders.sql",
    78 to "V78__hierarchy_project.sql",
    79 to "V79__hierarchy_task_revision.sql",
    80 to "V80__hierarchy_cycle_task_links.sql",
    81 to "V81__hierarchy_budgets.sql",
    82 to "V82__hierarchy_p4c_mirror.sql",
    83 to "V83__hierarchy_p4c_drop_orders.sql",
    84 to "V84__plan_project.sql",
    85 to "V85__plan_messages.sql",
    86 to "V86__project_parent_activity.sql",
    87 to "V87__operation_context.sql",
    88 to "V88__plan_audit.sql",
    89 to "V89__planner_costs.sql",
    90 to "V90__planner_memories.sql",
    91 to "V91__plan_judgements.sql",
    92 to "V92__root_project_migration.sql",
    93 to "V93__plan_agreement_rule.sql",
)

/** The versions applied on the full chain. V22 and V30 are never used (reserved gaps), so the list skips them. */
internal val EXPECTED_APPLIED_VERSIONS: List<String> =
    ((1..21) + (23..29) + (31..93)).map { it.toString() }

/**
 * Versions left unused on purpose. V22 is reserved and V30 is left for another change.
 */
internal val RESERVED_MIGRATION_VERSIONS: Set<Int> = setOf(22, 30)

/**
 * Migration chain V1 -> V2 -> ... -> V21 (Issue #88, #94, #53, #100, #112, #26, #56, #229, #277). Runs on H2 by default and on MariaDB with `KIVRA_TEST_DB=mariadb`.
 *
 * Partial histories are built from copies of the real migration files in a temporary directory. Nothing here repairs,
 * skips or baselines a history: a mismatch must fail.
 */
class MigrationChainTest {

    @Test
    fun `V63 leaves existing projects unset and enforces the Claude account ID and project foreign key`() =
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it < 63 }.toIntArray()) }.use { db ->
            val projects = ProjectRepository(db.database, db.clock)
            // A row of the V38 shape. ProjectRepository maps the V84 columns too, so the pre-V84 schema cannot take it.
            val projectId = "01J0000000000000000000000A"
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO projects (project_id, name, description, created_at, updated_at) VALUES (?, ?, ?, NOW(6), NOW(6))",
                    projectId, "Existing", null,
                )
            }
            runMigrations(db.dataSource)
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            assertNull(projects.claudeAccount(projectId))

            fun insertAccount(id: String, account: String) = transaction(db.database) {
                execUpdate(
                    "INSERT INTO project_claude_accounts (project_id, account_id, updated_at) VALUES (?, ?, NOW(6))",
                    id, account,
                )
            }

            for (invalid in listOf("", "-demo", "Demo-a", "demo-a\n", "a".repeat(64))) {
                assertFailsWith<SQLException> { insertAccount(projectId, invalid) }
            }
            assertFailsWith<SQLException> { insertAccount(Ulid.generate(), "demo-a") }
            assertEquals(1, insertAccount(projectId, "demo-a"))
            assertFailsWith<SQLException> {
                transaction(db.database) { execUpdate("DELETE FROM projects WHERE project_id = ?", projectId) }
            }
            assertEquals("demo-a", projects.claudeAccount(projectId))
        }

    @Test
    fun `V92 moves projects without a parent under the existing root and fills a missing project activity`() {
        val existing = "01M60ZK1HCMFPQNC4ZZNVZNVZ5"
        val migrated = "01M60ZK1HCMFPQNC4ZZNVZNVZ6"
        TestDb { ds ->
            migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 87 }.toIntArray())
            ds.connection.use { conn ->
                conn.createStatement().use { st ->
                    // Existing root and a P4c project Activity for the second project.
                    st.execute("INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at) " +
                        "VALUES ('root-x', NULL, 'AI', 'Root', '', 'Noop', '{}', '[]', '[]', 0, 'ACTIVE', NULL, NOW(6), NOW(6))")
                    st.execute("INSERT INTO hierarchy_activities (id, parent_id, type, name, description, operation_kind, operation_config, domain_binds, scoped_binds, revision, status, project_id, created_at, updated_at) " +
                        "VALUES ('p4c-proj-$existing', 'root-x', 'SYSTEM', '$existing', '', 'Noop', '{}', '[]', '[]', 0, 'ACTIVE', '$existing', NOW(6), NOW(6))")
                    st.execute("INSERT INTO projects (project_id, name, description, created_at, updated_at) VALUES ('$existing', 'Existing', NULL, NOW(6), NOW(6))")
                    st.execute("INSERT INTO projects (project_id, name, description, created_at, updated_at) VALUES ('$migrated', 'Migrated', NULL, NOW(6), NOW(6))")
                }
            }
        }.use { db ->
            classpathFlyway(db.dataSource).migrate()
            classpathFlyway(db.dataSource).validate()
            transaction(db.database) {
                val parents = execQuery("SELECT project_id, parent_activity_id FROM projects ORDER BY project_id") {
                    it.getString(1) to it.getString(2)
                }.toMap()
                assertEquals(mapOf(existing to "root-x", migrated to "root-x"), parents)
                assertEquals(1, execQuery("SELECT COUNT(*) FROM hierarchy_activities WHERE parent_id IS NULL") { it.getInt(1) }.single())
                // 既存の project Activity は再利用し、無いものだけ Root 直下に作る。
                assertEquals(1, execQuery("SELECT COUNT(*) FROM hierarchy_activities WHERE project_id = ?", existing) { it.getInt(1) }.single())
                assertEquals("p4c-proj-$existing", execQuery("SELECT id FROM hierarchy_activities WHERE project_id = ?", existing) { it.getString(1) }.single())
                assertEquals("v92-proj-$migrated", execQuery("SELECT id FROM hierarchy_activities WHERE project_id = ?", migrated) { it.getString(1) }.single())
            }
        }
    }

    @Test
    fun `V92 creates a root only when projects exist and no root exists`() {
        val projectId = "01M60ZK1HCMFPQNC4ZZNVZNVZ7"
        TestDb().use { db ->
            // The full chain on a fresh DB has no projects, so V92 invents no root.
            transaction(db.database) {
                assertEquals(0, execQuery("SELECT COUNT(*) FROM hierarchy_activities") { it.getInt(1) }.single())
            }
        }
        TestDb { ds ->
            migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 87 }.toIntArray())
            ds.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.execute("INSERT INTO projects (project_id, name, description, created_at, updated_at) VALUES ('$projectId', 'Legacy', NULL, NOW(6), NOW(6))")
                }
            }
        }.use { db ->
            classpathFlyway(db.dataSource).migrate()
            transaction(db.database) {
                val rootId = execQuery("SELECT id FROM hierarchy_activities WHERE parent_id IS NULL") { it.getString(1) }.single()
                assertEquals("v92-root", rootId)
                assertEquals(rootId, execQuery("SELECT parent_activity_id FROM projects WHERE project_id = ?", projectId) { it.getString(1) }.single())
                assertEquals("v92-proj-$projectId", execQuery("SELECT id FROM hierarchy_activities WHERE project_id = ?", projectId) { it.getString(1) }.single())
            }
        }
    }

    @Test
    fun `empty database applies V1 to V21, V23, V24, V25, V26 and V27 in order and flyway validate passes`() = TestDb().use { db ->
        val flyway = classpathFlyway(db.dataSource)
        flyway.validate()
        assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
        assertEquals(1, db.columnCount("selfdev_memory_quota_lock", "guard_id"))
        // P4c V75 drops the current order tables: the final schema keeps none of them.
        assertEquals(0, db.columnCount("selfdev_order_stop_requests", "target_is_root"))
        assertEquals(0, db.columnCount("selfdev_orders", "spent_jpy"))
        assertEquals(0, db.columnCount("selfdev_orders", "cycle_budget_jpy"))
        assertEquals(0, db.columnCount("selfdev_orders", "order_budget_jpy"))
        assertEquals(0, db.columnCount("selfdev_orders", "allocated_jpy"))
        assertEquals(0, db.columnCount("selfdev_orders", "child_count"))
        assertEquals(0, db.columnCount("selfdev_orders", "idempotency_key"))
        assertEquals(0, db.columnCount("selfdev_order_events", "parent_order_id"))
        assertEquals(0, db.columnCount("selfdev_tasks", "order_id"))
        assertEquals(0, db.columnCount("selfdev_tasks", "cycle_no"))
        assertEquals(1, db.tableCount("selfdev_memory_records"))
        assertEquals(1, db.tableCount("selfdev_memory_events"))
        assertEquals(1, db.tableCount("selfdev_tasks"))
        assertEquals(1, db.tableCount("selfdev_memory_quota_lock"))
        assertEquals(1, db.tableCount("selfdev_assignees"))
        assertEquals(1, db.tableCount("selfdev_assignee_members"))
        assertEquals(1, db.tableCount("selfdev_assignee_events"))
        assertEquals(1, db.count("selfdev_memory_quota_lock"))
        assertEquals(0, db.tableCount("selfdev_orders"))
        assertEquals(0, db.tableCount("selfdev_order_split_proposals"))
        assertEquals(0, db.tableCount("selfdev_order_stop_requests"))
        assertEquals(0, db.tableCount("selfdev_order_events"))
        assertEquals(0, db.tableCount("selfdev_order_assignments"))
        assertEquals(0, db.tableCount("selfdev_order_cycle_spend"))
        // selfdev_goals dropped in V40
        // assertEquals(1, db.columnCount("selfdev_goals", "order_id"))
        // assertEquals(1, db.columnCount("selfdev_goals", "cycle_no"))
        assertTrue(flyway.info().all().all { it.state == MigrationState.SUCCESS })
        assertEquals(1, db.tableCount("approvals"))
        assertEquals(1, db.tableCount("coding_results"))
        assertEquals(1, db.tableCount("coding_monitor_events"))
        assertEquals(1, db.tableCount("coding_attempt_usage"))
        assertEquals(1, db.tableCount("budget_periods"))
        assertEquals(1, db.tableCount("tenant_budget_settings"))
        assertEquals(1, db.tableCount("budget_reservations"))
        assertEquals(1, db.tableCount("budget_reservation_scopes"))
        assertEquals(1, db.tableCount("task_bindings"))
        assertEquals(1, db.columnCount("external_operations", "tenant_id"))
        assertEquals(1, db.columnCount("external_operations", "provider_contract_version"))
        for (column in listOf("pr_number", "pr_node_id", "pr_repository_id", "pr_base_ref", "pr_policy_revision", "pr_review_manifest_digest")) {
            assertEquals(1, db.columnCount("development_runs", column))
        }
        for (column in listOf("task_title", "principal", "idempotency_key", "task_body", "task_source")) {
            assertEquals(1, db.columnCount("development_runs", column))
        }
    }

    /**
     * A stop request and its order written under V26 (before the child stop) stay root requests under V27, and the root's separation CHECK
     * still refuses a self-approval on the upgraded schema (ADR 0015 section 4.2 (b)).
     * The upgrade stops at V74: V75 (P4c) drops these tables, so the V27 behavior is verified before the drop.
     */
    @Test
    fun `a stop request written before V27 is a root request, and V27 keeps the root's separation CHECK`() {
        val beforeV27 = (1..21).toList() + (23..26).toList()
        TestDb { ds -> migrateOnly(ds, *beforeV27.toIntArray()) }.use { db ->
            val orderId = "01AAAAAAAAAAAAAAAAAAAAAAAA"
            val requestId = "01BBBBBBBBBBBBBBBBBBBBBBBB"
            transaction(db.database) {
                execUpdate(
                    """
                    INSERT INTO selfdev_orders (order_id, parent_order_id, depth, root_slot, title, policy, target_repo, max_cycles,
                        cycles_started, consecutive_failed_cycles, state, expires_at, created_by, version, created_at, updated_at)
                    VALUES (?, NULL, 0, 1, 't', 'p', 'r', 1, 0, 0, 'PAUSED', NOW(6), 'op', 2, NOW(6), NOW(6))
                    """.trimIndent(),
                    orderId,
                )
                execUpdate(
                    """
                    INSERT INTO selfdev_order_stop_requests (request_id, order_id, requested_by, requester_kind, reason_code, order_version,
                        digest, state, active_key, decided_by, decider_kind, decided_at, expires_at, created_at)
                    VALUES (?, ?, 'ai', 'AI', 'OPERATOR_REQUEST', 1, ?, 'CONSUMED', NULL, 'op', 'HUMAN', NOW(6), NOW(6), NOW(6))
                    """.trimIndent(),
                    requestId, orderId, "0".repeat(64),
                )
            }
            migrateOnly(db.dataSource, *((1..21) + (23..29) + (31..74)).toList().toIntArray())
            val targetIsRoot = transaction(db.database) {
                execQuery("SELECT target_is_root FROM selfdev_order_stop_requests WHERE request_id = ?", requestId) { it.getInt(1) }.single()
            }
            assertEquals(1, targetIsRoot)
            assertFailsWith<java.sql.SQLException> {
                transaction(db.database) {
                    execUpdate("UPDATE selfdev_order_stop_requests SET decided_by = requested_by WHERE request_id = ?", requestId)
                }
            }
        }
    }

    @Test
    fun `existing external_operations rows survive V3 and V4 with NULL tenant and contract binding`() {
        TestDb { ds -> migrateOnly(ds, 1, 2) }.use { db ->
            val runId = db.insertLegacyRun("task-legacy")
            val opId = db.insertPreV4Row(runId, key = "legacy-key", status = "IN_FLIGHT", version = 3)
            val before = db.snapshot(opId)

            // The later migrations are applied on top of the existing history, in order.
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))

            // The row is kept as written: no backfill, no guessed binding.
            assertEquals(before, db.snapshot(opId))
            assertEquals(null to null, db.bindings(opId))
            val entry = assertNotNull(db.journal.get(opId))
            assertNull(entry.tenantId)
            assertNull(entry.providerContractVersion)
            assertNull(entry.evidenceRef)
        }
    }

    /**
     * V50 and V51 (ADR 0022, expand only). A task or memory row written with the pre-V50 column list is accepted and keeps
     * project_id NULL. The new project tables take rows, and a project that still owns a task cannot be deleted (RESTRICT).
     * Built up to V51: from V52 on, a NULL project is refused (see the V52 tests below).
     */
    @Test
    fun `V50 and V51 keep pre-V50 rows unassigned and restrict deleting a project that owns rows`() =
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 51 }.toIntArray()) }.use { db ->
        val projectId = Ulid.generate()
        val assigneeId = Ulid.generate()
        val taskId = Ulid.generate()
        transaction(db.database) {
            execUpdate(
                "INSERT INTO projects (project_id, name, created_at, updated_at) VALUES (?, 'p', NOW(6), NOW(6))",
                projectId,
            )
            // The pre-V50 column list: project_id is not named, so it stays NULL.
            execUpdate(
                """
                INSERT INTO selfdev_tasks
                    (task_id, created_by, idempotency_key, title, target_repo, state, dependencies, created_at, updated_at)
                VALUES (?, 'operator', ?, 'title', 'owner/repo', 'TASK_SUBMITTED', '[]', NOW(6), NOW(6))
                """.trimIndent(),
                taskId, "idem-$taskId",
            )
            execUpdate(
                """
                INSERT INTO selfdev_memory_records
                    (record_id, kind, source_kind, trust_tier, status, count_value, created_at)
                VALUES (?, 'COST_FACT', 'SYSTEM', 'UNTRUSTED', 'ACTIVE', 1, NOW(6))
                """.trimIndent(),
                Ulid.generate(),
            )
            execUpdate(
                "INSERT INTO selfdev_assignees (assignee_id, display_name, role, created_by, created_at, updated_at) " +
                    "VALUES (?, 'a', 'OPERATOR', 'bootstrap', NOW(6), NOW(6))",
                assigneeId,
            )
            execUpdate(
                "INSERT INTO project_members (project_id, assignee_id, role, created_at) VALUES (?, ?, 'VIEWER', NOW(6))",
                projectId, assigneeId,
            )
            execUpdate(
                "INSERT INTO project_repos (project_id, repo_key, created_at) VALUES (?, 'owner/repo', NOW(6))",
                projectId,
            )
            execUpdate(
                "INSERT INTO project_budgets (project_id, monthly_limit_jpy, updated_at) VALUES (?, 5000, NOW(6))",
                projectId,
            )
        }
        assertNull(transaction(db.database) {
            execQuery("SELECT project_id FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) }.single()
        })
        // The owning row blocks the delete: RESTRICT, not SET NULL.
        transaction(db.database) {
            execUpdate("UPDATE selfdev_tasks SET project_id = ? WHERE task_id = ?", projectId, taskId)
        }
        assertFailsWith<Exception> {
            transaction(db.database) { execUpdate("DELETE FROM projects WHERE project_id = ?", projectId) }
        }
        assertEquals(projectId, transaction(db.database) {
            execQuery("SELECT project_id FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) }.single()
        })
    }

    /**
     * V52 (ADR 0022 PR-F). While a task or memory row has no project, [runMigrations] stops at V51 and does not fail: the app still starts and
     * the row is kept. Once no such row is left, the next run applies V52, and the column refuses NULL.
     */
    @Test
    fun `V52 waits while a task or memory row has no project, then applies once none is left`() =
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 51 }.toIntArray()) }.use { db ->
            val taskId = Ulid.generate()
            transaction(db.database) {
                execUpdate(
                    """
                    INSERT INTO selfdev_tasks
                        (task_id, created_by, idempotency_key, title, target_repo, state, dependencies, created_at, updated_at)
                    VALUES (?, 'operator', ?, 'title', 'owner/repo', 'TASK_SUBMITTED', '[]', NOW(6), NOW(6))
                    """.trimIndent(),
                    taskId, "idem-$taskId",
                )
                execUpdate(
                    "INSERT INTO selfdev_memory_records (record_id, kind, source_kind, trust_tier, status, count_value, created_at) " +
                        "VALUES (?, 'COST_FACT', 'SYSTEM', 'UNTRUSTED', 'ACTIVE', 1, NOW(6))",
                    Ulid.generate(),
                )
            }

            // Held: no failure, V52 not applied, the NULL rows are kept.
            runMigrations(db.dataSource)
            assertTrue("52" !in appliedVersions(db.dataSource))
            assertEquals(0, db.tableCount("tenant_budget_settings"))
            val store = newDbStore(db, java.time.Clock.systemUTC(), daily = "100")
            assertEquals("env", store.operatorStatus().dailyLimitSource)
            assertEquals(1, db.count("selfdev_tasks", "project_id IS NULL"))
            assertEquals(1, db.count("selfdev_memory_records", "project_id IS NULL"))

            // Assigned (the backfill does this in production): the next run applies V52.
            val projectId = Ulid.generate()
            transaction(db.database) {
                execUpdate("INSERT INTO projects (project_id, name, created_at, updated_at) VALUES (?, 'p', NOW(6), NOW(6))", projectId)
                execUpdate("UPDATE selfdev_tasks SET project_id = ? WHERE task_id = ?", projectId, taskId)
                execUpdate("UPDATE selfdev_memory_records SET project_id = ?", projectId)
            }
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            assertFailsWith<Exception> {
                transaction(db.database) { execUpdate("UPDATE selfdev_tasks SET project_id = NULL WHERE task_id = ?", taskId) }
            }
            assertEquals(projectId, transaction(db.database) {
                execQuery("SELECT project_id FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) }.single()
            })
        }

    /**
     * V57 (ADR 0023 追補 5). The rows written on V56 keep their values: an order row gets ORDER, a Task code's row gets TASK, and both are RULE
     * proposals. After V57 an assignee target and an AI proposal with a parameter are accepted, and an unknown kind or origin is refused.
     */
    @Test
    fun `V57 keeps the V56 proposals, sets the Task rows' kind, and takes an assignee target and an AI origin`() {
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 56 }.toIntArray()) }.use { db ->
            val projectId = Ulid.generate()
            val orderRow = Ulid.generate()
            val taskRow = Ulid.generate()
            transaction(db.database) {
                execUpdate("INSERT INTO projects (project_id, name, created_at, updated_at) VALUES (?, 'p', NOW(6), NOW(6))", projectId)
                // The V56 column list (an old Writer's INSERT).
                for ((id, code) in listOf(orderRow to "ORDER_START_CYCLE", taskRow to "TASK_REPLAN")) {
                    execUpdate(
                        "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, expected_version, state, active_key, proposed_at) " +
                            "VALUES (?, ?, ?, ?, 1, 'PROPOSED', 1, NOW(6))",
                        id, projectId, code, Ulid.generate(),
                    )
                }
            }
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            fun kindAndOrigin(id: String) = transaction(db.database) {
                execQuery("SELECT target_kind, origin FROM project_chat_actions WHERE action_id = ?", id) { it.getString(1) to it.getString(2) }.single()
            }
            assertEquals("ORDER" to "RULE", kindAndOrigin(orderRow))
            assertEquals("TASK" to "RULE", kindAndOrigin(taskRow))
            // An old Writer's INSERT still works after V57 (the new columns have defaults).
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, expected_version, state, active_key, proposed_at) " +
                        "VALUES (?, ?, 'ORDER_START_CYCLE', ?, 2, 'PROPOSED', 1, NOW(6))",
                    Ulid.generate(), projectId, Ulid.generate(),
                )
                execUpdate(
                    "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, target_kind, origin, param_code, " +
                        "expected_version, state, active_key, proposed_at) VALUES (?, ?, 'MEMBER_ADD', ?, 'ASSIGNEE', 'AI', 'VIEWER', 0, 'PROPOSED', 1, NOW(6))",
                    Ulid.generate(), projectId, "x".repeat(64),
                )
            }
            assertFailsWith<Exception> {
                transaction(db.database) {
                    execUpdate(
                        "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, target_kind, origin, state, active_key, proposed_at) " +
                            "VALUES (?, ?, 'MEMBER_ADD', ?, 'USER', 'AI', 'PROPOSED', 1, NOW(6))",
                        Ulid.generate(), projectId, Ulid.generate(),
                    )
                }
            }
            assertFailsWith<Exception> {
                transaction(db.database) {
                    execUpdate(
                        "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, origin, state, active_key, proposed_at) " +
                            "VALUES (?, ?, 'ORDER_STOP_REQUEST', ?, 'MODEL', 'PROPOSED', 1, NOW(6))",
                        Ulid.generate(), projectId, Ulid.generate(),
                    )
                }
            }
        }
    }

    /**
     * V75 (ADR 0033 stage 1). Every assignee becomes one worker with the same id and a kind derived from its role
     * (AI -> AI, anything else -> HUMAN); every owner key becomes a KEYCLOAK_SUB identity and every live token hash a
     * TOKEN identity. A revoked token leaves no identity. Old writers' INSERTs still work (new tables only).
     */
    @Test
    fun `V75 backfills one worker per assignee and identities for owner keys and live tokens`() {
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 74 }.toIntArray()) }.use { db ->
            val opId = Ulid.generate()
            val aiId = Ulid.generate()
            val viewerId = Ulid.generate()
            val liveHash = "b".repeat(64)
            val revokedHash = "c".repeat(64)
            transaction(db.database) {
                execUpdate(
                    "INSERT INTO selfdev_assignees (assignee_id, display_name, role, state, version, created_by, created_at, updated_at) " +
                        "VALUES (?, 'op', 'OPERATOR', 'ACTIVE', 0, 'bootstrap', NOW(6), NOW(6)), " +
                        "(?, 'ai', 'AI', 'ACTIVE', 0, 'bootstrap', NOW(6), NOW(6)), " +
                        "(?, 'view', 'VIEWER', 'DISABLED', 0, 'bootstrap', NOW(6), NOW(6))",
                    opId, aiId, viewerId,
                )
                execUpdate(
                    "INSERT INTO selfdev_assignee_members (owner_key, member_ref, assignee_id, created_at) VALUES " +
                        "(?, ?, ?, NOW(6)), (?, ?, ?, NOW(6))",
                    "owner-op", "d".repeat(16), opId, "owner-ai", "e".repeat(16), aiId,
                )
                execUpdate(
                    "INSERT INTO selfdev_assignee_tokens (token_id, assignee_id, token_hash, token_ref, created_by, created_at, expires_at, revoked_at) " +
                        "VALUES (?, ?, ?, ?, 'bootstrap', NOW(6), TIMESTAMPADD(YEAR, 1, NOW(6)), NULL), " +
                        "(?, ?, ?, ?, 'bootstrap', NOW(6), TIMESTAMPADD(YEAR, 1, NOW(6)), NOW(6))",
                    Ulid.generate(), aiId, liveHash, "f".repeat(16),
                    Ulid.generate(), aiId, revokedHash, "0".repeat(15) + "1",
                )
            }
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            fun worker(id: String) = transaction(db.database) {
                execQuery("SELECT kind, display_name, state FROM workers WHERE worker_id = ?", id) {
                    Triple(it.getString(1), it.getString(2), it.getString(3))
                }.single()
            }
            assertEquals(Triple("HUMAN", "op", "ACTIVE"), worker(opId))
            assertEquals(Triple("AI", "ai", "ACTIVE"), worker(aiId))
            assertEquals(Triple("HUMAN", "view", "DISABLED"), worker(viewerId))
            fun identities(id: String) = transaction(db.database) {
                execQuery("SELECT identity_kind, subject FROM worker_identities WHERE worker_id = ? ORDER BY identity_kind", id) {
                    it.getString(1) to it.getString(2)
                }
            }.toSet()
            assertEquals(setOf("KEYCLOAK_SUB" to "owner-op"), identities(opId))
            assertEquals(setOf("KEYCLOAK_SUB" to "owner-ai", "TOKEN" to liveHash), identities(aiId))
            assertEquals(emptySet(), identities(viewerId))
            // An unknown kind is refused.
            assertFailsWith<Exception> {
                transaction(db.database) {
                    execUpdate(
                        "INSERT INTO workers (worker_id, kind, display_name, state, created_at, updated_at) " +
                            "VALUES (?, 'ROBOT', 'r', 'ACTIVE', NOW(6), NOW(6))",
                        Ulid.generate(),
                    )
                }
            }
        }
    }

    /**
     * V76 (ADR 0033 stage 1). Every subject column is a nullable FK to workers: old rows keep NULL, an unknown worker
     * is refused, and an old Writer's INSERT (which does not name the new columns) still works after V76.
     */
    @Test
    fun `V76 adds nullable worker references, keeps history NULL, and enforces the foreign keys`() {
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 75 }.toIntArray()) }.use { db ->
            val projectId = Ulid.generate()
            val assigneeId = Ulid.generate()
            val orderId = Ulid.generate()
            val eventId = Ulid.generate()
            val requestId = Ulid.generate()
            val taskId = Ulid.generate()
            val actionId = Ulid.generate()
            val assignmentId = Ulid.generate()
            val auditId = Ulid.generate()
            transaction(db.database) {
                execUpdate("INSERT INTO projects (project_id, name, created_at, updated_at) VALUES (?, 'p', NOW(6), NOW(6))", projectId)
                // The V75 backfill already ran inside migrateOnly, so this assignee has no worker row yet: one is made by hand.
                execUpdate(
                    "INSERT INTO selfdev_assignees (assignee_id, display_name, role, state, version, created_by, created_at, updated_at) " +
                        "VALUES (?, 'op', 'OPERATOR', 'ACTIVE', 0, 'bootstrap', NOW(6), NOW(6))",
                    assigneeId,
                )
                execUpdate(
                    "INSERT INTO workers (worker_id, kind, display_name, state, version, created_at, updated_at) " +
                        "VALUES (?, 'HUMAN', 'op', 'ACTIVE', 0, NOW(6), NOW(6))",
                    assigneeId,
                )
                execUpdate(
                    "INSERT INTO selfdev_orders (order_id, parent_order_id, depth, root_slot, title, policy, target_repo, max_cycles, " +
                        "cycles_started, consecutive_failed_cycles, state, expires_at, created_by, version, created_at, updated_at, project_id) " +
                        "VALUES (?, NULL, 0, 1, 't', 'p', 'r', 1, 0, 0, 'PAUSED', NOW(6), 'op', 0, NOW(6), NOW(6), ?)",
                    orderId, projectId,
                )
                // Old Writers' INSERTs: the worker columns are not named.
                execUpdate(
                    "INSERT INTO selfdev_order_events (event_id, order_id, kind, actor_kind, occurred_at) VALUES (?, ?, 'CREATED', 'HUMAN', NOW(6))",
                    eventId, orderId,
                )
                execUpdate(
                    "INSERT INTO selfdev_order_stop_requests (request_id, order_id, requested_by, requester_kind, reason_code, order_version, " +
                        "digest, state, expires_at, created_at) VALUES (?, ?, 'op', 'HUMAN', 'OPERATOR_REQUEST', 1, ?, 'CANCELLED', NOW(6), NOW(6))",
                    requestId, orderId, "0".repeat(64),
                )
                execUpdate(
                    "INSERT INTO selfdev_tasks (task_id, created_by, idempotency_key, title, target_repo, state, dependencies, created_at, updated_at, project_id) " +
                        "VALUES (?, 'op', ?, 'title', 'r', 'TASK_SUBMITTED', '[]', NOW(6), NOW(6), ?)",
                    taskId, "idem-$taskId", projectId,
                )
                execUpdate(
                    "INSERT INTO project_chat_actions (action_id, project_id, action_code, target_id, expected_version, state, active_key, proposed_at) " +
                        "VALUES (?, ?, 'ORDER_START_CYCLE', ?, 1, 'PROPOSED', 1, NOW(6))",
                    actionId, projectId, Ulid.generate(),
                )
                execUpdate(
                    "INSERT INTO selfdev_order_assignments (assignment_id, order_id, assignee_id, assigned_by, assigned_at, active_slot) " +
                        "VALUES (?, ?, ?, ?, NOW(6), 1)",
                    assignmentId, orderId, assigneeId, "a".repeat(12),
                )
                execUpdate(
                    "INSERT INTO audit_events (event_id, seq, occurred_at, actor, action, result, hash) " +
                        "VALUES (?, 1, NOW(6), 'human:sub', 'RELEASE', 'OK', ?)",
                    auditId, "1".repeat(64),
                )
            }
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            // P4c (V83) drops the order tables, so their V76 worker columns are gone with them.
            // The surviving tables keep their V76 columns, and the history rows kept NULL.
            assertEquals(0, db.columnCount("selfdev_order_events", "worker_id"))
            assertEquals(0, db.columnCount("selfdev_order_stop_requests", "requester_worker_id"))
            assertEquals(0, db.columnCount("selfdev_order_stop_requests", "decider_worker_id"))
            assertEquals(1, db.columnCount("selfdev_tasks", "created_by_worker_id"))
            assertEquals(1, db.columnCount("selfdev_tasks", "approved_by_worker_id"))
            assertEquals(1, db.columnCount("audit_events", "worker_id"))
            assertEquals(0, db.columnCount("selfdev_order_assignments", "assigned_by_worker_id"))
            assertEquals(1, db.columnCount("project_chat_actions", "worker_id"))
            fun <T> one(sql: String, id: String, read: (java.sql.ResultSet) -> T): T = transaction(db.database) {
                execQuery(sql, id) { read(it) }.single()
            }
            assertNull(one("SELECT created_by_worker_id FROM selfdev_tasks WHERE task_id = ?", taskId) { it.getString(1) })
            assertNull(one("SELECT worker_id FROM audit_events WHERE event_id = ?", auditId) { it.getString(1) })
            assertNull(one("SELECT worker_id FROM project_chat_actions WHERE action_id = ?", actionId) { it.getString(1) })
            // An unknown worker is refused; the known one is accepted.
            assertFailsWith<Exception> {
                transaction(db.database) {
                    execUpdate("UPDATE selfdev_tasks SET created_by_worker_id = ? WHERE task_id = ?", Ulid.generate(), taskId)
                }
            }
            transaction(db.database) {
                execUpdate("UPDATE selfdev_tasks SET created_by_worker_id = ? WHERE task_id = ?", assigneeId, taskId)
                execUpdate("UPDATE audit_events SET worker_id = ? WHERE event_id = ?", assigneeId, auditId)
                execUpdate("UPDATE project_chat_actions SET worker_id = ? WHERE action_id = ?", assigneeId, actionId)
            }
        }
    }

    /**
     * V77 (ADR 0033 stage 3, slice 1). The holder columns are nullable FKs to workers: history rows keep NULL, an
     * unknown worker is refused, and an old Writer's INSERT (which does not name the new columns) still works. The two
     * system workers exist with the fixed ids the holder mapping uses.
     */
    @Test
    fun `V77 adds nullable holder references and seeds the system workers`() {
        TestDb { ds -> migrateOnly(ds, *MIGRATION_FILES.keys.filter { it <= 76 }.toIntArray()) }.use { db ->
            val runId = Ulid.generate()
            transaction(db.database) {
                execUpdate(
                    """
                    INSERT INTO development_runs
                        (run_id, task_id, state, completion_mode, attempt, plan_revision, lease_generation, cancel_requested, version, created_at, updated_at)
                    VALUES (?, 'task-holder', 'CREATED', 'RELEASE', 0, 0, 0, FALSE, 0, NOW(6), NOW(6))
                    """.trimIndent(),
                    runId,
                )
                execUpdate(
                    "INSERT INTO coding_attempts (attempt_id, run_id, attempt_no, state, base_sha, queued_expires_at, version, created_at, updated_at) " +
                        "VALUES (?, ?, 1, 'QUEUED', ?, TIMESTAMPADD(DAY, 1, NOW(6)), 0, NOW(6), NOW(6))",
                    Ulid.generate(), runId, "a".repeat(40),
                )
            }
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()
            assertEquals(EXPECTED_APPLIED_VERSIONS, appliedVersions(db.dataSource))
            assertEquals(1, db.columnCount("development_runs", "holder_worker_id"))
            assertEquals(1, db.columnCount("coding_attempts", "holder_worker_id"))
            fun holder(table: String, idColumn: String, id: String) = transaction(db.database) {
                execQuery("SELECT holder_worker_id FROM $table WHERE $idColumn = ?", id) { it.getString(1) }.single()
            }
            assertNull(holder("development_runs", "run_id", runId))
            // The system seeds exist with the fixed ids.
            fun worker(id: String) = transaction(db.database) {
                execQuery("SELECT kind, display_name, state FROM workers WHERE worker_id = ?", id) {
                    Triple(it.getString(1), it.getString(2), it.getString(3))
                }.single()
            }
            assertEquals(Triple("SYSTEM", "orchestrator", "ACTIVE"), worker("00000000000000000000000001"))
            assertEquals(Triple("SYSTEM", "selfdev-runner", "ACTIVE"), worker("00000000000000000000000002"))
            // An unknown worker is refused; a known one is accepted.
            assertFailsWith<Exception> {
                transaction(db.database) {
                    execUpdate("UPDATE development_runs SET holder_worker_id = ? WHERE run_id = ?", Ulid.generate(), runId)
                }
            }
            transaction(db.database) {
                execUpdate("UPDATE development_runs SET holder_worker_id = ? WHERE run_id = ?", "00000000000000000000000001", runId)
            }
            assertEquals("00000000000000000000000001", holder("development_runs", "run_id", runId))
            // An old Writer's INSERT still works after V77 (the new columns are not named).
            transaction(db.database) {
                execUpdate(
                    """
                    INSERT INTO development_runs
                        (run_id, task_id, state, completion_mode, attempt, plan_revision, lease_generation, cancel_requested, version, created_at, updated_at)
                    VALUES (?, 'task-holder-old', 'CREATED', 'RELEASE', 0, 0, 0, FALSE, 0, NOW(6), NOW(6))
                    """.trimIndent(),
                    Ulid.generate(),
                )
            }
        }
    }

    @Test
    fun `a late migration is applied out of order without skipping or repairing history`() {
        TestDb { ds -> migrateOnly(ds, 1, 2, 4) }.use { db ->
            assertEquals(listOf("1", "2", "4"), appliedVersions(db.dataSource))
            assertEquals(0, db.tableCount("approvals"))

            // Late migrations are allowed because V40 was added after V41–V43 had shipped to dev.
            runMigrations(db.dataSource)
            classpathFlyway(db.dataSource).validate()

            val states = classpathFlyway(db.dataSource).info().all().associate { it.version?.version to it.state }
            assertEquals(MigrationState.SUCCESS, states["4"])
            assertEquals(MigrationState.OUT_OF_ORDER, states["3"])
            // V3 was applied out of order; existing history was neither repaired nor skipped.
            assertTrue(appliedVersions(db.dataSource).containsAll(listOf("1", "2", "3", "4")))
            assertEquals(1, db.tableCount("approvals"))
        }
    }

    @Test
    fun `a pre-V4 writer row cannot advance without verified evidence`() = TestDb().use { db ->
        val run = db.runs.create("task-old-writer", "test", RunCompletionMode.RELEASE)
        val lease = assertNotNull(db.leases.acquire(run.runId, "old-writer", TTL))
        // Written by a binary that does not know the V4 columns: tenant_id / provider_contract_version stay NULL.
        val inFlight = db.insertPreV4Row(run.runId.value, key = "old-inflight", status = "IN_FLIGHT", version = 1)
        val unknown = db.insertPreV4Row(run.runId.value, key = "old-unknown", status = "UNKNOWN", version = 2)
        val ref = VerifiedEvidenceRef("ev-not-verified-by-authority")

        val notSent = assertFailsWith<InvalidTransitionException> { runBlocking { db.journal.markNotSent(lease, inFlight, 1, ref) } }
        assertTrue(notSent.message!!.contains("no tenant binding"))
        assertFailsWith<InvalidTransitionException> { runBlocking { db.journal.markRejected(lease, inFlight, 1, ref) } }
        assertFailsWith<InvalidTransitionException> { db.journal.transition(lease, inFlight, 1, OperationStatus.RETRYABLE) }
        assertFailsWith<InvalidTransitionException> {
            runBlocking { db.journal.reconcile(lease, unknown, 2, OperationStatus.CONFIRMED, ref, externalRef = "ext-1") }
        }
        assertFailsWith<InvalidTransitionException> {
            runBlocking { db.journal.reconcile(lease, unknown, 2, OperationStatus.RETRYABLE, ref) }
        }

        // A new writer must not adopt the legacy row through the idempotency key either.
        assertFailsWith<OperationBindingMismatchException> {
            db.journal.prepare(
                lease,
                PrepareOperation(
                    opType = "EXKES_CREATE_WORKSPACE", idempotencyKey = "old-inflight", externalSystem = "EXKES",
                    stableRef = "kivra-run-legacy", requestHash = HASH, tenantId = "tenant-1",
                    providerContractVersion = "2026-01",
                ),
            )
        }

        // Every refused call left the rows exactly as the old writer wrote them.
        val a = db.journal.get(inFlight)!!
        assertEquals(OperationStatus.IN_FLIGHT, a.status)
        assertEquals(1L, a.version)
        val b = db.journal.get(unknown)!!
        assertEquals(OperationStatus.UNKNOWN, b.status)
        assertEquals(2L, b.version)
        assertNull(b.evidenceRef)
    }

    /** Columns that exist before V4, so it can be read on a V1/V2 database too. */
    private data class Snapshot(val status: String, val version: Long, val requestHash: String)

    private fun TestDb.snapshot(opId: String): Snapshot = transaction(database) {
        execQuery(
            "SELECT status, version, request_hash FROM external_operations WHERE op_id = ?",
            opId,
        ) { rs -> Snapshot(rs.getString(1), rs.getLong(2), rs.getString(3)) }.single()
    }

    /** The V4 binding columns as stored: (tenant_id, provider_contract_version). Only valid after V4. */
    private fun TestDb.bindings(opId: String): Pair<String?, String?> = transaction(database) {
        execQuery(
            "SELECT tenant_id, provider_contract_version FROM external_operations WHERE op_id = ?",
            opId,
        ) { rs -> rs.getString(1) to rs.getString(2) }.single()
    }

    /**
     * Inserts a development run with the V1 / V2 columns only. The Exposed table maps later columns (V7), so the repository
     * cannot be used on a partial history.
     */
    private fun TestDb.insertLegacyRun(taskId: String): String {
        val runId = Ulid.generate()
        transaction(database) {
            execUpdate(
                """
                INSERT INTO development_runs
                    (run_id, task_id, state, completion_mode, attempt, plan_revision, lease_generation, cancel_requested, version, created_at, updated_at)
                VALUES (?, ?, 'CREATED', 'RELEASE', 0, 0, 0, FALSE, 0, NOW(6), NOW(6))
                """.trimIndent(),
                runId, taskId,
            )
        }
        return runId
    }

    /** Inserts a row shaped like the V2 schema: the columns V4 adds are not named, so they stay NULL. */
    private fun TestDb.insertPreV4Row(runId: String, key: String, status: String, version: Long): String {
        val opId = Ulid.generate()
        transaction(database) {
            execUpdate(
                """
                INSERT INTO external_operations
                    (op_id, run_id, op_type, idempotency_key, external_system, stable_ref, request_hash, status,
                     attempt, max_attempts, lease_generation, version, created_at, updated_at)
                VALUES (?, ?, 'EXKES_CREATE_WORKSPACE', ?, 'EXKES', 'kivra-run-legacy', ?, ?, 1, 3, 1, ?, NOW(6), NOW(6))
                """.trimIndent(),
                opId, runId, key, HASH, status, version,
            )
        }
        return opId
    }

    private fun TestDb.tableCount(table: String): Int = transaction(database) {
        execQuery(
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ${TestDb.schemaSql} AND LOWER(TABLE_NAME) = ?",
            table,
        ) { it.getInt(1) }.single()
    }

    private fun TestDb.columnCount(table: String, column: String): Int = transaction(database) {
        execQuery(
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = ${TestDb.schemaSql} " +
                "AND LOWER(TABLE_NAME) = ? AND LOWER(COLUMN_NAME) = ?",
            table, column,
        ) { it.getInt(1) }.single()
    }
}

internal fun classpathFlyway(dataSource: DataSource): Flyway =
    Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").validateMigrationNaming(true).load()

internal fun appliedVersions(dataSource: DataSource): List<String> =
    classpathFlyway(dataSource).info().applied().map { it.version.version }

/**
 * The schema before the ADR 0022 PR-F contract (V1 to V51). Tests that need rows with no project (the legacy rows that the backfill
 * assigns) build the schema with this, because from V52 the column refuses NULL. Use with `TestDb(::migrateBeforeContract)`.
 */
internal fun migrateBeforeContract(dataSource: DataSource) =
    migrateOnly(dataSource, *MIGRATION_FILES.keys.filter { it <= 51 }.toIntArray())

/** Applies only the given versions, in order, from copies of the real migration files. */
internal fun migrateOnly(dataSource: DataSource, vararg versions: Int) {
    val dir = Files.createTempDirectory("kivra-migration-chain")
    try {
        for (v in versions) {
            val name = requireNotNull(MIGRATION_FILES[v]) { "no migration for V$v" }
            val src = requireNotNull(TestDb::class.java.classLoader.getResourceAsStream("db/migration/$name")) { name }
            src.use { Files.copy(it, dir.resolve(name)) }
        }
        Flyway.configure().dataSource(dataSource).locations("filesystem:${dir.toAbsolutePath()}")
            .validateMigrationNaming(true).load().migrate()
    } finally {
        dir.toFile().deleteRecursively()
    }
}
