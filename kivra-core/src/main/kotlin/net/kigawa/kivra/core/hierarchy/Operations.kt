package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §3.2 Operation の種類と実行ディスパッチ。
 *
 * Root 以外の Operation の具体形は未確定事項 (§13) のため、ここでは
 * Activity の実行方式に対応する暫定の種類だけを定義する:
 * - noop: 何もしない (テスト/プレースホルダ)。
 * - manual: 人間の操作で駆動する。execute() は何もしない。
 * - polling: 定期実行。間隔は config の `intervalSeconds`。駆動は Scheduler の責務 (未配線)。
 * - reactive: Message 受信で駆動する。execute() は何もしない。
 *
 * [OperationController] はハンドラ表で解決し、未知の種類や未配線の種類は
 * fail-closed で拒否する ([Refusal.UNKNOWN_OPERATION])。
 */
sealed interface OperationKind {
    val name: String

    data object Noop : OperationKind {
        override val name = "noop"
    }

    data object Manual : OperationKind {
        override val name = "manual"
    }

    data object Polling : OperationKind {
        override val name = "polling"
    }

    data object Reactive : OperationKind {
        override val name = "reactive"
    }

    data class Custom(override val name: String) : OperationKind {
        init {
            require(name.isNotBlank()) { "operation kind must not be blank" }
        }
    }

    companion object {
        fun parse(name: String): OperationKind {
            require(name.isNotBlank()) { "operation kind must not be blank" }
            return when (name) {
                Noop.name -> Noop
                Manual.name -> Manual
                Polling.name -> Polling
                Reactive.name -> Reactive
                else -> Custom(name)
            }
        }

        val wellKnown: Set<String> = setOf(Noop.name, Manual.name, Polling.name, Reactive.name)
    }
}

class NoopActivityOperation : ActivityOperation {
    override suspend fun execute(context: ActivityContext) = Unit
    override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
}

/**
 * 受動的な Operation (manual / reactive の execute 側)。
 * 人間や Message が駆動するため、駆動 tick 自体は何もせずに成功する。
 * 受信した Message は受け付ける (内容の解釈は未配線)。
 */
class PassiveActivityOperation : ActivityOperation {
    override suspend fun execute(context: ActivityContext) = Unit
    override suspend fun onMessage(context: ActivityContext, message: Message) = Unit
}

/**
 * §9 Operation Controller の最小形。Activity の [OperationDefinition] を
 * ハンドラ表で [ActivityOperation] に解決して実行する。
 * 未知の種類・未配線の種類 (polling は振る舞いの登録が必須)・ハンドラ例外は
 * いずれも拒否する (fail-closed)。
 */
class OperationController(
    handlers: Map<String, ActivityOperation> = emptyMap(),
) {
    private val handlers: Map<String, ActivityOperation> = mapOf(
        OperationKind.Noop.name to NoopActivityOperation(),
        OperationKind.Manual.name to PassiveActivityOperation(),
        OperationKind.Reactive.name to PassiveActivityOperation(),
    ) + handlers
    suspend fun execute(activity: Activity): Decision {
        val handler = handlers[activity.operation.kind] ?: return refused(Refusal.UNKNOWN_OPERATION)
        return try {
            handler.execute(ActivityContext(activity.id))
            allowed()
        } catch (e: Exception) {
            refused(Refusal.UNKNOWN_OPERATION)
        }
    }

    suspend fun onMessage(activity: Activity, message: Message): Decision {
        val handler = handlers[activity.operation.kind] ?: return refused(Refusal.UNKNOWN_OPERATION)
        return try {
            handler.onMessage(ActivityContext(activity.id), message)
            allowed()
        } catch (e: Exception) {
            refused(Refusal.UNKNOWN_OPERATION)
        }
    }
}
