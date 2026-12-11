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

    public CallService(CallRepository callRepository, LeadRepository leadRepository, LeadService leadService,
                       LocalSimCallService localSimCallService) {
        this.callRepository = callRepository;
        this.leadRepository = leadRepository;
        this.leadService = leadService;
        this.localSimCallService = localSimCallService;
    }

    @Transactional
    public CallResponse createCall(CallRequest request) {
        if (request.getLeadId() != null) leadService.assertLeadAccess(leadRepository.findByLeadId(request.getLeadId()).orElseThrow(() -> new RuntimeException("Lead not found")));

        // One phone call = one record. A double click / retry sends the same requestId twice; the second
        // copy used to stay "initiated" forever and was counted as an extra (not answered) call.
        String requestId = request.getRequestId();
        if (requestId != null && !requestId.isBlank()) {
            java.util.Optional<Call> existing = callRepository.findFirstByRequestId(requestId);
            if (existing.isPresent()) return convertToResponse(existing.get());
        }

        // An outcome saved after the call (the telecaller moved to another lead and came back, refreshed
        // the page, ...) used to become a separate "outcome_only" record that is not counted, so the call
        // never showed as INTERESTED. Put the outcome on the real call it belongs to instead.
        if ("outcome_only".equalsIgnoreCase(request.getCallStatus()) && request.getOutcome() != null
                && request.getLeadId() != null) {
            Call recent = findRecentCallWithoutOutcome(request.getLeadId(), request.getAgentUsername());
            if (recent != null) {
                recent.setOutcome(request.getOutcome());
                if (request.getInterestedIn() != null) recent.setInterestedIn(request.getInterestedIn());
                if (request.getSentiment() != null) recent.setSentiment(request.getSentiment());
                if (request.getNotes() != null) recent.setNotes(request.getNotes());
                if (request.getRemarks() != null) recent.setRemarks(request.getRemarks());
                recent.setUpdatedAt(new Date());
                Call saved = callRepository.save(recent);
                leadService.recordActivity(request.getLeadId(), "CALL", "Call Panel", "Call outcome", "status", null,
                        request.getOutcome(), "Outcome saved for the last call", request.getAgentUsername());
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
            leadRepository.findById(request.getLeadId()).ifPresent(lead -> {
                String oldStatus = lead.getStatus();
                String oldLeadStatus = lead.getStatus();
                lead.setStatus(request.getOutcome());
                lead.setUpdatedAt(new Date());
                leadRepository.save(lead);
                leadService.recordActivity(lead, "CALL", "Call Panel", "Call updated", "status", oldLeadStatus, request.getOutcome(),
                        "Call outcome updated", call.getAgentUsername());
                leadRepository.save(lead);
                leadService.recordActivity(lead, "CALL", "Call Panel", "Call outcome", "status", oldStatus, request.getOutcome(),
                        "Call created: " + (request.getCallStatus() == null ? "ringing" : request.getCallStatus()), request.getAgentUsername());
                leadRepository.save(lead);
            });
        } else if (request.getLeadId() != null) {
            leadService.recordActivity(request.getLeadId(), "CALL", "Call Panel", "Call Made", null, null, null,
                    "Call initiated to " + request.getCalledNumber(), request.getAgentUsername());
        }
        
        return convertToResponse(saved);
    }

    @Transactional
    public CallResponse updateCall(String id, CallRequest request) {
        Call call = callRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Call not found: " + id));
        if (call.getLeadId() != null) leadService.assertLeadAccess(leadRepository.findByLeadId(call.getLeadId()).orElseThrow(() -> new RuntimeException("Lead not found")));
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
        
        if (request.getOutcome() != null && 
            ("ended".equals(request.getCallStatus()) || "connected".equals(request.getCallStatus())) &&
            call.getLeadId() != null) {
            leadRepository.findById(call.getLeadId()).ifPresent(lead -> {
                lead.setStatus(request.getOutcome());
                lead.setUpdatedAt(new Date());
                leadRepository.save(lead);
            });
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
        List<Call> calls;
        if (agentUsername != null && !agentUsername.isEmpty()) {
            calls = callRepository.findByAgentUsername(agentUsername);
        } else {
            calls = callRepository.findAll();
        }

        // "Today" is the Indian day; the server itself may run in UTC.
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata"));
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        Date todayStart = cal.getTime();

        List<Call> todayCalls = calls.stream()
                .filter(c -> c.getStartedAt() != null && !c.getStartedAt().before(todayStart))
                .collect(Collectors.toList());
        return buildStats(todayCalls);
    }

    /** Stats for ONE telecaller, only for calls started in [start, end]. */
    public CallStatsResponse getCallStatsBetween(String agentUsername, Date start, Date end) {
        if (agentUsername == null || agentUsername.isBlank()) return buildStats(List.of());
        return buildStats(callsOfAgentBetween(agentUsername, start, end));
    }

    /**
     * Stats for every telecaller in one query, grouped strictly by agentUsername,
     * only for calls started in [start, end]. Calls without an agent are ignored.
     */
    public Map<String, CallStatsResponse> getCallStatsByAgentBetween(Date start, Date end) {
        Map<String, List<Call>> byAgent = callRepository.findByStartedAtBetween(start, end).stream()
                .filter(c -> c.getAgentUsername() != null && !c.getAgentUsername().isBlank())
                // the key is lower-case: "Priya" in the telecaller list and "priya" in the login are the same person
                .collect(Collectors.groupingBy(c -> c.getAgentUsername().trim().toLowerCase()));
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
    /** Calls of one telecaller in [start, end]; the username match ignores upper/lower case. */
    private List<Call> callsOfAgentBetween(String agentUsername, Date start, Date end) {
        String regex = "^" + java.util.regex.Pattern.quote(agentUsername.trim()) + "$";
        return callRepository.findByAgentUsernameRegexAndStartedAtBetween(regex, start, end);
    }

    /** The telecaller's latest real call to this lead (last 12 hours) that has no outcome yet. */
    private Call findRecentCallWithoutOutcome(String leadId, String agentUsername) {
        long since = System.currentTimeMillis() - 12L * 3600_000L;
        return callRepository.findByLeadId(leadId).stream()
                .filter(c -> agentUsername == null || agentUsername.equalsIgnoreCase(c.getAgentUsername()))
                .filter(c -> c.getOutcome() == null || c.getOutcome().isBlank())
                .filter(c -> {
                    String st = c.getCallStatus() == null ? "" : c.getCallStatus().toLowerCase();
                    return !st.equals("outcome_only") && !st.equals("failed") && !st.equals("cancelled");
                })
                .filter(c -> c.getStartedAt() != null && c.getStartedAt().getTime() >= since)
                .max(java.util.Comparator.comparing(Call::getStartedAt))
                .orElse(null);
    }

    private CallStatsResponse buildStats(List<Call> calls) {
        CallStatsResponse stats = new CallStatsResponse();

        Map<String, Integer> outcomeCounts = new HashMap<>();
        Map<String, Integer> statusCounts = new HashMap<>();

        int total = 0;
        int answered = 0;
        int notAnswered = 0;
        int interested = 0;
        int notInterested = 0;
        int callBack = 0;
        int talkSecs = 0;

        long staleBefore = System.currentTimeMillis() - 15L * 60_000L;

        for (Call call : calls) {
            String status = call.getCallStatus() == null ? "" : call.getCallStatus().trim().toLowerCase();
            if ("outcome_only".equals(status)) continue;
            // the phone never dialled (companion offline / request lost): not a call
            if ("failed".equals(status) || "cancelled".equals(status)) continue;
            total++;

            statusCounts.merge(status.isEmpty() ? "unknown" : status, 1, Integer::sum);

            String outcome = call.getOutcome() == null ? null : call.getOutcome().trim();
            if (outcome != null && !outcome.isEmpty()) {
                outcomeCounts.merge(outcome, 1, Integer::sum);
                if ("Interested".equalsIgnoreCase(outcome)) {
                    interested++;
                } else if ("Not Interested".equalsIgnoreCase(outcome)) {
                    notInterested++;
                } else if ("Call Back".equalsIgnoreCase(outcome)) {
                    callBack++;
                }
            }

            int seconds = call.getDuration() == null ? 0 : Math.max(0, call.getDuration());
            if (seconds > 0 || "connected".equals(status)) {
                // talk time > 0 = the client answered, whatever the status text says
                answered++;
                talkSecs += seconds;
            } else if (status.equals("no_answer") || status.equals("busy") || status.equals("rejected")
                    || status.equals("ended") || status.equals("completed")) {
                notAnswered++;
            } else {
                // "initiated" / "ringing" that never got a final status (browser closed, server restarted):
                // after 15 minutes it is certainly over, and nobody picked up.
                java.util.Date t = call.getStartedAt() != null ? call.getStartedAt() : call.getCreatedAt();
                if (t != null && t.getTime() < staleBefore) notAnswered++;
            }
        }

        stats.setTotalCalls(total);
        stats.setAnswered(answered);
        stats.setNotAnswered(notAnswered);
        stats.setInterested(interested);
        stats.setNotInterested(notInterested);
        stats.setCallBack(callBack);
        stats.setTalkSecs(talkSecs);
        stats.setStatusCounts(statusCounts);
        stats.setOutcomeCounts(outcomeCounts);
        return stats;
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
        List<Call> calls = (agentUsername == null || agentUsername.isBlank())
                ? callRepository.findByStartedAtBetween(start, end)
                : callsOfAgentBetween(agentUsername, start, end);
        return buildStats(calls);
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


