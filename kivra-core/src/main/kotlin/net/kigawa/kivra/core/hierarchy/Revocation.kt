package net.kigawa.kivra.core.hierarchy

/**
 * 失効時のエンティティ側の巻き戻し連携 (§7.6: 上位の権限が失効したら派生も失効)。
 *
 * [PermissionManager] は割り当て記録の削除だけを行い、エンティティが保持する
 * 権限集合は残る。このサービスは消した割り当てごとに、対象エンティティの
 * 集合から該当の Exec Perm を取り除いて書き戻す。Task の巻き戻しで権限が
 * 減った場合、その Task の実行中 (RUNNING) の Run は CANCELLED で閉じる
 * (2026-12-09 に確定。失効した権限での実行継続を防ぐ (§19 権限失効))。
 * 終端済みの Run には触れない。[runs] 未配線時は巻き戻しのみ行う。
 *
 * 巻き戻しと Run の終了は Control Plane の安全動作であり、対象の自己改変ではない。
 * そのため親の承認を要さず (承認要求なし)、revision を進めて書き戻す。
 * 対象が存在しない・集合に変化がない場合は何も書かない。
 */
class RevocationService(
    private val permissions: PermissionManager,
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
    private val runs: TaskRunManager? = null,
) {
    data class Result(
        val revoked: List<PermissionBinding>,
        val stripped: List<EntityRef>,
        /** 巻き戻しで権限を失った Task の、今回 CANCELLED で閉じた RUNNING の Run。 */
        val cancelledRuns: List<TaskRunId> = emptyList(),
    )

    fun revoke(granterRef: EntityRef, targetRef: EntityRef): Result {
        val revoked = permissions.revokeDetailed(granterRef, targetRef)
        val stripped = mutableListOf<EntityRef>()
        for (binding in revoked) {
            if (strip(binding)) stripped.add(binding.target)
        }
        return Result(revoked, stripped, cancelRunningRuns(stripped))
    }

    /**
     * 巻き戻しで権限を失った Task の実行中 Run を CANCELLED で閉じる。
     * 終端済みの Run には触れない (二重完了防止は [TaskRunManager.finish] が担う)。
     */
    private fun cancelRunningRuns(stripped: List<EntityRef>): List<TaskRunId> {
        val runMgr = runs ?: return emptyList()
        val cancelled = mutableListOf<TaskRunId>()
        for (target in stripped) {
            if (target is EntityRef.Task) {
                for (run in runMgr.runsOf(target.id)) {
                    if (run.status == TaskRunStatus.RUNNING &&
                        runMgr.finish(run.id, TaskRunStatus.CANCELLED) is Decision.Allowed
                    ) {
                        cancelled.add(run.id)
                    }
                }
            }
        }
        return cancelled
    }

    private fun strip(binding: PermissionBinding): Boolean {
        val perms = binding.perms
        if (perms.isEmpty()) return false
        return when (val target = binding.target) {
            is EntityRef.Activity -> {
                val current = activities.get(target.id) ?: return false
                val domain = pruneBinds(current.domainBindPerms, perms) { DomainBindPerm(it) }
                val scoped = pruneBinds(current.scopedBindPerms, perms) { ScopedBindPerm(it) }
                if (domain == current.domainBindPerms && scoped == current.scopedBindPerms) return false
                activities.put(current.copy(domainBindPerms = domain, scopedBindPerms = scoped, revision = current.revision + 1))
                true
            }
            is EntityRef.Order -> {
                val current = orders.get(target.id) ?: return false
                val domain = pruneBinds(current.domainBindPerms, perms) { DomainBindPerm(it) }
                val scoped = pruneBinds(current.scopedBindPerms, perms) { ScopedBindPerm(it) }
                if (domain == current.domainBindPerms && scoped == current.scopedBindPerms) return false
                orders.put(current.copy(domainBindPerms = domain, scopedBindPerms = scoped, revision = current.revision + 1))
                true
            }
            is EntityRef.Task -> {
                val current = tasks.get(target.id) ?: return false
                val kept = current.execPerms - perms
                if (kept == current.execPerms) return false
                tasks.put(current.copy(execPerms = kept, revision = current.revision + 1))
                true
            }
        }
    }

    private fun <T : BindPerm> pruneBinds(
        binds: Set<T>,
        revoked: Set<ExecPerm>,
        wrap: (Set<ExecPerm>) -> T,
    ): Set<T> = binds.map { wrap(it.permissions - revoked) }.filter { it.permissions.isNotEmpty() }.toSet()
}
