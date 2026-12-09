package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §7 Permission Manager の中核。
 *
 * §7.3 の検証 ([checkBindAssignment]) を通過した割り当てだけを記録し (§7.6)、
 * 上位の権限が失効したら派生した割り当ても連鎖して失効させる。
 * エンティティ側の権限集合の更新は各 Manager が行う。ここでは割り当ての
 * 記録と失効範囲の決定だけを扱う。
 */
data class PermissionBinding(
    val id: BindingId?,
    val granter: EntityRef,
    val target: EntityRef,
    val assignment: BindAssignment,
    val perms: Set<ExecPerm>,
)

interface BindingStore {
    fun record(binding: PermissionBinding): PermissionBinding
    fun remove(id: BindingId): Boolean
    fun get(id: BindingId): PermissionBinding?
    fun byTarget(target: EntityRef): List<PermissionBinding>
    fun grantedBy(granter: EntityRef): List<PermissionBinding>
}

class PermissionManager(private val bindings: BindingStore) {
    fun bindingsFor(target: EntityRef): List<PermissionBinding> = bindings.byTarget(target)

    /**
     * §7.3 の範囲検証を通過した割り当てを記録する。範囲超過は拒否し、何も記録しない。
     */
    fun grant(
        granter: BindPermHolder,
        granterRef: EntityRef,
        targetRef: EntityRef,
        assignment: BindAssignment,
        requested: Set<ExecPerm>,
    ): Decision {
        val d = checkBindAssignment(granter, assignment, requested)
        if (d is Decision.Refused) return d
        bindings.record(PermissionBinding(null, granterRef, targetRef, assignment, requested))
        return allowed()
    }

    /**
     * §7.6 の失効カスケード。granter -> target の直接割り当てを消し、
     * target が付与者となった割り当てを再帰的に消す。返値は消した件数。
     * 対応する割り当てが無ければ 0 (何もしない)。
     */
    fun revoke(granterRef: EntityRef, targetRef: EntityRef): Int =
        revokeDetailed(granterRef, targetRef).size

    /**
     * [revoke] と同じ走査で、消した割り当ての一覧を返す。
     * [RevocationService] がエンティティ側の権限集合の巻き戻しに使う。
     */
    fun revokeDetailed(granterRef: EntityRef, targetRef: EntityRef): List<PermissionBinding> {
        val removed = mutableListOf<PermissionBinding>()
        val queue = ArrayDeque<Pair<EntityRef, EntityRef>>()
        queue.add(granterRef to targetRef)
        val visited = mutableSetOf<Pair<EntityRef, EntityRef>>()
        while (queue.isNotEmpty()) {
            val (g, t) = queue.removeFirst()
            if (!visited.add(g to t)) continue
            for (b in bindings.byTarget(t).filter { it.granter == g }) {
                val id = b.id ?: continue
                if (bindings.remove(id)) removed.add(b)
            }
            for (b in bindings.grantedBy(t)) {
                queue.add(t to b.target)
            }
        }
        return removed
    }
}
