-- V68: the incident codes gain FX_EXPIRED (the USD/JPY rate is past its maximum age, so USD calls are refused and
-- self-development stops). Expand only: the existing constraint is replaced with a wider one; no column or row changes.
ALTER TABLE selfdev_incident_issues DROP CONSTRAINT ck_selfdev_incident_issues_code;
ALTER TABLE selfdev_incident_issues ADD CONSTRAINT ck_selfdev_incident_issues_code
    CHECK (incident_code IN ('RUN_FAILED', 'RUN_UNKNOWN', 'BREAKER_OPEN', 'MAIN_CI_RED', 'FX_EXPIRED'));
