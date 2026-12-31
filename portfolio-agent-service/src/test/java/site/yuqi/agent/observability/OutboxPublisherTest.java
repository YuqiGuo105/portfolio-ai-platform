package site.yuqi.agent.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.OperationType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OutboxPublisherTest {
    @Test void onlyRetriesRejectedItemsAndNeverCreatesDailyShards() throws Exception {
        var repo = mock(OutboxRepository.class);
        var client = mock(OpenSearchClient.class);
        var publisher = new OutboxPublisher(repo, client, new ObjectMapper());
        ReflectionTestUtils.setField(publisher,"batchSize",100);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var malformed = UUID.randomUUID();
        var event = """
                {"eventType":"model_call.completed","timestamp":"2026-12-30T01:00:00Z",
                 "payload":{"operation":"voice_live","input":"PRIVATE_VALUE","model":"qwen"}}
                """;
        when(repo.findPendingBatch(100)).thenReturn(List.of(
                new OutboxRepository.OutboxEvent(first,"model_call",event,0,Instant.now()),
                new OutboxRepository.OutboxEvent(malformed,"bad","not-json",0,Instant.now()),
                new OutboxRepository.OutboxEvent(second,"model_call",event,1,Instant.now())));
        var good = BulkResponseItem.of(b -> b.operationType(OperationType.Index)
                .index(OutboxPublisher.TIMELINE).id(first.toString()).status(201));
        var bad = BulkResponseItem.of(b -> b.operationType(OperationType.Index)
                .index(OutboxPublisher.TIMELINE).id(second.toString()).status(429)
                .error(e -> e.type("rejected_execution_exception").reason("busy")));
        var response = BulkResponse.of(b -> b.took(1).errors(true).items(List.of(good, bad)));
        when(client.bulk(any(BulkRequest.class))).thenReturn(response);
        publisher.publishPendingEvents();
        var request = ArgumentCaptor.forClass(BulkRequest.class);
        verify(client).bulk(request.capture());
        var ops = request.getValue().operations();
        assertThat(ops).hasSize(2);
        assertThat(ops.get(0).index().index()).isEqualTo("platform-operation-events-v1");
        assertThat(ops.get(0).index().id()).isEqualTo(first.toString());
        assertThat(ops.get(0).index().document().toString()).contains("voice_live").doesNotContain("PRIVATE_VALUE");
        verify(repo).markPublished(List.of(first));
        verify(repo).markFailedWithRetry(List.of(malformed,second));
    }

    @Test
    @EnabledIfSystemProperty(named="model.logs.test.port", matches="[0-9]+")
    void wakeAndTimerCannotTakeTheSameRows() throws Exception {
        String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("model.logs.test.port") + "/postgres";
        try (var ds = new SingleConnectionDataSource(url, "testadmin", "", true)) {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("set search_path = pg_temp");
            for (String script : List.of("V3__outbox.sql","V6__outbox_retry_enhancement.sql")) {
                ScriptUtils.executeSqlScript(ds.getConnection(), new ClassPathResource("db/migration/" + script));
            }
            var repo = new OutboxRepository(jdbc, event -> {});
            repo.insert("model_call", "{}");
            var first = repo.findPendingBatch(10);
            assertThat(first).hasSize(1);
            assertThat(repo.findPendingBatch(10)).isEmpty();
            jdbc.update("update outbox_event set next_retry_at=now()");
            var retry = repo.findPendingBatch(10);
            assertThat(retry).isEqualTo(first);
            var id = first.get(0).id();
            repo.markPublished(List.of(id));
            repo.markFailedWithRetry(List.of(id));
            assertThat(repo.countPending()).isZero();
            assertThat(repo.countDeadLetters()).isZero();
        }
    }
}
