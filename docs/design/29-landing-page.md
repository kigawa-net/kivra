# 29. 公開ランディングページ (LP)

- 対応: ユーザー要件 (2027-01-02)「Kivra の公開ランディングページ（LP）」
- 前提: `docs/design/16-site-structure.md` (サイト構成)、`docs/design/19-control-center-ui.md` (UI)、
  `docs/design/20-plan-project.md` (Plan / Project)、`docs/design/23-acting-activity.md` (操作主体と特権モード)
- 状態: 実装済み (kivra-app の静的ページ + ルート)
- 日付: 2027-01-02

## 1. 目的と範囲

Kivra を初めて見る人に「人とAIが、同じ仕組みで活動する。」という訴求軸と、Activity の階層・Plan から実行へ・
権限/承認/予算による統制の仕組みを伝える公開ページを `/` に置く。アプリ本体 (Compose Wasm UI) とその API は
従来どおり `/ui/compose` と `/api/*` で、認証・Activities/Plans の二系統ナビ・権限仕様・URL は一切変えない。

## 2. 決定事項

| 項目 | 決定 |
|---|---|
| URL | `/` を LP にする (従来は `/ui/compose` へ 302)。`/ui` と `/ui/` の `/ui/compose` への 302 は変えない。`/ui/compose#/...` の直接リンクもそのまま。`/lp` と `/lp/` は `/` へ 302 |
| 配信 | `kivra-app/src/main/resources/lp/` の `index.html` / `landing.css` / `favicon.svg` を `LandingRoutes.kt` が配信する。`/lp/{file}` はこの 2 ファイル (CSS と SVG) の allowlist だけで、それ以外は 404 (リクエストのパスをファイルシステムに渡さない) |
| 登録条件 | `configureLandingRoutes()` は `KIVRA_AUTH_MODE` に関係なく常に登録する (API を呼ばない静的ページで、秘密もデータも無い)。`/ui/compose` などアプリのルートは従来どおり `KIVRA_AUTH_MODE` が有る場合だけ登録する |
| セキュリティ | JavaScript なし。CSS は同一オリジンの外部ファイルのみで、インライン style・インライン SVG の style 属性・イベントハンドラ属性は使わない。外部リソース (CDN・フォント・画像) への参照なし。フォームなし。CSP は `default-src 'none'; script-src 'none'; style-src 'self'; img-src 'self'; font-src 'self'; connect-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`、`X-Content-Type-Options: nosniff`、`Referrer-Policy: no-referrer`、HTML/CSS は `Cache-Control: no-store`、favicon は `public, max-age=86400` |
| リンク | 同一サイトの `/ui/compose` (アプリ・ログインの入口) とページ内アンカー (`#value` / `#how` / `#flow` / `#main`) のみ。ログイン・ログアウトの実装は oauth2-proxy / Keycloak / `/api/auth/*` の既存経路で、LP はそれらを変更しない |
| 公開経路 (dev) | k8s の `kivra-lp-ingress` (同じホスト、`/` は `Exact`、`/lp/` は `Prefix` → `kivra-svc:8080`) が oauth2-proxy を通さず kivra へ渡す。`/ui/compose`・`/api/*`・`/oauth2/*` は従来の `kivra-ingress` (oauth2-proxy 経由、`admin-panel:admin`) のまま |
| 内容の正確さ | 実装済みの機能だけを書く。料金・実績・顧客ロゴ・数値の宣伝文は置かない。プレビューは「画面構成のイメージ (実際のスクリーンショットではない)」と明記した図で、実画面のスクリーンショットと偽らない。ログインには運用権限が必要な限定公開であることを明記する |

## 3. ページ構成

`kivra-app/src/main/resources/lp/index.html` (日本語、`lang="ja"`, `viewport`) と `landing.css`。

| 節 | 内容 |
|---|---|
| ヘッダー | ブランド、主要セクションへのアンカー、アプリを開く (`/ui/compose`) |
| ファーストビュー | タグライン「人とAIが、同じ仕組みで活動する。」、説明、アプリを開く / 仕組みを見る、限定公開の注記、Activity ツリーの図 (User / AI / System の色分けと Order・Task・Run) |
| 主要な価値 (`#value`) | 4 項目: 同じ活動モデルを共有する / 計画から実行までつながる / 権限を委譲として設計する / 自律活動の境界を決める |
| 仕組み (`#how`) | Activity → Order → Task → Run → Artifact の構造図、Plan → Project・Activity の 2 レーンの図、統制の 4 層 (権限・承認・予算・操作モード) |
| 利用の流れ (`#flow`) | ログイン → 操作主体 → Plan → Order・Task の実行と統制の 4 ステップ、Compose UI の構成イメージ (3 ペイン・タブ・操作モード)、アプリへの CTA |
| フッター | ブランド、ページ内リンク、アプリを開く、限定公開の注記、著作権表記 |

図はすべて HTML/CSS とインライン SVG で描き、外部画像を持たない。装飾の SVG は `aria-hidden="true"`、Activity ツリーは
リストとして読める。見出しは h1 が 1 つで以降 h2/h3/h4 を階層どおりに使う。

## 4. レイアウトとアクセシビリティ

- モバイルファーストのレスポンシブ。960px 以下で 2 カラムを 1 カラムにし、構造図 (チェーン) は縦、760px 以下でヘッダーの
  セクションリンクを隠し (フッターの nav に残す)、480px 以下でカードを 1 列にする。
- `prefers-color-scheme: dark` に追従 (CSS 変数で配色を切り替える)。`prefers-reduced-motion: reduce` では
  スムーズスクロールとトランジションを無効化する。
- スキップリンク (`#main`)、`header` / `nav` / `main` / `footer` のランドマーク、`:focus-visible` のフォーカス表示、
  44px 前後のタップ領域、コントラスト比を確保した文字色。
- フォントはシステムの日本語フォントスタックを使い、Web フォントを読み込まない (追加の通信なし、オフラインでも同じ表示)。

## 5. テスト・確認

- `kivra-app` `LandingRoutesTest`: `/` の本文とヘッダー、CSS/SVG の配信とキャッシュ、allowlist 外の 404、`/lp`・`/lp/` の 302、
  HTML に script・インライン style・イベントハンドラ・外部参照が無いこと、見出しとアンカー、CSP の内容。
- `kivra-app` `UiRoutesTest`: `KIVRA_AUTH_MODE` 未設定で `/` は 200 (LP)、`/ui`・`/ui/compose` は 404。`configureUiRoutes()` 単体では `/` を登録しない。
- `RolesCoverageArchitectureTest`: `OPEN_ROUTES` に LP のルートを追加 (認証不要の公開ルートとして明示)。`PermissionsArchitectureTest` の公開ファイル一覧に `LandingRoutes.kt` を追加。
- 見た目はヘッドレス Chrome で 1440px / 768px / 390px とダークテーマを撮影して確認した (スクリーンショットはリポジトリに入れない)。

## 6. 変えないもの

- Activities/Plans の二系統ナビ、Activities 配下の画面構成、権限 (`Permission`) と操作コンテキスト (通常/特権モード)、
  API の認証 (JWT / oauth2-proxy)、既存のハッシュ URL と `/ui/compose` の直接リンク。
- `/ui` と `/ui/` は従来どおり `/ui/compose` へ 302。旧 vanilla UI のアセットは無いまま。
