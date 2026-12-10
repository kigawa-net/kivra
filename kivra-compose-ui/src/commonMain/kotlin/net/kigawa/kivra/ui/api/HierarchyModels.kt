package net.kigawa.kivra.ui.api

import kotlinx.serialization.Serializable

/**
 * Hierarchy (docs/design/18) の読み取りモデル。
 * サーバー `HierarchyRoutes.kt` の `Hierarchy*Json` に対応 (UI は kivra-app に依存しないため再定義)。
 * 権限集合 (binds/exec) の中身は詳細画面の Perms タブで使う場合のみ読む。
 */
@Serializable
data class ApiHierarchyActivity(
    val id: String,
    val parentId: String? = null,
    val type: String,
    val name: String,
    val description: String = "",
    val operationKind: String = "",
    val revision: Long = 0,
    val status: String,
)

@Serializable
data class ApiHierarchyOrder(
    val id: String,
    val activityId: String,
    val parentId: String? = null,
    val title: String,
    val description: String = "",
    val revision: Long = 0,
    val status: String,
)

@Serializable
data class ApiHierarchyTask(
    val id: String,
    val orderId: String,
    val parentId: String? = null,
    val title: String,
    val description: String = "",
    val status: String,
)

@Serializable
data class ApiHierarchyPerm(
    val resource: String,
    val actions: List<String> = emptyList(),
    val constraints: List<String> = emptyList(),
)

@Serializable
data class ApiHierarchyEntityRef(
    val kind: String,
    val id: String,
)

@Serializable
data class ApiHierarchyMessage(
    val id: String,
    val sender: ApiHierarchyEntityRef,
    val recipient: ApiHierarchyEntityRef,
    val type: String,
    val content: String,
    val conversationId: String,
    val replyToId: String? = null,
    val createdAt: String,
)

@Serializable
data class ApiHierarchyModification(
    val id: String,
    val target: ApiHierarchyEntityRef,
    val requester: ApiHierarchyEntityRef,
    val approver: ApiHierarchyEntityRef,
    val expectedRevision: Long,
    val status: String,
)

@Serializable
data class ApiHierarchyModificationRevision(
    val seq: Long,
    val fromStatus: String,
    val toStatus: String,
    val at: String,
)

/** Hierarchy TaskRun (server `HierarchyRunJson`)。状態と開始時刻のみ。ログ・実行環境は未配線。 */
@Serializable
data class ApiHierarchyRun(
    val id: String,
    val taskId: String,
    val status: String,
    val createdAt: String,
)

/** Hierarchy 成果物 (server `HierarchyArtifactJson`)。名前のみ。中身・差分の API は無い。 */
@Serializable
data class ApiHierarchyArtifact(
    val id: String,
    val taskRunId: String,
    val name: String,
    val createdAt: String,
)
