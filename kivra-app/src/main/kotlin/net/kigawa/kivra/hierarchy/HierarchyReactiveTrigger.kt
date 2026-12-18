package net.kigawa.kivra.hierarchy

import net.kigawa.kivra.core.hierarchy.ActivityStatus
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.OperationController
import net.kigawa.kivra.core.hierarchy.OperationKind
import org.slf4j.LoggerFactory

/**
 * reactive Activity への Message 到着 push (Activity 実行方式の確定 2026-12-11、§19 の一部)。
 *
 * 送信経路 (REST `POST /api/hierarchy/messages`、MCP `messageSend`) が配送成功後に呼ぶ。
 * 受信者が ACTIVE かつ `operation.kind == reactive` の Activity のときだけ
 * [OperationController.onMessage] を1回試行する (push)。拒否・非対象の場合は
 * 何もしない: Message 自身は QUEUED で残るため、pull (`pendingFor` + `acknowledge`)
 * で後から辿れる。push の成否は送信の成否に影響しない (配送保証と反応は分離する)。
 */
class HierarchyReactiveTrigger(
    private val activities: ActivityStore,
    private val controller: OperationController,
) {
    suspend fun onSent(message: Message) {
        val recipient = message.recipient
        if (recipient !is EntityRef.Activity) return
        val activity = activities.get(recipient.id) ?: return
        if (activity.status != ActivityStatus.ACTIVE) return
        if (activity.operation.kind != OperationKind.Reactive.name) return
        when (controller.onMessage(activity, message)) {
            is Decision.Allowed -> logger.info(
                "hierarchy reactive: activity={} message={} reacted",
                activity.id.value, message.id.value,
            )
            is Decision.Refused -> logger.warn(
                "hierarchy reactive: activity={} message={} refused, left queued for pull",
                activity.id.value, message.id.value,
            )
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(HierarchyReactiveTrigger::class.java)
    }
}
