# ADR 0029: M5-6 Run 完了時の記憶書き込みと Working Memory の締め

- ステータス: 採用 (Accepted)
- 日付: 2026-12-01
- 関連: ADR 0026、ADR 0027、ADR 0028、設計書 06-memory-architecture §5.5・§6.2

## 背景

読み出し（M5-1〜M5-5）は揃ったが、書き込み側は未結線だった。`ReclSummaryWriter` は存在するものの
provider を直接持ち（timeout・breaker・Write Queue を通らない）、`null` で配線され、どこからも呼ばれて
いなかった。また Working Memory は `finish` を呼ぶ経路が無く、完了後も active TTL（7 日）まで残っていた。

## 決定

- `ReclSummaryWriter` は `MemoryService` を受け取る。書き込みは `MemoryService.remember` を通すので、
  読み取りと同じ timeout・circuit breaker・Write Queue（同じ冪等キーでの再送）が効く。
  recl 不達時は `Queued` としてログし、Run は失敗させない。
- `RunCompletionRecorder` を追加し、終端の `AgentRunOutcome` だけを対象にする。
  - `Completed` → Working Memory を成功保持（24 時間）にし、Episodic の要約を 1 件書く
  - `Failed` → 失敗保持（7 日）にし、要約を書く（importance 0.5）
  - `Cancelled` → 成功保持にし、要約を書く（importance 0.3）
  - `Busy` / `NotAcquired` / `Halted` / `LeaseLost` などは「実行は他所で続く」なので何もしない
  - 2 つの処理は独立で、どちらかが失敗してもログ（クラス名のみ）に留め、Run は止めない
- 要約本文は Run の結果から作るため、`SecretFilter` に当たる場合は書き込みをスキップする（秘密を記憶に入れない）。
- 冪等キーは `kivra-run-summary-<runId>`（Run ごとに 1 件）。
- `Orchestrator` は `agentManager.run` の戻り値で `RunCompletionRecorder.record` を呼ぶ。
  recl OFF（`memoryService` が null）でも Working Memory の締めは行い、記憶への書き込みだけをしない。

## 範囲外

- エージェントへの ContextBundle 受け渡し（task.json 経由の文脈伝達）
- 矛盾解消の自動化、Retention / 削除伝播、評価基盤
- Working Memory を ContextBundle の `working` セクションに載せる組み立て

## 完了条件

1. 終端の outcome だけで Working Memory が締まり、TTL が成功 24h / 失敗 7d になる。
2. 要約が `MemoryService` 経由で 1 件書かれ、recl 不達時はキューに入って Run は失敗しない。
3. 秘密を含む要約は書かれない。
4. recl OFF では書き込みが発生せず、Working Memory の締めだけが行われる。
