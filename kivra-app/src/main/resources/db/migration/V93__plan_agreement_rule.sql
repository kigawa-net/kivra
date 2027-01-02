-- V93: Plan の合意形成ルール (docs/design/29-agreement-rule.md、仕様 §20 の未確定事項の暫定)。
-- RECORD_ONLY (既定: 判断は記録のみ、従来の確定条件のまま) / UNANIMOUS (全会一致) / MAJORITY (賛同 > 反対)。
-- 既存の Plan も既定になるよう DEFAULT を付ける。作成後に変えない (更新はしない)。expand-only の列追加。

ALTER TABLE plans ADD COLUMN agreement_rule VARCHAR(16) NOT NULL DEFAULT 'RECORD_ONLY';
