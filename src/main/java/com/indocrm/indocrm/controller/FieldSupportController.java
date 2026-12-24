package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/field")
public class FieldSupportController {
    private static final Logger log = LoggerFactory.getLogger(FieldSupportController.class);
    private static final URI PROVIDER_URL =
            URI.create("https://openrouter.ai/api/v1/chat/completions");

    private final ObjectMapper json;
    private final String key, model;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final Map<String, Long> last = new ConcurrentHashMap<>();

    public FieldSupportController(
            ObjectMapper json,
            @Value("${OPENROUTER_API_KEY:}") String key,
            @Value("${INDOCRM_SUPPORT_MODEL:${OPENROUTER_MODEL:openrouter/free}}") String model) {
        this.json = json;
        this.key = key;
        this.model = model == null || model.isBlank() ? "openrouter/free" : model.trim();
    }

    private static final String MANUAL = """
        You are IndoCRM Field app's support assistant. Answer only app workflow and troubleshooting questions.
        Reply in the language used by the employee, including Tamil and Tanglish. Be concise and practical.
        You have no access to live CRM data, location, school addresses, employee records, account changes or device settings.
        Never claim to make a database change, mark attendance, bypass GPS, or resolve a school yourself.
        Ask for no personal details, passwords, API keys, student details, or customer phone numbers.
        App facts:
        1. Morning attendance requires current GPS, selfie, starting meter photo and confirmed odometer reading. Meter OCR is a suggestion; correct the reading manually if needed.
        Today's assigned schools unlock after attendance. Ask your telecaller if no schools appear.
        2. Telecaller selects leads and assigns schools. Backend looks up the full address and saves a street-level GPS match.
        If location unresolved, telecaller corrects the lead address and resolves the assigned school from the dashboard. Employee refreshes assignments; no manual destination pin.
        3. In Schools, open school details and navigate. Estimated road route is not actual distance travelled. Within 100 m of assigned location, take a selfie with school board and check in. Accurate GPS is required.
        4. Enter the discussion update, save and manually check out. Auto checkout uses two reliable outside-radius readings; missing update notification appears if needed. Use visit history to complete missing updates.
        5. Reports shows shift distances and school visit time, filtered Day/Week/Month/Year. Missing GPS travel is not estimated; network sync or permissions may delay tracking. Keep work location permissions enabled during work.
        6. End attendance requires end meter reading/photo; confirm OCR reading and complete shift. Historical records are synced.
        7. Telecaller can see own linked executive; Super Admin can see all. School calling uses existing phone behaviour; automatic audio recording is not included.
        Never invent precise distances, school coordinates, or promises about device settings. If question exceeds this scope ask employee to contact CRM support.
        """;

    private static String faq(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        if (q.contains("meter") || q.contains("ocr") || q.contains("odometer"))
            return "Take a clear photo of the total odometer (not trip meter), review the detected reading and manually correct it before saving attendance. Capture start and end readings separately.";
        if (q.contains("gps") || q.contains("pin") || q.contains("address") || q.contains("location"))
            return "School coordinates are resolved in the Telecaller dashboard at assignment. If the school location is pending, ask your telecaller to verify the full address and resolve it. Refresh Schools. For your own GPS, enable location permission and move outdoors.";
        if (q.contains("checkout") || q.contains("check-out") || q.contains("update") || q.contains("100"))
            return "Save your school discussion update and check out manually. If you leave the school radius, auto checkout requires two reliable outside readings. Open Visit History to submit a missed update.";
        if (q.contains("report") || q.contains("km") || q.contains("distance") || q.contains("history"))
            return "Open Reports > Daily travel & attendance history. Choose Day, Week, Month or Year. GPS totals reflect recorded movement only; missing GPS travel is not estimated.";
        if (q.contains("attendance") || q.contains("check-in") || q.contains("school"))
            return "Mark morning attendance with selfie, GPS and confirmed starting meter reading. Then open Schools and choose an assigned school. Navigate, reach within 100 m, take the school board selfie and check in.";
        return "I can help with attendance, meter reading, assignment location, school visit updates, checkout and travel reports. Select a suggested question or contact your CRM administrator for other issues.";
    }

    @PostMapping("/support-chat")
    public ResponseEntity<Map<String, Object>> chat(Authentication auth, @RequestBody JsonNode body) {
        if (auth == null || !auth.isAuthenticated()
                || auth.getAuthorities().stream().noneMatch(x -> "ROLE_MARKETING_EXECUTIVE".equals(x.getAuthority()))) {
            return ResponseEntity.status(403).body(Map.of("message", "Marketing executive access required"));
        }

        String question = body.path("question").asText("").trim();
        if (question.isEmpty() || question.length() > 1000) {
            return ResponseEntity.badRequest().body(Map.of("message", "Enter a question of up to 1000 characters"));
        }

        long now = System.currentTimeMillis();
        synchronized (last) {
            Long previous = last.get(auth.getName());
            if (previous != null && now - previous < 8000) {
                return ResponseEntity.status(429).body(Map.of("message", "Wait a few seconds before asking again"));
            }
            last.put(auth.getName(), now);
        }

        if (key == null || key.isBlank()) {
            return ResponseEntity.ok(Map.of(
                    "answer", faq(question),
                    "mode", "FAQ",
                    "notice", "AI is not configured on the server. Showing built-in help."));
        }

        try {
            List<Map<String, String>> messages = new ArrayList<>();
            messages.add(Map.of("role", "system", "content", MANUAL));

            JsonNode history = body.path("history");
            if (history.isArray()) {
                int start = Math.max(0, history.size() - 6);
                for (int i = start; i < history.size(); i++) {
                    JsonNode m = history.get(i);
                    String role = m.path("role").asText();
                    String value = m.path("content").asText();
                    if (Set.of("user", "assistant").contains(role)
                            && !value.isBlank() && value.length() <= 1500) {
                        messages.add(Map.of("role", role, "content", value));
                    }
                }
            }
            messages.add(Map.of("role", "user", "content", question));

            Map<String, Object> payload = Map.of(
                    "model", model,
                    "messages", messages,
                    "max_tokens", 400,
                    "stream", false
            );

            HttpRequest request = HttpRequest.newBuilder(PROVIDER_URL)
                    .timeout(Duration.ofSeconds(22))
                    .header("Authorization", "Bearer " + key.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                // Log only the status; do not log employee questions or credentials.
                log.warn("IndoCRM support provider returned HTTP {}", response.statusCode());
            } else {
                JsonNode content = json.readTree(response.body())
                        .path("choices").path(0).path("message").path("content");
                String answer = content.isTextual() ? content.asText().trim() : "";
                if (!answer.isBlank()) {
                    return ResponseEntity.ok(Map.of("answer", answer, "mode", "AI"));
                }
                log.warn("IndoCRM support provider returned no text answer");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("IndoCRM support provider request failed ({})", ex.getClass().getSimpleName());
        }

        return ResponseEntity.ok(Map.of(
                "answer", faq(question),
                "mode", "FAQ",
                "notice", "AI provider unavailable. Showing built-in help."));
    }
}
