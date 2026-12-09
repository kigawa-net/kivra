package net.kigawa.kivra.core.hierarchy

/**
 * 基本設計仕様 §4 Order。
 *
 * すべての Order は単一の Activity に所属する。子 Order も親 Order と
 * 同じ Activity に所属する (§4.1)。自己改変には例外なく親の承認が必要 (§4.3)。
 */
enum class OrderStatus { OPEN, IN_PROGRESS, COMPLETED, CANCELLED }

data class Order(
    val id: OrderId,
    val activityId: ActivityId,
    val parentId: OrderId?,
    val title: String,
    val description: String,
    val acceptanceCriteria: List<String>,
    override val domainBindPerms: Set<DomainBindPerm>,
    override val scopedBindPerms: Set<ScopedBindPerm>,
    val revision: Long,
    val status: OrderStatus,
) : BindPermHolder {
    init {
        require(title.isNotBlank()) { "order title must not be blank" }
        require(revision >= 0) { "revision must be >= 0" }
    }
}

val Order.isTopLevel: Boolean get() = parentId == null
