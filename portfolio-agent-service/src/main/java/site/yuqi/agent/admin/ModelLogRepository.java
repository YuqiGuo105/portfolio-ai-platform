package site.yuqi.agent.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class ModelLogRepository {
    private final JdbcTemplate jdbc;

    // Never select the full event. Older payloads can include user text or identifiers.
    private static final String COLUMNS = """
            e.id, e.created_at, e.payload_json ->> 'runId' as run_id,
            e.payload_json #>> '{payload,provider}' as provider,
            e.payload_json #>> '{payload,model}' as model,
            e.payload_json #>> '{payload,operation}' as operation,
            e.payload_json ->> 'status' as outcome, e.payload_json ->> 'latencyMs' as latency,
            e.payload_json #>> '{payload,usage,inputTokens}' as tokens_in,
            e.payload_json #>> '{payload,usage,outputTokens}' as tokens_out,
            e.payload_json #>> '{payload,usage,costUsd}' as cost,
            e.payload_json #>> '{payload,errorType}' as error_type
            """;

    private static final RowMapper<ModelLog> ROW = (rs, i) -> new ModelLog(
            rs.getObject("id", UUID.class), rs.getTimestamp("created_at").toInstant(),
            rs.getString("run_id") == null ? null : UUID.fromString(rs.getString("run_id")),
            rs.getString("provider"), rs.getString("model"), rs.getString("operation"),
            rs.getString("outcome"), rs.getString("latency") == null ? null : rs.getInt("latency"),
            rs.getString("tokens_in") == null ? null : rs.getLong("tokens_in"),
            rs.getString("tokens_out") == null ? null : rs.getLong("tokens_out"),
            rs.getBigDecimal("cost"), rs.getString("error_type"));

    public List<ModelLog> list(ModelLog.Filter f) {
        String run = f.runId() == null ? "" : f.runId().toString();
        return jdbc.query("select " + COLUMNS + """
                from outbox_event e
                where event_type = 'model_call' and created_at >= ?
                  and (? = '' or payload_json ->> 'runId' = ?)
                  and (? = '' or payload_json ->> 'status' = ?)
                  and strpos(lower(concat_ws(' ', payload_json #>> '{payload,model}',
                                                  payload_json #>> '{payload,operation}')), ?) > 0
                  and (created_at, id) < (?, ?)
                order by created_at desc, id desc limit ?
                """, ROW, Timestamp.from(f.since()), run, run, f.status(), f.status(),
                f.search(), Timestamp.from(f.before()), f.beforeId(), ModelLog.Filter.PAGE_SIZE + 1);
    }

    public List<ModelLog> claim(Instant start, int minimumAgeSeconds) {
        return jdbc.query("""
                with batch as (
                    select id from outbox_event
                    where event_type = 'model_call' and bq_delivered_at is null
                      and created_at >= ? and (bq_retry_at is null or bq_retry_at <= now())
                      and created_at <= now() - make_interval(secs => ?)
                    order by created_at, id limit 200 for update skip locked
                )
                update outbox_event e set bq_retry_at = now() + interval '5 minutes'
                from batch where e.id = batch.id returning
                """ + COLUMNS, ROW, Timestamp.from(start), minimumAgeSeconds);
    }

    public void acknowledge(List<UUID> ids) {
        if (ids.isEmpty()) return;
        jdbc.update("update outbox_event set bq_delivered_at = now(), bq_retry_at = null "
                        + "where event_type = 'model_call' and id = any (?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids.toArray())));
    }
}
