package net.kigawa.kivra.core.hierarchy

import kotlin.test.Test
import kotlin.test.assertEquals

/** The §3.4 management table as [canManage] judges it (main の ActivityManagementTest を型付きモデルに合わせたもの). */
class ActivityManagementTest {
    private val parent = activity(id = "parent", parentId = null)
    private val actor = activity(id = "actor", parentId = "parent")
    private val sibling = activity(id = "sibling", parentId = "parent")
    private val child = activity(id = "child", parentId = "actor")

    @Test
    fun childAndOwnOrderActionsAreAllowed() {
        for (action in listOf(
            ManagementAction.CREATE_CHILD,
            ManagementAction.MODIFY_CHILD,
            ManagementAction.DELETE_CHILD,
            ManagementAction.CREATE_OWN_ORDER,
            ManagementAction.MODIFY_OWN_ORDER,
            ManagementAction.DELETE_OWN_ORDER,
        )) {
            assertEquals(ManagementDecision.ALLOW, canManage(actor, child, action), action.name)
        }
    }

    @Test
    fun selfModificationRequiresParentApproval() {
        assertEquals(
            ManagementDecision.REQUIRE_PARENT_APPROVAL,
            canManage(actor, actor, ManagementAction.MODIFY_SELF),
        )
    }

    @Test
    fun rootOperationExemptsSelfModificationFromApproval() {
        val root = actor.copy(operation = OperationDefinition(ROOT_OPERATION_NAME))
        assertEquals(ManagementDecision.ALLOW, canManage(root, root, ManagementAction.MODIFY_SELF))
    }

    @Test
    fun modifySelfOfAnotherActivityIsDenied() {
        assertEquals(ManagementDecision.DENY, canManage(actor, parent, ManagementAction.MODIFY_SELF))
    }

    @Test
    fun modifyingParentOrSiblingIsDenied() {
        assertEquals(ManagementDecision.DENY, canManage(actor, parent, ManagementAction.MODIFY_PARENT))
        assertEquals(ManagementDecision.DENY, canManage(actor, sibling, ManagementAction.MODIFY_SIBLING))
    }

    private fun activity(id: String, parentId: String?) = Activity(
        id = ActivityId(id),
        parentId = parentId?.let { ActivityId(it) },
        type = ActivityType.AI,
        name = id,
        description = "",
        operation = OperationDefinition("noop"),
        domainBindPerms = emptySet(),
        scopedBindPerms = emptySet(),
        revision = 0,
        status = ActivityStatus.ACTIVE,
    )
}
