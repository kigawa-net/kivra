package net.kigawa.kivra.hierarchy

import net.kigawa.kivra.scheduler.ScheduleTrigger
import net.kigawa.kivra.scheduler.ScheduleTriggerSink
import org.slf4j.LoggerFactory

/**
 * ai-scheduler からの wake-up で [HierarchyPoller.tick] を回す (基本設計仕様 §9 Scheduler)。
 *
 * ai-scheduler は at-least-once 配送のため、重複 tick は無害である (tick 自体は冪等:
 * 各 Activity の execute 成否を記録するだけで、副作用は controller のハンドラ側に閉じる)。
 * 有効間隔は activity ごとの `operation.config["intervalSeconds"]` に従う (未設定・不正時は poller の固定間隔)。
 *
 * 配送は二経路 (at-least-once): `POST /api/scheduler/callback` と、同じハンドラを
 * 共有する `SchedulePollLoop` の再観測 (callback retry と poll が再配送を担う)。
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
