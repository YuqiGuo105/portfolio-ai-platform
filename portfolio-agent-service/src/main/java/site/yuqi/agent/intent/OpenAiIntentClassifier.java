package site.yuqi.agent.intent;

import site.yuqi.agent.language.ResponseLanguagePolicy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import site.yuqi.agent.generation.ModelCallObservation;
import site.yuqi.agent.observability.EventRecorder;
import site.yuqi.agent.guide.WebGuideCatalog;

import java.time.LocalDate;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Cheap OpenAI-backed intent classifier. Uses Chat Completions with
 * {@code response_format: { type: "json_object" }} to force strict JSON
 * output. The model id is read from {@code OPENAI_INTENT_MODEL} (env);
 * no hardcoded model names appear in business logic.
 *
 * <h3>Safety</h3>
 * <ol>
 *   <li>The LLM is given an allowlist of tool names from
 *       {@link ToolRegistry}. Output is re-checked.</li>
 *   <li>If JSON parsing fails or {@code targetTool} is not in the registry,
 *       this method throws and the orchestrator falls back to
 *       clarification.</li>
 *   <li>The classifier NEVER executes a tool or touches downstream state.</li>
 * </ol>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.intent.provider", havingValue = "openai", matchIfMissing = true)
public class OpenAiIntentClassifier implements IntentClassifier {

    private final ToolRegistry toolRegistry;
    private final WebClient.Builder webClientBuilder;
    private final EventRecorder events;
    private final ObjectMapper objectMapper;

    @Value("${agent.model.openai.api-key:}")
    private String apiKey;

    @Value("${agent.model.openai.base-url:https://api.openai.com/v1}")
    private String baseUrl;

    @Value("${agent.intent.openai.model:${OPENAI_INTENT_MODEL:gpt-4o-mini}}")
    private String defaultModel;

    @Value("${agent.intent.openai.escalation-model:${OPENAI_INTENT_ESCALATION_MODEL:gpt-4o}}")
    private String escalationModel;

    @Value("${agent.intent.openai.timeout-ms:15000}")
    private int timeoutMs;

    public OpenAiIntentClassifier(ToolRegistry toolRegistry,
                                  WebClient.Builder webClientBuilder,
                                  ObjectMapper objectMapper, EventRecorder events) {
        this.events = events;
        this.toolRegistry = toolRegistry;
        this.webClientBuilder = webClientBuilder;
        this.objectMapper = objectMapper;
    }

    @Override
    public IntentResult classify(IntentRequest request) {
        return classifyWithModel(request, defaultModel);
    }

    @Override
    public IntentResult escalate(IntentRequest request, IntentResult firstPass) {
        if (escalationModel == null || escalationModel.isBlank() || escalationModel.equals(defaultModel)) {
            return firstPass;
        }
        log.debug("Escalating intent classification: {} -> {}", defaultModel, escalationModel);
        return classifyWithModel(request, escalationModel);
    }

    @Override
    public IntentResult reviewRoute(IntentRequest request, IntentResult firstPass) {
        String reviewModel = escalationModel == null || escalationModel.isBlank()
                ? defaultModel
                : escalationModel;
        log.debug("Reviewing intent route with model {}", reviewModel);
        return classifyWithModel(
                request,
                reviewModel,
                buildRouteReviewSystemPrompt(),
                buildRouteReviewUserPrompt(request, firstPass));
    }

    // ── Internals ───────────────────────────────────────────────────────

    private IntentResult classifyWithModel(IntentRequest request, String model) {
        return classifyWithModel(request, model, buildSystemPrompt(), buildUserPrompt(request));
    }

    private IntentResult classifyWithModel(IntentRequest request,
                                           String model,
                                           String systemPrompt,
                                           String userPrompt) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IntentClassificationException(
                    "OPENAI_API_KEY is not configured — cannot classify intent.");
        }

        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("temperature", 0);
        body.set("response_format", objectMapper.createObjectNode().put("type", "json_object"));
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userPrompt);

        WebClient client = webClientBuilder.baseUrl(baseUrl).build();

        String content;
        try (var call = new ModelCallObservation(events, model, "intent")) {
            JsonNode resp = client.post()
                    .uri("/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .block();

            if (resp == null) {
                throw new IntentClassificationException("Empty response from OpenAI.");
            }
            JsonNode choices = resp.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new IntentClassificationException("OpenAI response missing choices: " + resp);
            }
            content = choices.get(0).path("message").path("content").asText(null);
            if (content == null || content.isBlank()) {
                throw new IntentClassificationException("OpenAI response missing message content.");
            }
            call.completed(resp.path("usage"));
        } catch (IntentClassificationException e) {
            throw e;
        } catch (Exception e) {
            throw new IntentClassificationException("OpenAI call failed: " + e.getMessage(), e);
        }

        return parseAndAllowlist(content);
    }

    /** Visible for testing — parse a raw model output and apply allowlist checks. */
    IntentResult parseAndAllowlist(String rawJson) {
        JsonNode node;
        try {
            node = objectMapper.readTree(rawJson);
        } catch (JsonProcessingException e) {
            throw new IntentClassificationException("LLM did not return valid JSON: " + e.getMessage(), e);
        }
        if (!node.isObject()) {
            throw new IntentClassificationException("LLM JSON is not an object.");
        }

        IntentType intent = parseIntent(node.path("intent").asText(""));
        String targetTool = nullIfBlank(node.path("targetTool").asText(null));

        // Allowlist enforcement: if a tool name is provided it MUST exist.
        if (targetTool != null && !toolRegistry.contains(targetTool)) {
            throw new IntentClassificationException(
                    "LLM returned non-allowlisted tool: " + targetTool);
        }

        double confidence = clamp(node.path("confidence").asDouble(0.0));
        String language = nullIfBlank(node.path("language").asText(null));
        String normalized = nullIfBlank(node.path("normalizedQuery").asText(null));
        Map<String, Object> entities = parseEntities(node.get("entities"));
        RiskLevel risk = parseRisk(node.path("riskLevel").asText(""));
        boolean requiresConfirmation = node.path("requiresConfirmation").asBoolean(false);
        List<String> missing = parseStringArray(node.get("missingEntities"));
        String clarification = nullIfBlank(node.path("clarificationQuestion").asText(null));
        String responsePolicy = nullIfBlank(node.path("responsePolicy").asText(null));
        List<String> responseConstraints = parseStringArray(node.get("responseConstraints"));
        GenerationTier generationTier = GenerationTier.fromModelValue(
                node.path("generationTier").asText(null));
        String progressMessage = nullIfBlank(node.path("progressMessage").asText(null));

        return new IntentResult(intent, targetTool, confidence, language, normalized,
                entities, risk, requiresConfirmation, missing, clarification,
                responsePolicy, responseConstraints, generationTier, progressMessage);
    }

    String buildSystemPrompt() {
        ArrayNode toolsJson = objectMapper.createArrayNode();
        toolRegistry.all().values().forEach(t -> {
            ObjectNode n = toolsJson.addObject();
            n.put("name", t.name());
            n.put("intent", t.intent().name());
            n.put("description", t.description());
            n.put("riskLevel", t.riskLevel().name());
            n.put("requiresConfirmation", t.requiresConfirmation());
            ArrayNode req = n.putArray("requiredEntities");
            t.requiredEntities().forEach(req::add);
            ArrayNode opt = n.putArray("optionalEntities");
            t.optionalEntities().forEach(opt::add);
            if (!t.entitySchema().isEmpty()) {
                n.set("entitySchema", objectMapper.valueToTree(t.entitySchema()));
            }
        });
        String toolsBlock;
        try {
            toolsBlock = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(toolsJson);
        } catch (JsonProcessingException e) {
            toolsBlock = toolsJson.toString();
        }

        return """
            You are an intent classifier for a Portfolio MCP server.

            Current UTC date: %s.

            The user may write in any language (English, Chinese, Spanish, Japanese, ...).

            Your job:
            1. Return a structured route decision:
               - Select exactly one tool name from the ALLOWED tool list for operational platform tasks.
               - Return KNOWLEDGE_QA with targetTool=null when the user asks a portfolio/site-content question best answered from the knowledge base.
               - Return WEB_GUIDE with targetTool=null when the user asks for interactive orientation or navigation through the portfolio website.
               - Return HANDOFF_REQUESTED with targetTool=null when the user asks for a human, support agent, or manual escalation.
               - Return CLARIFICATION_NEEDED / GENERAL_CHAT / UNKNOWN when no tool or knowledge retrieval should run.
            2. Extract entities from the user input. Use the entity keys exactly as named in requiredEntities / optionalEntities. When entitySchema is present, follow its canonical field names, nested shape, allowed values, and action-specific requirements exactly.
            3. Return JSON only. No prose, no markdown fences.
            4. Do NOT execute any action.
            5. Never invent opaque internal identifiers. Reuse them only from trusted conversation state or trusted prior tool results. Plain user-provided fields may be extracted from the current utterance or conversation history.
            6. Set requiresConfirmation from the selected tool's declared metadata. Do not create exceptions in the route decision.
            7. If the user intent is ambiguous, return CLARIFICATION_NEEDED with a helpful clarificationQuestion in the user's language.
            8. If the request is unrelated to the available tools and not a portfolio knowledge-base question, return GENERAL_CHAT (small-talk / open question) or UNKNOWN (out of scope).
            9. Select the response language from the current utterance using the response language contract below.
            10. normalizedQuery can be an English paraphrase suitable for internal search.
            11. Infer continuations and references semantically from the current utterance, trusted recent messages, compact state, and pending action context. Do not use phrase lists or worked examples.
            12. Choose responsePolicy, responseConstraints, and generationTier as part of the same semantic decision. Use only values allowed by the output schema.
            13. Trusted attachmentContext in structuredState is user-supplied evidence. When answering the current request requires reasoning over that evidence and no operational tool is needed, select a generation route rather than returning a canned conversational response.

            %s

            Allowed tools:
            %s

            Output JSON schema (return EXACTLY these fields, no extras):
            {
              "intent": "<IntentType enum value, including KNOWLEDGE_QA, WEB_GUIDE, or HANDOFF_REQUESTED when appropriate>",
              "targetTool": "<tool name from allowed list, or null>",
              "confidence": 0.0,
              "language": "<response language: ISO 639-1 or BCP-47>",
              "normalizedQuery": "<string or null>",
              "entities": { "...": "..." },
              "riskLevel": "READ_ONLY | SAFE_WRITE | RISKY_WRITE | DESTRUCTIVE",
              "requiresConfirmation": true,
              "missingEntities": [],
              "clarificationQuestion": "<string or null>",
              "responsePolicy": "STANDARD | GROUNDED | PUBLIC_ESTIMATE | RESTRICTED",
              "responseConstraints": ["<policy constraint>"],
              "generationTier": "STANDARD | DEEP",
              "progressMessage": "<short user-facing progress message in the user's language; no hidden reasoning>"
            }
            """.formatted(LocalDate.now(ZoneOffset.UTC), WebGuideCatalog.classifierContract(), toolsBlock)
                + ResponseLanguagePolicy.CLASSIFIER_INSTRUCTION
                + site.yuqi.agent.guide.BrowserActionPlan.CONTRACT;
    }

    private String buildRouteReviewSystemPrompt() {
        return buildSystemPrompt() + """

            You are now the route adjudicator. The input includes the original
            request context and a first-pass route. Re-evaluate the request
            independently against the complete route contract above.

            A GENERAL_CHAT result is valid only when answering requires no
            portfolio content, no grounded retrieval, no interactive website
            navigation, and no operational tool. If any specialized route is
            semantically required, return that route instead. Do not preserve
            the first-pass result merely because it was supplied. Return the
            same strict JSON schema as the primary classifier.
            """;
    }

    private String buildRouteReviewUserPrompt(IntentRequest request, IntentResult firstPass) {
        ObjectNode review = objectMapper.createObjectNode();
        try {
            review.set("request", objectMapper.readTree(buildUserPrompt(request)));
        } catch (JsonProcessingException e) {
            review.put("request", buildUserPrompt(request));
        }
        review.set("firstPass", objectMapper.valueToTree(firstPass));
        return review.toString();
    }

    private String buildUserPrompt(IntentRequest request) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("utterance", request.getUtterance());
        if (request.getPendingActionId() != null) n.put("pendingActionId", request.getPendingActionId());
        if (request.getUserRoles() != null) n.put("userRoles", request.getUserRoles());
        if (request.getPageContext() != null) {
            try {
                n.set("pageContext", objectMapper.valueToTree(request.getPageContext()));
            } catch (Exception ignored) { /* best-effort hint */ }
        }
        if (request.getCompactSummary() != null && !request.getCompactSummary().isEmpty()) {
            try {
                n.set("compactSummary", objectMapper.valueToTree(request.getCompactSummary()));
            } catch (Exception ignored) { /* best-effort hint */ }
        }
        if (request.getStructuredState() != null && !request.getStructuredState().isEmpty()) {
            try {
                n.set("structuredState", objectMapper.valueToTree(request.getStructuredState()));
            } catch (Exception ignored) { /* best-effort hint */ }
        }
        if (request.getPendingActionContext() != null && !request.getPendingActionContext().isEmpty()) {
            try {
                n.set("pendingAction", objectMapper.valueToTree(request.getPendingActionContext()));
            } catch (Exception ignored) { /* best-effort hint */ }
        }
        // Include conversation history so the classifier can extract entities
        // from earlier turns (e.g. name/email/message provided a turn ago).
        if (request.getRecentMessages() != null && !request.getRecentMessages().isEmpty()) {
            try {
                java.util.List<java.util.Map<String, String>> history = request.getRecentMessages();
                int start = Math.max(0, history.size() - 6);
                ArrayNode historyNode = objectMapper.createArrayNode();
                for (int i = start; i < history.size(); i++) {
                    java.util.Map<String, String> turn = history.get(i);
                    ObjectNode turnNode = historyNode.addObject();
                    turnNode.put("role", turn.getOrDefault("role", "user"));
                    String content = turn.getOrDefault("content", "");
                    if (content.length() > 600) content = content.substring(0, 600);
                    turnNode.put("content", content);
                }
                n.set("recentMessages", historyNode);
            } catch (Exception ignored) { /* best-effort */ }
        }
        return n.toString();
    }

    private IntentType parseIntent(String raw) {
        if (raw == null || raw.isBlank()) return IntentType.UNKNOWN;
        try {
            return IntentType.valueOf(raw.trim());
        } catch (IllegalArgumentException e) {
            log.debug("Unknown intent value from LLM: {}", raw);
            return IntentType.UNKNOWN;
        }
    }

    private RiskLevel parseRisk(String raw) {
        if (raw == null || raw.isBlank()) return RiskLevel.READ_ONLY;
        try {
            return RiskLevel.valueOf(raw.trim());
        } catch (IllegalArgumentException e) {
            return RiskLevel.READ_ONLY;
        }
    }

    private Map<String, Object> parseEntities(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) return Map.of();
        Map<String, Object> out = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = node.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            out.put(e.getKey(), unwrap(e.getValue()));
        }
        return out;
    }

    private Object unwrap(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isTextual()) return v.asText();
        if (v.isBoolean()) return v.asBoolean();
        if (v.isInt() || v.isLong()) return v.asLong();
        if (v.isDouble() || v.isFloat()) return v.asDouble();
        if (v.isArray()) {
            List<Object> list = new ArrayList<>();
            v.forEach(item -> list.add(unwrap(item)));
            return list;
        }
        if (v.isObject()) {
            Map<String, Object> m = new HashMap<>();
            v.fields().forEachRemaining(f -> m.put(f.getKey(), unwrap(f.getValue())));
            return m;
        }
        return v.toString();
    }

    private List<String> parseStringArray(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        node.forEach(v -> {
            if (v.isTextual() && !v.asText().isBlank()) out.add(v.asText());
        });
        return List.copyOf(out);
    }

    private static double clamp(double v) {
        if (Double.isNaN(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static String nullIfBlank(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
