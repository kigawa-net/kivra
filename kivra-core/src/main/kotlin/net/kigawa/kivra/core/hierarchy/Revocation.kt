package net.kigawa.kivra.core.hierarchy

/**
 * 失効時のエンティティ側の巻き戻し連携 (§7.6: 上位の権限が失効したら派生も失効)。
 *
 * [PermissionManager] は割り当て記録の削除だけを行い、エンティティが保持する
 * 権限集合は残る。このサービスは消した割り当てごとに、対象エンティティの
 * 集合から該当の Exec Perm を取り除いて書き戻す。
 *
 * 巻き戻しは Control Plane の安全動作であり、対象の自己改変ではない。
 * そのため親の承認を要さず (承認要求なし)、Activity / Order は revision を
 * 進めて書き戻す (Task に revision は無い §5.3)。対象が存在しない・集合に
 * 変化がない場合は何も書かない。
 */
class RevocationService(
    private val permissions: PermissionManager,
    private val activities: ActivityStore,
    private val orders: OrderStore,
    private val tasks: TaskStore,
) {
    data class Result(
        val revoked: List<PermissionBinding>,
        val stripped: List<EntityRef>,
    )

    fun revoke(granterRef: EntityRef, targetRef: EntityRef): Result {
        val revoked = permissions.revokeDetailed(granterRef, targetRef)
        val stripped = mutableListOf<EntityRef>()
        for (binding in revoked) {
            if (strip(binding)) stripped.add(binding.target)
        }
        return Result(revoked, stripped)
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
                tasks.put(current.copy(execPerms = kept))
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
