package net.kigawa.kivra.ui

import androidx.compose.ui.graphics.Color
import net.kigawa.kivra.ui.api.ApiHierarchyActivity
import net.kigawa.kivra.ui.api.ApiHierarchyOrder
import net.kigawa.kivra.ui.api.ApiHierarchyTask

/*
 * Activity 中心の UI のための純粋ロジック (確定 UI 仕様):
 * - 左の Activity Tree (Root Operation からの再帰的な木)
 * - Activity 種別の色 (USER 青 / AI 紫 / SYSTEM オレンジ)
 * - Order Tree と Task Tree は別々の階層 (親子の深さ付き)
 */

/** Activity 種別の表示色。USER 青 / AI 紫 / SYSTEM オレンジ、未知は灰色。 */
fun activityTypeColor(type: String): Color = when (type.uppercase()) {
    "USER" -> Color(0xFF2563EB)
    "AI" -> Color(0xFF818CF8)
    "SYSTEM" -> Color(0xFFD97706)
    else -> Color(0xFF64748B)
}

/** Activity 種別の表示名。知らない値はそのまま返す。 */
fun activityTypeLabel(type: String): String = when (type.uppercase()) {
    "USER" -> "USER"
    "AI" -> "AI"
    "SYSTEM" -> "SYSTEM"
    else -> type
}

/** Activity Tree の 1 行。深さは Root Operation が 0。 */
data class ActivityTreeRow(val activity: ApiHierarchyActivity, val level: Int)

/**
 * Root Operation からの再帰的な Activity Tree。入力順を保つ (子の並びも入力順)。
 * 親が一覧に無いノード・循環は最上位として扱い、どの根からも届かないノードは末尾に出す。
 */
fun activityTreeRows(activities: List<ApiHierarchyActivity>): List<ActivityTreeRow> {
    val ids = activities.mapTo(HashSet()) { it.id }
    val children = HashMap<String, MutableList<ApiHierarchyActivity>>()
    val roots = mutableListOf<ApiHierarchyActivity>()
    for (a in activities) {
        val parent = a.parentId?.takeIf { it in ids && it != a.id }
        if (parent == null) roots.add(a) else children.getOrPut(parent) { mutableListOf() }.add(a)
    }
    val out = mutableListOf<ActivityTreeRow>()
    val seen = HashSet<String>()
    fun walk(a: ApiHierarchyActivity, level: Int) {
        if (!seen.add(a.id)) return
        out.add(ActivityTreeRow(a, level))
        children[a.id].orEmpty().forEach { walk(it, level + 1) }
    }
    roots.forEach { walk(it, 0) }
    activities.forEach { walk(it, 0) }
    return out
}

/** Order / Task の木の 1 行。深さは最上位を 0。 */
data class HierarchyTreeRow(val id: String, val parentId: String?, val label: String, val status: String, val revision: Long, val level: Int)

private fun treeRowsOf(
    nodes: List<Triple<String, String?, String>>,
    statuses: (String) -> Pair<String, Long>,
    underId: String?,
): List<HierarchyTreeRow> {
    val ids = nodes.mapTo(HashSet()) { it.first }
    val children = HashMap<String, MutableList<Triple<String, String?, String>>>()
    val roots = mutableListOf<Triple<String, String?, String>>()
    for (n in nodes) {
        val parent = n.second?.takeIf { it in ids && it != n.first }
        if (parent == null) roots.add(n) else children.getOrPut(parent) { mutableListOf() }.add(n)
    }
    val out = mutableListOf<HierarchyTreeRow>()
    val seen = HashSet<String>()
    fun walk(n: Triple<String, String?, String>, level: Int) {
        if (!seen.add(n.first)) return
        val (status, revision) = statuses(n.first)
        out.add(HierarchyTreeRow(n.first, n.second, n.third, status, revision, level))
        children[n.first].orEmpty().forEach { walk(it, level + 1) }
    }
    if (underId == null) {
        roots.forEach { walk(it, 0) }
        nodes.forEach { walk(it, 0) }
    } else {
        val start = nodes.firstOrNull { it.first == underId }
        if (start != null) walk(start, 0)
    }
    return out
}

/** Order の木 (Activity 配下)。[underId] を指定するとその Order の部分木だけを深さ 0 から返す。 */
fun hierarchyOrderTreeRows(orders: List<ApiHierarchyOrder>, underId: String? = null): List<HierarchyTreeRow> {
    val byId = orders.associateBy { it.id }
    return treeRowsOf(orders.map { Triple(it.id, it.parentId, it.title) }, { id ->
        val o = byId[id]
        (o?.status ?: "") to (o?.revision ?: 0L)
    }, underId)
}

/** Task の木 (Order 配下)。[underId] を指定するとその Task の部分木だけを深さ 0 から返す。 */
fun hierarchyTaskTreeRows(tasks: List<ApiHierarchyTask>, underId: String? = null): List<HierarchyTreeRow> {
    val byId = tasks.associateBy { it.id }
    return treeRowsOf(tasks.map { Triple(it.id, it.parentId, it.title) }, { id ->
        val t = byId[id]
        (t?.status ?: "") to (t?.revision ?: 0L)
    }, underId)
}

/** Activities 配下の画面が指す Activity の ID (左の Activity Tree の選択表示に使う)。 */
fun activityContextIdOf(route: Route): String? = when (route) {
    is Route.ActivityDetail -> route.activityId
    is Route.HierarchyOrderDetail -> route.activityId
    is Route.HierarchyTaskDetail -> route.activityId
    is Route.HierarchyRunDetail -> route.activityId
    else -> null
}

/**
 * Root Operation (親のいない Activity) の既定の選択先。`#/activities` の中央に置く画面を決める。
 * 通常モードの一覧は選択中 User Activity の部分木だけなので、一覧に親が無い最上位の Activity
 * (選択中 User Activity 自身) を Root として扱う。複数あるときは名前→ID の順で最初の 1 つを選ぶ
 * (サーバーの一覧順に依存しない)。
 */
fun rootActivityOf(activities: List<ApiHierarchyActivity>): ApiHierarchyActivity? {
    val ids = activities.mapTo(HashSet()) { it.id }
    return activities
        .filter { it.parentId == null || it.parentId !in ids }
        .minWithOrNull(compareBy({ it.name }, { it.id }))
}
