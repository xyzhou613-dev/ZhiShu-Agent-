-- V2 seeded a sample reservation before formal receipts and managed workflows existed.
START TRANSACTION;

UPDATE gpu_group g
JOIN compute_node n ON n.id = g.node_id AND n.node_key = 'a800-demo'
JOIN gpu_allocation a ON a.id = g.pending_allocation_id AND a.group_id = g.id
JOIN compute_job j ON j.id = a.job_id
JOIN compute_request r ON r.id = j.request_id
LEFT JOIN compute_queue q ON q.request_id = r.id
SET g.pending_allocation_id = NULL,
    a.status = 'CANCELLED', a.closed_at = UTC_TIMESTAMP(6),
    a.close_reason = 'LEGACY_DEMO_RESERVATION_RETIRED',
    j.status = 'CANCELLED', j.ended_at = UTC_TIMESTAMP(6),
    r.status = 'CANCELLED',
    q.status = 'CANCELLED', q.reason_code = 'LEGACY_DEMO_RESERVATION_RETIRED',
    q.next_evaluate_at = NULL, q.updated_at = UTC_TIMESTAMP(6)
WHERE g.group_code = 'B'
  AND r.id = 1 AND j.id = 1 AND a.id = 1
  AND r.client_request_key = 'a800-demo-training'
  AND r.submitted_at = '2026-11-06 10:00:00'
  AND a.reserved_at = '2026-11-06 10:00:00'
  AND r.status = 'APPROVED' AND j.status = 'PENDING' AND a.status = 'PENDING'
  AND j.started_at IS NULL AND j.ended_at IS NULL AND j.runtime_ref IS NULL
  AND a.activated_at IS NULL AND a.closed_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM compute_reservation_receipt receipt WHERE receipt.allocation_id = a.id)
  AND NOT EXISTS (SELECT 1 FROM workflow_run w WHERE w.request_id = r.id OR w.job_id = j.id)
  AND NOT EXISTS (SELECT 1 FROM hold_period h WHERE h.allocation_id = a.id)
  AND NOT EXISTS (SELECT 1 FROM compute_runtime_binding b WHERE b.job_id = j.id);

DELETE active FROM active_job active
JOIN compute_job j ON j.id = active.job_id AND j.request_id = active.request_id
JOIN compute_request r ON r.id = active.request_id
JOIN gpu_allocation a ON a.job_id = j.id
WHERE r.id = 1 AND j.id = 1 AND a.id = 1
  AND r.client_request_key = 'a800-demo-training'
  AND r.status = 'CANCELLED' AND j.status = 'CANCELLED' AND a.status = 'CANCELLED'
  AND a.close_reason = 'LEGACY_DEMO_RESERVATION_RETIRED';

COMMIT;
