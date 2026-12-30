package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyMessage

/*
 * Phase 3 Communication の純粋ロジック(提案書 §8、docs/design/19 §4.3)。
 * 送信可否・既読の最終判定はサーバー(resolveMessageRelation・acknowledge)。UI は表示の整理だけを持つ。
 */

/** 本文の上限(サーバーの HIERARCHY_TEXT_MAX と同じ。UI の HIERARCHY_TEXT_LIMIT と合わせる)。 */
const val MESSAGE_TEXT_LIMIT = 256

/** 一覧の上限(サーバーが take(50) で切る)。それ以上は返らない。 */
const val MESSAGE_LIST_LIMIT = 50

/**
 * Message Workspace の見る主体 (docs/design/19 §4.3)。常にヘッダーの現在の操作主体 (User Activity)。
 * 選択中の User Activity が無い (id が空) ときと特権モードは null で、空状態の案内を出す。
 */
fun messageViewerIdOf(acting: ActingIdentity): String? =
    if (acting.kind == ActingKind.ACTIVITY && acting.id.isNotBlank()) acting.id else null

/** 見る主体が定まらないときの案内文。定まるときは null。 */
fun messageViewerGuidance(acting: ActingIdentity): String? {
    if (messageViewerIdOf(acting) != null) return null
    return when (acting.kind) {
        ActingKind.PRIVILEGED ->
            "特権モードでは操作主体の User Activity が無いため、ここには出せません。" +
                "各 Activity / Order / Task 詳細の Messages タブから見てください。"
        else ->
            "現在の操作主体の User Activity がありません。ヘッダーの「操作:」で選んでください。"
    }
}

/** 本文の検査。空と 256 文字超を弾く(サーバーと同じ基準)。通れば null。 */
fun messageTextError(content: String): String? = when {
    content.isBlank() -> "入力してください。"
    content.length > MESSAGE_TEXT_LIMIT -> "256 文字以内で入力してください。"
    else -> null
}

/** 会話の一覧。受信の一覧から conversationId を新しい順に並べる(時刻は ISO 文字列で比較できる)。 */
fun conversationIdsOf(messages: List<ApiHierarchyMessage>): List<String> =
    messages.sortedByDescending { it.createdAt }.map { it.conversationId }.distinct()

/** 会話の表示順。古いものから新しいものへ(チャットと同じ向き)。 */
fun sortMessagesByTime(messages: List<ApiHierarchyMessage>): List<ApiHierarchyMessage> =
    messages.sortedBy { it.createdAt }

/**
 * 見る主体から見た向き。「送信」「受信」。どちらでもなければ「—」(会話の相手の表示用)。
 * 種別と ID の両方が一致したときだけ送信者とみなす。
 */
fun messageDirectionOf(message: ApiHierarchyMessage, viewerKind: String, viewerId: String): String =
    if (message.sender.kind == viewerKind && message.sender.id == viewerId) "送信" else "受信"
