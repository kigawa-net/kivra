package net.kigawa.kivra.db

import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * P4c c4 (V74): selfdev_orders → hierarchy mirror Orders.
 * Applies the migration file's statements onto sample current orders and
 * checks the P4b mapping (statuses, parent linkage, project Activities,
 * STOP_REQUESTED modification). Re-running changes nothing.
 */
class HierarchyP4cMirrorTest {
    private val clock: Clock = Clock.systemUTC()

    private fun runSql(db: TestDb, sql: String) {
        // Strip the file's own `--` comment lines first: they may contain ';'.
        val code = sql.lines().filter { !it.trimStart().startsWith("--") }.joinToString("\n")
        db.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                code.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { chunk -> st.execute(chunk) }
            }
        }
    }

    private fun applyV74(db: TestDb) {
        val sql = javaClass.getResource("/db/migration/V74__hierarchy_p4c_mirror.sql")!!.readText()
        runSql(db, sql)
    }

    private fun count(db: TestDb, sql: String): Int {
        db.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs -> rs.next(); return rs.getInt(1) }
            }
        }
    }

    private fun cell(db: TestDb, sql: String): String? {
        db.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs -> return if (rs.next()) rs.getString(1) else null }
            }
        }
    }

    private fun insertOrder(
        db: TestDb,
        id: String,
        parent: String?,
        depth: Int,
        rootSlot: Int?,
        state: String,
        projectId: String?,
    ) {
        db.dataSource.connection.use { conn ->
            conn.prepareStatement(
                "INSERT INTO selfdev_orders (order_id, parent_order_id, depth, root_slot, title, policy, target_repo, " +
                    "max_cycles, state, expires_at, created_by, created_at, updated_at, project_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, '2030-01-01 00:00:00', 'tester', " +
                    "'2026-12-01 00:00:00.000000', '2026-12-01 00:00:00.000000', ?)",
            ).use { ps ->
                ps.setString(1, id)
                ps.setString(2, parent)
                ps.setInt(3, depth)
                if (rootSlot == null) ps.setNull(4, java.sql.Types.TINYINT) else ps.setInt(4, rootSlot)
                ps.setString(5, "title $id")
                ps.setString(6, "policy $id")
                ps.setString(7, "kigawa-net/kivra")
                ps.setString(8, state)
                ps.setString(9, projectId)
                ps.executeUpdate()
            }
        }
    }

    @Test
    fun `v74 mirrors orders with the p4b mapping and is re-runnable`() =
        TestDb({ ds -> migrateOnly(ds, *((1..21) + (23..29) + (31..74)).toList().toIntArray()) }).use { db ->
            val project = ProjectRepository(db.database, clock).create("P1", null).projectId
        val r1 = "01P4C00000000000000000001"
        val r2 = "01P4C00000000000000000002"
        val r3 = "01P4C00000000000000000003"
        val c1 = "01P4C00000000000000000004"
        insertOrder(db, r1, null, 0, 1, "ACTIVE", null)
        insertOrder(db, c1, r1, 1, null, "STOP_REQUESTED", null)
        insertOrder(db, r2, null, 0, null, "STOPPED", null)
        insertOrder(db, r3, null, 0, null, "PAUSED", project)

        applyV74(db)

        assertEquals("IN_PROGRESS", cell(db, "SELECT status FROM hierarchy_orders WHERE id = 'p4c-mirror-$r1'"))
        assertEquals("IN_PROGRESS", cell(db, "SELECT status FROM hierarchy_orders WHERE id = 'p4c-mirror-$c1'"))
        assertEquals("CANCELLED", cell(db, "SELECT status FROM hierarchy_orders WHERE id = 'p4c-mirror-$r2'"))
        assertEquals("IN_PROGRESS", cell(db, "SELECT status FROM hierarchy_orders WHERE id = 'p4c-mirror-$r3'"))
        // Child joins the parent mirror's Activity; project order sits under its project Activity.
        assertEquals(
            cell(db, "SELECT activity_id FROM hierarchy_orders WHERE id = 'p4c-mirror-$r1'"),
            cell(db, "SELECT activity_id FROM hierarchy_orders WHERE id = 'p4c-mirror-$c1'"),
        )
        assertEquals(
            cell(db, "SELECT id FROM hierarchy_activities WHERE project_id = '$project'"),
            cell(db, "SELECT activity_id FROM hierarchy_orders WHERE id = 'p4c-mirror-$r3'"),
        )
        assertEquals(
            "p4c-mirror-$r1",
            cell(db, "SELECT parent_id FROM hierarchy_orders WHERE id = 'p4c-mirror-$c1'"),
        )
        // STOP_REQUESTED arrives with a REQUESTED modification approved by the parent mirror.
        assertEquals(
            "REQUESTED",
            cell(db, "SELECT status FROM hierarchy_modification_requests WHERE id = 'p4c-stopmod-$c1'"),
        )
        assertEquals(
            "ORDER|p4c-mirror-$r1",
            cell(
                db,
                "SELECT CONCAT(approver_kind, '|', approver_id) FROM hierarchy_modification_requests WHERE id = 'p4c-stopmod-$c1'",
            ),
        )
        assertEquals(
            "CANCELLED",
            cell(db, "SELECT new_value FROM hierarchy_modification_requests WHERE id = 'p4c-stopmod-$c1'"),
        )
        assertEquals(0, count(db, "SELECT COUNT(*) FROM hierarchy_modification_requests WHERE id LIKE 'p4c-stopmod-$r1'"))

        val mirrors = count(db, "SELECT COUNT(*) FROM hierarchy_orders WHERE id LIKE 'p4c-mirror-%'")
        val mods = count(db, "SELECT COUNT(*) FROM hierarchy_modification_requests WHERE id LIKE 'p4c-stopmod-%'")
        applyV74(db)
        assertEquals(mirrors, count(db, "SELECT COUNT(*) FROM hierarchy_orders WHERE id LIKE 'p4c-mirror-%'"))
        assertEquals(mods, count(db, "SELECT COUNT(*) FROM hierarchy_modification_requests WHERE id LIKE 'p4c-stopmod-%'"))
        assertTrue(mirrors == 4 && mods == 1)
    }
}
