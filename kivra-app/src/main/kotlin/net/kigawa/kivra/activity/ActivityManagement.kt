package net.kigawa.kivra.activity

/** The operation name that marks an [Activity] as holding a Root Operation. */
const val ROOT_OPERATION_NAME = "root"

/** An action one [Activity] takes on another, one row of the management table (§3.4). */
enum class ManagementAction {
    CREATE_CHILD,
    MODIFY_CHILD,
    DELETE_CHILD,
    CREATE_OWN_ORDER,
    MODIFY_OWN_ORDER,
    DELETE_OWN_ORDER,
    MODIFY_SELF,
    MODIFY_PARENT,
    MODIFY_SIBLING,
}

/** The result of [canManage]. */
enum class ManagementDecision { ALLOW, REQUIRE_PARENT_APPROVAL, DENY }

/**
 * Judges whether [actor] may take [action] on [target] (§3.4). Pure: no side effects, no I/O.
 *
 * Self-modification needs parent approval unless the actor holds a Root Operation.
 * Modifying a parent or a sibling is always denied.
 */
fun canManage(actor: Activity, target: Activity, action: ManagementAction): ManagementDecision =
    when (action) {
        ManagementAction.CREATE_CHILD,
        ManagementAction.MODIFY_CHILD,
        ManagementAction.DELETE_CHILD,
        ManagementAction.CREATE_OWN_ORDER,
        ManagementAction.MODIFY_OWN_ORDER,
        ManagementAction.DELETE_OWN_ORDER -> ManagementDecision.ALLOW
        ManagementAction.MODIFY_SELF -> when {
            actor.id != target.id -> ManagementDecision.DENY
            actor.holdsRootOperation() -> ManagementDecision.ALLOW
            else -> ManagementDecision.REQUIRE_PARENT_APPROVAL
        }
        ManagementAction.MODIFY_PARENT,
        ManagementAction.MODIFY_SIBLING -> ManagementDecision.DENY
    }

private fun Activity.holdsRootOperation(): Boolean = operation?.name == ROOT_OPERATION_NAME
