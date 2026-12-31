package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Lead;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/** Canonical axes. Legacy status is kept for backwards-compatible pages. */
public final class PipelineStatus {
    private PipelineStatus() {}
    public static final Set<String> OUTCOMES = Set.of("Not Answering", "Answering");
    public static final Set<String> STAGES = Set.of("Not Interested", "Interested", "Demo", "Quotation", "Agreement", "Payment", "Client");
    public static String key(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replaceAll("[_-]+", " ").replaceAll(" +", " ");
    }
    public static String stage(String value) {
        return switch (key(value)) {
            case "not interested", "rejected lead", "no need" -> "Not Interested";
            case "interested" -> "Interested";
            case "demo", "demo scheduled", "demo scheduling" -> "Demo";
            case "quotation", "quotation sent" -> "Quotation";
            case "agreement", "agreement sent" -> "Agreement";
            case "payment", "payment pending" -> "Payment";
            case "client", "converted", "existing customer" -> "Client";
            default -> "";
        };
    }
    public static String outcome(String value) {
        return switch (key(value)) {
            case "no answer", "not answer", "not answered", "not answering", "no incoming", "not reachable / out of order", "not existing", "missed", "busy", "rejected", "wrong number" -> "Not Answering";
            case "answering", "answered", "connected", "interested", "not interested", "call back", "callback", "follow up", "general enquiry", "existing customer", "personal / other", "client", "converted", "convey to management", "already software using", "no need", "answering but not responded" -> "Answering";
            default -> "";
        };
    }
    /** Answering is the reachability axis. Once a lead has a sales stage, present it in
     * that stage instead of repeating it in the unclassified Answering lead list. */
    public static boolean showInColumn(String column, String callOutcome, String salesStage) {
        if ("All Leads".equals(column)) return true;
        if ("Answering".equals(column)) return column.equals(callOutcome) && (salesStage == null || salesStage.isBlank());
        return column.equals(callOutcome) || column.equals(salesStage);
    }
    public static void apply(Lead lead, String status, Date at) {
        String call = outcome(status), stage = stage(status);
        // Recover the old sales state before updating old-style status fields.
        if (lead.getSalesStage() == null && !stage(lead.getStatus()).isEmpty())
            lead.setSalesStage(stage(lead.getStatus()));
        if (lead.getCallOutcome() == null && !outcome(lead.getStatus()).isEmpty())
            lead.setCallOutcome(outcome(lead.getStatus()));
        if (!call.isEmpty() && !call.equals(lead.getCallOutcome())) {
            lead.setCallOutcome(call); lead.setCallOutcomeAt(at);
        }
        if (!stage.isEmpty() && !stage.equals(lead.getSalesStage())) {
            lead.setSalesStage(stage); lead.setSalesStageAt(at);
        }
        lead.setStatus(status);
    }
}
