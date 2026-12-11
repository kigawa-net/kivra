package net.kigawa.kivra.ui

/**
 * Hierarchy API の path (docs/design/19 §2)。
 * Activity は projectId での絞り込みに対応 (V78、未分類は `projectId=unassigned`)。
 */
object HierarchyApi {
    fun activities(parentId: String? = null, projectId: String? = null): String {
        val query = listOfNotNull(
            parentId?.let { "parentId=${percentEncode(it)}" },
            projectId?.let { "projectId=${percentEncode(it)}" },
        ).joinToString("&").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        return "/api/hierarchy/activities$query"
    }

    fun activity(id: String): String = "/api/hierarchy/activities/${percentEncode(id)}"

    fun orders(activityId: String? = null): String =
        if (activityId == null) "/api/hierarchy/orders"
        else "/api/hierarchy/orders?activityId=${percentEncode(activityId)}"

    fun order(id: String): String = "/api/hierarchy/orders/${percentEncode(id)}"

    fun tasks(orderId: String? = null): String =
        if (orderId == null) "/api/hierarchy/tasks"
        else "/api/hierarchy/tasks?orderId=${percentEncode(orderId)}"

    fun task(id: String): String = "/api/hierarchy/tasks/${percentEncode(id)}"

    /** Message の一覧。受信者指定か会話指定のいずれかが必須 (サーバーはどちらも無ければ 400)。最大 50 件。 */
    fun messagesForRecipient(recipientKind: String, recipientId: String): String =
        "/api/hierarchy/messages?recipientKind=${percentEncode(recipientKind)}&recipientId=${percentEncode(recipientId)}"

    fun messagesForConversation(conversationId: String): String =
        "/api/hierarchy/messages?conversationId=${percentEncode(conversationId)}"

    fun messages(): String = "/api/hierarchy/messages"

    fun modification(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}"

    fun modificationRevisions(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/revisions"

    fun modificationDecide(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/decide"

    fun modificationApply(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/apply"

    fun modifications(): String = "/api/hierarchy/modifications"
}
