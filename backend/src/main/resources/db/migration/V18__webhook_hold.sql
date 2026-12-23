-- A receiver that gives no answer is backed off as a whole. That used to be stored on every
-- waiting delivery of its webhook: each attempt moved all of them to a later time, one UPDATE of
-- the whole backlog (200,000 waiting deliveries: about 3 s and 270 MB of WAL per attempt). The
-- back-off is now one row per webhook: none of its deliveries is claimed before "until".
CREATE TABLE dsp_webhook_hold (
  webhook_id CHAR(36) NOT NULL,
  until TIMESTAMPTZ NOT NULL,
  CONSTRAINT dsp_webhook_hold_pk PRIMARY KEY (webhook_id)
);

-- The claim takes the oldest due delivery of each webhook that is not held or busy. With
-- dsp_webhook_delivery_due (status, next_attempt_at) alone it read past every waiting delivery of
-- the webhooks it had to leave alone, and sorted all deliveries that were due at the same time, to
-- pick one. Only waiting deliveries are in this index, so it stays as small as the backlog.
CREATE INDEX dsp_webhook_delivery_claim ON dsp_webhook_delivery (webhook_id, next_attempt_at, created_at, id) WHERE status = 'pending';
