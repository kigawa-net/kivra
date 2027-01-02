package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §3.2 Operation の種類と実行ディスパッチ。
 *
 * Activity 実行方式の確定 (2026-12-11 に確定宣言。§19 の一部):
 *
 * | 方式 | 駆動源 | 対象 kind | 実装 |
 * | 定期 | `HierarchyPoller.tick` (内部タイマ + ai-scheduler callback は同一 tick) | `polling` | 実装済み。ACTIVE のみ、有効間隔ごと |
 * | イベント | Message 到着 (push 試行 + pull 代替) | `reactive` | `onMessage` で push 試行し、拒否時は QUEUED のまま `pendingFor` で pull |
 * | 手動 | 運営者の明示実行 (`POST activities/{id}/execute`) | `manual` | `execute` を1回駆動。ACTIVE のみ |
 * | 常駐 | なし | — | Activity 単位の常駐プロセスは持たない。常駐するのは poller のループのみ |
 *
 * - `noop`: 何もしない (テスト/プレースホルダ)。
 * - `Custom`: 外部配線が必須。ハンドラ未登録は fail-closed で拒否する。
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

/**
 * polling の `intervalSeconds` の正準範囲 (2026-12-09 に確定。§19 Operation の種類)。
 * 5 秒未満の busy-loop と 1 時間超の放置を防ぐ。実行側 (`HierarchyPoller`) の
 * 有効窓 (5〜3600、不正時は既定間隔へ倒す) と一致させ、作成・更新時には
 * 範囲外を拒否して意図の食い違いを早期に止める (fail-closed)。
 */
val VALID_POLLING_INTERVAL_SECONDS = 5L..3600L

/**
 * 実行設定の検証。polling の `intervalSeconds` は、存在するときだけ
 * [VALID_POLLING_INTERVAL_SECONDS] の整数でなければならない。
 * 未設定は可 (poller の固定間隔を使う)。polling 以外の種別は検証しない
 * (Custom の config 運用を縛らない)。
 */
fun validateOperationConfig(definition: OperationDefinition): Decision {
    if (definition.kind != OperationKind.Polling.name) return allowed()
    val raw = definition.config["intervalSeconds"] ?: return allowed()
    val seconds = raw.toLongOrNull() ?: return refused(Refusal.INVALID_MODIFICATION)
    return if (seconds in VALID_POLLING_INTERVAL_SECONDS) allowed()
    else refused(Refusal.INVALID_MODIFICATION)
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
 * reactive の標準ハンドラ (2027-01-02 確定。§19 manual/reactive の振る舞い本体)。
 *
 * Message の到着 (onMessage) で受領記録 (acknowledge) だけを行う最小の振る舞い。
 * reactive は Message 駆動と定義されているため、到着した Message は受領済みとして
 * DELIVERED にする (未受領の pull 運用を不要にする)。受信側の処理 (Order 作成等) は
 * 配線で [OperationController] の handlers に登録して上書きする拡張点を維持する。
 * execute 側は何もしない (定期駆動・手動実行の execute は空でも成功する)。
 */
class ReactiveAcknowledgeOperation(
    private val messages: MessageService,
) : ActivityOperation {
    override suspend fun execute(context: ActivityContext) = Unit
    override suspend fun onMessage(context: ActivityContext, message: Message) {
        messages.acknowledge(message.id)
    }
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
