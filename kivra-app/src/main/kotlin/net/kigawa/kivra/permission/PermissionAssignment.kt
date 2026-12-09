package net.kigawa.kivra.permission

/** A record that [holder] was given [perm] by [granter]. */
data class Grant(val holder: BindPerm, val perm: ExecPerm, val granter: BindPerm)

/** True only when [perm] lies within the range [holder] holds. Anything outside is refused. */
fun assignable(holder: BindPerm, perm: ExecPerm): Boolean = perm in holder.execPerms

/** A [BindPerm] is never usable as an [ExecPerm], so this always fails. */
fun useBindAsExec(bind: BindPerm): Result<ExecPerm> =
    Result.failure(IllegalArgumentException("$bind cannot be used as an ExecPerm"))

/** A [BindPerm.Domain] never yields a [BindPerm.Scoped], so this always fails. */
fun scopeFromDomain(domain: BindPerm.Domain): Result<BindPerm.Scoped> =
    Result.failure(IllegalArgumentException("$domain cannot be turned into a Scoped binding"))

/** Assigns [perm] to [holder], recording [granter]. Fails unless [granter] itself holds [perm]. */
fun grant(holder: BindPerm, perm: ExecPerm, granter: BindPerm): Result<Grant> =
    if (assignable(granter, perm)) {
        Result.success(Grant(holder, perm, granter))
    } else {
        Result.failure(IllegalArgumentException("granter does not hold $perm"))
    }
