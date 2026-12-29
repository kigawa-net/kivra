package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §7 権限モデル。
 *
 * - Exec Perm: リソースに対する実際の操作権限。Task のみが保持する。
 * - Bind Perm: 権限を他のエンティティに割り当てる権限。Activity と Order が保持する。
 * - Domain Bind Perm: 自身の管理領域で使用できる Bind Perm。
 * - Scoped Bind Perm: 子エンティティに引き継げる Bind Perm。
 *
 * 不変条件 (§7.6):
 * - Bind Perm は Exec Perm として使用できない (型で分離)。
 * - Domain Bind Perm から Scoped Bind Perm を生成できない (変換 API を持たない)。
 * - 保持する権限の範囲を超えた割り当ては拒否する ([covers] で検証)。
 * - Message による権限取得、自己改変による権限拡張はこの層では扱わない
 *   (取得経路は Bind のみ。検証は PermissionManager の責務)。
 */
data class ResourceRef(val value: String) {
    init { require(value.isNotBlank()) { "resource must not be blank" } }
}

data class ExecPerm(
    val resource: ResourceRef,
    val actions: Set<String>,
    val constraints: Set<String> = emptySet(),
) {
    init {
        require(actions.isNotEmpty()) { "actions must not be empty" }
        require(actions.all { it.isNotBlank() }) { "actions must not contain blank" }
    }
}

sealed interface BindPerm {
    val permissions: Set<ExecPerm>
}

data class DomainBindPerm(override val permissions: Set<ExecPerm>) : BindPerm
data class ScopedBindPerm(override val permissions: Set<ExecPerm>) : BindPerm

interface BindPermHolder {
    val domainBindPerms: Set<DomainBindPerm>
    val scopedBindPerms: Set<ScopedBindPerm>
}

interface ExecPermHolder {
    val execPerms: Set<ExecPerm>
}

/** 全 Bind Perm がカバーする Exec Perm の集合。 */
fun BindPermHolder.allBoundExecPerms(): Set<ExecPerm> =
    domainBindPerms.flatMap { it.permissions }.toSet() +
        scopedBindPerms.flatMap { it.permissions }.toSet()

/** Scoped Bind Perm がカバーする Exec Perm の集合 (子への継承可能範囲)。 */
fun BindPermHolder.scopedExecPerms(): Set<ExecPerm> =
    scopedBindPerms.flatMap { it.permissions }.toSet()

/** Domain Bind Perm がカバーする Exec Perm の集合 (自身の管理領域)。 */
fun BindPermHolder.domainExecPerms(): Set<ExecPerm> =
    domainBindPerms.flatMap { it.permissions }.toSet()

/**
 * [requested] の各 ExecPerm が [granted] のいずれかに包含されるか。
 * 包含条件: 同一 resource、かつ actions が部分集合、かつ付与側の制約が
 * 要求側にすべて含まれる (要求側が同等以上に厳しい条件を受け入れる場合のみ可)。
 *
 * 確定ルール (2026-12-11 に確定宣言。§19 の一部)。全検証経路
 * (作成・改変・委譲・standalone 付与) で強制する。
 */
fun covers(granted: Set<ExecPerm>, requested: Set<ExecPerm>): Boolean =
    requested.all { req ->
        granted.any { g ->
            g.resource == req.resource &&
                req.actions.all { it in g.actions } &&
                g.constraints.all { it in req.constraints }
        }
    }

/**
 * 保持している Exec Perm を「利用」してよいかの判定 (§19 権限失効: 失効後は新規の権限利用を拒否する、2026-12-19 確定)。
 * [holder].execPerms が [requested] を覆っているときだけ許可し、そうでなければ [Refusal.EXCEEDS_HELD_PERMS] で拒否する (fail-closed)。
 * 失効の巻き戻し ([RevocationService]) は保持集合から該当の Exec Perm をその場で取り除くため、
 * 失効直後から新しい利用は即座に拒否される (実行中の Run は [TaskRunStatus.CANCELLING] へ移す)。
 */
fun checkExecPermUse(holder: ExecPermHolder, requested: Set<ExecPerm>): Decision =
    if (covers(holder.execPerms, requested)) allowed() else refused(Refusal.EXCEEDS_HELD_PERMS)
