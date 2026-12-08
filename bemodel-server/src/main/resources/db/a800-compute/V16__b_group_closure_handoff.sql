ALTER TABLE workflow_run
 ADD COLUMN continuation_of_workflow_id BIGINT NULL,
 ADD UNIQUE KEY uk_workflow_continuation (continuation_of_workflow_id),
 ADD CONSTRAINT fk_workflow_continuation FOREIGN KEY (continuation_of_workflow_id) REFERENCES workflow_run(id);
