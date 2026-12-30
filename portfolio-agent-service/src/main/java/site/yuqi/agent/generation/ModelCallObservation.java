package site.yuqi.agent.generation;

import com.fasterxml.jackson.databind.JsonNode;
import site.yuqi.agent.observability.EventRecorder;
import site.yuqi.ai.contracts.event.EventTypes;
import site.yuqi.ai.contracts.event.PlatformEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** One blocking provider invocation; never retain prompts, responses or exception messages. */
public final class ModelCallObservation implements AutoCloseable {
    private static final ThreadLocal<UUID> RUN = new ThreadLocal<>();

    static Runnable inRun(UUID runId, Runnable work) {
        return () -> {
            try (var scope = new RunScope(runId)) { work.run(); }
        };
    }

    // Re-establish the run at each boundedElastic callback, restoring any enclosing run on exit.
    public static final class RunScope implements AutoCloseable {
        private final UUID previous = RUN.get();
        public RunScope(UUID runId) { RUN.set(runId); }
        @Override public void close() {
            if (previous == null) RUN.remove();
            else RUN.set(previous);
        }
    }

    private final EventRecorder events;
    private final UUID runId;
    private final String model;
    private final String operation;
    private final long started = System.nanoTime();
    private final GenerationUsage usage = new GenerationUsage();
    private boolean success;

    public ModelCallObservation(EventRecorder events, String model, String operation) {
        this(events, RUN.get(), model, operation);
    }

    public ModelCallObservation(EventRecorder events, UUID runId, String model, String operation) {
        this.events = events;
        this.runId = runId;
        this.model = model;
        this.operation = operation;
    }

    static String provider(String model) {
        if (model == null) return "unknown";
        if (model.startsWith("qwen")) return "qwen";
        if (model.startsWith("gemini")) return "google";
        if (model.startsWith("gpt-")) return "openai";
        return "unknown";
    }

    public void completed(JsonNode receipt) {
        success = true;
        if (receipt != null) usage.observe(receipt);
    }

    @Override public void close() {
        String name = model == null ? "unknown" : model;
        events.record(PlatformEvent.now(EventTypes.MODEL_CALL_COMPLETED)
                .runId(runId).service("agent-runtime-service")
                .latencyMs((int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .status(success ? "success" : "failed")
                .payload(Map.of("provider", provider(name), "model", name, "operation", operation,
                        "usage", usage.snapshot(name))).build());
    }
}
