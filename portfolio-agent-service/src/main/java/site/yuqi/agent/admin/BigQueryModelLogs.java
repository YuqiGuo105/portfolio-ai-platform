package site.yuqi.agent.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.auth.oauth2.GoogleCredentials;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

/** Optional warehouse mirror. No network calls from a chat request or during startup. */
@Component
@ConditionalOnProperty(name = "agent.model-logs.bigquery.enabled", havingValue = "true")
@Slf4j
public class BigQueryModelLogs {
    private final ModelLogRepository repository;
    private final ObjectMapper mapper;
    private final String table;
    private final String insertPath;
    private final String location;
    private final Instant start;
    private final Transport transport;

    interface Transport {
        JsonNode post(String path, Object body) throws IOException;
    }

    @Autowired
    BigQueryModelLogs(ModelLogRepository repository, ObjectMapper mapper,
                      @Value("${MODEL_LOG_BQ_PROJECT}") String project,
                      @Value("${MODEL_LOG_BQ_DATASET}") String dataset,
                      @Value("${MODEL_LOG_BQ_LOCATION}") String location,
                      @Value("${MODEL_LOG_BQ_START}") String start) {
        this(repository, mapper, project, dataset, location, Instant.parse(start), new GoogleTransport(project));
    }

    BigQueryModelLogs(ModelLogRepository repository, ObjectMapper mapper, String project,
                      String dataset, String location, Instant start, Transport transport) {
        if (!project.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]") || !dataset.matches("[a-zA-Z_][a-zA-Z0-9_]{0,127}")
                || !location.matches("[a-zA-Z0-9-]{2,40}")) {
            throw new IllegalArgumentException("Invalid model log warehouse configuration");
        }
        this.repository = repository;
        this.mapper = mapper.copy().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.table = project + "." + dataset + ".model_calls";
        this.insertPath = "/datasets/" + dataset + "/tables/model_calls/insertAll";
        this.location = location;
        this.start = start;
        this.transport = transport;
    }

    // Fixed-rate reactive scheduling keeps ADC and warehouse I/O off the shared scheduler.
    @Scheduled(fixedRate = 60_000, initialDelay = 5_000)
    public Mono<Void> exportPending() {
        return Mono.<Void>fromRunnable(this::export).subscribeOn(Schedulers.boundedElastic());
    }

    void export() {
        try {
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
            var batch = repository.claim(start.isAfter(cutoff) ? start : cutoff);
            if (batch.isEmpty()) return;
            var rows = batch.stream().map(row -> {
                ObjectNode fields = mapper.valueToTree(row);
                fields.put("createdAt", BigDecimal.valueOf(row.createdAt().getEpochSecond())
                        .add(BigDecimal.valueOf(row.createdAt().getNano(), 9)));
                return Map.of("insertId", row.eventId().toString(), "json", fields);
            }).toList();
            JsonNode result = transport.post(insertPath,
                    Map.of("rows", rows, "skipInvalidRows", true));
            if (!"bigquery#tableDataInsertAllResponse".equals(result.path("kind").asText())
                    || result.has("error") || result.has("insertErrors") && !result.get("insertErrors").isArray()) {
                throw new IOException("Unexpected insert receipt");
            }
            BitSet rejected = new BitSet(batch.size());
            for (JsonNode error : result.path("insertErrors")) {
                JsonNode index = error.path("index");
                if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0
                        || index.intValue() >= batch.size()) throw new IOException("Invalid receipt position");
                rejected.set(index.intValue());
            }
            var accepted = new ArrayList<java.util.UUID>();
            for (int i = 0; i < batch.size(); i++) {
                if (!rejected.get(i)) accepted.add(batch.get(i).eventId());
            }
            repository.acknowledge(accepted);
            if (!rejected.isEmpty()) log.warn("BigQuery model log rows pending retry: {}", rejected.cardinality());
        } catch (Exception ex) {
            // Credentials, provider error bodies and row values must never appear in logs.
            log.warn("Model log export pending retry ({})", ex.getClass().getSimpleName());
        }
    }

    public List<ModelLog> list(ModelLog.Filter f) throws IOException {
        String query = """
                SELECT TO_JSON_STRING(t)
                FROM (
                    SELECT eventId, createdAt, runId, provider, model, operation, status, latencyMs,
                           inputTokens, outputTokens, costUsd, errorType
                    FROM `%s`
                    WHERE createdAt >= @since AND createdAt <= @before
                      AND (createdAt < @before OR eventId < @beforeId)
                      AND (@run = '' OR runId = @run) AND (@status = '' OR status = @status)
                      AND STRPOS(LOWER(CONCAT(model, ' ', operation)), @search) > 0
                    QUALIFY ROW_NUMBER() OVER (PARTITION BY eventId ORDER BY createdAt DESC) = 1
                ) t ORDER BY createdAt DESC, eventId DESC LIMIT %d
                """.formatted(table, ModelLog.Filter.PAGE_SIZE + 1);
        var response = transport.post("/queries", Map.of(
                "query", query, "useLegacySql", false, "parameterMode", "NAMED", "location", location,
                "maximumBytesBilled", "104857600", "timeoutMs", 8000, "queryParameters", List.of(
                        parameter("since", "TIMESTAMP", f.since().toString()),
                        parameter("before", "TIMESTAMP", f.before().toString()),
                        parameter("beforeId", "STRING", f.beforeId().toString()),
                        parameter("run", "STRING", f.runId() == null ? "" : f.runId().toString()),
                        parameter("search", "STRING", f.search()), parameter("status", "STRING", f.status()))));
        if (!response.path("jobComplete").asBoolean() || response.has("pageToken") || response.has("error")
                || response.path("totalRows").asInt(-1) != response.path("rows").size()) {
            throw new IOException("Incomplete model log query");
        }
        List<ModelLog> rows = new ArrayList<>();
        for (JsonNode row : response.path("rows")) {
            rows.add(mapper.readValue(row.at("/f/0/v").asText(), ModelLog.class));
        }
        return rows;
    }

    private static Map<String, Object> parameter(String name, String type, String value) {
        return Map.of("name", name, "parameterType", Map.of("type", type), "parameterValue", Map.of("value", value));
    }

    private static final class GoogleTransport implements Transport {
        private final RestClient client;
        private GoogleCredentials credentials;

        GoogleTransport(String project) {
            var http = new SimpleClientHttpRequestFactory();
            http.setConnectTimeout(3000);
            http.setReadTimeout(10000);
            client = RestClient.builder().requestFactory(http)
                    .baseUrl("https://bigquery.googleapis.com/bigquery/v2/projects/" + project).build();
        }

        private synchronized String token() throws IOException {
            if (credentials == null) credentials = GoogleCredentials.getApplicationDefault()
                    .createScoped("https://www.googleapis.com/auth/bigquery");
            credentials.refreshIfExpired();
            return credentials.getAccessToken().getTokenValue();
        }

        @Override public JsonNode post(String path, Object body) throws IOException {
            String token = token();
            return client.post().uri(path).headers(headers -> headers.setBearerAuth(token))
                    .body(body).retrieve().body(JsonNode.class);
        }
    }
}
