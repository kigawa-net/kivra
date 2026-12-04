# ADR 0035: 自己開発の書き込み先を Forgejo にする（GitHub は互換のため残す）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-04
- 関連: ADR 0008（自己開発）、ADR 0011（オートパイロット）、ADR 0014（自動マージ）

## 背景

このデプロイの正本は Forgejo（`git.kigawa.net`）で、GitHub はミラーである。自己開発は `api.github.com` 固定で、
GitHub App の認証が `401 A JSON web token could not be decoded` になり、Run が `GITHUB_READ_FAILED` のまま
進まなくなった。正本でない側の認証に自己開発全体が依存する状態をやめる。

## 決定

- `KIVRA_SELFDEV_FORGE` で書き込み先を選ぶ。`github`（既定、従来の挙動）または `forgejo`。
- `forgejo` のときは `KIVRA_SELFDEV_FORGEJO_TOKEN`（対象リポジトリへの write 権限）と
  `KIVRA_SELFDEV_FORGEJO_API_BASE`（既定 `https://git.kigawa.net/api/v1`）を使う。GitHub の認証変数は読まない。
- PR 作者のユーザー id は `KIVRA_SELFDEV_FORGEJO_BOT_USER_ID` を優先し、無ければ
  `KIVRA_SELFDEV_GITHUB_APP_BOT_USER_ID` を共通の値として使う（既存デプロイの移行を容易にするため）。
- アダプタは 1 つだけ作る。`ForgejoAdapter` は `GitHubPort` / `PrBranchPort` / `PrClosePort` / `GitHubIssueReader`
  を実装し、既存の自己開発コンポーネント（Runner、Planner、自動マージ、PR レビュー、インシデント、チャットの
  リポジトリ読み取り）はすべて同じインスタンスを port 越しに使う。読み取りと書き込みで別クライアントに分かれない。
- Gitea API と GitHub API の差分はアダプタで吸収する:
  - ブランチは `/branches`（`/git/ref` は 404）。**作成は SHA を指定できない**ため `git fetch --depth=1 <sha>` +
    `git push <sha>:refs/heads/<branch>` で作る。
  - 複数ファイルの一括コミット API が無いため、`commitFiles` は `git` で 1 コミットにする。トークンは一時的な
    credential file にだけ書き、argv とログには出さない。
  - チェックは commit status から合成する（`pending` → `in_progress`、`success`/`failure`/`error`/`warning` を写像）。
  - compare は `total_commits` しか返さないため、`behind` は `compare(head...base)`、`ahead` は
    `compare(base...head)` の `total_commits` で数える。
  - `mergeable_state` は無い。`mergeable=true` を `clean` として扱う。必須チェックとレビューは従来どおり
    アプリ側が別途検証するので、判定を緩めるものではない。
  - PR の head は、マージ後にブランチが消えると `refs/pull/N/head` になり、元のブランチ名は `head.label` に残る。
    アダプタは label を使って Run の PR を照合する。
- 実行イメージに `git` と `ca-certificates` を入れる（`commitFiles` とブランチ作成に必要）。

## 範囲外

- GitHub 側の書き込み経路の削除（互換のため残す）
- Forgejo から GitHub へのミラー方向の変更
- Gitea の branch protection と必須チェックの同期

## 完了条件

1. `KIVRA_SELFDEV_FORGE=forgejo` で起動すると、`GET /api/selfdev/status` が `forge: forgejo` を返し、
   GitHub の認証変数が無くても起動する。
2. 小さな自己開発タスクが Forgejo にブランチ・PR を作り、CI（Forgejo Actions）の結果を読める。
3. 自動マージが有効な場合、`mergeable=true` の PR が squash merge され、マージコミット SHA が記録される。
