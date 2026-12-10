package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyMessage

/*
 * Activity Graph の関係レイヤーの辺 (HierarchyGraphRules.kt の配置に載せる)。
 * 単一グラフに全関係を重ねず、レイヤー (Messages/Permissions) のフィルタとして実装する。
 */

/**
 * Message レイヤーの辺。送信者と受信者がどちらも ACTIVITY で、表示中の集合に入っているものだけ。
 * 会話の向き (送信→受信) を表す。
 */
fun messageEdges(messages: List<ApiHierarchyMessage>, activityIds: Set<String>): List<GraphEdge> =
    messages.mapNotNull { m ->
        val from = m.sender.takeIf { it.kind == "ACTIVITY" }?.id
        val to = m.recipient.takeIf { it.kind == "ACTIVITY" }?.id
        if (from != null && to != null && from in activityIds && to in activityIds && from != to) {
            GraphEdge(from, to)
        } else null
    }.distinct()
