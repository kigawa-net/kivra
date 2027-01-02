package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiPlan
import net.kigawa.kivra.ui.api.ApiPlanInvitation

/**
 * Plan の画面の出し分け (docs/design/21 §2.3)。
 *
 * [planActions] はサーバ `PlanRules.checkPlanStatusTransition` の遷移表と対にする。
 * 画面のボタンはここで決め、最終判定はサーバが行う。招待 ([PlanAction.INVITE]) だけは
 * 仕様 §7.2 (計画中に専門性を持つ Activity を追加招待できる) に従い、遷移表の外側で
 * サーバの `isPlanning` (CREATED / INVITING / PLANNING / REVIEWING) に合わせる。
 */
enum class PlanAction {
    /** Planner の招待 (§7.2)。遷移を起こさない。 */
    INVITE,
    /** 評価フェーズへ (PLANNING → REVIEWING)。 */
    OPEN_REVIEW,
    /** 計画へ戻す (REVIEWING → PLANNING、SUSPENDED → PLANNING)。 */
    BACK_TO_PLANNING,
    /** レビューへ戻す (SUSPENDED → REVIEWING)。 */
    RESUME_REVIEWING,
    /** 確定 (REVIEWING → FINALIZED)。Active Revision が必要。 */
    FINALIZE,
    /** 適用 (FINALIZED / APPLY_FAILED → APPLYING)。 */
    APPLY,
    /** 一時停止 (PLANNING / REVIEWING → SUSPENDED)。 */
    SUSPEND,
    /** 取り消し (終端の手前)。 */
    CANCEL,
    /** アーカイブ (終端)。 */
    ARCHIVE,
}

private val PLAN_ACTIONS: Map<String, List<PlanAction>> = mapOf(
    // CREATED / INVITING は終端操作だけ (招待は状態に応じて [planActions] が足す)。
    "CREATED" to listOf(PlanAction.CANCEL, PlanAction.ARCHIVE),
    "INVITING" to listOf(PlanAction.CANCEL, PlanAction.ARCHIVE),
    "PLANNING" to listOf(
        PlanAction.OPEN_REVIEW, PlanAction.SUSPEND, PlanAction.CANCEL, PlanAction.ARCHIVE,
    ),
    "REVIEWING" to listOf(
        PlanAction.FINALIZE, PlanAction.BACK_TO_PLANNING, PlanAction.SUSPEND, PlanAction.CANCEL,
    ),
    "SUSPENDED" to listOf(
        PlanAction.BACK_TO_PLANNING, PlanAction.RESUME_REVIEWING, PlanAction.CANCEL, PlanAction.ARCHIVE,
    ),
    "FINALIZED" to listOf(PlanAction.APPLY, PlanAction.ARCHIVE),
    "APPLYING" to emptyList(),
    "APPLY_FAILED" to listOf(PlanAction.APPLY, PlanAction.CANCEL, PlanAction.ARCHIVE),
    "APPLIED" to listOf(PlanAction.ARCHIVE),
    "CANCELLED" to listOf(PlanAction.ARCHIVE),
    "ARCHIVED" to emptyList(),
)

/** 招待できる状態 (サーバ `PlanRules.isPlanning` と同じ)。SUSPENDED 中は不可。 */
fun canInvitePlan(status: String): Boolean =
    status == "CREATED" || status == "INVITING" || status == "PLANNING" || status == "REVIEWING"

/** この状態で画面に出す操作 (招待は状態に応じて追加)。空なら読み取りだけ。 */
fun planActions(status: String): List<PlanAction> {
    val base = PLAN_ACTIONS[status] ?: return emptyList()
    return if (canInvitePlan(status)) listOf(PlanAction.INVITE) + base else base
}

/** 議論に書き込める Plan の状態 (サーバ `canDiscuss` と同じ)。確定後は読み取りだけ。 */
fun canDiscuss(status: String): Boolean =
    status == "INVITING" || status == "PLANNING" || status == "REVIEWING" || status == "SUSPENDED"

/** 議論に参加できる Planner の状態 (サーバ `canSpeakInDiscussion` と同じ)。SUSPENDED も発言はできる。 */
fun canSpeakInDiscussion(status: String): Boolean =
    status == "ACTIVE" || status == "THINKING" || status == "WAITING" || status == "SUSPENDED"

/** Revision に判断 (賛同・反対) を記録できる Planner の状態 (サーバ `PlanManager.judge` と同じ。提案と同じ ACTIVE 系)。 */
fun canJudgeAsPlanner(status: String): Boolean =
    status == "ACTIVE" || status == "THINKING" || status == "WAITING"

/** 判断の表示名 (docs/design/27-plan-judgement.md)。 */
fun judgementVerdictLabel(verdict: String): String = when (verdict) {
    "APPROVE" -> "賛同"
    "REJECT" -> "反対"
    else -> verdict
}

/** Revision の提案フォームを出せるか (サーバ `PlanManager.addRevision` と同じ)。 */
fun canProposeRevision(status: String): Boolean = status == "PLANNING" || status == "REVIEWING"

/** まだ Planner がいない状態 (Planners タブの案内と、確定の失敗予防に使う)。 */
fun hasNoPlannersYet(status: String): Boolean = status == "CREATED"

fun planActionLabel(action: PlanAction): String = when (action) {
    PlanAction.INVITE -> "招待する"
    PlanAction.OPEN_REVIEW -> "レビューへ"
    PlanAction.BACK_TO_PLANNING -> "計画へ戻す"
    PlanAction.RESUME_REVIEWING -> "レビューへ戻す"
    PlanAction.FINALIZE -> "確定する"
    PlanAction.APPLY -> "適用する"
    PlanAction.SUSPEND -> "一時停止"
    PlanAction.CANCEL -> "取り消す"
    PlanAction.ARCHIVE -> "アーカイブ"
}

/** Plan の状態の表示名 (不明な状態はそのまま出す。サーバが先に増やした状態に備える)。 */
fun planStatusLabel(status: String): String = when (status) {
    "CREATED" -> "作成済み"
    "INVITING" -> "招待中"
    "PLANNING" -> "計画策定中"
    "REVIEWING" -> "評価中"
    "FINALIZED" -> "確定済み"
    "APPLYING" -> "反映中"
    "APPLIED" -> "反映完了"
    "APPLY_FAILED" -> "反映失敗"
    "SUSPENDED" -> "一時停止"
    "CANCELLED" -> "取り消し"
    "ARCHIVED" -> "アーカイブ"
    else -> status
}

/** 状態の補足 (確認の促しと、失敗の読み方に使う)。 */
fun planStatusNote(status: String): String? = when (status) {
    "APPLYING" -> "反映中です。完了するまで再適用はしません (再適用は結果を返すだけの冪等な操作です)。"
    "APPLY_FAILED" -> "反映に失敗しました。既存 Project の Revision はそのままです。再適用できます。"
    "APPLIED" -> "反映が完了しました。この Plan から作られた Project を開けます。"
    "FINALIZED" -> "確定済みです。内容は変わりません。適用すると Project が作られます。"
    "ARCHIVED" -> "履歴として保存されています。操作はありません。"
    else -> null
}

fun planTypeLabel(type: String): String = when (type) {
    "CREATE" -> "新規作成"
    "REPLAN" -> "再計画"
    else -> type
}

/**
 * REPLAN の基準の説明 (作成画面、docs/design/28-first-replan.md)。
 * Revision を持たない Project は基準なしで再計画でき、適用で Revision 1 が作られる。
 */
fun replanBaseNote(currentRevisionId: String?): String =
    if (currentRevisionId == null) {
        "この Project はまだ Revision を持っていません。この Plan の適用で Revision 1 が作られます " +
            "(Project の ID は変わりません。名前と説明は Revision の定義で置き換わります)。"
    } else {
        "基準 Revision: ${currentRevisionId.take(12)}…"
    }

/** 合意形成ルールの表示名 (docs/design/29-agreement-rule.md)。 */
fun agreementRuleLabel(rule: String): String = when (rule) {
    "RECORD_ONLY" -> "記録のみ"
    "UNANIMOUS" -> "全会一致"
    "MAJORITY" -> "多数決"
    else -> rule
}

/** 合意形成ルールの説明 (作成画面・Decision タブ)。 */
fun agreementRuleNote(rule: String): String = when (rule) {
    "UNANIMOUS" -> "判断できる Planner 全員の最新の判断が賛同である必要があります (未判断・反対があれば確定できません)。"
    "MAJORITY" -> "賛同が反対を上回る必要があります (同数は不成立、未判断は数えません)。"
    else -> "判断は記録・集計するだけで、確定の条件にはしません。"
}

/** 合意形成ルールを満たすか (サーバ `agreementSatisfied` と同じ。approved / rejected / pending は人数)。 */
fun agreementRuleSatisfied(rule: String, approved: Int, rejected: Int, pending: Int): Boolean = when (rule) {
    "UNANIMOUS" -> rejected == 0 && pending == 0 && approved > 0
    "MAJORITY" -> approved > rejected
    else -> true
}

/** REPLAN の対象と基準の説明 (Plan の概要・Apply タブ)。基準が無いのは Revision を持たない既存 Project の初回 Replan。 */
fun replanTargetNote(targetProjectId: String?, baseProjectRevisionId: String?): String =
    if (baseProjectRevisionId == null) {
        "対象 Project ${targetProjectId ?: "—"} はまだ Revision を持っていません。適用で Revision 1 が作られます " +
            "(Project の ID は変わりません)。適用に失敗しても既存の行は変わりません。"
    } else {
        "対象 Project ${targetProjectId ?: "—"} を、基準 Revision $baseProjectRevisionId から改変します。" +
            "適用に失敗しても既存の Revision は変わりません。"
    }

fun plannerStatusLabel(status: String): String = when (status) {
    "ACTIVE" -> "参加中"
    "THINKING" -> "検討中"
    "WAITING" -> "応答待ち"
    "SUSPENDED" -> "待機"
    "LEFT" -> "離脱"
    "REMOVED" -> "参加解除"
    else -> status
}

/**
 * 費用合計の表示 (docs/design/25-plan-cost.md)。例: "1200 JPY, 300 USD"。記録が無ければ "未記録"。
 * 金額の書式は hierarchy の Budget タブと同じ (amountMinor と通貨コードをそのまま並べる)。
 */
fun formatPlanCostTotals(totals: List<net.kigawa.kivra.ui.api.ApiPlanCostTotal>): String =
    if (totals.isEmpty()) "未記録" else totals.joinToString(", ") { "${it.amountMinor} ${it.currency}" }

/** 監査ログの操作の表示名 (docs/design/24-plan-audit.md)。 */
fun planAuditActionLabel(action: String): String = when (action) {
    "PLAN_CREATED" -> "計画の作成"
    "REVISION_PROPOSED" -> "Revision の提案"
    "REVIEW_OPENED" -> "評価へ"
    "PLAN_FINALIZED" -> "確定"
    "PROJECT_CREATED" -> "Project の生成"
    "PROJECT_REVISED" -> "Project の改変"
    "APPLY_FAILED" -> "適用の失敗"
    "PLAN_STATUS_CHANGED" -> "計画の状態変更"
    "PROJECT_STATUS_CHANGED" -> "Project の状態変更"
    else -> action
}

fun invitationStatusLabel(status: String): String = when (status) {
    "PENDING" -> "承諾待ち"
    "ACCEPTED" -> "承諾"
    "DECLINED" -> "辞退"
    "REVOKED" -> "取消"
    else -> status
}

/**
 * Project の状態から次に移れる状態 (docs/design/20 §14、`PlanRules.kt` の `PROJECT_TRANSITIONS` と同じ)。
 * UI はここから移せる先だけを出す。移せない先はサーバが `WRONG_STATUS` で拒否するので、
 * ここは表示の候補にすぎない (最終判定はサーバ)。
 */
fun projectStatusTargets(status: String): List<String> = when (status) {
    "CREATED" -> listOf("ACTIVE", "CANCELLED", "ARCHIVED")
    "ACTIVE" -> listOf("SUSPENDED", "COMPLETED", "CANCELLED")
    "SUSPENDED" -> listOf("ACTIVE", "CANCELLED")
    "COMPLETED" -> listOf("ARCHIVED")
    "CANCELLED" -> listOf("ARCHIVED")
    else -> emptyList()
}

/** Project の状態の表示名 (docs/design/20 §3)。 */
fun projectStatusLabel(status: String): String = when (status) {
    "CREATED" -> "生成済み"
    "ACTIVE" -> "活動中"
    "SUSPENDED" -> "一時停止"
    "COMPLETED" -> "完了"
    "CANCELLED" -> "中止"
    "ARCHIVED" -> "アーカイブ"
    else -> status
}

/**
 * 計画一覧に Plan 行としてまだ出ていない PENDING 招待 (招待されただけで、まだ作成者でも Planner でもない Plan)。
 * 通常モードの `GET /api/plans` は作成者/Planner の Plan だけを返すため、招待待ちは invitations 側から補って表示する
 * (docs/design/21 §2.5)。同じ Plan への重複招待は 1 件にまとめる。
 */
fun unlistedPendingInvitations(invitations: List<ApiPlanInvitation>, plans: List<ApiPlan>): List<ApiPlanInvitation> {
    val listed = plans.mapTo(HashSet()) { it.id }
    return invitations
        .filter { it.status == "PENDING" && it.planId !in listed }
        .distinctBy { it.planId }
}
