# 30. 既存 Project API との統合 (読み取り列の追加)

- 前提: `docs/design/20-plan-project.md` §2, §7, §10 (未確定でした)
- 状態: 実装済み (2027-01-02)
- 対応: Plan / Project 設計仕様 (2026-12-15) §19 (Idempotency)・§20 (既存システムとの統合) の未確定事項

## 1. 決定

`/api/projects` と `/api/plan-projects` は引き続き併存する (正本は同じ `projects` 表の行)。
既存 `/api/projects` の応答に、Plan / Project が使う列を**読み取り専用**で追加し、
Plan から作られた Project (CREATE) や改変された Project (REPLAN) を既存の画面・API からも見えるようにする。

| 項目 | 値 |
|---|---|
| `status` | `ProjectStatus` の名前 (`CREATED` / `ACTIVE` / `SUSPENDED` / `COMPLETED` / `CANCELLED` / `ARCHIVED`)。Plan を経ない行は `ACTIVE` |
| `parentId` | 親 Project の ID。無ければ `null` |
| `parentActivityId` | 親 Activity の ID (V86)。無ければ `null` |
| `currentRevisionId` | 現在の Project Revision の ID。Plan を経ない行は `null` |

追加する列・表は無く、マイグレーションは不要 (V84 `parent_id` / `current_revision_id` / `status`、V86 `parent_activity_id` の既存列を読む)。

## 2. 書き込みの扱い

- `POST /api/projects` (Plan を経ない作成): `status = ACTIVE`、`parentId = null`、`parentActivityId = null`、`currentRevisionId = null`。
  値は選べない (Plan の適用だけが Project を作る列を設定する)。
- `PUT /api/projects/{id}`: `name` と `description` だけを更新し、上の 4 列は変えない。
- `DELETE /api/projects/{id}`: 従来どおり空の Project だけ。Plan の Revision が参照する場合は既存の外部キーで拒否される。
- 状態変更は `/api/plan-projects/{id}/status` のまま。既存 API からは変更できない。

## 3. API と UI

- `ProjectResponse` (`GET /api/projects`、`GET /api/projects/{id}`、作成・更新応答、`GET /api/projects/{id}/dashboard` の `project`) に
  上の 4 項目を常に含める。
- UI の `ApiProject` に任意項目として同じ名前を追加し、プロジェクト一覧とダッシュボードに状態 (`projectStatusLabel`) を表示する。
  旧サーバーの応答 (項目なし) では `status` は `null` 扱いで、状態行を出さないだけ。
- MCP には Projects の一覧・取得ツールが無いため変更なし。Plan 側の MCP (`kivra_plan_*`) も変更なし。

## 4. 残る未確定

- `/api/projects` と `/api/plan-projects` のルート一本化 (同じ行を指すことを前提に、どちらかを廃止・別名にするか)。
- 既存 API からの状態変更・親変更の許可、Permission / Creator の特別権限 (`docs/design/20` §10) との関係。
- Project の木 (親子) を既存 API から編集できるようにするか (現在は Plan の Definition でのみ設定)。

## 5. テスト

- `kivra-app/src/test/kotlin/net/kigawa/kivra/routes/ProjectRoutesTest.kt`: 既存の作成は `ACTIVE` と空の 3 列で返ること、
  V84/V86 の列を設定した Project が一覧・単体・ダッシュボードで返ること、`PUT` が 4 列を保つこと。
- `kivra-app/src/test/kotlin/net/kigawa/kivra/db/PlanDbTest.kt`: Plan の適用・既存 Project への REPLAN の結果が
  `ProjectRepository` (既存 API と同じ読み取り) から `status` と `currentRevisionId` を読めること。
