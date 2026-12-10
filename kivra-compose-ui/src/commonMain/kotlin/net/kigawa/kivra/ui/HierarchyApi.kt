package net.kigawa.kivra.ui

/**
 * Hierarchy API の path (docs/design/19 §2)。
 * projectId を持たない (hierarchy に project 紐付けは無い)。
 */
object HierarchyApi {
    fun activities(parentId: String? = null): String =
        if (parentId == null) "/api/hierarchy/activities"
        else "/api/hierarchy/activities?parentId=${percentEncode(parentId)}"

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

    /** Message の一覧。会話指定。最大 50 件。 */
    fun messagesForConversation(conversationId: String): String =
        "/api/hierarchy/messages?conversationId=${percentEncode(conversationId)}"

    fun messages(): String = "/api/hierarchy/messages"

    fun modification(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}"

    fun modificationRevisions(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/revisions"

    fun modificationDecide(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/decide"

    fun modificationApply(id: String): String = "/api/hierarchy/modifications/${percentEncode(id)}/apply"

    fun modifications(): String = "/api/hierarchy/modifications"

    /** TaskRun の一覧と開始。`GET|POST /api/hierarchy/tasks/{id}/runs`。 */
    fun taskRuns(taskId: String): String = "/api/hierarchy/tasks/${percentEncode(taskId)}/runs"

    /** TaskRun の終端。`POST /api/hierarchy/runs/{id}/finish`。 */
    fun runFinish(runId: String): String = "/api/hierarchy/runs/${percentEncode(runId)}/finish"

    /** 成果物の添付と一覧。`GET|POST /api/hierarchy/runs/{id}/artifacts`。名前のみ。 */
    fun runArtifacts(runId: String): String = "/api/hierarchy/runs/${percentEncode(runId)}/artifacts"
}
