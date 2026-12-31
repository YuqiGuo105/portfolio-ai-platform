package site.yuqi.agent.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.auth.oauth2.GoogleCredentials;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Optional warehouse mirror. No network calls from a chat request or during startup. */
@Component
@ConditionalOnProperty(name = "agent.model-logs.bigquery.enabled", havingValue = "true")
@Slf4j
public class BigQueryModelLogs {
    private final ModelLogRepository repository;
    private final ObjectMapper mapper;
    private final String table;
    private final String project;
    private final String dataset;
    private final String location;
    private final Instant start;
    private final Transport transport;

    @Value("${agent.model-logs.dispatch.enabled:false}")
    private boolean dispatchEnabled;

    interface Transport {
        JsonNode request(String path, Object body) throws IOException;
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
        this.project = project;
        this.dataset = dataset;
        this.location = location;
        this.start = start;
        this.transport = transport;
    }

    // Fixed-rate reactive scheduling keeps ADC and warehouse I/O off the shared scheduler.
    @Scheduled(fixedRate = 60_000, initialDelay = 5_000)
    public Mono<Void> exportPending() {
        // On wake-up, let the request with allocated CPU claim fresh rows before the timer.
        return Mono.<Void>fromRunnable(() -> export(dispatchEnabled ? 45 : 0))
                .subscribeOn(Schedulers.boundedElastic());
    }

    void export() {
        export(0);
    }

    private synchronized void export(int minimumAgeSeconds) {
        try {
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
            var batch = repository.claim(start.isAfter(cutoff) ? start : cutoff, minimumAgeSeconds);
            if (batch.isEmpty()) return;
            String job = "mrpot_" + UUID.randomUUID();
            var destination = Map.of("projectId", project, "datasetId", dataset, "tableId", "model_calls");
            var load = Map.of("destinationTable", destination, "sourceFormat", "NEWLINE_DELIMITED_JSON",
                    "createDisposition", "CREATE_NEVER", "writeDisposition", "WRITE_APPEND");
            var metadata = Map.of("jobReference", Map.of("jobId", job, "location", location, "projectId", project),
                    "configuration", Map.of("load", load));
            String path = "/jobs/" + job + "?location=" + location;
            JsonNode result;
            try {
                result = transport.request("/jobs?uploadType=multipart", upload(job, metadata, batch));
            } catch (ResourceAccessException ambiguous) {
                // The server may already be loading this batch. Recover that receipt before retrying.
                result = transport.request(path, null);
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (!"DONE".equals(result.at("/status/state").asText())) {
                if (!job.equals(result.at("/jobReference/jobId").asText()) || result.has("error")
                        || System.nanoTime() >= deadline) throw new IOException("Missing load receipt");
                Thread.sleep(800);
                result = transport.request(path, null);
            }
            // Batch load is atomic. Never acknowledge partial or ambiguous receipts.
            if (!job.equals(result.at("/jobReference/jobId").asText()) || result.has("error")
                    || result.path("status").has("errorResult")
                    || result.at("/statistics/load/outputRows").asInt(-1) != batch.size()) {
                throw new IOException("Unconfirmed model log load");
            }
            repository.acknowledge(batch.stream().map(ModelLog::eventId).toList());
            log.info("BigQuery batch delivered rows={} job={}", batch.size(), job);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            // Credentials, provider error bodies and row values must never appear in logs.
            log.warn("Model log export pending retry ({})", ex.getClass().getSimpleName());
        }
    }

    record Upload(String boundary, byte[] bytes) {}

    private Upload upload(String boundary, Object metadata, List<ModelLog> rows) throws IOException {
        var content = new StringBuilder("--").append(boundary)
                .append("\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n")
                .append(mapper.writeValueAsString(metadata))
                .append("\r\n--").append(boundary).append("\r\nContent-Type: application/octet-stream\r\n\r\n");
        for (ModelLog row : rows) content.append(mapper.writeValueAsString(row)).append('\n');
        content.append("\r\n--").append(boundary).append("--\r\n");
        return new Upload(boundary, content.toString().getBytes(StandardCharsets.UTF_8));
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
        var response = transport.request("/queries", Map.of(
                "query", query, "useLegacySql", false, "parameterMode", "NAMED", "location", location,
                "maximumBytesBilled", "16777216", "timeoutMs", 8000, "queryParameters", List.of(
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

    static final class GoogleTransport implements Transport {
        private final String base;
        private final RestClient client;
        private GoogleCredentials credentials;

        GoogleTransport(String project) {
            var http = new SimpleClientHttpRequestFactory();
            http.setConnectTimeout(3000);
            http.setReadTimeout(10000);
            client = RestClient.builder().requestFactory(http).build();
            base = "/bigquery/v2/projects/" + project;
        }

        private synchronized String token() throws IOException {
            if (credentials == null) credentials = GoogleCredentials.getApplicationDefault()
                    .createScoped("https://www.googleapis.com/auth/bigquery");
            credentials.refreshIfExpired();
            return credentials.getAccessToken().getTokenValue();
        }

        @Override public JsonNode request(String path, Object body) throws IOException {
            String token = token();
            String url = "https://bigquery.googleapis.com" + (body instanceof Upload ? "/upload" : "") + base + path;
            if (body == null) return client.get().uri(url).headers(h -> h.setBearerAuth(token))
                    .retrieve().body(JsonNode.class);
            var request = client.post().uri(url).headers(h -> h.setBearerAuth(token));
            if (body instanceof Upload upload) {
                request.header("Content-Type", "multipart/related; boundary=" + upload.boundary());
                body = upload.bytes();
            }
            return request.body(body).retrieve().body(JsonNode.class);
        }
    }
}
