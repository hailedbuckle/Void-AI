package com.example.voidai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** Minimal non-blocking client for Gemini's generateContent REST endpoint. */
final class GeminiClient {

    record Settings(String apiKey, String model, String systemPrompt, int maxOutputTokens, Duration timeout) {}

    /** A request that was rejected, or answered without usable text. */
    static final class ApiException extends RuntimeException {
        final int status;

        ApiException(int status, String message) {
            super("HTTP " + status + ": " + message);
            this.status = status;
        }
    }

    private static final String BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models/";

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    CompletableFuture<String> ask(Settings settings, String question) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(BASE_URL + settings.model() + ":generateContent"))
                    .timeout(settings.timeout())
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", settings.apiKey()) // header, so the key never appears in a URL
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody(settings, question)))
                    .build();
            return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .thenApply(GeminiClient::readAnswer);
        } catch (IllegalArgumentException e) {
            // Don't pass the original message on: it can contain the API key.
            return CompletableFuture.failedFuture(
                    new ApiException(0, "Bad model name, timeout or API key format in config.yml"));
        }
    }

    void shutdown() {
        http.shutdownNow();
    }

    private static String requestBody(Settings settings, String question) {
        JsonObject body = new JsonObject();
        body.add("systemInstruction", content(settings.systemPrompt()));

        JsonObject userTurn = content(question);
        userTurn.addProperty("role", "user");
        JsonArray contents = new JsonArray();
        contents.add(userTurn);
        body.add("contents", contents);

        JsonObject generation = new JsonObject();
        generation.addProperty("maxOutputTokens", settings.maxOutputTokens());
        body.add("generationConfig", generation);

        JsonArray safety = new JsonArray();
        for (String category : new String[] {"HARASSMENT", "HATE_SPEECH", "SEXUALLY_EXPLICIT", "DANGEROUS_CONTENT"}) {
            JsonObject rule = new JsonObject();
            rule.addProperty("category", "HARM_CATEGORY_" + category);
            rule.addProperty("threshold", "BLOCK_MEDIUM_AND_ABOVE");
            safety.add(rule);
        }
        body.add("safetySettings", safety);
        return body.toString();
    }

    private static JsonObject content(String text) {
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        JsonArray parts = new JsonArray();
        parts.add(part);
        JsonObject content = new JsonObject();
        content.add("parts", parts);
        return content;
    }

    private static String readAnswer(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status != 200) {
            String error = response.body().replaceAll("\\s+", " ");
            throw new ApiException(status, error.substring(0, Math.min(error.length(), 300)));
        }

        JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
        StringBuilder answer = new StringBuilder();
        String finishReason = "none";
        JsonArray candidates = root.getAsJsonArray("candidates");
        if (candidates != null && !candidates.isEmpty()) {
            JsonObject candidate = candidates.get(0).getAsJsonObject();
            if (candidate.has("finishReason")) {
                finishReason = candidate.get("finishReason").getAsString();
            }
            JsonObject content = candidate.getAsJsonObject("content");
            if (content != null && content.has("parts")) {
                for (JsonElement element : content.getAsJsonArray("parts")) {
                    JsonObject part = element.getAsJsonObject();
                    boolean thought = part.has("thought") && part.get("thought").getAsBoolean();
                    if (!thought && part.has("text")) {
                        answer.append(part.get("text").getAsString());
                    }
                }
            }
        }
        if (answer.toString().isBlank()) {
            throw new ApiException(status,
                    "No text (finishReason=" + finishReason + ", promptFeedback=" + root.get("promptFeedback") + ")");
        }
        return answer.toString();
    }
}
