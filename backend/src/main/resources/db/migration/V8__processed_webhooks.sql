CREATE TABLE IF NOT EXISTS processed_webhooks (
    webhook_id VARCHAR(255) PRIMARY KEY,
    processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_processed_webhooks_at ON processed_webhooks(processed_at);
