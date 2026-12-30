-- Independent of OpenSearch delivery. A crashed exporter releases its lease on timeout.
alter table outbox_event
    add column if not exists bq_delivered_at timestamptz,
    add column if not exists bq_retry_at timestamptz;

create index if not exists idx_model_log_export
    on outbox_event (created_at, id)
    where event_type = 'model_call' and bq_delivered_at is null;
