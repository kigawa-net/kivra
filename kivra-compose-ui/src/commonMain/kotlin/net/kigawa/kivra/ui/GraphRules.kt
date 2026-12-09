package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyBinding
import net.kigawa.kivra.ui.api.ApiHierarchyMessage

/*
 * Phase 6 Visualization の純粋ロジック(提案書 §4、docs/design/19 §4.2)。
 * 単一グラフに全関係を重ねず、レイヤー（Hierarchy/Messages/Permissions/Execution）の
 * フィルタとして実装する。配置は layoutActivityTree（深さ×葉順）に任せ、ここでは辺だけを作る。
 * Budget は dashboard の spend との対応が未確定のため対象外。最終判定はサーバー。
 */

/** Graph の辺。from → to の向き（親→子、送信→受信、付与元→対象）。 */
data class GraphEdge(val from: String, val to: String)

/**
 * Message レイヤーの辺。送信者と受信者がどちらも ACTIVITY で、表示中の集合に入っているものだけ。
 * 会話の向き（送信→受信）を表す。
 */
fun messageEdges(messages: List<ApiHierarchyMessage>, activityIds: Set<String>): List<GraphEdge> =
    messages.mapNotNull { m ->
        val from = m.sender.takeIf { it.kind == "ACTIVITY" }?.id
        val to = m.recipient.takeIf { it.kind == "ACTIVITY" }?.id
        if (from != null && to != null && from in activityIds && to in activityIds && from != to) {
            GraphEdge(from, to)
        } else null
    }.distinct()

/**
 * Permission レイヤーの辺。割当記録の付与元（ACTIVITY のみ）が表示中の集合に入っているものだけ。
 * 継承経路（付与元→対象）を表す。失効の影響範囲の表示は Phase 4 の BindingsSection が持つ。
 */
fun bindingEdges(bindings: List<ApiHierarchyBinding>, targetId: String, activityIds: Set<String>): List<GraphEdge> =
    bindings.mapNotNull { b ->
        val from = b.granter.takeIf { it.kind == "ACTIVITY" }?.id
        if (from != null && from in activityIds && from != targetId) GraphEdge(from, targetId) else null
    }.distinct()
