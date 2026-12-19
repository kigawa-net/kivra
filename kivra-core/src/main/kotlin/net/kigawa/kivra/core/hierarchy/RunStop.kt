package net.kigawa.kivra.core.hierarchy

/**
 * exkes 停止連携の port (基本設計仕様の仕様判断 #6、2026-12-19 確定)。
 *
 * 状態機械は `RUNNING → CANCELLING → (exkes の停止確認) → CANCELLED`。
 * 停止要求 ([TaskRunManager.requestStop]) は状態遷移だけで、実行者への指示はこの port が担う。
 * 停止確認 ([TaskRunManager.finish] の CANCELLED) は [StopConfirm.Confirmed] を得たときだけ行い、
 * 確認前に CANCELLED にしない。具体的なアダプタ (exkes の Runtime/Execution への割り当てと観測) は別途。
 *
 * 失敗の区分は ADR 0005 (`PortResult` の Transient / Retryable / Unknown) に合わせる:
 * 未送信の失敗だけを再送し、送信済みで結果不明な mutating 呼び出しは自動で再送しない。
 */

/** 実行者への停止要求の結果。 */
sealed interface StopDispatch {
    /** 停止を受け付けた (202 Accepted 相当)。停止の確定は [RunStopPort.confirmStop] で観測する。 */
    data object Accepted : StopDispatch

    /** 権威的な 404: 停止対象が実行者に存在しない (既に無い)。確認経路に進む。 */
    data object Absent : StopDispatch

    /** 確定的な拒否 (4xx・事前ガード)。効果は無く、再試行しても同じ結果になる。 */
    data object Refused : StopDispatch

    /** 送信前に確実に失敗 (未送信)。再試行してよい (ADR 0005 Transient)。 */
    data object Retry : StopDispatch

    /** 送信済みで結果不明。自動再送はせず、観測で確定を待つ (ADR 0005 Unknown)。 */
    data object Unknown : StopDispatch

    /** 実行者が停止に対応していない (capability なし)。再試行しても無駄なので通知する。 */
    data object Unsupported : StopDispatch

    /** 未連携 (既定の [RunStopPort.None])。何もしない: 状態は CANCELLING のまま、通知も再試行もしない。 */
    data object NotLinked : StopDispatch
}

/** 停止の観測結果。[Confirmed] のときだけ呼び出し側は CANCELLED にする。 */
sealed interface StopConfirm {
    /** 実行者が停止を確認した (STOPPED / DELETED 相当)。 */
    data object Confirmed : StopConfirm

    /** まだ動いている (STOPPING 相当)。CANCELLING のまま待つ。 */
    data object Running : StopConfirm

    /** 観測できない (未連携・観測失敗)。状態は変えず、通知の対象にする。 */
    data object Unknown : StopConfirm
}

/** 停止失敗の通知口 (2026-12-19 確定: 停止失敗は再試行と通知)。実装は kivra-app (ログ・hierarchy Message)。 */
fun interface RunStopNotifier {
    fun notifyStopFailed(run: TaskRun, detail: String)
}

/**
 * exkes への停止要求と停止確認のポート。kivra-core は純粋ドメインのため I/O を持たず、
 * 呼び出し側 (kivra-app の停止サービス) はこの契約だけに依存する。
 *
 * 既定の [None] は未連携を表し、送信は [StopDispatch.NotLinked]、観測は [StopConfirm.Unknown] を返す。
 * その場合、状態遷移 (CANCELLING) だけが行われ、CANCELLED は実行者自身の
 * [TaskRunManager.finish] を待つ (確認前に CANCELLED にしない)。
 */
interface RunStopPort {
    /** 停止要求の送信。同じ Run への再送は破壊しない (冪等)。 */
    suspend fun requestStop(run: TaskRun): StopDispatch

    /** 停止の観測。[StopConfirm.Confirmed] のときだけ呼び出し側は CANCELLED にする。 */
    suspend fun confirmStop(run: TaskRun): StopConfirm

    companion object {
        /** 未連携 (既定)。状態遷移のみを行い、実行者への指示も観測も行わない。 */
        val None: RunStopPort = object : RunStopPort {
            override suspend fun requestStop(run: TaskRun): StopDispatch = StopDispatch.NotLinked
            override suspend fun confirmStop(run: TaskRun): StopConfirm = StopConfirm.Unknown
        }
    }
}

/** 停止失敗のときの行動 (再試行と通知)。 */
enum class StopAction {
    /** 未送信の失敗なので再送する。 */
    Retry,

    /** 送信結果を観測して確定を待つ (再送しない)。 */
    Observe,

    /** 停止対象が既に無いので確認経路に進む。 */
    Confirm,

    /** 再試行しても無駄・上限に達したので通知する。 */
    Notify,

    /** 未連携。何もしない (状態は CANCELLING のまま)。 */
    Ignore,
}

/**
 * 停止失敗の扱い (2026-12-19 確定: 停止失敗は再試行と通知)。純粋関数で、再試行の上限だけを持つ。
 *
 * - [StopDispatch.Retry] (未送信): 上限まで再送し、超えたら通知。
 * - [StopDispatch.Unknown] (送信済み・結果不明): 自動再送しない (ADR 0005)。観測で確定を待つ。
 * - [StopDispatch.Refused] / [StopDispatch.Unsupported]: 再試行しても同じなので即時通知。
 * - [StopDispatch.Absent]: 権威的な 404 なので確認経路へ。
 * - [StopDispatch.NotLinked]: 未連携なので何もしない。
 */
class StopDispatchPolicy(val maxAttempts: Int = 3) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
    }

    fun next(attempt: Int, result: StopDispatch): StopAction = when (result) {
        StopDispatch.Accepted -> StopAction.Observe
        StopDispatch.Absent -> StopAction.Confirm
        StopDispatch.Retry -> if (attempt < maxAttempts) StopAction.Retry else StopAction.Notify
        StopDispatch.Unknown -> StopAction.Observe
        StopDispatch.Refused, StopDispatch.Unsupported -> StopAction.Notify
        StopDispatch.NotLinked -> StopAction.Ignore
    }
}

/** journal / ログ / 通知に載せる機械値 (メッセージ本文は含めない)。 */
fun StopDispatch.kindCode(): String = when (this) {
    StopDispatch.Accepted -> "ACCEPTED"
    StopDispatch.Absent -> "ABSENT"
    StopDispatch.Refused -> "REFUSED"
    StopDispatch.Retry -> "RETRY"
    StopDispatch.Unknown -> "UNKNOWN"
    StopDispatch.Unsupported -> "UNSUPPORTED"
    StopDispatch.NotLinked -> "NOT_LINKED"
}
