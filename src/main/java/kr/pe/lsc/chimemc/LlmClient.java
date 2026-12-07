package kr.pe.lsc.chimemc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

public class LlmClient {
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<(?:think|thought)>.*?</(?:think|thought)>");
    private static final Pattern UNCLOSED_THINK = Pattern.compile("(?is)<(?:think|thought)>.*$");

    private final HttpClient http;
    private volatile String baseUrl;
    private volatile String apiKey;
    private volatile String configuredModel;
    private volatile String cachedAutoModel;
    private volatile long lastModelFetchMs;
    private volatile int timeoutSeconds;
    private volatile double temperature;
    private volatile double topP;
    private volatile int maxTokens;

    public LlmClient() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public void configure(String baseUrl, String apiKey, String model, int timeoutSeconds,
                          double temperature, double topP, int maxTokens) {
        String cleanUrl = baseUrl == null ? "http://127.0.0.1:8090/v1" : baseUrl.trim();
        while (cleanUrl.endsWith("/")) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 1);
        }
        this.baseUrl = cleanUrl;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.configuredModel = model == null || model.isBlank() ? "auto" : model.trim();
        this.cachedAutoModel = null;
        this.lastModelFetchMs = 0;
        this.timeoutSeconds = Math.max(5, timeoutSeconds);
        this.temperature = temperature;
        this.topP = topP;
        this.maxTokens = Math.max(32, maxTokens);
    }

    public record ChatMessage(String role, String content) {}

    public CompletableFuture<String> fetchActiveModel() {
        if (!"auto".equalsIgnoreCase(configuredModel)) {
            return CompletableFuture.completedFuture(configuredModel);
        }
        long now = System.currentTimeMillis();
        if (cachedAutoModel != null && (now - lastModelFetchMs) < 60_000L) {
            return CompletableFuture.completedFuture(cachedAutoModel);
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/models"))
                .timeout(Duration.ofSeconds(5))
                .GET();
        if (!apiKey.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + apiKey);
        }

        return http.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                        JsonArray data = root.getAsJsonArray("data");
                        if (data != null && !data.isEmpty()) {
                            String id = data.get(0).getAsJsonObject().get("id").getAsString();
                            cachedAutoModel = id;
                            lastModelFetchMs = System.currentTimeMillis();
                            return id;
                        }
                    }
                    throw new RuntimeException("HTTP " + resp.statusCode());
                });
    }

    public CompletableFuture<String> chat(List<ChatMessage> messages, Integer overrideMaxTokens, Double overrideTemp) {
        return fetchActiveModel().exceptionally(ex -> "default").thenCompose(modelId -> {
            JsonObject payload = new JsonObject();
            payload.addProperty("model", modelId);
            payload.addProperty("temperature", overrideTemp != null ? overrideTemp : temperature);
            payload.addProperty("top_p", topP);
            payload.addProperty("max_tokens", overrideMaxTokens != null ? overrideMaxTokens : maxTokens);
            payload.addProperty("stream", false);

            JsonArray msgArray = new JsonArray();
            for (ChatMessage m : messages) {
                JsonObject obj = new JsonObject();
                obj.addProperty("role", m.role());
                obj.addProperty("content", m.content());
                msgArray.add(obj);
            }
            payload.add("messages", msgArray);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()));

            if (!apiKey.isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }

            return http.sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
                    .thenApply(resp -> {
                        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                            throw new RuntimeException("LLM HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
                        }
                        JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
                        JsonArray choices = root.getAsJsonArray("choices");
                        if (choices == null || choices.isEmpty()) {
                            return "";
                        }
                        JsonObject msg = choices.get(0).getAsJsonObject().getAsJsonObject("message");
                        if (msg == null) return "";
                        JsonElement contentEl = msg.get("content");
                        if (contentEl == null || contentEl.isJsonNull()) return "";
                        return cleanOutput(contentEl.getAsString());
                    });
        });
    }

    public CompletableFuture<String> checkHealth() {
        long start = System.currentTimeMillis();
        return fetchActiveModel().thenApply(model -> {
            long ms = System.currentTimeMillis() - start;
            return "온라인 (" + model + ", " + ms + "ms)";
        }).exceptionally(ex -> "오프라인 (" + rootCauseMessage(ex) + ")");
    }

    public static String cleanOutput(String raw) {
        if (raw == null) return "";
        String s = THINK_BLOCK.matcher(raw).replaceAll("");
        s = UNCLOSED_THINK.matcher(s).replaceAll("");
        // Strip markdown formatting that looks ugly in MC chat
        s = s.replace("```", "");
        s = s.replaceAll("\\*\\*([^*]+)\\*\\*", "$1");
        s = s.replaceAll("__([^_]+)__", "$1");
        s = s.replaceAll("(?m)^#+\\s*", "");
        s = s.replaceAll("(?m)^[-*]\\s+", "• ");
        return s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String rootCauseMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null) cur = cur.getCause();
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }
}
