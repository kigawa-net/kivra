# ADR 0032: 記憶の引用タグの監査（T-CITE-1）

- ステータス: 採用 (Accepted)
- 日付: 2026-12-01
- 関連: ADR 0027、ADR 0031、設計書 06-memory-architecture §5.3・§8.2

## 背景

設計 #6 §5.3 は「Bundle の各項目に `[M:<id>@v<n>]` の引用タグを付け、Agent の出力で参照されれば追跡できる」とし、
T-CITE-1 を主要テストに挙げている。ADR 0031 で記憶をエージェントに渡すところまで来たが、出力側の引用は
何も記録していなかった。

## 決定

- `CitationTags`（kivra-memory、純粋）が Agent の要約から引用タグを読む。形式は `M:<id>@v<n>`（角括弧は任意）。
  重複は初出順で 1 つ、最大 50 件。**周囲の文は返さない**。`@v` の後ろが数字で続くものは別物として扱わない。
- 受理された結果（`CodingRuntimeService.submitResult` の Accepted）で、要約のタグを数える。
  - `served`: その Run に渡した記憶ブロック（Working Memory の `context`）に現れるタグ
  - `unknown`: 現れないタグ
- `CitationSink` に `CitationReport(total, served, unknown)` を渡す。本番の実装は `AuditCitationSink` で、
  Run の監査に `MEMORY_CITATIONS` / `REPORTED` と 3 つの件数だけを記録する（id・本文・パスは載せない）。
- 記録の失敗は受理を取り消さない（ログはクラス名のみ）。タグが無ければ何も記録しない。

## 範囲外

- タグから recl の実体を引き直して原資料を検証すること（recl の API が未提供）
- Agent 出力からの自動修正・自動適用
- 引用の採用率などの指標集計（設計 §8.1）

## 完了条件

1. 要約のタグが重複・上限つきで抽出され、悪い形は無視される。
2. 受理された結果で、served と unknown が件数として報告される。
3. 監査には 3 つの件数だけが残る。
4. 記録の失敗やタグ無しは受理に影響しない。
