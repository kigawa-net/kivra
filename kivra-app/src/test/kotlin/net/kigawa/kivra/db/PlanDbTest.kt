package net.kigawa.kivra.db

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import net.kigawa.kivra.core.hierarchy.Activity
import net.kigawa.kivra.core.hierarchy.ActivityId
import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityType
import net.kigawa.kivra.core.hierarchy.DomainBindPerm
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Money
import net.kigawa.kivra.core.hierarchy.OperationDefinition
import net.kigawa.kivra.core.hierarchy.ScopedBindPerm
import net.kigawa.kivra.core.plan.Milestone
import net.kigawa.kivra.core.plan.ParticipantPlan
import net.kigawa.kivra.core.hierarchy.CostTotal
import net.kigawa.kivra.core.plan.PlanApplyResult
import net.kigawa.kivra.core.plan.PlanCostResult
import net.kigawa.kivra.core.plan.PlanCreationResult
import net.kigawa.kivra.core.plan.PlanManager
import net.kigawa.kivra.core.plan.PlanRevisionResult
import net.kigawa.kivra.core.plan.PlanStatus
import net.kigawa.kivra.core.plan.PlanType
import net.kigawa.kivra.core.plan.PlannerStatus
import net.kigawa.kivra.core.plan.ProjectDefinition
import net.kigawa.kivra.core.plan.ProjectId
import net.kigawa.kivra.core.plan.ProjectRevision
import net.kigawa.kivra.core.plan.ProjectRevisionId
import net.kigawa.kivra.core.plan.ProjectStatus
import net.kigawa.kivra.core.plan.Requirement
import net.kigawa.kivra.core.plan.Risk

class PlanDbTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC)
    private fun ulid(suffix: Char): String = "01J" + "0".repeat(22) + suffix
    private val projectIds = ArrayDeque(listOf(ulid('A'), ulid('B')))
    private val judgementSeq = java.util.concurrent.atomic.AtomicLong()

    private fun manager(db: TestDb) = PlanManager(
        plans = DbPlanStore(db.database),
        planners = DbPlannerStore(db.database),
        invitations = DbPlanInvitationStore(db.database),
        revisions = DbPlanRevisionStore(db.database),
        projects = DbProjectStore(db.database),
        clock = clock,
        newProjectId = { projectIds.removeFirst() },
        messages = DbPlanMessageStore(db.database),
        audit = DbPlanAuditStore(db.database),
        costs = DbPlanCostStore(db.database),
        memories = DbPlannerMemoryStore(db.database),
        judgements = DbPlanJudgementStore(db.database),
        // 固定クロックでは createdAt が同値になるため、判断の順序は ID で確定させる (最新の行 = 現在の判断)。
        newJudgementId = { "judge-%04d".format(judgementSeq.incrementAndGet()) },
    )

    private fun activity(id: String): Activity = Activity(
        id = ActivityId(id),
        parentId = null,
        type = ActivityType.AI,
        name = id,
        description = "desc $id",
        operation = OperationDefinition(kind = "noop"),
        domainBindPerms = setOf(DomainBindPerm(emptySet())),
        scopedBindPerms = setOf(ScopedBindPerm(emptySet())),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )

    private fun definition(name: String = "SSO Platform", parent: ProjectId? = null) = ProjectDefinition(
        name = name,
        description = "統合認証基盤",
        parentProjectId = parent,
        requirements = listOf(Requirement("OIDC", "認証")),
        architecture = "OIDC + RBAC",
        scope = "全社",
        strategy = "段階移行",
        participants = listOf(ParticipantPlan(ActivityId("act-backend"), "backend")),
        budget = Money(4_000_000_000, "JPY"),
        milestones = listOf(Milestone("M1", "2027-03-31")),
        completionCriteria = listOf("全サービスが SSO でログインできる"),
        risks = listOf(Risk("移行遅延", "段階移行")),
    )

    @Test
    fun `plan stores round trip through the V84 tables`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        val created = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", "OIDC 基盤"),
        ).plan
        assertEquals(PlanStatus.CREATED, plans.get(created.id)?.status)

        assertIs<net.kigawa.kivra.core.plan.PlanInvitationResult.Created>(
            plans.invite(created.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator"))),
        )
        val invitation = assertNotNull(plans.invitationsOf(created.id).singleOrNull())
        assertEquals(EntityRef.Activity(ActivityId("act-creator")), invitation.invitedBy)
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.acceptInvitation(invitation.id, "backend"))
        val planner = assertNotNull(plans.plannersOf(created.id).singleOrNull())
        assertEquals(PlannerStatus.ACTIVE, planner.status)
        assertEquals(PlanStatus.PLANNING, plans.get(created.id)?.status)

        val revision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(created.id, planner.id, definition(), "初版の合意"),
        ).revision
        val loaded = assertNotNull(DbPlanRevisionStore(db.database).get(revision.id))
        assertEquals(definition(), loaded.definition)
        assertEquals("初版の合意", loaded.rationale)
        assertEquals(planner.id, loaded.createdBy)
        assertEquals(revision.id, plans.get(created.id)?.activeRevisionId)
    }

    @Test
    fun `discussion messages round trip through V85`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        val created = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        plans.invite(created.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        plans.acceptInvitation(plans.invitationsOf(created.id).single().id)
        val planner = plans.plannersOf(created.id).single()

        val shared = assertIs<net.kigawa.kivra.core.plan.PlanMessageResult.Created>(
            plans.sendMessage(created.id, planner.id, "OIDC を中心にしたい"),
        ).message
        val direct = assertIs<net.kigawa.kivra.core.plan.PlanMessageResult.Created>(
            plans.sendMessage(created.id, planner.id, "親は Security が良い", planner.id),
        ).message

        val loaded = DbPlanMessageStore(db.database).ofPlan(created.id)
        // 履歴保持 (§7.2)。順序は (createdAt, id) 昇順 (docs/design/22)。同じ時刻は id で決まる。
        assertEquals(
            listOf(shared.id.value, direct.id.value).sorted(),
            loaded.map { it.id.value }.sorted(),
        )
        assertEquals(
            mapOf(shared.id.value to "OIDC を中心にしたい", direct.id.value to "親は Security が良い"),
            loaded.associate { it.id.value to it.content },
        )
        val sharedRow = loaded.first { it.id == shared.id }
        val directRow = loaded.first { it.id == direct.id }
        assertEquals(null, sharedRow.recipientPlannerId)
        assertEquals(planner.id, directRow.recipientPlannerId)
        assertTrue(sharedRow.createdAt <= directRow.createdAt)
    }

    @Test
    fun `apply creates a project row and replan appends a revision`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))
        activities.put(activity("act-security"))

        val plans = manager(db)
        val create = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        plans.invite(create.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        val invitation = plans.invitationsOf(create.id).single()
        plans.acceptInvitation(invitation.id)
        val planner = plans.plannersOf(create.id).single()
        val revision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(create.id, planner.id, definition(), "初版"),
        ).revision
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.openReview(create.id))
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.finalize(create.id, revision.id))

        val applied = assertIs<PlanApplyResult.Applied>(plans.apply(create.id))
        assertTrue(applied.created)
        val row = assertNotNull(ProjectRepository(db.database, db.clock).get(applied.project.id.value))
        assertEquals("SSO Platform", row.name)
        assertEquals("統合認証基盤", row.description)
        assertEquals(ProjectStatus.CREATED, applied.project.status)
        assertNull(applied.project.parentId)
        assertEquals(1L, applied.revision.revision)
        // 既存 Project API も同じ行を読む (docs/design/30-existing-project-api.md)。
        assertEquals("CREATED", row.status)
        assertEquals(applied.revision.id.value, row.currentRevisionId)
        assertNull(row.parentId)
        assertNull(row.parentActivityId)

        // 同じ確定 Plan の再適用では Project を作り直さない (§19 Idempotency)。
        val again = assertIs<PlanApplyResult.Applied>(plans.apply(create.id))
        assertFalse(again.created)
        assertEquals(applied.project.id, again.project.id)
        assertTrue(DbProjectStore(db.database).revisionsOf(applied.project.id).size == 1)

        // REPLAN: 同じ Project の Revision 2 を作り、名前と親を更新する。
        val replan = assertIs<PlanCreationResult.Created>(
            plans.createPlan(
                ActivityId("act-creator"), PlanType.REPLAN, "SSO Platform 改訂", "",
                targetProjectId = applied.project.id,
                baseProjectRevisionId = applied.revision.id,
            ),
        ).plan
        plans.invite(replan.id, ActivityId("act-security"), EntityRef.Activity(ActivityId("act-creator")))
        val replanInvitation = plans.invitationsOf(replan.id).single()
        plans.acceptInvitation(replanInvitation.id)
        val replanPlanner = plans.plannersOf(replan.id).single()
        val replanRevision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(replan.id, replanPlanner.id, definition("SSO Platform v2"), "機能拡張"),
        ).revision
        plans.openReview(replan.id)
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.finalize(replan.id, replanRevision.id))
        val replanned = assertIs<PlanApplyResult.Applied>(plans.apply(replan.id))
        assertFalse(replanned.created)
        assertEquals(applied.project.id, replanned.project.id)
        assertEquals(2L, replanned.revision.revision)
        assertEquals(applied.revision.id, replanned.revision.previousRevisionId)
        assertEquals("SSO Platform v2", ProjectRepository(db.database, db.clock).get(applied.project.id.value)?.name)
        assertEquals(PlanStatus.APPLIED, plans.get(replan.id)?.status)
        assertEquals(
            listOf(1L, 2L),
            DbProjectStore(db.database).revisionsOf(applied.project.id).map { it.revision },
        )
    }

    @Test
    fun `audit events round trip through V88`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        val create = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", "OIDC 基盤"),
        ).plan
        plans.invite(create.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        val invitation = plans.invitationsOf(create.id).single()
        plans.acceptInvitation(invitation.id)
        val planner = plans.plannersOf(create.id).single()
        val revision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(create.id, planner.id, definition(), "初版の合意"),
        ).revision
        plans.openReview(create.id)
        plans.finalize(create.id, revision.id, actorActivityId = "act-operator")
        val applied = assertIs<PlanApplyResult.Applied>(plans.apply(create.id, actorActivityId = "act-operator"))
        plans.changeProjectStatus(applied.project.id, ProjectStatus.ACTIVE, reason = "開始", actorActivityId = "act-operator")

        val store = DbPlanAuditStore(db.database)
        val byPlan = store.ofPlan(create.id)
        assertEquals(
            // 同じ時刻 (固定クロック) のイベントは id 順なので、操作の集合で比べる。
            setOf(
                "PLAN_CREATED", "REVISION_PROPOSED", "REVIEW_OPENED", "PLAN_FINALIZED",
                "PROJECT_CREATED",
            ),
            byPlan.map { it.action.name }.toSet(),
        )
        val appliedEvent = byPlan.first { it.action.name == "PROJECT_CREATED" }
        assertEquals("初版の合意", appliedEvent.reason)
        assertEquals("project revision 1", appliedEvent.detail)
        assertEquals(applied.project.id, appliedEvent.projectId)
        assertEquals("act-operator", appliedEvent.actorActivityId)
        assertEquals(clock.instant(), appliedEvent.occurredAt)

        val byProject = store.ofProject(applied.project.id)
        assertEquals(
            setOf("PROJECT_CREATED", "PROJECT_STATUS_CHANGED"),
            byProject.map { it.action.name }.toSet(),
        )
        // Project の状態変更は Plan を持たない。
        val statusEvent = byProject.first { it.action.name == "PROJECT_STATUS_CHANGED" }
        assertNull(statusEvent.planId)
        assertEquals("CREATED→ACTIVE", statusEvent.detail)
        assertEquals("開始", statusEvent.reason)
    }

    @Test
    fun `planner costs round trip through V89`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        val create = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        plans.invite(create.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        plans.acceptInvitation(plans.invitationsOf(create.id).single().id)
        val planner = plans.plannersOf(create.id).single()

        val recorded = assertIs<PlanCostResult.Created>(
            plans.recordPlannerCost(create.id, planner.id, Money(600, "JPY"), note = "設計の LLM 呼び出し"),
        ).cost
        val store = DbPlanCostStore(db.database)
        val loaded = store.ofPlan(create.id)
        assertEquals(listOf(recorded), loaded)
        assertEquals("設計の LLM 呼び出し", loaded.single().note)
        assertEquals(ActivityId("act-backend"), loaded.single().activityId)
        assertEquals(listOf(CostTotal("JPY", 600, 1)), plans.costTotals(create.id))
        assertEquals(mapOf(planner.id to listOf(CostTotal("JPY", 600, 1))), plans.costTotalsByPlanner(create.id))
    }

    @Test
    fun `planner memories round trip through V90`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        val create = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        plans.invite(create.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        plans.acceptInvitation(plans.invitationsOf(create.id).single().id)
        val planner = plans.plannersOf(create.id).single()

        val first = assertIs<net.kigawa.kivra.core.plan.PlanMemoryResult.Created>(
            plans.addMemory(create.id, planner.id, "論点: SSO の対象範囲"),
        ).memory
        val second = assertIs<net.kigawa.kivra.core.plan.PlanMemoryResult.Created>(
            plans.addMemory(create.id, planner.id, "次: コスト試算"),
        ).memory
        val store = DbPlannerMemoryStore(db.database)
        val loaded = store.ofPlanner(create.id, planner.id)
        // 固定クロックなので (createdAt, id) 昇順は id 順になる。内容の集合で確かめる。
        assertEquals(setOf("論点: SSO の対象範囲", "次: コスト試算"), loaded.map { it.content }.toSet())
        assertTrue(loaded.any { it.id == first.id } && loaded.any { it.id == second.id })
        assertEquals(loaded.map { it.id }.toSet(), store.ofPlan(create.id).map { it.id }.toSet())
        // コンテキストにも作業メモが入る。
        assertEquals(2, plans.contextOf(create.id, planner.id)?.memories?.size)
    }

    @Test
    fun `judgements round trip through V91`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))
        activities.put(activity("act-security"))

        val plans = manager(db)
        val create = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "SSO Platform", ""),
        ).plan
        plans.invite(create.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        plans.invite(create.id, ActivityId("act-security"), EntityRef.Activity(ActivityId("act-creator")))
        plans.acceptInvitation(plans.invitationsOf(create.id).first().id)
        plans.acceptInvitation(plans.invitationsOf(create.id).last().id)
        val planner = plans.plannersOf(create.id).first { it.activityId.value == "act-backend" }
        val other = plans.plannersOf(create.id).first { it.activityId.value == "act-security" }
        val revision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(create.id, planner.id, definition(), "初版"),
        ).revision
        val approve = assertIs<net.kigawa.kivra.core.plan.PlanJudgementResult.Created>(
            plans.judge(create.id, revision.id, planner.id, net.kigawa.kivra.core.plan.JudgementVerdict.APPROVE, "妥当"),
        ).judgement
        assertIs<net.kigawa.kivra.core.plan.PlanJudgementResult.Created>(
            plans.judge(create.id, revision.id, other.id, net.kigawa.kivra.core.plan.JudgementVerdict.REJECT),
        )
        // 判断の変更は新しい行で残る。
        assertIs<net.kigawa.kivra.core.plan.PlanJudgementResult.Created>(
            plans.judge(create.id, revision.id, other.id, net.kigawa.kivra.core.plan.JudgementVerdict.APPROVE),
        )

        val store = DbPlanJudgementStore(db.database)
        val loaded = store.ofRevision(create.id, revision.id)
        assertEquals(3, loaded.size)
        assertEquals(setOf(loaded.map { it.id }), setOf(store.ofPlan(create.id).map { it.id }))
        assertEquals("妥当", loaded.first { it.id == approve.id }.comment)
        val summary = plans.judgementSummary(create.id, revision.id)
        assertEquals(setOf(planner.id, other.id), summary.approved.toSet())
        assertEquals(emptyList(), summary.rejected)
        assertEquals(emptyList(), summary.pending)
    }

    @Test
    fun `agreement rule round trips through V93`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))

        val plans = manager(db)
        // 既定は RECORD_ONLY、指定すると保存される。
        val default = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "P1", ""),
        ).plan
        val unanimous = assertIs<PlanCreationResult.Created>(
            plans.createPlan(
                ActivityId("act-creator"), PlanType.CREATE, "P2", "",
                agreementRule = net.kigawa.kivra.core.plan.PlanAgreementRule.UNANIMOUS,
            ),
        ).plan
        val store = DbPlanStore(db.database)
        assertEquals(net.kigawa.kivra.core.plan.PlanAgreementRule.RECORD_ONLY, store.get(default.id)?.agreementRule)
        assertEquals(net.kigawa.kivra.core.plan.PlanAgreementRule.UNANIMOUS, store.get(unanimous.id)?.agreementRule)
        // 更新 (put の update 経路) でもルールは変わらない。
        plans.invite(unanimous.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        assertEquals(net.kigawa.kivra.core.plan.PlanAgreementRule.UNANIMOUS, store.get(unanimous.id)?.agreementRule)
    }

    @Test
    fun `a project row without a revision gets revision 1 from a replan without a base`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        activities.put(activity("act-backend"))
        // Plan を経ずに作られた既存の行 (V38 の INSERT。V84 の列は既定値: Revision なし・ACTIVE)。
        val legacy = ProjectRepository(db.database, db.clock).create("Legacy", "既存")

        val plans = manager(db)
        val replan = assertIs<PlanCreationResult.Created>(
            plans.createPlan(
                ActivityId("act-creator"), PlanType.REPLAN, "再計画", "",
                targetProjectId = ProjectId(legacy.projectId),
            ),
        ).plan
        plans.invite(replan.id, ActivityId("act-backend"), EntityRef.Activity(ActivityId("act-creator")))
        plans.acceptInvitation(plans.invitationsOf(replan.id).single().id)
        val planner = plans.plannersOf(replan.id).single()
        val revision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(replan.id, planner.id, definition("Legacy 改訂"), "初回の再計画"),
        ).revision
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.openReview(replan.id))
        assertEquals(net.kigawa.kivra.core.hierarchy.Decision.Allowed, plans.finalize(replan.id, revision.id))
        val applied = assertIs<PlanApplyResult.Applied>(plans.apply(replan.id))

        // 行は更新される (新規作成ではない)。ID・状態・作成時刻はそのまま。
        assertFalse(applied.created)
        assertEquals(ProjectId(legacy.projectId), applied.project.id)
        assertEquals(1L, applied.revision.revision)
        assertNull(applied.revision.previousRevisionId)
        val store = DbProjectStore(db.database)
        val after = assertNotNull(store.get(ProjectId(legacy.projectId)))
        assertEquals(ProjectStatus.ACTIVE, after.status)
        assertEquals(applied.revision.id, after.currentRevisionId)
        assertNull(after.parentId)
        val rows = store.revisionsOf(ProjectId(legacy.projectId))
        assertEquals(listOf(1L), rows.map { it.revision })
        assertNull(rows.single().previousRevisionId)
        assertEquals("Legacy 改訂", rows.single().definition.name)
        // 従来画面向けの name / description は Definition から写す。
        val renamed = assertNotNull(ProjectRepository(db.database, db.clock).get(legacy.projectId))
        assertEquals("Legacy 改訂", renamed.name)
        assertEquals(legacy.createdAt, renamed.createdAt)
        assertEquals("ACTIVE", renamed.status)
        assertEquals(applied.revision.id.value, renamed.currentRevisionId)
        assertNull(renamed.parentId)
        // Plan の行は基準 null のまま読める。
        assertNull(DbPlanStore(db.database).get(replan.id)?.baseProjectRevisionId)
    }

    @Test
    fun `putWithRevision refuses a second revision for the same plan revision`() = TestDb().use { db ->
        val activities = DbActivityStore(db.database, db.clock)
        activities.put(activity("act-creator"))
        val store = DbProjectStore(db.database)
        val projectId = ProjectId(ulid('C'))
        val project = net.kigawa.kivra.core.plan.Project(
            id = projectId,
            parentId = null,
            currentRevisionId = null,
            status = ProjectStatus.CREATED,
            createdAt = clock.instant(),
            updatedAt = clock.instant(),
        )
        fun revision(planId: net.kigawa.kivra.core.plan.PlanId, id: String, source: String, number: Long, previous: String?) = ProjectRevision(
            id = ProjectRevisionId(id),
            projectId = projectId,
            sourcePlanId = planId,
            sourcePlanRevisionId = net.kigawa.kivra.core.plan.PlanRevisionId(source),
            previousRevisionId = previous?.let(::ProjectRevisionId),
            revision = number,
            definition = definition(),
            createdAt = clock.instant(),
        )
        // plan / planners / plan_revisions の FK を満たす行を先に作る。
        val plans = manager(db)
        val plan = assertIs<PlanCreationResult.Created>(
            plans.createPlan(ActivityId("act-creator"), PlanType.CREATE, "P", ""),
        ).plan
        plans.invite(plan.id, ActivityId("act-creator"), EntityRef.Activity(ActivityId("act-creator")))
        val invitation = plans.invitationsOf(plan.id).single()
        plans.acceptInvitation(invitation.id)
        val planner = plans.plannersOf(plan.id).single()
        val planRevision = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(plan.id, planner.id, definition(), "r"),
        ).revision
        val planRevision2 = assertIs<PlanRevisionResult.Created>(
            plans.addRevision(plan.id, planner.id, definition(), "r2"),
        ).revision

        val first = project.copy(currentRevisionId = ProjectRevisionId("pr-1"))
        assertTrue(store.putWithRevision(first, revision(plan.id, "pr-1", planRevision.id.value, 1, null)))
        // 同じ Plan Revision の再適用は Project を二重に作らない。
        assertFalse(
            store.putWithRevision(
                first.copy(currentRevisionId = ProjectRevisionId("pr-2")),
                revision(plan.id, "pr-2", planRevision.id.value, 2, "pr-1"),
            ),
        )
        assertEquals(ProjectRevisionId("pr-1"), store.get(projectId)?.currentRevisionId)
        assertTrue(
            store.putWithRevision(
                first.copy(currentRevisionId = ProjectRevisionId("pr-2")),
                revision(plan.id, "pr-2", planRevision2.id.value, 2, "pr-1"),
            ),
        )
    }
}
