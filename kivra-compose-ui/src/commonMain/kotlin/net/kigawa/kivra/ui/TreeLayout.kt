package net.kigawa.kivra.ui

/**
 * Activity Graph の配置 (docs/design/19 §4.2)。深さを x、葉の順序を y に取る
 * tidy 配置の最小実装。Compose に依存しない純粋関数で、Canvas は結果を写すだけ。
 *
 * - 入力順を保つ (子の並び・ルートの並びは入力の順)。
 * - 親の行は最初と最後の子の中央。葉は採番順に行を取る。
 * - 集合に無い親を持つノードはルート扱い。循環は検出して葉として置き、止まらない。
 */
data class TreePoint(val depth: Int, val row: Int)

fun layoutActivityTree(nodes: List<Pair<String, String?>>): Map<String, TreePoint> {
    val ids = nodes.map { it.first }.toSet()
    val children = mutableMapOf<String, MutableList<String>>()
    val roots = mutableListOf<String>()
    for ((id, parent) in nodes) {
        if (parent != null && parent in ids) {
            children.getOrPut(parent) { mutableListOf() }.add(id)
        } else {
            roots.add(id)
        }
    }
    val pos = mutableMapOf<String, TreePoint>()
    var nextRow = 0
    val visiting = mutableSetOf<String>()

    fun visit(id: String, depth: Int) {
        if (id in pos) return
        if (id in visiting) {
            // 循環: 葉として置いて打ち切る。
            pos[id] = TreePoint(depth, nextRow++)
            return
        }
        val kids = children[id].orEmpty()
        if (kids.isEmpty()) {
            pos[id] = TreePoint(depth, nextRow++)
            return
        }
        visiting.add(id)
        kids.forEach { visit(it, depth + 1) }
        visiting.remove(id)
        val first = pos[kids.first()]!!.row
        val last = pos[kids.last()]!!.row
        pos[id] = TreePoint(depth, (first + last) / 2)
    }

    roots.forEach { visit(it, 0) }
    // 到達不能ノード (ルートから辿れない残り) は末尾に置く。
    nodes.forEach { (id, _) -> if (id !in pos) visit(id, 0) }
    return pos
}
