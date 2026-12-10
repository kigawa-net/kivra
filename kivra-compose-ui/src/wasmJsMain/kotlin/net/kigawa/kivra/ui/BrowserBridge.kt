package net.kigawa.kivra.ui

/*
 * ブラウザの時刻・表示状態・再読み込みとの接続。kotlinx-browser を増やさず @JsFun で直接呼ぶ(LocationHash.kt と同じ方針)。
 */

/** 現在時刻(エポックのミリ秒)。 */
@JsFun("() => Date.now()")
internal external fun nowMillis(): Double

/** ページが隠れているか(タブが背面など)。隠れている間は定期更新を止める。 */
@JsFun("() => document.hidden === true")
internal external fun isDocumentHidden(): Boolean

/** 時刻を端末の地域の `HH:MM:SS`(ja-JP)で返す。旧 UI の fmtClock と同じ。 */
@JsFun("(ms) => new Date(ms).toLocaleTimeString('ja-JP')")
internal external fun formatClock(ms: Double): String

/** ページを読み直す(サインインのやり直し)。ボタンからだけ呼ぶ。 */
@JsFun("() => { window.location.reload(); }")
internal external fun reloadPage()

/*
 * 最後に選んだプロジェクトの id(この端末のブラウザだけの記憶)。未割り当ての URL を開いたときの行き先に使う。
 * 保存できない・読めない(プライベートウインドウ、サイトデータの無効化など)ときは空として扱い、何も壊さない。
 */
@JsFun("(key) => { try { return window.localStorage.getItem(key) || ''; } catch (e) { return ''; } }")
internal external fun storageGet(key: String): String

@JsFun("(key, value) => { try { window.localStorage.setItem(key, value); } catch (e) { } }")
internal external fun storageSet(key: String, value: String)

private const val LAST_PROJECT_KEY = "kivra.lastProjectId"
private const val SHELL_LAYOUT_KEY = "kivra.shellLayout"
private const val WORKSPACE_TABS_KEY = "kivra.workspaceTabs"

/** 最後に選んだプロジェクトの id。無い・読めないときは null。 */
internal fun loadLastProjectId(): String? = storageGet(LAST_PROJECT_KEY).takeIf { it.isNotEmpty() }

/** 最後に選んだプロジェクトの id を覚える。 */
internal fun saveLastProjectId(projectId: String) = storageSet(LAST_PROJECT_KEY, projectId)

/** シェルの開閉状態の保存形。無い・読めないときは空。 */
internal fun loadShellLayout(): String = storageGet(SHELL_LAYOUT_KEY)

/** シェルの開閉状態を覚える。 */
internal fun saveShellLayout(encoded: String) = storageSet(SHELL_LAYOUT_KEY, encoded)

/** Workspace タブの保存形。無い・読めないときは空。 */
internal fun loadWorkspaceTabs(): String = storageGet(WORKSPACE_TABS_KEY)

/** Workspace タブを覚える。 */
internal fun saveWorkspaceTabs(encoded: String) = storageSet(WORKSPACE_TABS_KEY, encoded)

/**
 * シェルのショートカット通知を登録する (Ctrl/Cmd + キー)。ブラウザと競合しない B/J/P/K だけを返す。
 * 登録は一度だけ。戻り値の小文字キーを listener に渡す。
 */
@JsFun("(listener) => { window.addEventListener('keydown', (e) => { if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey) { var k = (e.key || '').toLowerCase(); if (k === 'b' || k === 'j' || k === 'p' || k === 'k') { e.preventDefault(); listener(k); } } }); }")
internal external fun addShellKeyListener(listener: (String) -> Unit)
