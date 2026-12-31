package site.yuqi.agent.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import site.yuqi.agent.web.AuthenticatedPrincipal;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelLogsTest {
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final ModelLogRepository database = mock(ModelLogRepository.class);
    final UUID run = UUID.randomUUID();

    ModelLog row() {
        return new ModelLog(UUID.randomUUID(), Instant.now(), run, "google", "qwen-test", "intent",
                "success", 42, 10L, 2L, new BigDecimal("0.000012"), null);
    }

    BigQueryModelLogs storage(BigQueryModelLogs.Transport transport) {
        return new BigQueryModelLogs(database, json, "test-project", "ops", "US", Instant.EPOCH, transport);
    }

    @Test void adminGateAndNoSilentFallback() {
        var api = new AdminModelLogController(database, Optional.empty());
        var request = new MockHttpServletRequest();
        assertThat(api.list(request, "recent", 24, null, "", "", null, null).getStatusCode().value()).isEqualTo(403);
        request.setAttribute(AuthenticatedPrincipal.REQUEST_ATTR, new AuthenticatedPrincipal(
                AuthenticatedPrincipal.Source.USER_JWT, "id", null, Set.of("VIEWER")));
        assertThat(api.list(request, "bigquery", 24, null, "", "", null, null).getStatusCode().value()).isEqualTo(403);
        request.setAttribute(AuthenticatedPrincipal.REQUEST_ATTR, new AuthenticatedPrincipal(
                AuthenticatedPrincipal.Source.INTERNAL_PROXY, null, null, Set.of()));
        assertThat(api.list(request, "bigquery", 24, null, "", "", null, null).getStatusCode().value()).isEqualTo(503);
        assertThat(api.list(request, "recent", 9999, null, "", "", null, null).getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(database);
        when(database.list(any())).thenReturn(java.util.Collections.nCopies(101, row()));
        var response = api.list(request, "recent", 24, run, "", "", null, null);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        var body = json.valueToTree(response.getBody());
        assertThat(body.path("items")).hasSize(100);
        assertThat(body.path("hasMore").asBoolean()).isTrue();
        assertThat(body.path("bigQueryEnabled").asBoolean()).isFalse();
    }

    @Test void onlyAcknowledgesCompleteAtomicLoads() {
        var first = row();
        var second = row();
        when(database.claim(any(), eq(0))).thenReturn(List.of(first, second));
        storage((path, body) -> {
            assertThat(path).isEqualTo("/jobs?uploadType=multipart");
            var upload = (BigQueryModelLogs.Upload) body;
            String mime = new String(upload.bytes(), java.nio.charset.StandardCharsets.UTF_8);
            String[] parts = mime.split("\r\n\r\n");
            var metadata = json.readTree(parts[1].split("\r\n")[0]);
            assertThat(metadata.at("/configuration/load/createDisposition").asText()).isEqualTo("CREATE_NEVER");
            assertThat(metadata.at("/configuration/load/destinationTable/tableId").asText()).isEqualTo("model_calls");
            assertThat(json.readValue(parts[2].split("\n")[0], ModelLog.class)).isEqualTo(first);
            return json.valueToTree(Map.of("jobReference", metadata.path("jobReference"),
                    "status", Map.of("state", "DONE"), "statistics", Map.of("load", Map.of("outputRows", "2"))));
        }).export();
        storage((path, body) -> { throw new IOException("timeout"); }).export();
        storage((path, body) -> json.readTree("{}")).export();
        storage((path, body) -> json.valueToTree(Map.of("jobReference",
                Map.of("jobId", ((BigQueryModelLogs.Upload) body).boundary()), "status", Map.of("state", "DONE"),
                "statistics", Map.of("load", Map.of("outputRows", "1"))))).export();
        verify(database, times(4)).claim(any(), eq(0));
        verify(database).acknowledge(List.of(first.eventId(), second.eventId()));
        verifyNoMoreInteractions(database);
    }

    @Test void recoversLoadReceiptWithoutUploadingAgain() {
        var item = row();
        when(database.claim(any(), eq(0))).thenReturn(List.of(item));
        var job = new java.util.concurrent.atomic.AtomicReference<String>();
        storage((path, body) -> {
            if (body instanceof BigQueryModelLogs.Upload upload) {
                assertThat(job.compareAndSet(null, upload.boundary())).isTrue();
                throw new org.springframework.web.client.ResourceAccessException("timeout");
            }
            assertThat(path).isEqualTo("/jobs/" + job.get() + "?location=US");
            return json.valueToTree(Map.of("jobReference", Map.of("jobId", job.get()),
                    "status", Map.of("state", "DONE"), "statistics", Map.of("load", Map.of("outputRows", "1"))));
        }).export();
        verify(database).acknowledge(List.of(item.eventId()));
    }

    @Test void boundedQueryUsesParametersAndRejectsUnfinishedJobs() throws Exception {
        var expected = row();
        var filter = new ModelLog.Filter(Instant.EPOCH, run, "", "private-search", Instant.now(), UUID.randomUUID());
        var warehouse = storage((path, body) -> {
            var query = json.valueToTree(body);
            assertThat(path).isEqualTo("/queries");
            assertThat(query.path("query").asText()).contains("@since", "@search", "PARTITION BY eventId")
                    .doesNotContain("private-search", run.toString());
            assertThat(query.path("maximumBytesBilled").asLong()).isEqualTo(16777216);
            return json.valueToTree(Map.of("jobComplete", true, "totalRows", "1", "rows",
                    List.of(Map.of("f", List.of(Map.of("v", json.writeValueAsString(expected)))))));
        });
        assertThat(warehouse.list(filter)).containsExactly(expected);
        assertThatThrownBy(() -> storage((path, body) -> json.readTree("{}")).list(filter))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> new BigQueryModelLogs(database, json, "test-project", "bad.name", "US",
                Instant.EPOCH, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @EnabledIfSystemProperty(named = "model.logs.test.port", matches = "[0-9]+")
    void postgresProjectionCursorAndIndependentLeases() throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("model.logs.test.port") + "/postgres";
        try (var ds = new SingleConnectionDataSource(url, "testadmin", "", true)) {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("set search_path = pg_temp");
            for (String script : List.of("V3__outbox.sql", "V8__model_log_export.sql")) {
                ScriptUtils.executeSqlScript(ds.getConnection(), new ClassPathResource("db/migration/" + script));
            }
            var repo = new ModelLogRepository(jdbc);
            String payload = """
                    {"status":"success","runId":"%s","userId":"private","payload":{
                    "input":"private","output":"private","model":"qwen-test","operation":"intent",
                    "usage":{"inputTokens":13,"outputTokens":0},"secret":"private"}}
                    """.formatted(run);
            jdbc.update("""
                    insert into outbox_event(event_type, payload_json, created_at)
                    select 'model_call', ?::jsonb, now() - interval '1 minute' from generate_series(1, 102)
                    """, payload);
            jdbc.update("insert into outbox_event(event_type, payload_json) values ('answer', ?::jsonb)", payload);
            var first = repo.list(new ModelLog.Filter(Instant.EPOCH, run, "success", "qwen", Instant.now(), run));
            assertThat(first).hasSize(101);
            assertThat(json.writeValueAsString(first)).doesNotContain("private");
            assertThat(first.get(0).costUsd()).isNull();
            assertThat(first.get(0).outputTokens()).isZero();
            var cursor = first.get(99);
            var rest = repo.list(new ModelLog.Filter(Instant.EPOCH, run, "", "", cursor.createdAt(), cursor.eventId()));
            assertThat(rest).hasSize(2).doesNotContainAnyElementsOf(first.subList(0, 100));
            assertThat(repo.list(new ModelLog.Filter(Instant.EPOCH, run, "failed", "", Instant.now(), run))).isEmpty();
            assertThat(repo.claim(Instant.EPOCH, 90)).isEmpty();
            assertThat(repo.claim(Instant.EPOCH, 0)).hasSize(102);
            assertThat(repo.claim(Instant.EPOCH, 0)).isEmpty();
            repo.acknowledge(List.of(cursor.eventId()));
            jdbc.update("update outbox_event set bq_retry_at = now()");
            assertThat(repo.claim(Instant.EPOCH, 0)).hasSize(101).doesNotContain(cursor);
            assertThat(jdbc.queryForObject("select count(*) from outbox_event where status = 'pending'", Integer.class))
                    .isEqualTo(103);
        }
    }
}
