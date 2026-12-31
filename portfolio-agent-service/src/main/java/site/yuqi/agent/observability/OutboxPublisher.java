package site.yuqi.agent.observability;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.IndexOperation;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One redacted projection per event into the same fixed index the admin timeline uses.
 * The full event stays in PostgreSQL. Never create per-day or per-category shards. */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxPublisher {

    private final OutboxRepository outboxRepo;
    private final OpenSearchClient openSearchClient;
    private final ObjectMapper objectMapper;

    @Value("${observability.outbox.batch-size:100}")
    private int batchSize;

    static final String TIMELINE = "platform-operation-events-v1";

    @Scheduled(fixedDelayString = "${observability.outbox.poll-interval-ms:5000}")
    public synchronized void publishPendingEvents() {
        var pending = outboxRepo.findPendingBatch(batchSize);
        if (pending.isEmpty()) return;
        var sent = new ArrayList<UUID>();
        var failed = new ArrayList<UUID>();
        var published = new ArrayList<UUID>();
        var builder = new BulkRequest.Builder();
        for (var event : pending) {
            try {
                Map<String, Object> doc = objectMapper.readValue(event.payloadJson(), new TypeReference<>() {});
                doc.putIfAbsent("eventId", event.id().toString());
                var projection = operationDocument(doc);
                builder.operations(op -> op.index(IndexOperation.of(idx -> idx.index(TIMELINE)
                        .id(doc.get("eventId").toString()).document(projection))));
                sent.add(event.id());
            } catch (Exception invalid) {
                failed.add(event.id());
                log.warn("Invalid outbox event id={} type={}", event.id(), invalid.getClass().getSimpleName());
            }
        }
        if (!sent.isEmpty()) {
            try {
                BulkResponse response = openSearchClient.bulk(builder.build());
                // OpenSearch returns items in submission order, including partial failures.
                if (response.items().size() != sent.size()) throw new IllegalStateException("Incomplete receipt");
                for (int i = 0; i < sent.size(); i++) {
                    var item = response.items().get(i);
                    var id = sent.get(i);
                    if (item.error() == null && item.status() >= 200 && item.status() < 300) {
                        published.add(id);
                    } else {
                        failed.add(id);
                        String type = item.error() == null ? null : item.error().type();
                        log.warn("OpenSearch write rejected index={} id={} status={} type={}", TIMELINE, id,
                                item.status(), type != null && type.matches("[a-z_]{1,100}") ? type : "unknown");
                    }
                }
            } catch (Exception ex) {
                log.warn("OpenSearch bulk receipt unavailable count={} type={}", sent.size(), ex.getClass().getSimpleName());
                failed.clear();
                published.clear();
                pending.forEach(e -> failed.add(e.id()));
            }
        }
        if (!published.isEmpty()) outboxRepo.markPublished(published);
        if (!failed.isEmpty()) outboxRepo.markFailedWithRetry(failed);
    }

    private Map<String, Object> operationDocument(Map<String, Object> doc) {
        Map<String, Object> payload = doc.get("payload") instanceof Map<?, ?> raw
                ? sanitizeAttributes(raw)
                : Map.of();
        Map<String, Object> operation = new java.util.LinkedHashMap<>();
        putIfPresent(operation, "eventId", doc.get("eventId"));
        putIfPresent(operation, "eventType", doc.get("eventType"));
        operation.put("schemaVersion", doc.getOrDefault("schemaVersion", 1));
        putIfPresent(operation, "occurredAt", doc.get("timestamp"));
        putIfPresent(operation, "traceId", doc.get("traceId"));
        putIfPresent(operation, "spanId", doc.get("spanId"));
        putIfPresent(operation, "runId", doc.get("runId"));
        putIfPresent(operation, "correlationId", doc.get("correlationId"));
        putIfPresent(operation, "causationId", doc.get("causationId"));
        putIfPresent(operation, "idempotencyKey", doc.get("idempotencyKey"));
        putIfPresent(operation, "actor", doc.get("actor"));
        putIfPresent(operation, "subject", doc.get("subject"));
        putIfPresent(operation, "sourceService", doc.get("service"));
        putIfPresent(operation, "status", doc.get("status"));
        operation.put("attempt", doc.getOrDefault("attempt", 1));
        putIfPresent(operation, "durationMs", doc.get("latencyMs"));
        operation.put("attributes", payload);
        return operation;
    }

    private Map<String, Object> sanitizeAttributes(Map<?, ?> payload) {
        Map<String, Object> sanitized = new java.util.LinkedHashMap<>();
        java.util.Set<String> allowed = java.util.Set.of(
                "route", "topic", "toolName", "model", "provider", "operation",
                "zeroHit", "returnedChunks", "retrievalStrategy", "verdict", "category",
                "promptVersion", "generationTier", "requiresConfirmation", "riskLevel");
        payload.forEach((key, value) -> {
            String field = String.valueOf(key);
            if (allowed.contains(field) && isScalar(value)) sanitized.put(field, value);
        });
        return sanitized;
    }

    private static boolean isScalar(Object value) {
        return value == null || value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (value != null && (!(value instanceof String text) || !text.isBlank())) target.put(key, value);
    }

}
