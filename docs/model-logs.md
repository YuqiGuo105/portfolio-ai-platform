# Mr. Pot model logs

The portal's **AI Operations > Model logs** uses the authenticated agent route
`GET /api/admin/model-logs`. Recent reads the PostgreSQL outbox without BigQuery.
Only the agent runtime forwards metadata to Google. Keep the existing admin
proxy token private. Deploy the agent and V8 migration before enabling the UI.

## Scope

One record per instrumented Java provider call (intent, input/output safety,
standard or grounded answer, utility, document and transcription). A model
outcome is not an overall workflow verdict. The voice relay with
`VOICE_MODEL_LOGS=true` records one voice_live event at the end of each
provider session. Its runId is the private conversation UUID when available;
latencyMs is elapsed call time, not model response latency. Only complete
Qwen token receipts are summed. Missing or ambiguous usage stays null.
Client-only development fallbacks and non-chat services are not covered.
Only calls with a run ID link back to Conversations. Earlier outbox data cannot
recover missing historical calls or usage. Costs are per-call estimates for
known models only; never treat them as an invoice or use them for enforcement.

Do not send prompt text, answers, raw provider payloads, device IDs, user
identities, documents, audio, session tokens or exception messages to BigQuery.
The eventId here is the unique outbox row ID, stable across delivery attempts.
Run IDs remain pseudonymous. Keep the dataset private.

## Optional mirror

Default off. No credentials or dataset needed for Recent. To enable after
approval, create a private dataset, substitute the project and dataset below,
and execute the following once as a provisioning identity, not the application:

```sql
CREATE TABLE IF NOT EXISTS `my-project.agent_ops.model_calls` (
  eventId STRING NOT NULL, createdAt TIMESTAMP NOT NULL, runId STRING,
  provider STRING, model STRING, operation STRING, status STRING,
  latencyMs INT64, inputTokens INT64, outputTokens INT64, costUsd FLOAT64, errorType STRING
)
PARTITION BY DATE(createdAt)
CLUSTER BY runId, model, status
OPTIONS (require_partition_filter = true, partition_expiration_days = 30);
```

Use Application Default Credentials (workload identity, no downloaded key).
Limit table read, create, update, and data update to this dedicated dataset;
grant job creation in the billing project. No dataset administration, public
access, or BigQuery configuration on the web client.

Agent environment:

- `MODEL_LOG_BQ_PROJECT`: billing and table project ID.
- `MODEL_LOG_BQ_DATASET`: dataset ID, for example `agent_ops`.
- `MODEL_LOG_BQ_LOCATION`: exact dataset region or multi-region.
- `MODEL_LOG_BQ_START`: explicit UTC lower bound (ISO instant). Use the
  activation time unless historical export was separately approved.
- `MODEL_LOG_BQ_ENABLED=true`: enable both worker and admin reads.

Keep the shared `AGENT_RUNTIME_SA_EMAIL` unchanged. Set the Agent-only
`AGENT_SERVICE_RUNTIME_SA_EMAIL` to `portfolio-agent-runtime@PROJECT.iam.gserviceaccount.com`
after provisioning its individual runtime secret bindings. Do not give
BigQuery permissions to the shared identity. The deployment checks this.
Use the repository variable `MODEL_LOG_BQ_START` to activate the production
workflow for the private `mrpot_ops` dataset in the service region. Leave it
unset to disable export. Use shared batch loads, not streaming inserts.
Each batch contains up to 200 records from the last 30 days. With
`MODEL_LOG_SYNC_ENABLED=true`, the agent signals after commit and voice
signals after its durable insert (`VOICE_LOG_DISPATCH=true`). The internal
POST to `MODEL_LOG_SYNC_ORIGIN/internal/model-logs/dispatch` has no payload.
It requires a Google ID token for that exact URL from a workload subject
in `MODEL_LOG_SYNC_SUBJECTS` (agent and relay only). The request stays active
during export. A minute timer retries missed notifications, leaving fresh rows
to dispatch for the first 45 seconds. Cloud Run suspension can still delay
recovery. No additional always-on compute is required.
Rows are leased atomically for five minutes;
only acknowledged rows are marked delivered. An ambiguous receipt may cause a
duplicate insert; the admin query deduplicates by eventId. Delivery state is
independent of OpenSearch. One destination per deployment; changing datasets
does not replay previously acknowledged rows.

OpenSearch uses one allowlisted projection in the existing admin timeline
`platform-operation-events-v1`, not new daily copies in `ai-*` and
`platform-operation-events-YYYY-MM-DD`. Legacy indices are not migrated.
Search and scheduled polling share a 90-second row lease. Successful items
are acknowledged individually; only failures retry. A 204 dispatch is not
proof of either write: verify the database receipts and both destinations.

BigQuery reads are explicit, use named parameters, filter partitions, and cap
each query at 16 MiB billed. There is no automatic dashboard refresh or
unbounded SQL endpoint. This is not a monthly spending cap. Check billing
and service quotas before activation.

After enabling, use one non-sensitive test conversation. Compare the run in
Recent and BigQuery, including a missing receipt. Inspect the worker warning
counts on failed batches. A query error must display an error, not zero rows.
To stop new exports and cloud reads, disable the flag and restart. This does
not erase previously exported data or change existing PostgreSQL retention.

## Local verification

Run `./mvnw -pl portfolio-agent-service -am test` with Java 21. To include
the database test, pass `-Dmodel.logs.test.port=PORT` for a disposable loopback
PostgreSQL database named postgres with testadmin as the test role. This test
uses only the session's temporary schema. The warehouse tests use a fake
transport, never cloud credentials or a real dataset.
