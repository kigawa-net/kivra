package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §3-§5 のエンティティID。
 *
 * [net.kigawa.kivra.core.TaskId] (fusha-task 参照 `fusha:{env}:{id}`) とは別物。
 * こちらは Kivra 内部の Activity / Order / Task 階層の ID である。
 */
@JvmInline value class ActivityId(val value: String) {
    init { require(value.isNotBlank()) { "activity id must not be blank" } }
}

@JvmInline value class OrderId(val value: String) {
    init { require(value.isNotBlank()) { "order id must not be blank" } }
}

@JvmInline value class TaskId(val value: String) {
    init { require(value.isNotBlank()) { "task id must not be blank" } }
}

/** Task の個別実行 (§1 Run)。[net.kigawa.kivra.core.RunId] (DevelopmentRun) とは別物。 */
@JvmInline value class TaskRunId(val value: String) {
    init { require(value.isNotBlank()) { "task run id must not be blank" } }
}

@JvmInline value class ArtifactId(val value: String) {
    init { require(value.isNotBlank()) { "artifact id must not be blank" } }
}

@JvmInline value class MessageId(val value: String) {
    init { require(value.isNotBlank()) { "message id must not be blank" } }
}

@JvmInline value class ConversationId(val value: String) {
    init { require(value.isNotBlank()) { "conversation id must not be blank" } }
}

@JvmInline value class ModificationRequestId(val value: String) {
    init { require(value.isNotBlank()) { "modification request id must not be blank" } }
}

/** 権限割り当て記録の ID (§7.6: 割り当て元を記録する)。DB では AUTO_INCREMENT。 */
@JvmInline value class BindingId(val value: Long) {
    init { require(value >= 0) { "binding id must be >= 0" } }
}
