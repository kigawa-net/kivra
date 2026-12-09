package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyActivity

/*
 * Activity Graph (docs/design/19 §4.2) の配置の純粋ロジック。画面と ApiClient に依存しない。
 * 親子関係から木を作り、列 = 深さ、行 = 順序で格子に置く (深さ優先で葉に行番号を振り、親は子の中央)。
 *
 * - 親の無いもの (parentId が null) と、親が見当たらないもの (orphan) は根として扱う (API は全件を返すが、欠けに備える)。
 * - 子は名前・id 順 (安定)。閉路は辿らない (作成・更新 API では作れないが、念のため)。
 * - 空の一覧は空の配置。
 */

/** 格子上の位置。列 = 深さ、行 = 上からの順序。 */
data class GraphPoint(val col: Int, val row: Int)

/** 親から子への辺。 */
data class GraphEdge(val fromId: String, val toId: String)

/** 配置の結果。行数・列数は Canvas の大きさに使う。 */
data class ActivityGraphLayout(
    val positions: Map<String, GraphPoint>,
    val edges: List<GraphEdge>,
    val columns: Int,
    val rows: Int,
)

/** Activity の一覧を木として配置する。 */
fun layoutActivityGraph(activities: List<ApiHierarchyActivity>): ActivityGraphLayout {
    if (activities.isEmpty()) return ActivityGraphLayout(emptyMap(), emptyList(), 0, 0)
    val byId = activities.associateBy { it.id }
    val childrenOf = mutableMapOf<String, MutableList<ApiHierarchyActivity>>()
    val roots = mutableListOf<ApiHierarchyActivity>()
    for (activity in activities.sortedWith(compareBy({ it.name }, { it.id }))) {
        val parent = activity.parentId?.let { byId[it] }
        if (parent == null) roots.add(activity)
        else childrenOf.getOrPut(parent.id) { mutableListOf() }.add(activity)
    }
    // 子は名前順に揃える (roots は上で揃えた順、子は追加順が名前順になるとは限らないため)。
    for (children in childrenOf.values) children.sortWith(compareBy({ it.name }, { it.id }))

    val positions = mutableMapOf<String, GraphPoint>()
    val edges = mutableListOf<GraphEdge>()
    val visited = mutableSetOf<String>()
    var nextRow = 0

    fun visit(node: ApiHierarchyActivity, col: Int): Int {
        if (!visited.add(node.id)) return positions[node.id]?.row ?: nextRow
        val children = childrenOf[node.id].orEmpty().filter { it.id !in visited }
        if (children.isEmpty()) {
            val row = nextRow++
            positions[node.id] = GraphPoint(col, row)
            return row
        }
        val childRows = children.map { child ->
            edges.add(GraphEdge(node.id, child.id))
            visit(child, col + 1)
        }
        val row = (childRows.first() + childRows.last()) / 2
        positions[node.id] = GraphPoint(col, row)
        return row
    }

    for (root in roots) visit(root, 0)
    // 閉路だけで根が無い場合の残り (通常は起きない)。行だけ進める。
    for (activity in activities) {
        if (activity.id !in visited) {
            visit(activity, 0)
        }
    }
    val columns = (positions.values.maxOfOrNull { it.col } ?: -1) + 1
    // 親が子の中央に来るため、親の行が子の行と重なることがある。行数は葉の数 (nextRow) を使う。
    return ActivityGraphLayout(positions, edges, columns, nextRow)
}
