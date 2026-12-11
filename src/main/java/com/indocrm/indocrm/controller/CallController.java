// BACKEND: src/main/java/com/indocrm/indocrm/controller/CallController.java

package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.dto.CallRequest;
import com.indocrm.indocrm.dto.CallResponse;
import com.indocrm.indocrm.dto.CallStatsResponse;
import com.indocrm.indocrm.service.CallService;
import com.indocrm.indocrm.service.TelecallerAccessService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Date;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/calls")
@CrossOrigin(origins = {
    "http://localhost:5173",
    "http://localhost:5174",
    "http://127.0.0.1:5173",
    "http://127.0.0.1:5174",
    "http://192.168.0.107:5173",
    "http://192.168.0.107:5174",
    "https://*.trycloudflare.com"
}, allowCredentials = "true")
public class CallController {

    private final CallService callService;
    private final TelecallerAccessService accessService;

    public CallController(CallService callService, TelecallerAccessService accessService) {
        this.callService = callService;
        this.accessService = accessService;
    }

    /** Lead calls: district check. Dialpad calls without a lead: only the telecaller who made them. */
    private void requireCallAccess(String callId) {
        CallResponse existing = callService.getCallById(callId);
        if (existing.getLeadId() != null && !existing.getLeadId().isBlank()) {
            accessService.requireLeadAccess(existing.getLeadId());
        } else if (!accessService.currentUsername().equals(existing.getAgentUsername())) {
            throw new org.springframework.security.access.AccessDeniedException("This call belongs to another user");
        }
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<CallResponse> createCall(@RequestBody CallRequest request) {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        // Dialpad calls to a number that is not a lead have no leadId.
        if (request.getLeadId() == null || request.getLeadId().isBlank()) request.setLeadId(null);
        else if (accessService.isTelecaller()) accessService.requireLeadAccess(request.getLeadId());
        request.setAgentUsername(username);
        
        CallResponse response = callService.createCall(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<CallResponse> updateCall(@PathVariable String id, @RequestBody CallRequest request) {
        if (accessService.isTelecaller()) requireCallAccess(id);
        CallResponse response = callService.updateCall(id, request);
        return ResponseEntity.ok(response);
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<CallResponse> updateCallStatus(@PathVariable String id, @RequestBody Map<String, String> payload) {
        if (accessService.isTelecaller()) requireCallAccess(id);
        String status = payload.get("status");
        if (status == null || status.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        CallRequest request = new CallRequest();
        request.setCallStatus(status);
        CallResponse response = callService.updateCall(id, request);
        return ResponseEntity.ok(response);
    }

    @PatchMapping("/{id}/outcome")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<CallResponse> updateCallOutcome(@PathVariable String id, @RequestBody Map<String, String> payload) {
        if (accessService.isTelecaller()) requireCallAccess(id);
        String outcome = payload.get("outcome");
        if (outcome == null || outcome.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        CallRequest request = new CallRequest();
        request.setOutcome(outcome);
        CallResponse response = callService.updateCall(id, request);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<CallResponse> getCall(@PathVariable String id) {
        if (accessService.isTelecaller()) requireCallAccess(id);
        CallResponse response = callService.getCallById(id);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/lead/{leadId}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<List<CallResponse>> getCallsByLead(@PathVariable String leadId) {
        if (accessService.isTelecaller()) accessService.requireLeadAccess(leadId);
        List<CallResponse> calls = callService.getCallsByLeadId(leadId);
        return ResponseEntity.ok(calls);
    }

    /**
     * My calls. Optional filters (Indian time):  ?period=today|week|month|year   or   ?from=yyyy-MM-dd[&to=yyyy-MM-dd]
     * Without any filter every call is returned (old behaviour).
     */
    @GetMapping("/agent")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<?> getMyCalls(@RequestParam(required = false) String period,
                                        @RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to) {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        if (isBlank(period) && isBlank(from)) {
            return ResponseEntity.ok(callService.getCallsByAgent(username));
        }
        Date[] range = parseRange(period, from, to);
        if (range == null) return badRange();
        return ResponseEntity.ok(callService.getCallsByAgentAndDateRange(username, range[0], range[1]));
    }

    @GetMapping("/agent/{username}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getCallsByAgent(@PathVariable String username,
                                             @RequestParam(required = false) String period,
                                             @RequestParam(required = false) String from,
                                             @RequestParam(required = false) String to) {
        if (isBlank(period) && isBlank(from)) {
            return ResponseEntity.ok(callService.getCallsByAgent(username));
        }
        Date[] range = parseRange(period, from, to);
        if (range == null) return badRange();
        return ResponseEntity.ok(callService.getCallsByAgentAndDateRange(username, range[0], range[1]));
    }

    /**
     * My numbers. No parameter = TODAY (old behaviour, the Call Panel header keeps working).
     * ?period=today|week|month|year   or   ?from=yyyy-MM-dd[&to=yyyy-MM-dd]   (Indian time)
     */
    @GetMapping("/stats")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<?> getCallStats(@RequestParam(required = false) String period,
                                          @RequestParam(required = false) String from,
                                          @RequestParam(required = false) String to) {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        Date[] range = parseRange(period, from, to);
        if (range == null) return badRange();
        return ResponseEntity.ok(callService.getCallStatsInRange(username, range[0], range[1]));
    }

    /** My today / week / month / year numbers in ONE request: { today:{..}, week:{..}, month:{..}, year:{..} } */
    @GetMapping("/stats/periods")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN', 'EMPLOYEE', 'TELECALLER')")
    public ResponseEntity<?> getMyPeriodStats() {
        String username = SecurityContextHolder.getContext().getAuthentication().getName();
        return ResponseEntity.ok(callService.getCallStatsAllPeriods(username));
    }

    /** Everybody's numbers (Super Admin). Same filters as /stats. */
    @GetMapping("/stats/all")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getAllCallStats(@RequestParam(required = false) String period,
                                             @RequestParam(required = false) String from,
                                             @RequestParam(required = false) String to) {
        Date[] range = parseRange(period, from, to);
        if (range == null) return badRange();
        return ResponseEntity.ok(callService.getCallStatsInRange(null, range[0], range[1]));
    }

    /** Everybody's today / week / month / year numbers in ONE request (Super Admin dashboard). */
    @GetMapping("/stats/all/periods")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getAllPeriodStats() {
        return ResponseEntity.ok(callService.getCallStatsAllPeriods(null));
    }

    private static boolean isBlank(String v) { return v == null || v.isBlank(); }

    /** from/to (yyyy-MM-dd) wins over period; nothing given = today. Returns null if the input is invalid. */
    private static Date[] parseRange(String period, String from, String to) {
        try {
            return CallService.resolveRange(period, from, to);
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }

    private static ResponseEntity<?> badRange() {
        return ResponseEntity.badRequest().body(Map.of("error",
                "Use period=today|week|month|year, or from=yyyy-MM-dd (and optional to=yyyy-MM-dd)"));
    }

    @GetMapping("/date-range")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<List<CallResponse>> getCallsByDateRange(
            @RequestParam Long start,
            @RequestParam Long end) {
        Date startDate = new Date(start);
        Date endDate = new Date(end);
        List<CallResponse> calls = callService.getCallsByDateRange(startDate, endDate);
        return ResponseEntity.ok(calls);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Map<String, String>> deleteCall(@PathVariable String id) {
        callService.deleteCall(id);
        return ResponseEntity.ok(Map.of("message", "Call deleted successfully"));
    }

    @DeleteMapping("/lead/{leadId}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Map<String, String>> deleteCallsByLead(@PathVariable String leadId) {
        callService.deleteCallsByLeadId(leadId);
        return ResponseEntity.ok(Map.of("message", "All calls for lead deleted successfully"));
    }
}

