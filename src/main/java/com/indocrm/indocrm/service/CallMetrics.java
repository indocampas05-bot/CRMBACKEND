package com.indocrm.indocrm.service;
import com.indocrm.indocrm.model.Call;
import java.util.*;
import com.indocrm.indocrm.dto.CallStatsResponse;

public final class CallMetrics {
    private CallMetrics() {}
    public static String status(Call c) {
        return c.getCallStatus() == null ? "" : c.getCallStatus().trim().toLowerCase(Locale.ROOT).replaceAll("[ -]+","_");
    }
    public static boolean answered(Call c) {
        return (c.getDuration() != null && c.getDuration() > 0) ||
            Set.of("connected", "on_hold", "answered", "interrupted_answered").contains(status(c));
    }
    public static boolean real(Call c) {
        return !"outcome_only".equals(status(c)) && (answered(c) ||
            Set.of("ringing", "connected", "on_hold", "no_answer", "not_answered", "missed", "busy", "rejected", "ended", "completed", "answered", "not_answering", "interrupted", "interrupted_answered").contains(status(c)));
    }
    /** A declared call disposition may classify a short/zero-duration real call as answered.
     * This does not change the physical duration, call status or whether an outcome-only row is a call. */
    public static boolean answeredForReporting(Call c) {
        return real(c) && (answered(c) || "Answering".equals(PipelineStatus.outcome(c.getOutcome())));
    }
    public static boolean missedForReporting(Call c) { return !answeredForReporting(c) && missed(c); }
    public static boolean missed(Call c) {
        return real(c) && !answered(c) && Set.of("no_answer","not_answered","not_answering","missed","busy","rejected","ended","completed").contains(status(c));
    }

    public static Date date(Call c) { return c.getStartedAt() != null ? c.getStartedAt() : c.getCreatedAt(); }
    private static long updated(Call c) { Date d = c.getUpdatedAt() != null ? c.getUpdatedAt() : date(c); return d == null ? 0 : d.getTime(); }
    private static boolean finalized(Call c) { return Boolean.TRUE.equals(c.getServerFinalized()); }
    private static boolean terminal(Call c) { return Set.of("ended","completed","no_answer","not_answered","not_answering","missed","busy","rejected","failed","cancelled","interrupted","interrupted_answered").contains(status(c)); }
    private static Call authoritative(Call a, Call b) {
        if (finalized(a) != finalized(b)) return finalized(a) ? a : b;
        if (real(a) != real(b)) return real(a) ? a : b;
        // Active bridge snapshots (no database ID) beat unfinalized browser estimates.
        boolean liveA=a.getId()==null && Set.of("ringing","connected","on_hold").contains(status(a));
        boolean liveB=b.getId()==null && Set.of("ringing","connected","on_hold").contains(status(b));
        if (liveA != liveB) return liveA ? a : b;
        if (terminal(a) != terminal(b)) return terminal(a) ? a : b;
        return updated(a) >= updated(b) ? a : b;
    }
    private static Call preferred(Call a, Call b) {
        Call winner=authoritative(a,b), other=winner==a?b:a;
        if (other.getOutcome()==null || other.getOutcome().isBlank() ||
            (winner.getOutcome()!=null && !winner.getOutcome().isBlank())) return winner;
        // A live snapshot or finalized duplicate can lack the user's saved disposition.
        // Merge into a reporting-only copy, never overwrite the stored call record.
        Call c=new Call(); c.setId(winner.getId());c.setRequestId(winner.getRequestId());
        c.setAgentUsername(winner.getAgentUsername());c.setAgentName(winner.getAgentName());
        c.setCallStatus(winner.getCallStatus());c.setDuration(winner.getDuration());c.setServerFinalized(winner.getServerFinalized());
        c.setStartedAt(winner.getStartedAt());c.setCreatedAt(winner.getCreatedAt());c.setUpdatedAt(winner.getUpdatedAt());
        c.setLeadId(winner.getLeadId());c.setLeadName(winner.getLeadName());c.setLeadMobile(winner.getLeadMobile());c.setDirection(winner.getDirection());
        c.setOutcome(other.getOutcome());return c;
    }
    /** A bridge request identifies one physical call. Legacy calls without a request ID
     * remain separate; never deduplicate on phone number or lead ID. Read-only copies. */
    public static List<Call> unique(Collection<Call> source) {
        Map<List<String>,Call> byRequest = new LinkedHashMap<>();
        List<Call> result = new ArrayList<>();
        for (Call c : source) {
            if (c == null || "outcome_only".equals(status(c))) continue;
            if (c.getRequestId() == null || c.getRequestId().isBlank()) { result.add(c); continue; }
            byRequest.merge(List.of(Objects.toString(c.getAgentUsername(),""),c.getRequestId()), c, CallMetrics::preferred);
        }
        result.addAll(byRequest.values());
        return result.stream().filter(CallMetrics::real).toList();
    }
    public static CallStatsResponse summarize(Collection<Call> source) {
        CallStatsResponse out = new CallStatsResponse();
        Map<String,Integer> statuses = new HashMap<>(), outcomes = new HashMap<>();
        int total=0, answered=0, missed=0, interested=0, notInterested=0, callback=0;
        long talk=0;
        for (Call c : unique(source)) {
            total++;
            statuses.merge(status(c),1,Integer::sum);
            String outcome=c.getOutcome()==null?"":c.getOutcome().trim();
            if (!outcome.isEmpty()) outcomes.merge(outcome,1,Integer::sum);
            if ("Interested".equalsIgnoreCase(outcome)) interested++;
            if ("Not Interested".equals(PipelineStatus.stage(outcome))) notInterested++;
            if (Set.of("call back","callback","follow up").contains(PipelineStatus.key(outcome))) callback++;
            if (answeredForReporting(c)) answered++;
            else if (missedForReporting(c)) missed++;
            if (answered(c) && c.getDuration()!=null) talk+=Math.max(0,c.getDuration());
        }
        out.setTotalCalls(total); out.setAnswered(answered); out.setNotAnswered(missed);
        out.setInterested(interested); out.setNotInterested(notInterested); out.setCallBack(callback);
        out.setTalkSecs(talk); out.setStatusCounts(statuses); out.setOutcomeCounts(outcomes);
        return out;
    }
}
