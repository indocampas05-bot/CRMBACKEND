package com.indocrm.indocrm.service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.data.mongodb.core.query.Criteria;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.Lead;
import com.indocrm.indocrm.model.Telecaller;

/**
 * ONE definition of every number shown on the Dashboard and Reports pages
 * (telecaller app + super admin app) and in the Call Panel stats.
 *
 * Before this class, DashboardService, ReportService and CallService each had their own
 * rules, so the same telecaller saw different numbers on different pages
 * (e.g. "not connected" was counted as connected because it contains "connected",
 * lead updates saved without a call were counted as calls, and "today" was calculated
 * in the server's time zone instead of IST).
 *
 *  Call            = any record in "calls" except callStatus "outcome_only"
 *                    (outcome_only = a lead update saved without dialling).
 *  Connected       = callStatus "connected", or "ended"/"completed" with talk time > 0.
 *  Missed/No answer= no_answer / busy / rejected / failed / missed / cancelled,
 *                    or "ended"/"completed" with 0 seconds talk time.
 *                    (ringing / initiated = still in progress -> neither.)
 *  Call time       = startedAt, else createdAt, else updatedAt.
 *  Telecaller lead = lead in one of the telecaller's assigned districts (same rule as
 *                    My Leads / Call Panel). Without districts -> lead.assignedTo == username.
 *  Follow-up       = lead with a next follow-up date (tcNextRefollowupDate), same as the
 *                    Follow-ups page.
 *  Interested      = lead status "Interested".
 *  Converted       = lead status containing converted / client / closed won.
 *  Day boundaries  = Asia/Kolkata.
 */
public final class CrmMetrics {

    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    public static final String OUTCOME_ONLY = "outcome_only";

    private static final Pattern MISSED_STATUS =
            Pattern.compile("^(no[ _-]?answer|busy|reject(ed)?|fail(ed)?|missed|cancell?ed|not[ _-]?answered)$");

    private static final String CONVERTED_REGEX = "converted|client|closed won";

    private CrmMetrics() {}

    // ───────────────────────────────────────── calls (Java side)
    public static boolean isRealCall(Call c) {
        return c != null && !OUTCOME_ONLY.equalsIgnoreCase(safe(c.getCallStatus()));
    }

    public static boolean isConnected(Call c) {
        return isRealCall(c) && isConnected(c.getCallStatus(), c.getDuration() != null && c.getDuration() > 0);
    }

    public static boolean isMissed(Call c) {
        return isRealCall(c) && isMissed(c.getCallStatus(), c.getDuration() != null && c.getDuration() > 0);
    }

    public static boolean isConnected(String callStatus, boolean hasTalkTime) {
        String s = safe(callStatus).toLowerCase(Locale.ROOT);
        if (s.equals("connected")) return true;
        return (s.equals("ended") || s.equals("completed")) && hasTalkTime;
    }

    public static boolean isMissed(String callStatus, boolean hasTalkTime) {
        String s = safe(callStatus).toLowerCase(Locale.ROOT);
        if (MISSED_STATUS.matcher(s).matches()) return true;
        return (s.equals("ended") || s.equals("completed")) && !hasTalkTime;
    }

    public static Date callTime(Call c) {
        if (c == null) return null;
        if (c.getStartedAt() != null) return c.getStartedAt();
        if (c.getCreatedAt() != null) return c.getCreatedAt();
        return c.getUpdatedAt();
    }

    /** Label used in the "Call Outcomes" chart: the saved outcome, else what happened to the call. */
    public static String outcomeLabel(Call c) {
        String outcome = safe(c.getOutcome());
        if (!outcome.isEmpty()) return outcome;
        if (isConnected(c)) return "Connected (no outcome saved)";
        if (isMissed(c)) return "No Answer";
        String s = safe(c.getCallStatus());
        return s.isEmpty() ? "Unknown" : s;
    }

    // ───────────────────────────────────────── calls (MongoDB side, same rules)
    public static Criteria realCallCriteria() {
        return Criteria.where("callStatus").not().regex("^" + OUTCOME_ONLY + "$", "i");
    }

    public static Criteria connectedCriteria() {
        return new Criteria().orOperator(
                Criteria.where("callStatus").regex("^connected$", "i"),
                new Criteria().andOperator(
                        Criteria.where("callStatus").regex("^(ended|completed)$", "i"),
                        Criteria.where("duration").gt(0)));
    }

    public static Criteria missedCriteria() {
        return new Criteria().orOperator(
                Criteria.where("callStatus").regex(MISSED_STATUS.pattern(), "i"),
                new Criteria().andOperator(
                        Criteria.where("callStatus").regex("^(ended|completed)$", "i"),
                        Criteria.where("duration").not().gt(0)));
    }

    /** Case-insensitive exact username match (agentUsername / createdBy / assignedTo). */
    public static Criteria userCriteria(String field, String username) {
        return Criteria.where(field).regex("^" + Pattern.quote(username == null ? "" : username.trim()) + "$", "i");
    }

    // ───────────────────────────────────────── leads
    public static boolean isInterested(String status) {
        return "interested".equalsIgnoreCase(safe(status));
    }

    public static boolean isConverted(String status) {
        String s = safe(status).toLowerCase(Locale.ROOT);
        return s.contains("converted") || s.contains("client") || s.contains("closed won");
    }

    public static String convertedRegex() {
        return CONVERTED_REGEX;
    }

    public static boolean hasFollowUp(Lead l) {
        return l != null && !safe(l.getTcNextRefollowupDate()).isEmpty();
    }

    public static Criteria followUpCriteria() {
        return Criteria.where("tcNextRefollowupDate").regex("\\S");
    }

    /** The follow-up date is stored as text: yyyy-MM-dd[THH:mm], dd-MM-yyyy or dd/MM/yyyy. */
    public static Criteria followUpOnDayCriteria(LocalDate day) {
        String iso = day.toString();
        String dmy = String.format("%02d-%02d-%04d", day.getDayOfMonth(), day.getMonthValue(), day.getYear());
        String dmySlash = String.format("%02d/%02d/%04d", day.getDayOfMonth(), day.getMonthValue(), day.getYear());
        return Criteria.where("tcNextRefollowupDate").regex(
                "^\\s*(" + Pattern.quote(iso) + "|" + Pattern.quote(dmy) + "|" + Pattern.quote(dmySlash) + ")");
    }

    public static boolean followUpOn(Lead l, LocalDate day) {
        String v = safe(l == null ? null : l.getTcNextRefollowupDate());
        if (v.isEmpty()) return false;
        String iso = day.toString();
        String dmy = String.format("%02d-%02d-%04d", day.getDayOfMonth(), day.getMonthValue(), day.getYear());
        String dmySlash = String.format("%02d/%02d/%04d", day.getDayOfMonth(), day.getMonthValue(), day.getYear());
        return v.startsWith(iso) || v.startsWith(dmy) || v.startsWith(dmySlash);
    }

    /** Leads that belong to a telecaller: his districts (case-insensitive), else assignedTo. */
    public static Criteria telecallerLeadCriteria(Telecaller tc, String username) {
        List<Object> matchers = new ArrayList<>();
        if (tc != null && tc.getDistricts() != null) {
            for (String d : tc.getDistricts()) {
                if (d != null && !d.trim().isEmpty()) {
                    matchers.add(Pattern.compile("^" + Pattern.quote(d.trim()) + "$", Pattern.CASE_INSENSITIVE));
                }
            }
        }
        if (!matchers.isEmpty()) return Criteria.where("district").in(matchers);
        return userCriteria("assignedTo", username);
    }

    public static boolean belongsTo(Lead l, Telecaller tc, String username) {
        if (l == null) return false;
        List<String> districts = districtsOf(tc);
        if (!districts.isEmpty()) {
            String d = safe(l.getDistrict()).toLowerCase(Locale.ROOT);
            return !d.isEmpty() && districts.contains(d);
        }
        return !safe(username).isEmpty() && safe(username).equalsIgnoreCase(safe(l.getAssignedTo()));
    }

    /** Lower-cased, trimmed, distinct assigned districts. */
    public static List<String> districtsOf(Telecaller tc) {
        List<String> out = new ArrayList<>();
        if (tc == null || tc.getDistricts() == null) return out;
        for (String d : tc.getDistricts()) {
            String v = safe(d).toLowerCase(Locale.ROOT);
            if (!v.isEmpty() && !out.contains(v)) out.add(v);
        }
        return out;
    }

    public static boolean isAdminAccount(Telecaller tc) {
        return tc != null && tc.getRole() != null && tc.getRole().toUpperCase(Locale.ROOT).contains("ADMIN");
    }

    // ───────────────────────────────────────── misc
    public static LocalDate day(Date d) {
        return d == null ? null : d.toInstant().atZone(ZONE).toLocalDate();
    }

    public static Date startOf(LocalDate day) {
        return Date.from(day.atStartOfDay(ZONE).toInstant());
    }

    public static String safe(String v) {
        return v == null ? "" : v.trim();
    }
}
