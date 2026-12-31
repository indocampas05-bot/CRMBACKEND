// BACKEND: src/main/java/com/indocrm/indocrm/service/CallService.java
// Full working file with all methods

package com.indocrm.indocrm.service;

import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.indocrm.indocrm.dto.CallAttemptDTO;
import com.indocrm.indocrm.dto.CallRequest;
import com.indocrm.indocrm.dto.CallResponse;
import com.indocrm.indocrm.dto.CallStatsResponse;
import com.indocrm.indocrm.dto.ContactNumberDTO;
import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.CallAttempt;
import com.indocrm.indocrm.model.ContactNumber;
import com.indocrm.indocrm.repository.CallRepository;
import com.indocrm.indocrm.repository.LeadRepository;

@Service
public class CallService {

    private final CallRepository callRepository;
    private final LeadRepository leadRepository;
    private final LeadService leadService;
    private final LocalSimCallService localSimCallService;
    private final org.springframework.data.mongodb.core.MongoTemplate mongo;

    public CallService(CallRepository callRepository, LeadRepository leadRepository, LeadService leadService,
                       LocalSimCallService localSimCallService, org.springframework.data.mongodb.core.MongoTemplate mongo) {
        this.callRepository = callRepository;
        this.leadRepository = leadRepository;
        this.leadService = leadService;
        this.localSimCallService = localSimCallService;
        this.mongo = mongo;
    }

    private void saveLeadDisposition(Call call, CallRequest request) {
        if (call.getLeadId() == null || call.getLeadId().isBlank() ||
                request.getOutcome() == null || request.getOutcome().isBlank()) return;
        String id = request.getDispositionId();
        if (id == null || id.isBlank()) {
            // Legacy clients did not supply a submission ID. Retries of the same
            // outcome/note on the same call must still be idempotent.
            String payload = call.getId() + "|" + request.getOutcome() + "|" + request.getNotes() + "|" + request.getRemarks();
            id = java.util.UUID.nameUUIDFromBytes(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        }
        leadService.saveCallDisposition(call.getLeadId(), request.getOutcome(), call.getAgentUsername(),
            request.getNotes() == null ? request.getRemarks() : request.getNotes(),
            request.getFollowUpDate(), request.getFollowUpNote(), "disposition:" + id);
    }

    private void validateDisposition(CallRequest request) {
        if (request.getDispositionId() != null && !request.getDispositionId().matches("[0-9a-fA-F-]{36}"))
            throw new IllegalArgumentException("Invalid disposition submission ID");
        if (request.getOutcome() != null && (request.getOutcome().isBlank() || request.getOutcome().length() > 100))
            throw new IllegalArgumentException("Invalid outcome");
        if (request.getNotes() != null && request.getNotes().length() > 2000)
            throw new IllegalArgumentException("Call notes too long");
        if (request.getFollowUpNote() != null && request.getFollowUpNote().length() > 2000)
            throw new IllegalArgumentException("Follow-up note too long");
        if (request.getFollowUpDate() != null && request.getFollowUpDate().length() > 64)
            throw new IllegalArgumentException("Invalid follow-up date");
    }

    @Transactional
    public synchronized CallResponse createCall(CallRequest request) {
        validateDisposition(request);
        if (request.getLeadId() != null) leadService.assertLeadAccess(leadRepository.findByLeadId(request.getLeadId()).orElseThrow(() -> new RuntimeException("Lead not found")));

        if (request.getDispositionId() != null) {
            java.util.Optional<Call> retry = callRepository.findFirstByDispositionIdAndAgentUsername(
                request.getDispositionId(), request.getAgentUsername());
            if (retry.isPresent()) {
                Call prior = retry.get();
                if (!java.util.Objects.equals(prior.getLeadId(), request.getLeadId()))
                    throw new IllegalArgumentException("Disposition belongs to a different lead");
                saveLeadDisposition(prior, request);
                return convertToResponse(prior);
            }
        }

        // One phone call = one record. A double click / retry sends the same requestId twice; the second
        // copy used to stay "initiated" forever and was counted as an extra (not answered) call.
        String requestId = request.getRequestId();
        if (requestId != null && !requestId.isBlank()) {
            java.util.Optional<Call> existing = callRepository.findFirstByRequestId(requestId);
            if (existing.isPresent()) {
                Call prior = existing.get();
                if (!java.util.Objects.equals(prior.getAgentUsername(), request.getAgentUsername()) ||
                    !java.util.Objects.equals(prior.getLeadId(), request.getLeadId()))
                    throw new org.springframework.security.access.AccessDeniedException("Call belongs to another lead or agent");
                if (request.getOutcome() != null) return updateCall(prior.getId(), request);
                return convertToResponse(prior);
            }
        }

        // An outcome saved after the call (the telecaller moved to another lead and came back, refreshed
        // the page, ...) used to become a separate "outcome_only" record that is not counted, so the call
        // never showed as INTERESTED. Put the outcome on the real call it belongs to instead.
        if ("outcome_only".equalsIgnoreCase(request.getCallStatus()) && request.getOutcome() != null
                && request.getLeadId() != null) {
            Call recent = findRecentCallWithoutOutcome(request.getLeadId(), request.getAgentUsername());
            if (recent != null) {
                recent.setOutcome(request.getOutcome());
                recent.setDispositionId(request.getDispositionId());
                if (request.getInterestedIn() != null) recent.setInterestedIn(request.getInterestedIn());
                if (request.getSentiment() != null) recent.setSentiment(request.getSentiment());
                if (request.getNotes() != null) recent.setNotes(request.getNotes());
                if (request.getRemarks() != null) recent.setRemarks(request.getRemarks());
                recent.setUpdatedAt(new Date());
                Call saved = callRepository.save(recent);
                saveLeadDisposition(saved, request);
                return convertToResponse(saved);
            }
        }

        Call call = new Call();
        
        call.setLeadId(request.getLeadId());
        call.setLeadName(request.getLeadName());
        call.setLeadMobile(request.getLeadMobile());
        call.setContactPerson(request.getContactPerson());
        call.setCategory(request.getCategory());
        
        call.setCalledNumber(request.getCalledNumber());
        call.setCallerNumber(request.getCallerNumber());
        call.setCallMethod(request.getCallMethod());
        call.setCallStatus(request.getCallStatus() != null ? request.getCallStatus() : "ringing");
        call.setOutcome(request.getOutcome());
        call.setDispositionId(request.getDispositionId());
        call.setDuration(request.getDuration());
        call.setRequestId(request.getRequestId());
        
        call.setNotes(request.getNotes());
        call.setRemarks(request.getRemarks());
        call.setSentiment(request.getSentiment());
        call.setInterestedIn(request.getInterestedIn());
        
        if (request.getContactNumbers() != null) {
            List<ContactNumber> contacts = request.getContactNumbers().stream()
                .map(dto -> {
                    ContactNumber cn = new ContactNumber();
                    cn.setId(dto.getId());
                    cn.setNumber(dto.getNumber());
                    cn.setLabel(dto.getLabel());
                    cn.setContactPerson(dto.getContactPerson());
                    cn.setPrimary(dto.isPrimary());
                    return cn;
                })
                .collect(Collectors.toList());
            call.setContactNumbers(contacts);
        }
        
        if (request.getAttempts() != null) {
            List<CallAttempt> attempts = request.getAttempts().stream()
                .map(dto -> new CallAttempt(dto.getNumber(), dto.getStatus(), dto.getTime()))
                .collect(Collectors.toList());
            call.setAttempts(attempts);
        }
        
        call.setAgentUsername(request.getAgentUsername());
        call.setAgentName(request.getAgentName());
        
        Date now = new Date();
        call.setStartedAt(request.getStartedAt() != null ? request.getStartedAt() : now);
        call.setEndedAt(request.getEndedAt());
        call.setCreatedAt(now);
        call.setUpdatedAt(now);
        
        Call saved = callRepository.save(call);

        // A very short call may already be over (busy / rejected): copy the server's final status + talk time.
        if (requestId != null && !requestId.isBlank()) {
            localSimCallService.syncCallRecord(requestId);
            saved = callRepository.findById(saved.getId()).orElse(saved);
        }
        
        if (request.getOutcome() != null && request.getLeadId() != null) {
            saveLeadDisposition(saved, request);
        } else if (request.getLeadId() != null) {
            leadService.recordActivity(request.getLeadId(), "CALL", "Call Panel", "Call Made", null, null, null,
                    "Call initiated to " + request.getCalledNumber(), request.getAgentUsername());
        }

        return convertToResponse(saved);
    }

    @Transactional
    public synchronized CallResponse updateCall(String id, CallRequest request) {
        validateDisposition(request);
        Call call = callRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Call not found: " + id));
        if (call.getLeadId() != null && !call.getLeadId().isBlank()) leadService.assertLeadAccess(leadRepository.findByLeadId(call.getLeadId()).orElseThrow(() -> new RuntimeException("Lead not found")));
        String oldOutcome = call.getOutcome();
        String oldStatus = call.getCallStatus();

        // Link a dialpad call to the lead created for that number (only if it has no lead yet).
        if (call.getLeadId() == null && request.getLeadId() != null && !request.getLeadId().isBlank()) {
            leadService.assertLeadAccess(leadRepository.findByLeadId(request.getLeadId()).orElseThrow(() -> new RuntimeException("Lead not found")));
            call.setLeadId(request.getLeadId());
            if (request.getLeadName() != null) call.setLeadName(request.getLeadName());
            if (request.getContactPerson() != null) call.setContactPerson(request.getContactPerson());
        }
        
        // Calls placed through the phone bridge are closed by the server itself (LocalSimCallService),
        // which gets the real talk time from the phone. The browser must not overwrite that result.
        boolean serverFinalized = Boolean.TRUE.equals(call.getServerFinalized());
        boolean alreadyAnswered = call.getDuration() != null && call.getDuration() > 0;
        if (request.getCallStatus() != null && !serverFinalized) {
            String incoming = request.getCallStatus();
            boolean hasTalkTime = alreadyAnswered || (request.getDuration() != null && request.getDuration() > 0);
            // talk time > 0 means the client answered, whatever status the browser guessed
            call.setCallStatus(hasTalkTime && isNotAnsweredStatus(incoming) ? "ended" : incoming);
        }
        if (request.getOutcome() != null) {
            call.setOutcome(request.getOutcome());
            if (request.getDispositionId() != null) call.setDispositionId(request.getDispositionId());
        }
        if (request.getDuration() != null && !serverFinalized) {
            // never replace a real talk time by a smaller / zero value
            int oldDuration = call.getDuration() == null ? 0 : call.getDuration();
            call.setDuration(Math.max(oldDuration, request.getDuration()));
        }
        if (request.getNotes() != null) {
            call.setNotes(request.getNotes());
        }
        if (request.getRemarks() != null) {
            call.setRemarks(request.getRemarks());
        }
        if (request.getSentiment() != null) {
            call.setSentiment(request.getSentiment());
        }
        if (request.getInterestedIn() != null) {
            call.setInterestedIn(request.getInterestedIn());
        }
        
        if (request.getAttempts() != null) {
            List<CallAttempt> attempts = request.getAttempts().stream()
                .map(dto -> new CallAttempt(dto.getNumber(), dto.getStatus(), dto.getTime()))
                .collect(Collectors.toList());
            call.setAttempts(attempts);
        }
        
        if (request.getStartedAt() != null && call.getStartedAt() == null) {
            call.setStartedAt(request.getStartedAt());
        }
        if (request.getEndedAt() != null) {
            call.setEndedAt(request.getEndedAt());
        } else if (request.getCallStatus() != null
                && ("ended".equalsIgnoreCase(request.getCallStatus())
                    || "completed".equalsIgnoreCase(request.getCallStatus()))) {
            if (call.getEndedAt() == null) call.setEndedAt(new Date());
        }
        
        call.setUpdatedAt(new Date());
        
        Call updated = callRepository.save(call);
        
        if (request.getOutcome() != null && call.getLeadId() != null) {
            saveLeadDisposition(updated, request);
        }

        return convertToResponse(updated);
    }

    public CallResponse getCallById(String id) {
        Call call = callRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Call not found: " + id));
        return convertToResponse(call);
    }

    public List<CallResponse> getCallsByLeadId(String leadId) {
        leadService.assertLeadAccess(leadRepository.findByLeadId(leadId).orElseThrow(() -> new RuntimeException("Lead not found")));
        return callRepository.findByLeadId(leadId).stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }

    public List<CallResponse> getCallsByAgent(String username) {
        return callRepository.findByAgentUsernameOrderByCreatedAtDesc(username).stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }

    // ✅ FIXED: Added this missing method
    public List<CallResponse> getCallsByDateRange(Date start, Date end) {
        List<Call> calls = callRepository.findByStartedAtBetween(start, end);
        return calls.stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }

    public List<CallResponse> getCallsByAgentAndDateRange(String username, Date start, Date end) {
        List<Call> calls = callsOfAgentBetween(username, start, end);
        return calls.stream()
                .map(this::convertToResponse)
                .collect(Collectors.toList());
    }

    public CallStatsResponse getCallStats(String agentUsername) {
        Date[] range = periodRange("today");
        return getCallStatsInRange(agentUsername, range[0], range[1]);
    }

    /** Stats for ONE telecaller, only for calls started in [start, end]. */
    public CallStatsResponse getCallStatsBetween(String agentUsername, Date start, Date end) {
        if (agentUsername == null || agentUsername.isBlank()) return buildStats(List.of());
        return buildStats(reportingCalls(agentUsername, start, end));
    }

    /**
     * Stats for every telecaller in one query, grouped strictly by agentUsername,
     * only for calls started in [start, end]. Calls without an agent are ignored.
     */
    public Map<String, CallStatsResponse> getCallStatsByAgentBetween(Date start, Date end) {
        Map<String, List<Call>> byAgent = reportingCalls(null, start, end).stream()
                .filter(c -> c.getAgentUsername() != null && !c.getAgentUsername().isBlank())
                // Canonical login username: never combine separate accounts.
                .collect(Collectors.groupingBy(c -> c.getAgentUsername()));
        Map<String, CallStatsResponse> result = new HashMap<>();
        byAgent.forEach((username, list) -> result.put(username, buildStats(list)));
        return result;
    }

    /**
     * The ONE place where calls are counted. The telecaller's own dashboard and the
     * Super Admin performance view both use it, so their numbers always match.
     *
     *  - "outcome_only" records are lead updates saved without a call: they are not
     *    counted at all (not as calls, not as interested, no talk time).
     *  - Answered      = talk time > 0 (or status "connected").
     *  - Not answering = no_answer / busy / rejected, or ended/completed with 0 seconds.
     *  - failed / cancelled = the phone never dialled: not counted at all.
     *  - Talk time     = sum of durations of answered calls only.
     */
    /** Calls of one telecaller in [start, end]; the canonical username must match exactly. */
    private List<Call> callsOfAgentBetween(String agentUsername, Date start, Date end) {
        return callRepository.findByAgentUsernameAndStartedAtBetween(agentUsername, start, end);
    }

    /** The telecaller's latest real call to this lead (last 12 hours) that has no outcome yet. */
    private Call findRecentCallWithoutOutcome(String leadId, String agentUsername) {
        long since = System.currentTimeMillis() - 12L * 3600_000L;
        return callRepository.findByLeadId(leadId).stream()
                .filter(c -> agentUsername == null || agentUsername.equals(c.getAgentUsername()))
                .filter(c -> c.getOutcome() == null || c.getOutcome().isBlank())
                .filter(c -> {
                    String st = c.getCallStatus() == null ? "" : c.getCallStatus().toLowerCase();
                    return !st.equals("outcome_only") && !st.equals("failed") && !st.equals("cancelled");
                })
                .filter(c -> c.getStartedAt() != null && c.getStartedAt().getTime() >= since)
                .max(java.util.Comparator.comparing(Call::getStartedAt))
                .orElse(null);
    }

    private CallStatsResponse buildStats(List<Call> calls) { return CallMetrics.summarize(calls); }

    /** Single reporting read shared by dashboards and period stats. Project only needed fields. */
    public List<Call> reportingCalls(String agent, Date start, Date end) {
        var criteria = new java.util.ArrayList<org.springframework.data.mongodb.core.query.Criteria>();
        if (agent != null) criteria.add(org.springframework.data.mongodb.core.query.Criteria.where("agentUsername").is(agent));
        if (start != null || end != null) {
            var started = org.springframework.data.mongodb.core.query.Criteria.where("startedAt");
            var created = org.springframework.data.mongodb.core.query.Criteria.where("createdAt");
            if (start != null) { started.gte(start); created.gte(start); }
            if (end != null) { started.lte(end); created.lte(end); }
            criteria.add(new org.springframework.data.mongodb.core.query.Criteria().orOperator(started,
                new org.springframework.data.mongodb.core.query.Criteria().andOperator(
                    org.springframework.data.mongodb.core.query.Criteria.where("startedAt").is(null), created)));
        }
        var q = new org.springframework.data.mongodb.core.query.Query();
        if (!criteria.isEmpty()) q.addCriteria(new org.springframework.data.mongodb.core.query.Criteria().andOperator(
            criteria.toArray(new org.springframework.data.mongodb.core.query.Criteria[0])));
        for (String f : List.of("requestId","serverFinalized","agentUsername","agentName","direction","leadId","leadName","leadMobile",
                "callStatus","outcome","duration","startedAt","createdAt","updatedAt")) q.fields().include(f);
        var rows = new java.util.ArrayList<Call>();
        // Snapshot first: if a live call ends during this query, the final database row takes precedence.
        for (Call c : localSimCallService.liveReportingCalls(agent)) {
            Date at = CallMetrics.date(c);
            if ((start == null || !at.before(start)) && (end == null || !at.after(end))) rows.add(c);
        }
        rows.addAll(mongo.find(q,Call.class));
        return CallMetrics.unique(rows);
    }

    private static boolean isNotAnsweredStatus(String status) {
        if (status == null) return false;
        String s = status.toLowerCase();
        return s.equals("no_answer") || s.equals("busy") || s.equals("rejected")
                || s.equals("completed") || s.equals("failed");
    }

    // ─────────────────────────── period / date-range statistics ───────────────────────────
    private static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");

    /** [start, end] of an Indian-time period. period = today | week | month | year (week starts Monday). */
    public static Date[] periodRange(String period) {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(IST);
        java.time.LocalDate today = now.toLocalDate();
        java.time.LocalDate from;
        switch (period == null ? "" : period.trim().toLowerCase()) {
            case "today": from = today; break;
            case "week":  from = today.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)); break;
            case "month": from = today.withDayOfMonth(1); break;
            case "year":  from = today.withDayOfYear(1); break;
            default: return null;
        }
        return new Date[] { Date.from(from.atStartOfDay(IST).toInstant()), Date.from(now.toInstant()) };
    }

    /** [00:00:00 of fromDate, 23:59:59.999 of toDate] in Indian time. Dates are yyyy-MM-dd; toDate may be blank. */
    public static Date[] dateRange(String fromDate, String toDate) {
        java.time.LocalDate from = java.time.LocalDate.parse(fromDate.trim());
        java.time.LocalDate to = (toDate == null || toDate.isBlank()) ? from : java.time.LocalDate.parse(toDate.trim());
        if (to.isBefore(from)) { java.time.LocalDate x = from; from = to; to = x; }
        Date start = Date.from(from.atStartOfDay(IST).toInstant());
        Date end = Date.from(to.plusDays(1).atStartOfDay(IST).toInstant().minusMillis(1));
        return new Date[] { start, end };
    }

    /** Resolves ?period=... or ?from=...&to=... (a date wins over a period). Returns null when neither is valid. */
    public static Date[] resolveRange(String period, String from, String to) {
        if (from != null && !from.isBlank()) return dateRange(from, to);
        return periodRange(period == null || period.isBlank() ? "today" : period);
    }

    /** Stats of one telecaller (or everyone when agentUsername is blank) inside [start, end]. */
    public CallStatsResponse getCallStatsInRange(String agentUsername, Date start, Date end) {
        return buildStats(reportingCalls(agentUsername == null || agentUsername.isBlank() ? null : agentUsername, start, end));
    }

    /** today / week / month / year in one call - used by the "period tabs" of every dashboard. */
    public Map<String, CallStatsResponse> getCallStatsAllPeriods(String agentUsername) {
        Map<String, CallStatsResponse> out = new java.util.LinkedHashMap<>();
        for (String p : new String[] { "today", "week", "month", "year" }) {
            Date[] r = periodRange(p);
            out.put(p, getCallStatsInRange(agentUsername, r[0], r[1]));
        }
        return out;
    }

    public void deleteCall(String id) {
        callRepository.deleteById(id);
    }

    public void deleteCallsByLeadId(String leadId) {
        List<Call> calls = callRepository.findByLeadId(leadId);
        callRepository.deleteAll(calls);
    }

    private CallResponse convertToResponse(Call call) {
        CallResponse response = new CallResponse();
        response.setId(call.getId());
        response.setLeadId(call.getLeadId());
        response.setDirection(call.getDirection());
        response.setIncomingDispositionSaved(call.getIncomingDispositionSaved());
        response.setLeadName(call.getLeadName());
        response.setLeadMobile(call.getLeadMobile());
        response.setContactPerson(call.getContactPerson());
        response.setCategory(call.getCategory());
        response.setCalledNumber(call.getCalledNumber());
        response.setCallerNumber(call.getCallerNumber());
        response.setCallMethod(call.getCallMethod());
        response.setCallStatus(call.getCallStatus());
        response.setOutcome(call.getOutcome());
        response.setDuration(call.getDuration());
        response.setNotes(call.getNotes());
        response.setRemarks(call.getRemarks());
        response.setSentiment(call.getSentiment());
        response.setInterestedIn(call.getInterestedIn());
        response.setAgentUsername(call.getAgentUsername());
        response.setAgentName(call.getAgentName());
        response.setStartedAt(call.getStartedAt());
        response.setEndedAt(call.getEndedAt());
        response.setCreatedAt(call.getCreatedAt());
        response.setUpdatedAt(call.getUpdatedAt());
        
        if (call.getContactNumbers() != null) {
            List<ContactNumberDTO> contactDTOs = call.getContactNumbers().stream()
                .map(cn -> {
                    ContactNumberDTO dto = new ContactNumberDTO();
                    dto.setId(cn.getId());
                    dto.setNumber(cn.getNumber());
                    dto.setLabel(cn.getLabel());
                    dto.setContactPerson(cn.getContactPerson());
                    dto.setPrimary(cn.isPrimary());
                    return dto;
                })
                .collect(Collectors.toList());
            response.setContactNumbers(contactDTOs);
        }
        
        if (call.getAttempts() != null) {
            List<CallAttemptDTO> attemptDTOs = call.getAttempts().stream()
                .map(a -> {
                    CallAttemptDTO dto = new CallAttemptDTO();
                    dto.setNumber(a.getNumber());
                    dto.setStatus(a.getStatus());
                    dto.setTime(a.getTime());
                    dto.setDuration(a.getDuration());
                    return dto;
                })
                .collect(Collectors.toList());
            response.setAttempts(attemptDTOs);
        }
        
        return response;
    }
}


