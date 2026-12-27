package net.kigawa.kivra.core.hierarchy

/**
 * 失効時のエンティティ側の巻き戻し連携 (§7.6: 上位の権限が失効したら派生も失効)。
 *
 * [PermissionManager] は割り当て記録の削除だけを行い、エンティティが保持する
 * 権限集合は残る。このサービスは消した割り当てごとに、対象エンティティの
 * 集合から該当の Exec Perm を取り除いて書き戻す。Task の巻き戻しで権限が
 * 減った場合、その Task の実行中 (RUNNING) の Run には停止要求を出す
 * (RUNNING → CANCELLING。2026-12-19 に確定。停止完了は exkes の停止確認後に
 * CANCELLED となる。失効した権限での実行継続を防ぐ (§19 権限失効))。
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
        /** 巻き戻しで権限を失った Task の、今回停止要求を出した (CANCELLING に移した) RUNNING の Run。 */
        val stoppedRuns: List<TaskRunId> = emptyList(),
    )

    fun revoke(granterRef: EntityRef, targetRef: EntityRef): Result {
        val revoked = permissions.revokeDetailed(granterRef, targetRef)
        val stripped = mutableListOf<EntityRef>()
        for (binding in revoked) {
            if (strip(binding)) stripped.add(binding.target)
        }
        return Result(revoked, stripped, requestStopRuns(stripped))
    }

    /**
     * [revoke] の影響を、割り当て・エンティティ・Run のいずれも変更せずに返す (失効影響の表示用)。
     * revoked / stripped / stoppedRuns の意味は [Result] と同じ。RUNNING の Run は停止対象として数えるだけで移さない。
     */
    fun preview(granterRef: EntityRef, targetRef: EntityRef): Result {
        val revoked = permissions.revokeImpact(granterRef, targetRef)
        val stripped = revoked.mapNotNull { binding -> binding.target.takeIf { wouldStrip(binding) } }.distinct()
        val stoppedRuns = mutableListOf<TaskRunId>()
        val runMgr = runs
        if (runMgr != null) {
            for (target in stripped) {
                if (target is EntityRef.Task) {
                    for (run in runMgr.runsOf(target.id)) {
                        if (run.status == TaskRunStatus.RUNNING && run.id !in stoppedRuns) {
                            stoppedRuns.add(run.id)
                        }
                    }
                }
            }
        }
        return Result(revoked, stripped, stoppedRuns)
    }

    /**
     * 巻き戻しで権限を失った Task の実行中 Run に停止要求を出す (RUNNING → CANCELLING)。
     * 停止完了 (CANCELLED) は exkes の停止確認後 ([TaskRunManager.finish] 経由) に確定する
     * (2026-12-19: 停止要求と停止完了を区別)。終端済みの Run には触れない。
     * 剥がした権限での実行継続は、拒否された新規の権限使用とともに防ぐ (§19 権限失効)。
     */
    private fun requestStopRuns(stripped: List<EntityRef>): List<TaskRunId> {
        val runMgr = runs ?: return emptyList()
        val stopped = mutableListOf<TaskRunId>()
        for (target in stripped) {
            if (target is EntityRef.Task) {
                for (run in runMgr.runsOf(target.id)) {
                    if (run.status == TaskRunStatus.RUNNING &&
                        runMgr.requestStop(run.id) is Decision.Allowed
                    ) {
                        stopped.add(run.id)
                    }
                }
            }
        }
        return stopped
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

    /** [strip] と同じ条件を、何も書き換えずに判定する。 */
    private fun wouldStrip(binding: PermissionBinding): Boolean {
        val perms = binding.perms
        if (perms.isEmpty()) return false
        return when (val target = binding.target) {
            is EntityRef.Activity -> {
                val current = activities.get(target.id) ?: return false
                current.domainBindPerms.any { b -> b.permissions.any { it in perms } } ||
                    current.scopedBindPerms.any { b -> b.permissions.any { it in perms } }
            }
            is EntityRef.Order -> {
                val current = orders.get(target.id) ?: return false
                current.domainBindPerms.any { b -> b.permissions.any { it in perms } } ||
                    current.scopedBindPerms.any { b -> b.permissions.any { it in perms } }
            }
            is EntityRef.Task -> {
                val current = tasks.get(target.id) ?: return false
                current.execPerms.any { it in perms }
            }
        }
    }

    private fun <T : BindPerm> pruneBinds(
        binds: Set<T>,
        revoked: Set<ExecPerm>,
        wrap: (Set<ExecPerm>) -> T,
    ): Set<T> = binds.map { wrap(it.permissions - revoked) }.filter { it.permissions.isNotEmpty() }.toSet()
}
