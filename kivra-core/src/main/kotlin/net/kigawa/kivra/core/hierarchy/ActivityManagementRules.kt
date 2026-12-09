package net.kigawa.kivra.core.hierarchy

/**
 * §3.4 の Activity 管理表。main 由来の `activity.canManage` を、このブランチの [Activity](型付き ID、状態は enum、
 * Operation は非 null)で判定できるように移したもの(ADR 0036 A-2c)。
 *
 * 純粋関数。ここでは I/O も承認の記録もしない。
 */
const val ROOT_OPERATION_NAME = "root"

/** ある [Activity] が別の [Activity] に取る操作 (§3.4 の管理表の行)。 */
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

enum class ManagementDecision { ALLOW, REQUIRE_PARENT_APPROVAL, DENY }

/**
 * [actor] が [target] に [action] を行えるかを判定する (§3.4)。
 *
 * - 子 Activity・自身の Order への操作は許可。
 * - 自己改変は Root Operation を持つ場合だけ許可、それ以外は親の承認を要する。
 * - 親・兄弟の改変は常に拒否。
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

private fun Activity.holdsRootOperation(): Boolean = operation.kind == ROOT_OPERATION_NAME
