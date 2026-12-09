-- V69: worker references on the event, task and audit tables (ADR 0033 stage 1). Expand only: nullable columns, no
-- backfill, no change to an existing column. V1 .. V68 are not edited.
-- History keeps NULL (the subject is unknown for old rows); new writers fill these columns in stage 2. The kind is always
-- derived from workers by JOIN, so no kind column is added (this narrows the ADR 0033 sketch; the reason is recorded there).
-- Old Writers keep working: none of their INSERTs names the new columns.

ALTER TABLE selfdev_order_events ADD COLUMN worker_id CHAR(26) NULL;
ALTER TABLE selfdev_order_events ADD CONSTRAINT fk_selfdev_order_events_worker FOREIGN KEY (worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_selfdev_order_events_worker ON selfdev_order_events (worker_id);

ALTER TABLE selfdev_order_stop_requests ADD COLUMN requester_worker_id CHAR(26) NULL;
ALTER TABLE selfdev_order_stop_requests ADD CONSTRAINT fk_selfdev_order_stop_requester_worker FOREIGN KEY (requester_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_selfdev_order_stop_requester_worker ON selfdev_order_stop_requests (requester_worker_id);
ALTER TABLE selfdev_order_stop_requests ADD COLUMN decider_worker_id CHAR(26) NULL;
ALTER TABLE selfdev_order_stop_requests ADD CONSTRAINT fk_selfdev_order_stop_decider_worker FOREIGN KEY (decider_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_selfdev_order_stop_decider_worker ON selfdev_order_stop_requests (decider_worker_id);

ALTER TABLE selfdev_tasks ADD COLUMN created_by_worker_id CHAR(26) NULL;
ALTER TABLE selfdev_tasks ADD CONSTRAINT fk_selfdev_tasks_creator_worker FOREIGN KEY (created_by_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_selfdev_tasks_creator_worker ON selfdev_tasks (created_by_worker_id);
ALTER TABLE selfdev_tasks ADD COLUMN approved_by_worker_id CHAR(26) NULL;
ALTER TABLE selfdev_tasks ADD CONSTRAINT fk_selfdev_tasks_approver_worker FOREIGN KEY (approved_by_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_selfdev_tasks_approver_worker ON selfdev_tasks (approved_by_worker_id);

ALTER TABLE audit_events ADD COLUMN worker_id CHAR(26) NULL;
ALTER TABLE audit_events ADD CONSTRAINT fk_audit_worker FOREIGN KEY (worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_audit_worker ON audit_events (worker_id);

ALTER TABLE selfdev_order_assignments ADD COLUMN assigned_by_worker_id CHAR(26) NULL;
ALTER TABLE selfdev_order_assignments ADD CONSTRAINT fk_order_assignments_assigner_worker FOREIGN KEY (assigned_by_worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_order_assignments_assigner_worker ON selfdev_order_assignments (assigned_by_worker_id);

-- The proposing worker (usually the operator; the AI origin stays in origin, ADR 0033 decision 6).
ALTER TABLE project_chat_actions ADD COLUMN worker_id CHAR(26) NULL;
ALTER TABLE project_chat_actions ADD CONSTRAINT fk_chat_action_worker FOREIGN KEY (worker_id) REFERENCES workers (worker_id);
CREATE INDEX ix_chat_action_worker ON project_chat_actions (worker_id);
