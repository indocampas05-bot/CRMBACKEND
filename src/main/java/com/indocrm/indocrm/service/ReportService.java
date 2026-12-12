package com.indocrm.indocrm.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.Lead;
import com.indocrm.indocrm.model.Telecaller;
import com.indocrm.indocrm.model.Payment;
import com.indocrm.indocrm.repository.PaymentRepository;
import com.indocrm.indocrm.repository.CallRepository;
import com.indocrm.indocrm.repository.LeadRepository;
import com.indocrm.indocrm.repository.TelecallerRepository;

@Service
public class ReportService {

    private final LeadRepository leadRepository;
    private final CallRepository callRepository;
    private final TelecallerRepository telecallerRepository;
    private final PaymentRepository paymentRepository;

    public ReportService(
            LeadRepository leadRepository,
            CallRepository callRepository,
            TelecallerRepository telecallerRepository, PaymentRepository paymentRepository) {
        this.leadRepository = leadRepository;
        this.callRepository = callRepository;
        this.telecallerRepository = telecallerRepository;
        this.paymentRepository = paymentRepository;
    }

    public Map<String, Object> myReport(String period, String from, String to) {
        Authentication auth = authentication();
        requireRole("ROLE_TELECALLER");
        return buildReport(auth.getName(), period, from, to);
    }

    public Map<String, Object> overallReport(String period, String from, String to) {
        requireAdmin();
        return buildReport(null, period, from, to);
    }

    @SuppressWarnings("unchecked")

    public List<Map<String, Object>> telecallerReports(String period, String from, String to) {
        requireAdmin();

        // Read once for the complete batch rather than reloading the collections for each agent.
        List<Lead> allLeads = leadRepository.findAll();
        List<Call> allCalls = callRepository.findAll();
        List<Payment> payments = paymentRepository.findAll();
        return telecallerRepository.findAll().stream()
                .filter(tc -> com.indocrm.indocrm.security.RoleUtil.isTelecallerFamily(com.indocrm.indocrm.security.RoleUtil.normalize(tc.getRole(), "TELECALLER")))
                .filter(tc -> tc.getUsername() != null && !tc.getUsername().isBlank())
                .map(tc -> {
                    Map<String, Object> report = buildReport(tc.getUsername(), period, from, to, allLeads, allCalls, payments);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", tc.getId());
                    row.put("employeeId", tc.getEmployeeId());
                    row.put("username", tc.getUsername());
                    row.put("fullName", tc.getFullName());
                    row.put("status", tc.getStatus());
                    row.put("target", tc.getTarget());
                    row.put("report", report);
                    return row;
                })
               .sorted((a, b) -> {
    Map<String, Object> bReport =
            (Map<String, Object>) b.get("report");

    Map<String, Object> aReport =
            (Map<String, Object>) a.get("report");

    Map<String, Object> bSummary =
            (Map<String, Object>) bReport.get("summary");

    Map<String, Object> aSummary =
            (Map<String, Object>) aReport.get("summary");

    return Long.compare(
            number(bSummary.get("callsMade")),
            number(aSummary.get("callsMade"))
    );
})
                .collect(Collectors.toList());
    }

    public Map<String, Object> telecallerReport(String username, String period, String from, String to) {
        requireAdmin();

        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Telecaller username is required");
        }

        if (telecallerRepository.findByUsername(username).isEmpty()) {
            throw new IllegalArgumentException("Telecaller not found");
        }

        return buildReport(username, period, from, to);
    }

    private Map<String, Object> buildReport(String username, String period, String from, String to) {
        return buildReport(username, period, from, to, leadRepository.findAll(), callRepository.findAll(), username == null ? paymentRepository.findAll() : paymentRepository.findByCreatedBy(username));
    }

    private Map<String, Object> buildReport(String username, String period, String from, String to,
                                            List<Lead> allLeads, List<Call> allCalls, List<Payment> payments) {
        Range range = resolveRange(period, from, to);

        Telecaller profile = username == null ? null : telecallerRepository.findByUsername(username)
                .orElseThrow(() -> new IllegalArgumentException("Telecaller not found"));
        List<Lead> leads = allLeads.stream()
                .filter(lead -> username == null || username.equals(safe(lead.getAssignedTo())))
                .filter(lead -> inRange(lead.getCreatedAt(), range))
                .collect(Collectors.toList());

        List<Lead> allAssignedLeads = allLeads.stream()
                .filter(lead -> username == null || username.equals(safe(lead.getAssignedTo())))
                .collect(Collectors.toList());

        List<Call> calls = allCalls.stream()
                .filter(call -> username == null || username.equals(safe(call.getAgentUsername())))
                .filter(call -> inRange(callTime(call), range))
                .collect(Collectors.toList());

        List<Call> todayCalls = allCalls.stream()
                .filter(call -> username == null || username.equals(safe(call.getAgentUsername())))
                .filter(call -> inRange(callTime(call), todayRange()))
                .collect(Collectors.toList());

        long availableLeads = profile == null ? allLeads.size() : allLeads.stream()
                .filter(l -> l.getDistrict() != null && profile.getDistricts() != null &&
                    profile.getDistricts().stream().anyMatch(d -> d != null && d.trim().equalsIgnoreCase(l.getDistrict().trim()))).count();

        long followUps = allAssignedLeads.stream()
                .filter(lead -> "FOLLOW-UP".equalsIgnoreCase(safe(lead.getStatus()))
                        || "FOLLOW UP".equalsIgnoreCase(safe(lead.getStatus())))
                .count();

        long converted = allAssignedLeads.stream()
                .filter(lead -> "CONVERTED".equalsIgnoreCase(safe(lead.getStatus())))
                .count();

        long interested = allAssignedLeads.stream()
                .filter(lead -> "INTERESTED".equalsIgnoreCase(safe(lead.getStatus())))
                .count();

        // same rule as CallService.buildStats: answered = talk time > 0; failed/cancelled/outcome_only are not calls
        calls = calls.stream().filter(this::isRealCall).collect(Collectors.toList());
        todayCalls = todayCalls.stream().filter(this::isRealCall).collect(Collectors.toList());
        long connected = calls.stream().filter(this::isConnected).count();
        long missed = calls.stream().filter(CallMetrics::missed).count();

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalLeads", leads.size());
        summary.put("assignedLeads", allAssignedLeads.size());
        summary.put("availableDistrictLeads", availableLeads);
        summary.put("verifiedPaymentsCollected", payments.stream()
            .filter(p -> username == null || username.equals(p.getCreatedBy()))
            .filter(p -> "Verified".equalsIgnoreCase(safe(p.getVerificationStatus())) ||
                Set.of("verified","invoice generated","invoice sent to telecaller","completed","fully paid").contains(safe(p.getStatus()).toLowerCase(Locale.ROOT)))
            .mapToDouble(p -> p.getAmountPaid() == null ? 0.0 : p.getAmountPaid()).sum());
        summary.put("incomingCalls", calls.stream().filter(c -> "incoming".equalsIgnoreCase(safe(c.getDirection())) || safe(c.getRequestId()).startsWith("incoming-")).count());
        summary.put("outgoingCalls", calls.stream().filter(c -> !"incoming".equalsIgnoreCase(safe(c.getDirection())) && !safe(c.getRequestId()).startsWith("incoming-")).count());
        summary.put("unresolvedCalls", calls.size() - connected - missed);
        summary.put("interestedCalls", calls.stream().filter(c -> "Interested".equalsIgnoreCase(safe(c.getOutcome()))).count());
        summary.put("notInterestedCalls", calls.stream().filter(c -> "Not Interested".equalsIgnoreCase(safe(c.getOutcome()))).count());
        summary.put("callsMade", calls.size());
        summary.put("connectedCalls", connected);
        summary.put("missedCalls", missed);
        summary.put("talkSecs", calls.stream().filter(CallMetrics::answered).mapToLong(c -> c.getDuration() == null ? 0 : Math.max(0,c.getDuration())).sum());
        summary.put("followUps", followUps);
        summary.put("interestedLeads", interested);
        summary.put("clientsConverted", converted);
        summary.put("conversionRate", percentage(converted, allAssignedLeads.size()));
        summary.put("connectionRate", percentage(connected, calls.size()));

        Map<String, Object> today = new LinkedHashMap<>();
        today.put("callsMade", todayCalls.size());
        today.put("connectedCalls", todayCalls.stream().filter(this::isConnected).count());
        today.put("missedCalls", todayCalls.stream().filter(CallMetrics::missed).count());
        today.put("talkSecs", todayCalls.stream().filter(CallMetrics::answered).mapToLong(c -> c.getDuration() == null ? 0 : Math.max(0,c.getDuration())).sum());
        Set<String> earlierContacted = allCalls.stream()
                .filter(CallMetrics::real)
                .filter(c -> username == null || username.equals(safe(c.getAgentUsername())))
                .filter(c -> callTime(c) != null && callTime(c).before(todayRange().start))
                .map(Call::getLeadId).filter(id -> id != null && !id.isBlank()).collect(Collectors.toSet());
        today.put("newLeadsContacted", todayCalls.stream()
                .map(Call::getLeadId).filter(id -> id != null && !id.isBlank() && !earlierContacted.contains(id)).distinct().count());
        today.put("followUpsCompleted", todayCalls.stream()
                .filter(c -> containsIgnoreCase(c.getOutcome(), "follow"))
                .count());
        today.put("interestedLeads", todayCalls.stream()
                .filter(c -> "Interested".equalsIgnoreCase(safe(c.getOutcome()).trim())) // "Not Interested" also contains "interest"
                .count());

        Map<String, Long> statusCounts = allAssignedLeads.stream()
                .collect(Collectors.groupingBy(
                        lead -> {
                            String status = safe(lead.getStatus());
                            return status.isBlank() ? "Unspecified" : status;
                        },
                        LinkedHashMap::new,
                        Collectors.counting()
                ));

        List<Map<String, Object>> leadStatus = statusCounts.entrySet().stream()
                .map(e -> mapOf("status", e.getKey(), "count", e.getValue()))
                .sorted((a, b) -> Long.compare(number(b.get("count")), number(a.get("count"))))
                .collect(Collectors.toList());

        Map<String, Long> callOutcomeCounts = calls.stream()
                .collect(Collectors.groupingBy(
                        call -> {
                            String outcome = safe(call.getOutcome());
                            if (outcome.isBlank()) outcome = safe(call.getCallStatus());
                            return outcome.isBlank() ? "Unknown" : outcome;
                        },
                        LinkedHashMap::new,
                        Collectors.counting()
                ));

        List<Map<String, Object>> callOutcomes = callOutcomeCounts.entrySet().stream()
                .map(e -> mapOf("outcome", e.getKey(), "count", e.getValue()))
                .sorted((a, b) -> Long.compare(number(b.get("count")), number(a.get("count"))))
                .collect(Collectors.toList());

        Map<String, Long> callsByDay = calls.stream()
                .collect(Collectors.groupingBy(
                        call -> dayKey(callTime(call)),
                        TreeMap::new,
                        Collectors.counting()
                ));

        List<Map<String, Object>> performanceTrend = callsByDay.entrySet().stream()
                .map(e -> mapOf("date", e.getKey(), "calls", e.getValue()))
                .collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scope", username == null ? "ALL_TELECALLERS" : "TELECALLER");
        result.put("username", username);
        result.put("period", (from != null && !from.isBlank()) ? "CUSTOM" : normalizePeriod(period));
        result.put("from", range.start == null ? null : range.start.toInstant().toString());
        result.put("to", range.end == null ? null : range.end.toInstant().toString());
        result.put("generatedAt", Instant.now().toString());
        if (profile != null) {
            Map<String,Object> details = new LinkedHashMap<>();
            details.put("id",profile.getId()); details.put("username",profile.getUsername());
            details.put("fullName",profile.getFullName()); details.put("employeeId",profile.getEmployeeId());
            details.put("districts",profile.getDistricts()); details.put("categories",profile.getCategories());
            details.put("status",profile.getStatus()); details.put("enabled",profile.isEnabled());
            details.put("permissions",profile.getPermissions());
            result.put("profile",details);
        }
        result.put("summary", summary);
        result.put("today", today);
        result.put("leadStatus", leadStatus);
        result.put("callOutcomes", callOutcomes);
        result.put("performanceTrend", performanceTrend);
        return result;
    }

    private Authentication authentication() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return auth;
    }

    private void requireRole(String role) {
        boolean allowed = authentication().getAuthorities().stream()
                .anyMatch(a -> role.equals(a.getAuthority()));
        if (!allowed) throw new AccessDeniedException("You are not allowed to access this report");
    }

    private void requireAdmin() {
        boolean allowed = authentication().getAuthorities().stream()
                .map(a -> a.getAuthority())
                .anyMatch(role -> "ROLE_SUPER_ADMIN".equals(role) || "ROLE_ADMIN".equals(role));
        if (!allowed) throw new AccessDeniedException("Only Super Admin/Admin can access this report");
    }

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /** from/to (yyyy-MM-dd, Indian time) win over the period. WEEK starts Monday, MONTH on the 1st, YEAR on 1 Jan. */
    private Range resolveRange(String rawPeriod, String from, String to) {
        ZonedDateTime now = ZonedDateTime.now(IST);

        if (from != null && !from.isBlank()) {
            java.time.LocalDate f;
            java.time.LocalDate t;
            try {
                f = java.time.LocalDate.parse(from.trim());
                t = (to == null || to.isBlank()) ? f : java.time.LocalDate.parse(to.trim());
            } catch (java.time.format.DateTimeParseException ex) {
                throw new IllegalArgumentException("Use dates like 2026-12-31 (yyyy-MM-dd)");
            }
            if (t.isBefore(f)) { java.time.LocalDate x = f; f = t; t = x; }
            return new Range(Date.from(f.atStartOfDay(IST).toInstant()),
                    Date.from(t.plusDays(1).atStartOfDay(IST).toInstant()));
        }

        String period = normalizePeriod(rawPeriod);
        java.time.LocalDate today = now.toLocalDate();
        java.time.LocalDate startDay;
        switch (period) {
            case "TODAY":
                startDay = today;
                break;
            case "WEEK":
                startDay = today.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
                break;
            case "MONTH":
                startDay = today.withDayOfMonth(1);
                break;
            case "YEAR":
                startDay = today.withDayOfYear(1);
                break;
            case "ALL":
            default:
                return new Range(null, null);
        }
        return new Range(Date.from(startDay.atStartOfDay(IST).toInstant()), Date.from(now.plusSeconds(1).toInstant()));
    }

    private Range todayRange() {
        ZonedDateTime start = ZonedDateTime.now(IST).toLocalDate().atStartOfDay(IST);
        return new Range(Date.from(start.toInstant()), Date.from(start.plusDays(1).toInstant()));
    }

    private String normalizePeriod(String value) {
        if (value == null) return "MONTH";
        String normalized = value.trim().toUpperCase().replace(" ", "_");
        if ("THIS_WEEK".equals(normalized) || "WEEK".equals(normalized)) return "WEEK";
        if ("THIS_MONTH".equals(normalized) || "MONTH".equals(normalized)) return "MONTH";
        if ("THIS_YEAR".equals(normalized) || "YEAR".equals(normalized)) return "YEAR";
        if ("TODAY".equals(normalized)) return "TODAY";
        if ("ALL".equals(normalized) || "ALL_TIME".equals(normalized)) return "ALL";
        return "MONTH";
    }

    private boolean inRange(Date date, Range range) {
        if (range.start == null || range.end == null) return true;
        if (date == null) return false;
        return !date.before(range.start) && date.before(range.end);
    }

    private Date callTime(Call call) {
        if (call.getStartedAt() != null) return call.getStartedAt();
        if (call.getCreatedAt() != null) return call.getCreatedAt();
        return null;
    }

    /** A call that really happened: not a lead update (outcome_only) and not a call the phone never dialled. */
    private boolean isRealCall(Call call) { return CallMetrics.real(call); }

    /** Answered = the client talked (duration > 0) or the call is marked connected. */
    private boolean isConnected(Call call) { return CallMetrics.answered(call); }

    private boolean containsIgnoreCase(String value, String expected) {
        return safe(value).toLowerCase().contains(expected.toLowerCase());
    }

    private String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private double percentage(long value, long total) {
        if (total <= 0) return 0D;
        return Math.round((value * 10000D / total)) / 100D;
    }

    private String dayKey(Date date) {
        if (date == null) return "Unknown";
        return date.toInstant().atZone(IST).toLocalDate().toString();
    }

    private Map<String, Object> mapOf(String key1, Object value1, String key2, Object value2) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key1, value1);
        map.put(key2, value2);
        return map;
    }

    private static class Range {
        private final Date start;
        private final Date end;

        private Range(Date start, Date end) {
            this.start = start;
            this.end = end;
        }
    }
}


