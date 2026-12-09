-- M-08: append-only runtime identity observations and explicitly reviewed ownership history.
-- These records never authorize execution or replace resource/hold/allocation ledgers.
CREATE TABLE compute_runtime_report (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    node_key VARCHAR(128) NOT NULL,
    runtime_kind VARCHAR(16) NOT NULL,
    source_kind VARCHAR(16) NOT NULL,
    source VARCHAR(128) NOT NULL,
    report_key VARCHAR(128) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    observed_at DATETIME(6) NOT NULL,
    received_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    gpu_inventory JSON NOT NULL,
    actor VARCHAR(64) NOT NULL,
    UNIQUE (node_key,source_kind,runtime_kind,source,report_key),
    CHECK (source_kind IN ('SIMULATED','REAL')),
    CHECK (runtime_kind IN ('DOCKER','K8S'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE compute_runtime_instance (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    node_key VARCHAR(128) NOT NULL,
    source_kind VARCHAR(16) NOT NULL,
    runtime_kind VARCHAR(16) NOT NULL,
    instance_key VARCHAR(128) NOT NULL,
    first_report_id BIGINT NOT NULL,
    UNIQUE (node_key,source_kind,runtime_kind,instance_key),
    FOREIGN KEY (first_report_id) REFERENCES compute_runtime_report(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE compute_runtime_observation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    report_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128) NOT NULL,
    runtime_state VARCHAR(16) NOT NULL,
    gpu_uuids JSON NOT NULL,
    gpu_identity_complete BOOLEAN NOT NULL,
    UNIQUE (report_id,instance_id),
    UNIQUE (id,instance_id),
    FOREIGN KEY (report_id) REFERENCES compute_runtime_report(id),
    FOREIGN KEY (instance_id) REFERENCES compute_runtime_instance(id),
    CHECK (runtime_state IN ('RUNNING','EXITED','CREATED','PAUSED','RESTARTING','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE compute_runtime_binding (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    instance_id BIGINT NOT NULL,
    observation_id BIGINT NOT NULL,
    node_id BIGINT NOT NULL,
    job_id BIGINT,
    deployment_revision_id BIGINT,
    project_id BIGINT NOT NULL,
    owner_employee_id BIGINT NOT NULL,
    replaces_binding_id BIGINT,
    bound_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    ended_at DATETIME(6),
    actor VARCHAR(64) NOT NULL,
    reason VARCHAR(512) NOT NULL,
    active_instance_id BIGINT GENERATED ALWAYS AS (CASE WHEN ended_at IS NULL THEN instance_id END) STORED,
    UNIQUE (active_instance_id),
    UNIQUE (replaces_binding_id),
    FOREIGN KEY (observation_id,instance_id) REFERENCES compute_runtime_observation(id,instance_id),
    FOREIGN KEY (node_id) REFERENCES compute_node(id),
    FOREIGN KEY (job_id) REFERENCES compute_job(id),
    FOREIGN KEY (deployment_revision_id) REFERENCES deployment_revision(id),
    FOREIGN KEY (project_id) REFERENCES project(id),
    FOREIGN KEY (owner_employee_id) REFERENCES employee(id),
    FOREIGN KEY (replaces_binding_id) REFERENCES compute_runtime_binding(id),
    CHECK ((job_id IS NULL) <> (deployment_revision_id IS NULL)),
    CHECK (ended_at IS NULL OR ended_at >= bound_at),
    CHECK (CHAR_LENGTH(TRIM(reason)) > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

DELIMITER $$
CREATE TRIGGER runtime_report_no_update BEFORE UPDATE ON compute_runtime_report FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime reports are immutable'; END$$
CREATE TRIGGER runtime_report_no_delete BEFORE DELETE ON compute_runtime_report FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime reports are immutable'; END$$
CREATE TRIGGER runtime_instance_no_update BEFORE UPDATE ON compute_runtime_instance FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime instance identities are immutable'; END$$
CREATE TRIGGER runtime_instance_no_delete BEFORE DELETE ON compute_runtime_instance FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime instance identities are immutable'; END$$
CREATE TRIGGER runtime_instance_report_identity BEFORE INSERT ON compute_runtime_instance FOR EACH ROW
BEGIN
    IF NOT EXISTS (SELECT 1 FROM compute_runtime_report r WHERE r.id=NEW.first_report_id AND r.node_key=NEW.node_key
        AND r.source_kind=NEW.source_kind AND r.runtime_kind=NEW.runtime_kind) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime first report identity mismatch';
    END IF;
END$$
CREATE TRIGGER runtime_observation_no_update BEFORE UPDATE ON compute_runtime_observation FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime observations are immutable'; END$$
CREATE TRIGGER runtime_observation_no_delete BEFORE DELETE ON compute_runtime_observation FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime observations are immutable'; END$$
CREATE TRIGGER runtime_observation_identity BEFORE INSERT ON compute_runtime_observation FOR EACH ROW
BEGIN
    IF NOT EXISTS (SELECT 1 FROM compute_runtime_instance i JOIN compute_runtime_report r ON r.id=NEW.report_id
        WHERE i.id=NEW.instance_id AND i.node_key=r.node_key AND i.source_kind=r.source_kind AND i.runtime_kind=r.runtime_kind) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime observation identity mismatch';
    END IF;
END$$
CREATE TRIGGER runtime_binding_identity BEFORE INSERT ON compute_runtime_binding FOR EACH ROW
BEGIN
    IF NEW.job_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM compute_job j JOIN compute_request r ON r.id=j.request_id
        JOIN gpu_allocation a ON a.job_id=j.id JOIN gpu_group g ON g.id=a.group_id
        WHERE j.id=NEW.job_id AND r.project_id=NEW.project_id AND r.employee_id=NEW.owner_employee_id AND g.node_id=NEW.node_id
    ) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime job ownership mismatch'; END IF;
    IF NEW.deployment_revision_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM deployment_revision v JOIN deployment d ON d.id=v.deployment_id JOIN gpu_group g ON g.id=d.group_id
        WHERE v.id=NEW.deployment_revision_id AND d.project_id=NEW.project_id AND d.owner_employee_id=NEW.owner_employee_id AND g.node_id=NEW.node_id
    ) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime deployment ownership mismatch'; END IF;
    IF NEW.replaces_binding_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM compute_runtime_binding prior_binding WHERE prior_binding.id=NEW.replaces_binding_id AND prior_binding.ended_at IS NOT NULL
        AND prior_binding.instance_id<>NEW.instance_id AND prior_binding.node_id=NEW.node_id
        AND (prior_binding.job_id <=> NEW.job_id) AND (prior_binding.deployment_revision_id <=> NEW.deployment_revision_id)
        AND prior_binding.project_id=NEW.project_id AND prior_binding.owner_employee_id=NEW.owner_employee_id
    ) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime replacement ownership mismatch'; END IF;
END$$
CREATE TRIGGER runtime_binding_close_only BEFORE UPDATE ON compute_runtime_binding FOR EACH ROW
BEGIN
    IF OLD.ended_at IS NOT NULL OR NEW.ended_at IS NULL OR NEW.ended_at < OLD.bound_at
        OR NOT (NEW.id <=> OLD.id) OR NOT (NEW.instance_id <=> OLD.instance_id)
        OR NOT (NEW.observation_id <=> OLD.observation_id) OR NOT (NEW.node_id <=> OLD.node_id)
        OR NOT (NEW.job_id <=> OLD.job_id) OR NOT (NEW.deployment_revision_id <=> OLD.deployment_revision_id)
        OR NOT (NEW.project_id <=> OLD.project_id) OR NOT (NEW.owner_employee_id <=> OLD.owner_employee_id)
        OR NOT (NEW.replaces_binding_id <=> OLD.replaces_binding_id) OR NOT (NEW.bound_at <=> OLD.bound_at)
        OR NOT (NEW.actor <=> OLD.actor) OR NOT (NEW.reason <=> OLD.reason)
    THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime bindings can only be closed once'; END IF;
END$$
CREATE TRIGGER runtime_binding_no_delete BEFORE DELETE ON compute_runtime_binding FOR EACH ROW
BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime binding history cannot be deleted'; END$$
CREATE TRIGGER runtime_event_no_update BEFORE UPDATE ON resource_event FOR EACH ROW
BEGIN IF OLD.source='COMPUTE_RUNTIME_IDENTITY' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime identity audit events are immutable'; END IF; END$$
CREATE TRIGGER runtime_event_no_delete BEFORE DELETE ON resource_event FOR EACH ROW
BEGIN IF OLD.source='COMPUTE_RUNTIME_IDENTITY' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Runtime identity audit events are immutable'; END IF; END$$
DELIMITER ;
