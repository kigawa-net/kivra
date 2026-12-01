-- V66: the incident codes gain MAIN_CI_RED (ADR 0030: a red main after an automatic merge).
-- Expand only: the existing constraint is replaced with a wider one; no column or row changes.
ALTER TABLE selfdev_incident_issues DROP CONSTRAINT ck_selfdev_incident_issues_code;
ALTER TABLE selfdev_incident_issues ADD CONSTRAINT ck_selfdev_incident_issues_code
    CHECK (incident_code IN ('RUN_FAILED', 'RUN_UNKNOWN', 'BREAKER_OPEN', 'MAIN_CI_RED'));
