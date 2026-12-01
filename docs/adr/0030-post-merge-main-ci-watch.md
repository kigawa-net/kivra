# ADR 0030: 自動マージ後の main CI 監視（ポストマージ・ブレーカー）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-01
- 関連: ADR 0014 §4、ADR 0011、設計書 09-self-development-pipeline

## 背景

ADR 0014 §4 は「自動マージのあと `main` の CI が赤になったら、自動マージと投入を止める」と決めているが、
実装は無く、runbook の残存リスク（U-9、週 1 回の人の確認）として残っていた。自律ループを回すほど、
赤い `main` のまま次のマージを重ねる危険が増える。

## 決定

- 自動マージが成功した時点で、その Run を「監視対象」として `selfdev_post_merge_watch` に記録する
  （主キーは Run。同じ Run の再記録は期限を変えない）。
- `PostMergeWatch` が 1 分ごとに、期限内の PENDING 行について merge commit の check-runs を読む。
  - **赤**（failure / timed_out / cancelled / action_required / stale のいずれか）: 自動マージを止め
    （`auto_merge_paused = true`）、投入も止め（全体の一時停止）、Run の監査に `POST_MERGE_HALTED` +
    `MAIN_CI_RED` を記録する。**自動では再開しない**（人が `main` を直して再開する）。
  - **緑**（全チェックが完了し、失敗なし。空は緑ではない）: GREEN で閉じる。
  - **実行中 / 読めない**: PENDING のまま。期限（60 分、ADR 0014 §4 の暫定値）を過ぎたら EXPIRED で閉じる。
    読めない応答を緑として扱わない（fail-closed）。
- 時刻は epoch ミリ秒で持つ（DB と JVM のタイムゾーン差で期限がずれないように）。
- 監視は自動マージが有効なときだけ動く（`KIVRA_SELFDEV_AUTOMERGE_ACTIVE_ENABLED=true` と同じ条件）。
  新しい環境変数は足さない。
- 記録するのは Run・repo・PR 番号・SHA・期限・状態・理由コードだけ。PR の題名・本文・ログ本文は持たない。

## 範囲外

- dashboard の赤表示（状態と理由コードは DB にあるので、表示は別 PR）
- `main` が赤い間の新規 Run の自動起票・自動修正（Incident 系の領分）
- 期限後の遅れて赤くなった CI の追跡（U-9 の人の確認で補う）

## 完了条件

1. 自動マージ成功で監視行が 1 つ作られ、再記録でも増えない。
2. 赤で自動マージと投入が止まり、理由コードが監査と行に残る。止めるのは 1 回だけ。
3. 緑で閉じ、実行中は期限まで PENDING、期限後は EXPIRED。
4. 読めない応答は緑にも赤にもせず、期限後 EXPIRED。
5. マイグレーション連鎖（〜V65）と既存テストが通る。

## 追補 2026-12-01: インシデント起票との接続

赤で止めるだけでなく、修復の入口に繋ぐ。

- `IncidentCode.MAIN_CI_RED` を追加し（V66 で CHECK 制約を広げる）、検知器の窓内で RED の行が 1 件以上あれば
  1 件のインシデントとして起票対象にする。既存の claim・窓・毎時上限はそのまま効く（同じ原因は窓内で 1 回）。
- Issue には固定コード（`MAIN_CI_RED`）と件数だけを載せ、Run・SHA・ログ・本文は載せない（#225 の規約どおり）。
- `KIVRA_SELFDEV_AUTO_ISSUE_ENABLED` が無効なら従来どおり何も起票しない。`KIVRA_SELFDEV_AUTO_FIX_ENABLED` が
  有効なら、既存の #226 の仕組みがその Issue から自己開発のタスクを作る（追加の配線は不要）。
- 停止は監視が行い、修復はインシデント経由で人が承認するか、自動修正の設定に従う。**停止の自動解除はしない**。

## 追補 2026-12-02: 修復タスクに merge commit を渡す

- インシデントに固定形の `detail`（40 hex の merge commit）を持たせ、`V67` で
  `selfdev_incident_issues.detail` に保存する（expand-only）。`MAIN_CI_RED` のときだけ、監視行の最新 SHA を入れる。
- Issue の本文には従来どおり SHA を載せない（#225 の規約）。`#226` の修復タスクの本文にだけ
  `- merge commit: <sha>` を 1 行足す（固定形だけを通す）。修復するエージェントが対象のマージを特定できる。
- 値が 40 hex でなければ無視する（自由文・id の列挙は決して載らない）。
