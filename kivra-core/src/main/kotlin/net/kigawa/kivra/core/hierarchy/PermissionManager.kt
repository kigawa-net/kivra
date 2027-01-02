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

    /** このエンティティが付与元になっている割り当て (委譲先の確認用、docs/design/19 §4.4)。 */
    fun bindingsGrantedBy(granter: EntityRef): List<PermissionBinding> = bindings.grantedBy(granter)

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

    /**
     * [revokeDetailed] と同じ走査で、消される割り当ての一覧を変更せずに返す (失効影響のプレビュー)。
     * 呼び出し側の表示用。実際の失効は [revokeDetailed] / [RevocationService.revoke] が行う。
     */
    fun revokeImpact(granterRef: EntityRef, targetRef: EntityRef): List<PermissionBinding> {
        val matched = mutableListOf<PermissionBinding>()
        val queue = ArrayDeque<Pair<EntityRef, EntityRef>>()
        queue.add(granterRef to targetRef)
        val visited = mutableSetOf<Pair<EntityRef, EntityRef>>()
        while (queue.isNotEmpty()) {
            val (g, t) = queue.removeFirst()
            if (!visited.add(g to t)) continue
            for (b in bindings.byTarget(t).filter { it.granter == g }) {
                if (b.id == null) continue
                matched.add(b)
            }
            for (b in bindings.grantedBy(t)) {
                queue.add(t to b.target)
            }
        }
        return matched
    }

    /**
     * エンティティの削除に伴う割り当て記録の掃除。対象が granter または target の
     * 行をすべて消す (standalone grant の行も含む)。
     * 削除ガード (子・所属・参照が残れば削除不可) により、削除対象が granter の
     * 割当先が残っていることはなく、target 側は対象自身が消えるため、派生権限の
     * 巻き戻しと連鎖失効は不要 (2027-01-02 確定、design/18 確定表 #10)。
     */
    fun purgeEntity(entity: EntityRef): Int = bindings.purgeEntity(entity)
}

/**
 * [PermissionManager.purgeEntity] の実体。[BindingStore] だけあれば使えるため、
 * 各 Manager の削除経路からも直接呼べる。
 */
fun BindingStore.purgeEntity(entity: EntityRef): Int {
    var removed = 0
    for (b in byTarget(entity)) {
        val id = b.id ?: continue
        if (remove(id)) removed++
    }
    for (b in grantedBy(entity)) {
        val id = b.id ?: continue
        if (remove(id)) removed++
    }
    return removed
}
