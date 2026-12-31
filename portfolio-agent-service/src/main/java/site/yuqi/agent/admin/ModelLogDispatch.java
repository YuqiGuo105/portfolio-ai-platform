package site.yuqi.agent.admin;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import reactor.core.scheduler.Schedulers;
import site.yuqi.agent.observability.OutboxPublisher;
import site.yuqi.agent.observability.OutboxRepository;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keep a request active while draining a batch on request-based Cloud Run.
 * Callers cannot supply payloads, destinations or filters, or read any results. */
@Slf4j
@RestController
@ConditionalOnProperty(name = "agent.model-logs.dispatch.enabled", havingValue = "true")
public class ModelLogDispatch {
    private static final String PATH = "/internal/model-logs/dispatch";
    private static final String IDENTITY = "X-Model-Log-Identity";
    private final BigQueryModelLogs warehouse;
    private final OutboxPublisher search;
    private final String audience;
    private final Set<String> subjects;
    private final JwtDecoder decoder;
    private final RestClient http;
    private final AtomicBoolean sending = new AtomicBoolean();
    private final AtomicBoolean dirty = new AtomicBoolean();

    public ModelLogDispatch(BigQueryModelLogs warehouse, OutboxPublisher search,
                            @Value("${MODEL_LOG_SYNC_ORIGIN}") String origin,
                            @Value("${MODEL_LOG_SYNC_SUBJECTS}") Set<String> subjects) {
        if (!origin.matches("https://portfolio-agent-service-[a-z0-9.-]+[.]run[.]app")
                || subjects.isEmpty() || subjects.stream().anyMatch(s -> !s.matches("[0-9]{10,30}"))) {
            throw new IllegalArgumentException("Invalid log dispatch config");
        }
        this.warehouse = warehouse;
        this.search = search;
        this.audience = origin + PATH;
        this.subjects = subjects;
        var rest = new RestTemplateBuilder().setConnectTimeout(Duration.ofSeconds(2));
        var jwt = NimbusJwtDecoder.withJwkSetUri("https://www.googleapis.com/oauth2/v3/certs")
                .restOperations(rest.setReadTimeout(Duration.ofSeconds(3)).build()).build();
        jwt.setJwtValidator(JwtValidators.createDefaultWithIssuer("https://accounts.google.com"));
        this.decoder = jwt;
        this.http = RestClient.create(rest.setReadTimeout(Duration.ofSeconds(25)).build());
    }

    @PostMapping(PATH)
    public ResponseEntity<Void> dispatch(@RequestHeader(value = IDENTITY, required = false) String token) {
        if (token == null || token.length() > 8192) return ResponseEntity.status(401).build();
        try {
            Jwt jwt = decoder.decode(token);
            if (jwt.getExpiresAt() == null || jwt.getSubject() == null || !subjects.contains(jwt.getSubject())
                    || jwt.getAudience() == null || !jwt.getAudience().contains(audience)) {
                return ResponseEntity.status(403).build();
            }
        } catch (JwtException invalid) {
            return ResponseEntity.status(401).build();
        }
        warehouse.export();
        search.publishPendingEvents();
        return ResponseEntity.noContent().build();
    }

    // Coalesce bursts from a text turn. Never block model streaming or signal a rolled-back row.
    @TransactionalEventListener(fallbackExecution = true)
    public void onCommit(OutboxRepository.DispatchSignal signal) {
        dirty.set(true);
        if (!sending.compareAndSet(false, true)) return;
        Schedulers.boundedElastic().schedule(() -> {
            dirty.set(false);
            try {
                String identity = http.get().uri("http://metadata.google.internal/computeMetadata/v1/"
                                + "instance/service-accounts/default/identity?audience={audience}", audience)
                        .header("Metadata-Flavor", "Google").retrieve().body(String.class);
                if (identity == null || identity.isBlank()) throw new IllegalStateException();
                http.post().uri(audience).header(IDENTITY, identity.trim()).retrieve().toBodilessEntity();
            } catch (Exception ex) {
                log.warn("Model log dispatch deferred ({})", ex.getClass().getSimpleName());
            } finally {
                sending.set(false);
                if (dirty.get()) onCommit(signal);
            }
        });
    }
}
