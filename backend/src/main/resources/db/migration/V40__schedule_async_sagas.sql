-- Preserve terminal legacy sagas. Pending payments can enter the queue, while
-- pending refunds continue to wait for the existing explicit approval.
UPDATE saga_instances s
SET saga_type = 'PAYMENT_ASYNC', current_step = 'INITIATE',
    attempts = 0, next_attempt_at = now(), timeout_at = now() + interval '2 minutes',
    last_error = NULL, updated_at = now()
FROM payments p
WHERE s.aggregate_type = 'PAYMENT' AND s.aggregate_id = p.id
  AND s.saga_type = 'PAYMENT_SYNC' AND s.status = 'RUNNING' AND p.status = 'PENDING';

UPDATE saga_instances s
SET saga_type = 'REFUND_ASYNC', current_step = 'INITIATE',
    attempts = 0, next_attempt_at = NULL, timeout_at = NULL,
    last_error = NULL, updated_at = now()
FROM refunds r
WHERE s.aggregate_type = 'REFUND' AND s.aggregate_id = r.id
  AND s.saga_type = 'REFUND_SYNC' AND s.status = 'RUNNING' AND r.status = 'PENDING';

-- Backfill pending operations created before sagas were introduced.
INSERT INTO saga_instances (id, aggregate_type, aggregate_id, saga_type, status, current_step,
                            next_attempt_at, timeout_at, payload, created_at, updated_at)
SELECT gen_random_uuid(), 'PAYMENT', p.id, 'PAYMENT_ASYNC', 'RUNNING', 'INITIATE',
       now(), now() + interval '2 minutes', '{}', now(), now()
FROM payments p
WHERE p.status = 'PENDING'
  AND NOT EXISTS (
    SELECT 1 FROM saga_instances s WHERE s.aggregate_type = 'PAYMENT' AND s.aggregate_id = p.id
  );

INSERT INTO saga_instances (id, aggregate_type, aggregate_id, saga_type, status, current_step,
                            payload, created_at, updated_at)
SELECT gen_random_uuid(), 'REFUND', r.id, 'REFUND_ASYNC', 'RUNNING', 'INITIATE', '{}', now(), now()
FROM refunds r
WHERE r.status = 'PENDING'
  AND NOT EXISTS (
    SELECT 1 FROM saga_instances s WHERE s.aggregate_type = 'REFUND' AND s.aggregate_id = r.id
  );
