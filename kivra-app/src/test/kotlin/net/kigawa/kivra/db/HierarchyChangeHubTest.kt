package net.kigawa.kivra.db

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import java.time.Instant
import net.kigawa.kivra.core.plan.Plan
import net.kigawa.kivra.core.plan.PlanId
import net.kigawa.kivra.core.plan.PlanStatus
import net.kigawa.kivra.core.plan.PlanType
import net.kigawa.kivra.hierarchy.HierarchyChangeHub

class HierarchyChangeHubTest {
    private fun activity(id: String) = Activity(
        id = ActivityId(id),
        parentId = null,
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = net.kigawa.kivra.core.hierarchy.OperationDefinition(kind = "noop"),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    @Test
    fun `hierarchy store writes publish a change event`() = runBlocking {
        TestDb().use { db ->
            val store = DbActivityStore(db.database, db.clock)
            val received = CompletableDeferred<Long>()
            val job = launch {
                received.complete(HierarchyChangeHub.events.first())
            }
            // 購読が始まるのを待ってから書く。
            kotlinx.coroutines.yield()
            store.put(activity("hub-a"))
            val seq = withTimeout(2_000) { received.await() }
            job.cancel()
            assertTrue(seq > 0)
            // 読み取りだけではイベントを出さない。
            val readOnly = CompletableDeferred<Long>()
            val readJob = launch { readOnly.complete(HierarchyChangeHub.events.first()) }
            kotlinx.coroutines.yield()
            store.get(ActivityId("hub-a"))
            readJob.cancel()
            assertTrue(!readOnly.isCompleted)
        }
    }

    @Test
    fun `plan store writes publish a change event`() = runBlocking {
        TestDb().use { db ->
            DbActivityStore(db.database, db.clock).put(activity("plan-hub"))
            val received = CompletableDeferred<Long>()
            val job = launch { received.complete(HierarchyChangeHub.events.first()) }
            kotlinx.coroutines.yield()
            val now = Instant.now()
            DbPlanStore(db.database).put(
                Plan(
                    id = PlanId("plan-hub-1"),
                    createdBy = ActivityId("plan-hub"),
                    type = PlanType.CREATE,
                    targetProjectId = null,
                    baseProjectRevisionId = null,
                    activeRevisionId = null,
                    name = "Plan Hub",
                    description = "",
                    status = PlanStatus.CREATED,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val seq = withTimeout(2_000) { received.await() }
            job.cancel()
            assertTrue(seq > 0)
        }
    }
}
