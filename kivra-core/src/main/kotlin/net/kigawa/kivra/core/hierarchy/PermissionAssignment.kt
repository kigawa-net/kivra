package net.kigawa.kivra.core.hierarchy

/** §7.3 の権限割り当て。main 由来の `permission`(assignable / grant / useBindAsExec / scopeFromDomain)を、
 * このブランチの [ExecPerm] / [BindPerm] で使えるように移したもの(ADR 0036 A-2c)。 */

/** [holder] に [perm] を [granter] が与えた記録。 */
data class Grant(val holder: BindPerm, val perm: ExecPerm, val granter: BindPerm)

/** [holder] が持つ範囲に [perm] があるときだけ true。範囲外は拒否。 */
fun assignable(holder: BindPerm, perm: ExecPerm): Boolean = perm in holder.permissions

/** Bind Perm は Exec Perm として使えないので、常に失敗する。 */
fun useBindAsExec(bind: BindPerm): Result<ExecPerm> =
    Result.failure(IllegalArgumentException("$bind cannot be used as an ExecPerm"))

/** Domain Bind Perm から Scoped Bind Perm は作れないので、常に失敗する (§7.6 の不変条件)。 */
fun scopeFromDomain(domain: DomainBindPerm): Result<ScopedBindPerm> =
    Result.failure(IllegalArgumentException("$domain cannot be turned into a Scoped binding"))

/** [granter] が [perm] を持つときだけ、[holder] への割り当てを記録する。 */
fun grant(holder: BindPerm, perm: ExecPerm, granter: BindPerm): Result<Grant> =
    if (assignable(granter, perm)) {
        Result.success(Grant(holder, perm, granter))
    } else {
        Result.failure(IllegalArgumentException("granter does not hold $perm"))
    }
