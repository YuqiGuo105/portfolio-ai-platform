package site.yuqi.agent.admin;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.util.ReflectionTestUtils;
import site.yuqi.agent.observability.OutboxPublisher;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ModelLogDispatchTest {
    @Test void requiresSignedWorkloadWithCorrectSubjectAndAudience() {
        var search = mock(OutboxPublisher.class);
        var bq = mock(BigQueryModelLogs.class);
        String origin = "https://portfolio-agent-service-test.a.run.app";
        String url = origin + "/internal/model-logs/dispatch";
        String voice = "123456789012345678901";
        var endpoint = new ModelLogDispatch(bq, search, origin, Set.of(voice));
        assertThat(endpoint.dispatch(null).getStatusCode().value()).isEqualTo(401);
        assertThat(endpoint.dispatch("not-a-jwt").getStatusCode().value()).isEqualTo(401);
        var verifier = mock(JwtDecoder.class);
        ReflectionTestUtils.setField(endpoint, "decoder", verifier);
        when(verifier.decode("wrong")).thenReturn(token("other", url));
        when(verifier.decode("foreign")).thenReturn(token(voice, origin));
        when(verifier.decode("voice")).thenReturn(token(voice, url));
        assertThat(endpoint.dispatch("wrong").getStatusCode().value()).isEqualTo(403);
        assertThat(endpoint.dispatch("foreign").getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(bq, search);
        assertThat(endpoint.dispatch("voice").getStatusCode().value()).isEqualTo(204);
        verify(bq).export();
        verify(search).publishPendingEvents();
    }

    private Jwt token(String sub, String audience) {
        return Jwt.withTokenValue("fixture").header("alg","RS256").subject(sub)
                .audience(java.util.List.of(audience)).expiresAt(Instant.now().plusSeconds(60)).build();
    }
}
