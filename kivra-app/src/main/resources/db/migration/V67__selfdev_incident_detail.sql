-- V67: a fixed-shape detail for an incident (ADR 0030 addendum): the merge commit of a red main.
-- Expand only: a nullable column; existing rows and old writers are unaffected.
ALTER TABLE selfdev_incident_issues ADD COLUMN detail VARCHAR(64) NULL;
