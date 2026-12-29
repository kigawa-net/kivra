package net.kigawa.kivra.ui

import net.kigawa.kivra.ui.api.ApiHierarchyPerm

/**
 * 権限の一括入力の構文 (作成フォーム用)。1行1権限:
 *
 * ```
 * resource: action1,action2 | constraint1,constraint2
 * ```
 *
 * - 空行と `#` 始まりの行は読み飛ばす。
 * - 制約 (`| ...`) は任意。resource・action・制約は空にできず 256 文字以内。
 * - 検証は形のみ。範囲の検証 (covers) と割当の可否はサーバーが行う。
 */
fun parsePermLines(text: String): Pair<List<ApiHierarchyPerm>, String?> {
    val perms = mutableListOf<ApiHierarchyPerm>()
    text.lines().forEachIndexed { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val row = index + 1
        val mainAndConstraints = line.split("|", limit = 2).map { it.trim() }
        if (mainAndConstraints.size == 2 && mainAndConstraints[1].isEmpty()) {
            return Pair(emptyList(), "${row}行目: 制約が空です。")
        }
        val main = mainAndConstraints[0]
        val resourceAndActions = main.split(":", limit = 2).map { it.trim() }
        if (resourceAndActions.size != 2) return Pair(emptyList(), "${row}行目: `resource: action1,action2` の形で入力してください。")
        val (resource, actionsRaw) = resourceAndActions
        if (resource.isEmpty() || resource.length > 256) return Pair(emptyList(), "${row}行目: resource が空か長すぎます。")
        val actions = actionsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (actions.isEmpty() || actions.any { it.length > 256 }) {
            return Pair(emptyList(), "${row}行目: action が空か長すぎます。")
        }
        val constraints = if (mainAndConstraints.size == 2) {
            mainAndConstraints[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        if (constraints.any { it.length > 256 }) return Pair(emptyList(), "${row}行目: 制約が長すぎます。")
        perms.add(ApiHierarchyPerm(resource, actions, constraints))
    }
    return Pair(perms, null)
}

/** 権限集合の表示 (resource:actions [constraints])。割当記録の対象リソースと制約の確認用。 */
fun bindingPermsText(perms: List<ApiHierarchyPerm>): String =
    perms.joinToString(" / ") { p ->
        "${p.resource}:${p.actions.joinToString("+")}" +
            (if (p.constraints.isNotEmpty()) " [${p.constraints.joinToString(",")}]" else "")
    }
