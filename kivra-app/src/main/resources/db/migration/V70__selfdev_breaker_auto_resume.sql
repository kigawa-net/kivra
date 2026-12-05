-- V70: the circuit breaker's automatic resume (ADR 0011 addendum 2026-12-04). Expand-only: three new columns on the control row.
-- breaker_opened_at: when the breaker last opened. The automatic resume waits a cooldown from it; an operator reset clears it.
-- breaker_auto_resume_day / _count: how many automatic resumes happened on the current UTC day, so a persistent failure cannot
-- reset the breaker in an endless loop. The default 0 keeps the existing row as "none today".
-- One ADD COLUMN per statement: H2 (the tests' default) refuses the comma-separated form.
ALTER TABLE selfdev_autopilot_control
    ADD COLUMN breaker_opened_at DATETIME(6) NULL;
ALTER TABLE selfdev_autopilot_control
    ADD COLUMN breaker_auto_resume_day DATE NULL;
ALTER TABLE selfdev_autopilot_control
    ADD COLUMN breaker_auto_resume_count INT NOT NULL DEFAULT 0;
