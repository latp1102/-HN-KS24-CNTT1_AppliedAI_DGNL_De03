package vn.rikkei.helpdesk.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import vn.rikkei.helpdesk.common.BusinessException;

/**
 * Client gọi API Chat Completions kiểu OpenAI bằng java.net.http.HttpClient.
 * Xử lý timeout, lỗi kết nối, mã lỗi HTTP và retry 1 lần khi gặp 429 (Retry-After tối đa 3 giây).
 */
@Component
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final long MAX_RETRY_AFTER_MS = 3000L;
    private static final long DEFAULT_RETRY_AFTER_MS = 500L;

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public LlmClient(
            @Value("${llm.base-url}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model}") String model,
            @Value("${llm.timeout-seconds:20}") int timeoutSeconds,
            ObjectMapper objectMapper) {
        this.baseUrl = normalizeBaseUrl(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey;
        this.model = model;
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 20;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public String getModel() {
        return model;
    }

    public String chatCompletion(String systemPrompt, String userPrompt) {
        String requestJson = buildRequestBody(systemPrompt, userPrompt);
        HttpResponse<String> response = sendWithRateLimitRetry(requestJson);
        if (response.statusCode() != 200) {
            log.warn("LLM trả mã HTTP {}", response.statusCode());
            throw unavailable();
        }
        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
            return contentNode.isTextual() ? contentNode.asText() : "";
        } catch (Exception ex) {
            log.warn("Không đọc được cấu trúc choices[0].message.content từ phản hồi LLM");
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "AI_BAD_OUTPUT", "AI trả kết quả không hợp lệ");
        }
    }

    private HttpResponse<String> sendWithRateLimitRetry(String requestJson) {
        HttpResponse<String> response = sendOnce(requestJson);
        if (response.statusCode() == 429) {
            long waitMs = parseRetryAfterMillis(response.headers());
            sleepQuietly(waitMs);
            response = sendOnce(requestJson);
        }
        return response;
    }

    private HttpResponse<String> sendOnce(String requestJson) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                    .build();
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | IllegalArgumentException ex) {
            log.warn("Lỗi kết nối hoặc quá thời gian khi gọi LLM: {}", ex.getClass().getSimpleName());
            throw unavailable();
        }
    }

    private String buildRequestBody(String systemPrompt, String userPrompt) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("temperature", 0.2);
            body.put("response_format", Map.of("type", "json_object"));
            body.put("messages", List.of(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt)));
            return objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw unavailable();
        }
    }

    private long parseRetryAfterMillis(HttpHeaders headers) {
        String raw = headers.firstValue("Retry-After").map(String::trim).orElse("");
        if (raw.isEmpty()) {
            return DEFAULT_RETRY_AFTER_MS;
        }
        try {
            double seconds = Double.parseDouble(raw);
            long ms = Math.round(seconds * 1000.0);
            return Math.min(MAX_RETRY_AFTER_MS, Math.max(0L, ms));
        } catch (NumberFormatException ignored) {
            try {
                Instant target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                long ms = Duration.between(Instant.now(), target).toMillis();
                return Math.min(MAX_RETRY_AFTER_MS, Math.max(0L, ms));
            } catch (Exception ignoredDate) {
                return DEFAULT_RETRY_AFTER_MS;
            }
        }
    }

    private void sleepQuietly(long waitMs) {
        if (waitMs <= 0) {
            return;
        }
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    private static String normalizeBaseUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static BusinessException unavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "AI_UNAVAILABLE",
                "Dịch vụ AI tạm thời không phản hồi");
    }
}
