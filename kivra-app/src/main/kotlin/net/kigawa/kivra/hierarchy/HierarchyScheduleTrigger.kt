package net.kigawa.kivra.hierarchy

import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerSink
import org.slf4j.LoggerFactory

/**
 * ai-scheduler からの wake-up で [HierarchyPoller.tick] を回す (基本設計仕様 §9 Scheduler)。
 *
 * ai-scheduler は at-least-once 配送のため、重複 tick は無害である (tick 自体は冪等:
 * 各 Activity の execute 成否を記録するだけで、副作用は controller のハンドラ側に閉じる)。
 * 個別 Activity の `intervalSeconds` には未対応 (固定間隔の v1)。
 *
 * 配送経路 (callback HTTP 受け口 / SchedulePoller の poll ループ) は未配線であり、
 * Application.kt では job 登録のみ行う。登録された job が発火したら本 sink が tick する。
 */
class HierarchyScheduleTrigger(
    private val poller: HierarchyPoller,
) : ScheduleTriggerSink {
    override suspend fun onTrigger(trigger: ScheduleTrigger) {
        logger.info(
            "hierarchy trigger: kind={} job={} scheduledAt={}",
            trigger.kind.name, trigger.job.id, trigger.scheduledAt,
        )
        poller.tick()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(HierarchyScheduleTrigger::class.java)
    }
}
