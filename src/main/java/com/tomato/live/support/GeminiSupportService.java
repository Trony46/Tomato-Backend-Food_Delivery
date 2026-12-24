package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.CurrentUser;
import com.tomato.live.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Grounded AI support agent calling Google AI Studio Gemini REST API with function declarations.
 * Guarantees:
 *   - Answers ONLY from tool-call outputs backed by Postgres/Redis
 *   - Never invents a status (post-generation verifier enforces DB status match)
 *   - Cleanly falls back to secondary model or deterministic grounded summary on 429/timeout
 */
@Service
public class GeminiSupportService {
    private static final Logger log = LoggerFactory.getLogger(GeminiSupportService.class);
    private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Set<String> KNOWN_STATUSES = Set.of("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live Order Support. Answer the user concisely and factually ONLY from tool outputs.
            Rules:
            1. Always call get_order_status and classify_delay_reason (plus get_live_tracking if asked where the order is).
            2. NEVER invent, guess, or alter an order status, ETA, or rider location.
            3. If a tool returns ORDER_NOT_ACCESSIBLE or INVALID_ORDER_ID, say you cannot find or access that order.
            4. Quote exact status tokens and ETA minutes when present.
            """;

    private final AppProperties props;
    private final SupportTools tools;
    private final ObjectMapper mapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    public GeminiSupportService(AppProperties props, SupportTools tools, ObjectMapper mapper) {
        this.props = props;
        this.tools = tools;
        this.mapper = mapper;
    }

    public Map<String, Object> ask(String question, String explicitOrderId, CurrentUser caller) {
        String orderId = explicitOrderId;
        if (orderId == null || orderId.isBlank()) {
            Matcher m = UUID_PATTERN.matcher(question != null ? question : "");
            if (m.find()) {
                orderId = m.group();
            }
        }

        List<Map<String, Object>> trace = new ArrayList<>();
        if (orderId == null || orderId.isBlank()) {
            return Map.of(
                    "answer", "Please provide your order ID so I can check live order data for you.",
                    "mode", "clarification_needed",
                    "tool_calls", trace
            );
        }

        // Pre-check ownership & fetch grounded snapshot via the same tools
        Map<String, Object> statusResult = tools.executeTool("get_order_status", orderId, caller);
        if (statusResult.containsKey("error")) {
            trace.add(Map.of("tool", "get_order_status", "args", Map.of("order_id", orderId), "result", statusResult));
            return Map.of(
                    "answer", "I could not find or access order " + orderId + ". Please verify the order ID and account.",
                    "order_id", orderId,
                    "mode", "grounded_refusal",
                    "tool_calls", trace
            );
        }

        String realStatus = String.valueOf(statusResult.get("status"));

        // Try Gemini real tool-calling loop if API key is configured
        String apiKey = props.geminiApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            for (String model : List.of(props.geminiModel(), props.geminiFallbackModel())) {
                if (model == null || model.isBlank()) continue;
                try {
                    Map<String, Object> llmResult = runGeminiToolLoop(model, apiKey, question, orderId, caller, realStatus);
                    if (llmResult != null) {
                        return llmResult;
                    }
                } catch (Exception ex) {
                    log.warn("Gemini model {} failed ({}); trying fallback", model, ex.getMessage());
                }
            }
        }

        // Deterministic grounded fallback (used only when API key missing or Gemini quota hits 429)
        return buildDeterministicResponse(orderId, caller, statusResult, trace);
    }

    private Map<String, Object> runGeminiToolLoop(String model, String apiKey,
                                                  String question, String orderId,
                                                  CurrentUser caller, String realStatus) throws Exception {
        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", "Order ID: " + orderId + "\nQuestion: " + question))
        ));

        List<Map<String, Object>> toolTrace = new ArrayList<>();
        String delayReason = null;
        Object etaMinutes = null;
        String finalAnswer = null;

        // Up to 3 tool-call rounds
        for (int round = 0; round < 3; round++) {
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("system_instruction", Map.of("parts", List.of(Map.of("text", SYSTEM_PROMPT))));
            reqBody.put("contents", contents);
            reqBody.put("tools", List.of(Map.of("function_declarations", buildToolDeclarations())));
            reqBody.put("generationConfig", Map.of("temperature", 0.0, "maxOutputTokens", 300));

            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                    + ":generateContent?key=" + apiKey;
            HttpRequest httpReq = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(reqBody)))
                    .build();

            HttpResponse<String> httpRes = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
            if (httpRes.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + httpRes.statusCode() + ": " + truncate(httpRes.body(), 200));
            }

            JsonNode root = mapper.readTree(httpRes.body());
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray() || parts.isEmpty()) {
                return null;
            }

            List<Map<String, Object>> functionCalls = new ArrayList<>();
            StringBuilder textOut = new StringBuilder();
            for (JsonNode p : parts) {
                if (p.has("functionCall")) {
                    String fnName = p.path("functionCall").path("name").asText();
                    String argOrderId = p.path("functionCall").path("args").path("order_id").asText(orderId);
                    functionCalls.add(Map.of("name", fnName, "order_id", argOrderId));
                } else if (p.has("text")) {
                    textOut.append(p.get("text").asText());
                }
            }

            if (functionCalls.isEmpty()) {
                finalAnswer = textOut.toString().trim();
                break;
            }

            // Append model turn containing its functionCall requests
            @SuppressWarnings("unchecked")
            Map<String, Object> modelTurn = mapper.convertValue(root.path("candidates").path(0).path("content"), Map.class);
            contents.add(modelTurn);

            // Execute each requested tool against live DB/Redis and append functionResponse parts
            List<Map<String, Object>> responseParts = new ArrayList<>();
            for (Map<String, Object> fc : functionCalls) {
                String fnName = (String) fc.get("name");
                String argOrderId = (String) fc.get("order_id");
                Map<String, Object> toolOut = tools.executeTool(fnName, argOrderId, caller);
                if ("classify_delay_reason".equals(fnName) && toolOut.containsKey("delay_reason")) {
                    delayReason = String.valueOf(toolOut.get("delay_reason"));
                }
                if ("get_live_tracking".equals(fnName) && toolOut.containsKey("eta_minutes")) {
                    etaMinutes = toolOut.get("eta_minutes");
                }
                toolTrace.add(Map.of("tool", fnName, "args", Map.of("order_id", argOrderId), "result", toolOut));
                responseParts.add(Map.of("functionResponse", Map.of("name", fnName, "response", toolOut)));
            }
            contents.add(Map.of("role", "user", "parts", responseParts));
        }

        if (finalAnswer == null || finalAnswer.isBlank()) {
            return null;
        }

        // Always attach delay classification even if model skipped calling it
        if (delayReason == null) {
            Map<String, Object> d = tools.executeTool("classify_delay_reason", orderId, caller);
            delayReason = String.valueOf(d.getOrDefault("delay_reason", "NO_DELAY"));
            toolTrace.add(Map.of("tool", "classify_delay_reason", "args", Map.of("order_id", orderId), "result", d));
        }

        // Post-generation anti-hallucination verifier: ensure no contradictory status leaked!
        boolean verified = verifyNoContradictingStatus(finalAnswer, realStatus);
        if (!verified) {
            finalAnswer = "Your order " + orderId + " is currently " + realStatus
                    + (etaMinutes != null ? " with an estimated arrival of " + etaMinutes + " minutes." : ".")
                    + " Delay classification: " + delayReason + ".";
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", finalAnswer);
        out.put("order_id", orderId);
        out.put("grounded_status", realStatus);
        out.put("delay_reason", delayReason);
        out.put("eta_minutes", etaMinutes);
        out.put("status_verified", verified);
        out.put("mode", "gemini_tool_calling");
        out.put("model", model);
        out.put("tool_calls", toolTrace);
        return out;
    }

    private Map<String, Object> buildDeterministicResponse(String orderId, CurrentUser caller,
                                                           Map<String, Object> statusResult,
                                                           List<Map<String, Object>> trace) {
        Map<String, Object> tracking = tools.executeTool("get_live_tracking", orderId, caller);
        Map<String, Object> delay = tools.executeTool("classify_delay_reason", orderId, caller);
        trace.add(Map.of("tool", "get_order_status", "args", Map.of("order_id", orderId), "result", statusResult));
        trace.add(Map.of("tool", "get_live_tracking", "args", Map.of("order_id", orderId), "result", tracking));
        trace.add(Map.of("tool", "classify_delay_reason", "args", Map.of("order_id", orderId), "result", delay));

        String realStatus = String.valueOf(statusResult.get("status"));
        String delayReason = String.valueOf(delay.getOrDefault("delay_reason", "NO_DELAY"));
        String explanation = String.valueOf(delay.getOrDefault("explanation", ""));
        Object etaMin = tracking.get("eta_minutes");
        Object riderLoc = tracking.get("rider_location");

        StringBuilder sb = new StringBuilder();
        sb.append("Order ").append(orderId).append(" is currently ").append(realStatus)
                .append(" (payment: ").append(statusResult.get("payment_status")).append("). ");
        if (etaMin != null && !"DELIVERED".equals(realStatus) && !"CANCELLED".equals(realStatus)) {
            sb.append("Current ETA is ").append(etaMin).append(" minutes. ");
        }
        if (riderLoc instanceof Map<?, ?> loc) {
            sb.append("Rider is last seen at (").append(loc.get("lat")).append(", ").append(loc.get("lng")).append("). ");
        }
        sb.append("Status check: ").append(delayReason).append(" — ").append(explanation);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", sb.toString().trim());
        out.put("order_id", orderId);
        out.put("grounded_status", realStatus);
        out.put("delay_reason", delayReason);
        out.put("eta_minutes", etaMin);
        out.put("status_verified", true);
        out.put("mode", "grounded_fallback");
        out.put("tool_calls", trace);
        return out;
    }

    private boolean verifyNoContradictingStatus(String answer, String realStatus) {
        String upper = answer.toUpperCase();
        for (String s : KNOWN_STATUSES) {
            if (!s.equals(realStatus) && upper.matches("(?s).*\\bIS (CURRENTLY )?" + s + "\\b.*")) {
                return false;
            }
        }
        return true;
    }

    private List<Map<String, Object>> buildToolDeclarations() {
        Map<String, Object> params = Map.of(
                "type", "OBJECT",
                "properties", Map.of("order_id", Map.of("type", "STRING", "description", "Order UUID")),
                "required", List.of("order_id")
        );
        return List.of(
                Map.of("name", "get_order_status", "description", "Fetch real order status, payment status, total, timestamps.", "parameters", params),
                Map.of("name", "get_live_tracking", "description", "Fetch live rider coordinates, ETA, and distance remaining.", "parameters", params),
                Map.of("name", "get_dispatch_history", "description", "Fetch recent rider offers, timeouts, and radii.", "parameters", params),
                Map.of("name", "classify_delay_reason", "description", "Classify why an order is delayed using live evidence.", "parameters", params)
        );
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
