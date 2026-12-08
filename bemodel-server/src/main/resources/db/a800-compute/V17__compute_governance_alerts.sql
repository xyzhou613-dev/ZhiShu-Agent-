CREATE TABLE compute_quality_issue (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 node_id BIGINT NOT NULL,
 subject_key VARCHAR(96) NOT NULL,
 reason_code VARCHAR(96) NOT NULL,
 asset_code VARCHAR(64) NOT NULL,
 owner VARCHAR(128) NOT NULL,
 source VARCHAR(128) NOT NULL,
 request_id BIGINT NOT NULL,
 snapshot_id BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
 present BOOLEAN NOT NULL DEFAULT TRUE,
 occurrences BIGINT NOT NULL DEFAULT 1,
 first_seen DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 last_seen DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 verified_at DATETIME(6),
 verified_by VARCHAR(64),
 UNIQUE(node_id,subject_key,reason_code),
 FOREIGN KEY(node_id) REFERENCES compute_node(id),
 FOREIGN KEY(request_id) REFERENCES compute_request(id),
 FOREIGN KEY(snapshot_id) REFERENCES evidence_snapshot(id),
 CHECK(status IN ('OPEN','RESOLVED'))
);

CREATE TABLE compute_alert (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 workflow_id BIGINT NOT NULL,
 alert_key VARCHAR(128) NOT NULL,
 request_id BIGINT NOT NULL,
 group_id BIGINT NOT NULL,
 action_id BIGINT,
 reason_code VARCHAR(96) NOT NULL,
 requires_human BOOLEAN NOT NULL,
 active BOOLEAN NOT NULL DEFAULT TRUE,
 acknowledged_at DATETIME(6),
 acknowledged_by VARCHAR(64),
 occurrences BIGINT NOT NULL DEFAULT 1,
 first_seen DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 last_seen DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 resolved_at DATETIME(6),
 UNIQUE(workflow_id,alert_key),
 FOREIGN KEY(workflow_id) REFERENCES workflow_run(id),
 FOREIGN KEY(request_id) REFERENCES compute_request(id),
 FOREIGN KEY(group_id) REFERENCES gpu_group(id),
 FOREIGN KEY(action_id) REFERENCES execution_action(id)
);

-- Governance verification and alert acknowledgment history must remain auditable.
DELIMITER //
CREATE TRIGGER compute_review_event_update_guard BEFORE UPDATE ON resource_event FOR EACH ROW
BEGIN
 IF OLD.source IN ('COMPUTE_GOVERNANCE','COMPUTE_ALERT') THEN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Compute review events are append-only';
 END IF;
END//
CREATE TRIGGER compute_review_event_delete_guard BEFORE DELETE ON resource_event FOR EACH ROW
BEGIN
 IF OLD.source IN ('COMPUTE_GOVERNANCE','COMPUTE_ALERT') THEN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Compute review events are append-only';
 END IF;
END//
DELIMITER ;
