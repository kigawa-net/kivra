package net.kigawa.kivra.hierarchy

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Hierarchy の変更通知 (docs/design/19 §6.4、SSE による即時更新)。
 *
 * 永続化ストアの書き込み (Activity / Order / Task / Run / Artifact / Message / Modification /
 * Binding / Budget など) が成功するたびに [publish] し、`GET /api/hierarchy/events` の SSE が
 * 接続中の UI に `refresh` イベントを配る。取りこぼしても UI は既存の 30 秒ポーリングで追いつく。
 * プロセス内の単純な通知なので、複数インスタンス間の配送は保証しない (将来は外部ブローカーに置換)。
 */
object HierarchyChangeHub {
    private val seq = AtomicLong(0)
    private val _events = MutableSharedFlow<Long>(extraBufferCapacity = 64)

    /** 変更の連番。テストとログの相関に使う。 */
    val events: SharedFlow<Long> = _events.asSharedFlow()

    /** 書き込み後に呼ぶ。購読者がいない・バッファ満杯でも待たず、例外も投げない。 */
    fun publish() {
        _events.tryEmit(seq.incrementAndGet())
    }
}
