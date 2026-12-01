# ADR 0028: M5-5 Working Memory の永続化

- ステータス: 採用 (Accepted)
- 日付: 2026-12-01
- 関連: ADR 0026、ADR 0027、設計書 06-memory-architecture §5.4・§5.5

## 背景

設計 #6 §5.5 の Working Memory は `InMemoryWorkingMemory` しか実装が無く、Core を再起動すると
実行中の作業領域（現在目標・引継ぎ）が失われていた。設計 01 の M5 は「MemoryPort + Working Memory」を
範囲に含むため、永続化を用意する。

## 決定

- `V64__working_memory.sql` で 2 テーブルを追加する。
  - `working_memory(execution_id, entry_key, value_text, value_bytes, expires_at_ms)`（PK は execution_id + entry_key）
  - `working_memory_handoff(handoff_id, from_execution_id, to_execution_id, task_id, payload, created_at_ms, expires_at_ms)`
  - 時刻は epoch ミリ秒（`BIGINT`）で持つ。DB と JVM のタイムゾーン差で TTL 判定がずれるのを避けるため。
- `DbWorkingMemoryStore`（kivra-app）が `WorkingMemoryStore` を実装する。保持期間と上限はインメモリ実装と同じ。
  - 実行単位 TTL: 成功 24 時間、失敗 7 日、`finish` を呼ばない実行は 7 日で失効
  - 上限: 1 値 64 KiB、1 実行 256 キー / 1 MiB
  - 書き込み時に `SecretFilter` で秘密を拒否する（Working Memory もチェックポイントも秘密を含めない）
- 引継ぎ（`HandoffRecord`）は JSON で保存する。**参照のみ**（memory の citation id と artifact の `SourceRef`）で、
  本文は持たない。読み出しはインメモリ実装と同じ fail-closed の結合条件（宛先 execution・同じ task・期限内）。
  壊れた JSON は「無い」ものとして扱い、部分的に適用しない。
- `WorkingMemoryPurgeWorker` が 1 時間ごとに期限切れを削除する。失敗はクラス名のみログして次の tick に回し、Core は止めない。
- `Orchestrator` は admission 成功時に run の目標（タスク title）を `goal` キーで書く（best-effort。
  失敗しても admission は続行）。これが Working Memory の最初の書き手になる。
- 既定で有効。フラグは設けない（テーブルと 1 行の書き込みのみで、失敗時は警告ログに留まる）。

## 範囲外

- run 完了時の `finish` 呼び出し（現状は active TTL で失効）。完了検知は #11 の回復処理と合わせて設計する
- Working Memory を ContextBundle の `working` セクションへ載せる組み立て
- エージェントへの受け渡し（task.json 経由の文脈伝達）
- recl 検索結果のキャッシュ

## 完了条件

1. 値が実行単位で往復し、別の execution からは見えない。
2. TTL（成功 24h / 失敗 7d / 未完了 7d）が DB 上で効き、`purgeExpired` が削除する。
3. 上限超過と秘密が `REJECTED` になり、Core は動き続ける。
4. 引継ぎが往復し、宛先・task・期限のいずれかが違えば読めない。
5. マイグレーション連鎖（V1〜V64）と既存テストが通る。
