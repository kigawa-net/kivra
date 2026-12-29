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

/** 最後に選んだプロジェクトの id。無い・読めないときは null。 */
internal fun loadLastProjectId(): String? = storageGet(LAST_PROJECT_KEY).takeIf { it.isNotEmpty() }

/** 最後に選んだプロジェクトの id を覚える。 */
internal fun saveLastProjectId(projectId: String) = storageSet(LAST_PROJECT_KEY, projectId)

private const val SHELL_LAYOUT_KEY = "kivra.shellLayout"
private const val WORKSPACE_TABS_KEY = "kivra.workspaceTabs"

/** Workspace Shell の開閉状態の保存形。無い・読めないときは空。 */
internal fun loadShellLayout(): String = storageGet(SHELL_LAYOUT_KEY)

/** Workspace Shell の開閉状態を覚える。 */
internal fun saveShellLayout(encoded: String) = storageSet(SHELL_LAYOUT_KEY, encoded)

/** Workspace のタブの保存形。無い・読めないときは空。 */
internal fun loadWorkspaceTabs(): String = storageGet(WORKSPACE_TABS_KEY)

/** Workspace のタブを覚える。 */
internal fun saveWorkspaceTabs(encoded: String) = storageSet(WORKSPACE_TABS_KEY, encoded)

/**
 * 修飾キー(Ctrl/Cmd)+キーの通知を登録する。ブラウザと競合する組み合わせ(Ctrl+J のダウンロード等)は
 * preventDefault してから呼ぶ。入力欄での通常の文字入力には触らない(修飾キー付きだけを拾う)。
 */
@JsFun("(listener) => { window.addEventListener('keydown', (e) => { if ((e.ctrlKey || e.metaKey) && ['b', 'j', 'p', 'k'].includes(e.key.toLowerCase())) { e.preventDefault(); listener(e.key.toLowerCase()); } }); }")
internal external fun addModifiedKeyListener(listener: (String) -> Unit)

/*
 * ライト / ダーク (確定 UI 仕様)。ブラウザの prefers-color-scheme に追従する。
 * 取得できない環境ではライトとして扱う。
 */
@JsFun("() => !!(window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches)")
internal external fun prefersDarkScheme(): Boolean

@JsFun("(listener) => { if (!window.matchMedia) return; window.matchMedia('(prefers-color-scheme: dark)').addEventListener('change', (e) => listener(e.matches)); }")
internal external fun addDarkSchemeListener(listener: (Boolean) -> Unit)

/*
 * Hierarchy の変更通知 (SSE、docs/design/19 §6.4)。イベントを受けたら onRefresh を呼ぶ。
 * 接続状態は onStatus("open" | "error") で返す。未対応/切断時は既存のポーリングが更新を続ける。
 * 同じページで再接続するときは前の EventSource を閉じる。
 */
@JsFun("""(onRefresh, onStatus) => {
  try {
    if (window.__kivraHierarchyEvents) { window.__kivraHierarchyEvents.close(); }
    if (typeof EventSource === 'undefined') { onStatus('unsupported'); return; }
    const es = new EventSource('/api/hierarchy/events');
    window.__kivraHierarchyEvents = es;
    es.addEventListener('ready', () => onStatus('open'));
    es.addEventListener('refresh', () => { onStatus('open'); onRefresh(); });
    es.onerror = () => onStatus('error');
  } catch (e) {
    onStatus('error');
  }
}""")
internal external fun connectHierarchyEvents(onRefresh: () -> Unit, onStatus: (String) -> Unit)
