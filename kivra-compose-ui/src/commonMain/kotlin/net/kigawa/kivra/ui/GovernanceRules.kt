package net.kigawa.kivra.ui

/*
 * Governance の純粋ロジック。改変要求の Revision 一致表示だけを持つ。
 * 権限マトリクスは出せない (割当の一覧・取得 API が無い)。承認可否の最終判定はサーバー。
 */

/**
 * 改変要求の revision の一致表示。期待 revision と現在の revision を比べる。
 * 現在値が読めていないときは「取得できません」。最終判定はサーバーが行う。
 */
fun revisionConsistencyText(expected: Long, current: Long?): String = when {
    current == null -> "取得できません"
    expected == current -> "一致"
    else -> "不一致（競合の可能性）"
}
