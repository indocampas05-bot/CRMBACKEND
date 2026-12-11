// FILE: src/main/java/com/indocrm/indocrm/controller/TelecallerController.java

package com.indocrm.indocrm.controller;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.indocrm.indocrm.dto.CallStatsResponse;
import com.indocrm.indocrm.model.Telecaller;
import com.indocrm.indocrm.service.CallService;
import com.indocrm.indocrm.service.TelecallerService;

@RestController
@RequestMapping("/api/telecallers")
public class TelecallerController {

    @Autowired
    private TelecallerService telecallerService;

    @Autowired
    private CallService callService;

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // ═══════════════════════════════════════════════════════════
    // Call performance (Super Admin -> Telecallers -> Performance)
    //   period = today | week | month | year   (Indian time; week starts Monday)
    //   Range is [start of period, now]. Calls are matched by the telecaller's
    //   username, which is what every call record stores as agentUsername.
    // ═══════════════════════════════════════════════════════════

    /** Start of the period in IST, or null if the period is not recognised. */
    private static ZonedDateTime periodStart(String period, ZonedDateTime now) {
        LocalDate today = now.toLocalDate();
        LocalDate from = switch (period == null ? "" : period.trim().toLowerCase()) {
            case "today" -> today;
            case "week"  -> today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "month" -> today.withDayOfMonth(1);
            case "year"  -> today.withDayOfYear(1);
            default -> null;
        };
        return from == null ? null : from.atStartOfDay(IST);
    }

    private static Map<String, Object> toPerformance(Telecaller t, CallStatsResponse s,
                                                     String period, ZonedDateTime from, ZonedDateTime to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("telecallerId", t.getId());
        m.put("employeeId", t.getEmployeeId());
        m.put("username", t.getUsername());
        m.put("fullName", t.getFullName());
        m.put("districts", t.getDistricts());
        m.put("period", period == null ? "custom" : period.trim().toLowerCase());
        m.put("from", from.toInstant().toString());
        m.put("to", to.toInstant().toString());
        m.put("totalCalls", s == null ? 0 : s.getTotalCalls());
        m.put("answered", s == null ? 0 : s.getAnswered());
        m.put("interested", s == null ? 0 : s.getInterested());
        m.put("notAnswered", s == null ? 0 : s.getNotAnswered());
        m.put("talkSecs", s == null ? 0 : s.getTalkSecs());
        return m;
    }

    /**
     * All telecallers, computed from a single query.
     *   ?period=today|week|month|year          (default today)
     *   ?from=yyyy-MM-dd[&to=yyyy-MM-dd]       a picked date / date range wins over the period (Indian time)
     */
    @GetMapping("/call-performance")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getAllCallPerformance(@RequestParam(defaultValue = "today") String period,
                                                   @RequestParam(required = false) String from,
                                                   @RequestParam(required = false) String to) {
        ZonedDateTime[] r = resolveWindow(period, from, to);
        if (r == null) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "period must be today, week, month or year, or pass from=yyyy-MM-dd (&to=yyyy-MM-dd)"));
        }
        String label = (from != null && !from.isBlank()) ? "custom" : period;
        Map<String, CallStatsResponse> byAgent =
                callService.getCallStatsByAgentBetween(Date.from(r[0].toInstant()), Date.from(r[1].toInstant()));

        List<Map<String, Object>> result = new ArrayList<>();
        for (Telecaller t : telecallerService.getAllTelecallers()) {
            CallStatsResponse s = t.getUsername() == null ? null : byAgent.get(t.getUsername().trim().toLowerCase());
            result.add(toPerformance(t, s, label, r[0], r[1]));
        }
        return ResponseEntity.ok(result);
    }

    /** One telecaller. Same filters as above. */
    @GetMapping("/{id}/call-performance")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> getCallPerformance(@PathVariable String id,
                                                @RequestParam(defaultValue = "today") String period,
                                                @RequestParam(required = false) String from,
                                                @RequestParam(required = false) String to) {
        ZonedDateTime[] r = resolveWindow(period, from, to);
        if (r == null) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "period must be today, week, month or year, or pass from=yyyy-MM-dd (&to=yyyy-MM-dd)"));
        }
        String label = (from != null && !from.isBlank()) ? "custom" : period;
        return telecallerService.getTelecallerById(id)
                .<ResponseEntity<?>>map(t -> ResponseEntity.ok(toPerformance(t,
                        callService.getCallStatsBetween(t.getUsername(),
                                Date.from(r[0].toInstant()), Date.from(r[1].toInstant())),
                        label, r[0], r[1])))
                .orElse(ResponseEntity.notFound().build());
    }

    /** [start, end] for ?period= or ?from=&to= (IST). null when the input is invalid. */
    private static ZonedDateTime[] resolveWindow(String period, String from, String to) {
        ZonedDateTime now = ZonedDateTime.now(IST);
        if (from != null && !from.isBlank()) {
            try {
                LocalDate f = LocalDate.parse(from.trim());
                LocalDate t = (to == null || to.isBlank()) ? f : LocalDate.parse(to.trim());
                if (t.isBefore(f)) { LocalDate x = f; f = t; t = x; }
                return new ZonedDateTime[] { f.atStartOfDay(IST), t.plusDays(1).atStartOfDay(IST).minusNanos(1_000_000) };
            } catch (java.time.format.DateTimeParseException ex) {
                return null;
            }
        }
        ZonedDateTime start = periodStart(period, now);
        return start == null ? null : new ZonedDateTime[] { start, now };
    }

    // NEW: self-service profile lookup for the currently logged-in telecaller.
    // Unlike the other endpoints here (which are for admins managing telecallers),
    // this one is meant to be called BY the telecaller's own app so it can refresh
    // its assigned districts (e.g. after a Super Admin reassigns a district)
    // without forcing the telecaller to log out and back in.
    @GetMapping("/me")
    @PreAuthorize("hasRole('TELECALLER')")
    public ResponseEntity<Telecaller> getMyProfile() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return telecallerService.getTelecallerByUsername(auth.getName())
                .map(tc -> {
                    // never leak the password hash to the client
                    tc.setPassword(null);
                    return ResponseEntity.ok(tc);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<List<Telecaller>> getAllTelecallers() {
        return ResponseEntity.ok(telecallerService.getAllTelecallers());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> getTelecaller(@PathVariable String id) {
        return telecallerService.getTelecallerById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/username/{username}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> getTelecallerByUsername(@PathVariable String username) {
        return telecallerService.getTelecallerByUsername(username)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/phone/{phoneNumber}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> getByPhoneNumber(@PathVariable String phoneNumber) {
        return telecallerService.findByAssignedPhoneNumber(phoneNumber)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/employee/{employeeId}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> getTelecallerByEmployeeId(@PathVariable String employeeId) {
        return telecallerService.getTelecallerByEmployeeId(employeeId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> createTelecaller(@RequestBody Telecaller telecaller) {
        Telecaller created = telecallerService.createTelecaller(telecaller);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> updateTelecaller(@PathVariable String id, @RequestBody Telecaller telecaller) {
        Telecaller updated = telecallerService.updateTelecaller(id, telecaller);
        return ResponseEntity.ok(updated);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> deleteTelecaller(@PathVariable String id) {
        telecallerService.deleteTelecaller(id);
        return ResponseEntity.ok(Map.of("message", "Telecaller deleted successfully"));
    }

    @PostMapping("/{id}/reset-password")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<?> resetPassword(@PathVariable String id, @RequestBody Map<String, String> payload) {
        String newPassword = payload.get("newPassword");
        if (newPassword == null || newPassword.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "New password is required"));
        }
        telecallerService.resetPassword(id, newPassword);
        return ResponseEntity.ok(Map.of("message", "Password reset successfully"));
    }

    @PatchMapping("/{id}/toggle-status")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> toggleStatus(@PathVariable String id) {
        Telecaller updated = telecallerService.toggleStatus(id);
        return ResponseEntity.ok(updated);
    }

    // NEW: Assign phone number to telecaller
    @PostMapping("/{id}/assign-phone")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> assignPhoneNumber(
            @PathVariable String id, 
            @RequestBody Map<String, String> request) {
        String phoneNumber = request.get("phoneNumber");
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        Telecaller updated = telecallerService.assignPhoneNumber(id, phoneNumber);
        return ResponseEntity.ok(updated);
    }

    // NEW: Unassign phone number
    @PostMapping("/{id}/unassign-phone")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Telecaller> unassignPhoneNumber(@PathVariable String id) {
        Telecaller updated = telecallerService.unassignPhoneNumber(id);
        return ResponseEntity.ok(updated);
    }
}


