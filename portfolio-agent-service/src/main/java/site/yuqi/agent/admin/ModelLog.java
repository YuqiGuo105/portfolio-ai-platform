package site.yuqi.agent.admin;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** The only projection allowed across either admin or BigQuery boundaries. */
public record ModelLog(UUID eventId, Instant createdAt, UUID runId, String provider,
                       String model, String operation, String status, Integer latencyMs,
                       Long inputTokens, Long outputTokens, BigDecimal costUsd, String errorType) {

    public ModelLog {
        model = label(model);
        operation = label(operation);
        errorType = errorType == null ? null : label(errorType);
        if (model.startsWith("qwen")) provider = "qwen"; // Older gateway events label every model google.
        else if (model.startsWith("gemini")) provider = "google";
        else provider = label(provider);
        status = switch (status == null ? "" : status) {
            case "success", "failed", "cancelled" -> status;
            default -> "unknown";
        };
    }

    private static String label(String value) {
        return value != null && value.matches("[a-zA-Z0-9_./:-]{1,100}") ? value : "unknown";
    }

    public record Filter(Instant since, UUID runId, String status, String search, Instant before, UUID beforeId) {
        public static final int PAGE_SIZE = 100;
    }
}
