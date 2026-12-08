package net.kigawa.kivra.permission

/** A single permission to perform [action] on [resource], optionally narrowed by [constraints]. */
data class ExecPerm(val resource: String, val action: String, val constraints: Map<String, String> = emptyMap())

/** A permission binding that grants a set of [ExecPerm]s. */
sealed interface BindPerm {
    val execPerms: Set<ExecPerm>

    /** A binding that applies across the whole domain. */
    data class Domain(override val execPerms: Set<ExecPerm>) : BindPerm

    /** A binding that applies only within a scope. */
    data class Scoped(override val execPerms: Set<ExecPerm>) : BindPerm
}
