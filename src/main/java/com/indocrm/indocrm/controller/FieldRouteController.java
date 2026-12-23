package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/field")
public class FieldRouteController {

    private final ObjectMapper json;
    private final String key;

    private final HttpClient http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private final Map<String, Long> last =
        new ConcurrentHashMap<>();

    public FieldRouteController(
        ObjectMapper json,
        @Value("${GOOGLE_ROUTES_API_KEY:}") String key
    ) {
        this.json = json;
        this.key = key == null ? "" : key.trim();
    }

    // COORDINATE VALIDATION

    private double readCoordinate(
        JsonNode node,
        String field,
        String label
    ) {
        if (node == null || !node.isObject()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                label + " coordinates required"
            );
        }

        JsonNode value = node.path(field);

        if (value.isMissingNode() || value.isNull()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                label + " " + field + " is required"
            );
        }

        double result;

        try {
            if (value.isNumber()) {
                result = value.asDouble();
            } else if (
                value.isTextual() &&
                !value.asText().isBlank()
            ) {
                result = Double.parseDouble(
                    value.asText().trim()
                );
            } else {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                label + " " + field +
                " must be a valid number"
            );
        }

        if (!Double.isFinite(result)) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                label + " coordinates are invalid"
            );
        }

        return result;
    }

    private Map<String, Object> waypoint(
        JsonNode node,
        String label
    ) {
        double lat = readCoordinate(node, "lat", label);
        double lng = readCoordinate(node, "lng", label);

        if (Math.abs(lat) > 90 ||
            Math.abs(lng) > 180) {

            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                label + " coordinates outside valid range"
            );
        }

        return Map.of(
            "location",
            Map.of(
                "latLng",
                Map.of(
                    "latitude", lat,
                    "longitude", lng
                )
            )
        );
    }

    // TRAVEL MODE VALIDATION

    private String normalizeMode(String mode) {

        if (mode == null || mode.isBlank()) {
            return "DRIVE";
        }

        String value = mode.trim()
            .toUpperCase(Locale.ROOT);

        switch (value) {

            case "CAR":
            case "DRIVE":
            case "DRIVING":
                return "DRIVE";

            case "BIKE":
            case "MOTORCYCLE":
            case "TWO_WHEELER":
            case "TWO-WHEELER":
                return "TWO_WHEELER";

            case "WALK":
            case "WALKING":
                return "WALK";

            default:
                throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid travel mode. Use Car, Bike or Walk."
                );
        }
    }

    // GOOGLE ROUTES API

    @PostMapping("/route")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public JsonNode route(
        Authentication auth,
        @RequestBody JsonNode input
    ) {

        if (auth == null || !auth.isAuthenticated()) {
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Please sign in again"
            );
        }

        if (input == null || !input.isObject()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid route request"
            );
        }

        if (key.isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Google Routes API key not configured on server"
            );
        }

        String mode = normalizeMode(
            input.path("mode").asText("DRIVE")
        );

        Map<String, Object> origin = waypoint(
            input.path("origin"),
            "Current location"
        );

        Map<String, Object> destination = waypoint(
            input.path("destination"),
            "School location"
        );

        Map<String, Object> body = Map.of(
            "origin", origin,
            "destination", destination,
            "travelMode", mode,
            "languageCode", "en-IN",
            "units", "METRIC",
            "polylineQuality", "HIGH_QUALITY"
        );

        long now = System.currentTimeMillis();

        last.compute(auth.getName(), (user, previous) -> {
            if (previous != null &&
                now - previous < 8000) {

                throw new ResponseStatusException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Please wait 8 seconds before refreshing route"
                );
            }
            return now;
        });

        try {

            HttpRequest req = HttpRequest.newBuilder(
                URI.create(
                    "https://routes.googleapis.com/directions/v2:computeRoutes"
                )
            )
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", key)
            .header(
                "X-Goog-FieldMask",
                "routes.distanceMeters," +
                "routes.duration," +
                "routes.polyline.encodedPolyline," +
                "routes.legs.steps.navigationInstruction," +
                "routes.legs.steps.distanceMeters," +
                "routes.legs.steps.startLocation," +
                "routes.legs.steps.endLocation"
            )
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    json.writeValueAsString(body)
                )
            )
            .build();

            HttpResponse<String> res = http.send(
                req,
                HttpResponse.BodyHandlers.ofString()
            );

            if (res.statusCode() != 200) {

                String googleMessage = "";

                try {
                    googleMessage = json
                        .readTree(res.body())
                        .path("error")
                        .path("message")
                        .asText("");
                } catch (Exception ignored) {
                }

                googleMessage = googleMessage
                    .replace(key, "[REDACTED]")
                    .replaceAll(
                        "AIza[\\w-]+",
                        "[REDACTED]"
                    );

                if (googleMessage.length() > 300) {
                    googleMessage =
                        googleMessage.substring(0, 300);
                }

                throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Google Routes returned HTTP " +
                    res.statusCode() +
                    (
                        googleMessage.isBlank()
                        ? ""
                        : ": " + googleMessage
                    )
                );
            }

            JsonNode response = json.readTree(res.body());
            JsonNode routes = response.path("routes");

            if (!routes.isArray() || routes.isEmpty()) {
                throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "No road route found. Verify school destination pin."
                );
            }

            return routes.get(0);

        } catch (ResponseStatusException e) {

            throw e;

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Route request interrupted"
            );


        } catch (Exception e) {

            throw new ResponseStatusException(
                HttpStatus.BAD_GATEWAY,




                
                "Google Routes unavailable. Check backend internet connection."
            );
        }
    }

    // DETAILED ERROR RESPONSE

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>>
        handleRouteError(ResponseStatusException ex) {

        String message = ex.getReason() != null
            ? ex.getReason()
            : "Route request failed";

        return ResponseEntity
            .status(ex.getStatusCode())
            .body(
                Map.of(
                    "status",
                    ex.getStatusCode().value(),
                    "message",
                    message
                )
            );
    }
}