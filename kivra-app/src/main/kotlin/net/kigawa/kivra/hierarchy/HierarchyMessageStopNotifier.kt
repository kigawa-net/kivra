package net.kigawa.kivra.hierarchy

import java.time.Clock
import java.time.Instant
import java.util.UUID
import net.kigawa.kivra.core.hierarchy.ActivityStore
import net.kigawa.kivra.core.hierarchy.ConversationId
import net.kigawa.kivra.core.hierarchy.Decision
import net.kigawa.kivra.core.hierarchy.EntityRef
import net.kigawa.kivra.core.hierarchy.Message
import net.kigawa.kivra.core.hierarchy.MessageId
import net.kigawa.kivra.core.hierarchy.MessageService
import net.kigawa.kivra.core.hierarchy.MessageType
import net.kigawa.kivra.core.hierarchy.OrderStore
import net.kigawa.kivra.core.hierarchy.RunStopNotifier
import net.kigawa.kivra.core.hierarchy.Task
import net.kigawa.kivra.core.hierarchy.TaskRun
import net.kigawa.kivra.core.hierarchy.TaskStore
import org.slf4j.LoggerFactory

/**
 * 停止失敗の通知を hierarchy Message で転送する [RunStopNotifier] (docs/design/18「exkes 停止連携 (port)」)。
 *
 * 送信者は停止対象の Task、宛先は親 Task (子 Task) か所属 Order (直下 Task)。
 * §6.2 の送信権限 ([MessageService.sendResolved]) に従い、送れない関係 (親が存在しない等) のときは
 * Message を残さず、既定のログ通知だけを行う。通知の失敗は停止の再試行に影響させない (fail-open)。
 */
class HierarchyMessageStopNotifier(
    private val messages: MessageService,
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val clock: Clock = Clock.systemUTC(),
    /** Message に加えて常に呼ぶ通知 (既定は warn ログ)。 */
    private val fallback: RunStopNotifier = RunStopNotifier { run, detail ->
        log.warn("hierarchy run stop failed id={} taskId={} {}", run.id.value, run.taskId.value, detail)
    },
) : RunStopNotifier {
    override fun notifyStopFailed(run: TaskRun, detail: String) {
        fallback.notifyStopFailed(run, detail)
        val task: Task = tasks.get(run.taskId) ?: return
        // 宛先: 子 Task は親 Task、直下 Task は所属 Order (§6.2 の Task 送信権限に沿う関係だけを選ぶ)。
        val recipient = task.parentId?.let { EntityRef.Task(it) } ?: EntityRef.Order(task.orderId)
        val message = Message(
            id = MessageId(UUID.randomUUID().toString()),
            sender = EntityRef.Task(run.taskId),
            recipient = recipient,
            type = MessageType.NOTIFY,
            content = "run=${run.id.value} の停止に失敗しました ($detail)",
            conversationId = ConversationId(UUID.randomUUID().toString()),
            replyToId = null,
            createdAt = Instant.now(clock),
        )
        when (val decision = messages.sendResolved(message, activities, orders, tasks)) {
            is Decision.Allowed -> log.info(
                "hierarchy run stop notice sent run={} task={} to={}/{}",
                run.id.value, run.taskId.value,
                (recipient as? EntityRef.Order)?.let { "ORDER" } ?: "TASK",
                when (recipient) {
                    is EntityRef.Order -> recipient.id.value
                    is EntityRef.Task -> recipient.id.value
                    else -> ""
                },
            )
            is Decision.Refused -> log.warn(
                "hierarchy run stop notice not sent run={} task={} reason={}",
                run.id.value, run.taskId.value, decision.reason.name,
            )
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(HierarchyMessageStopNotifier::class.java)
    }
}
