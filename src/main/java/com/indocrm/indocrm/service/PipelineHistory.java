package com.indocrm.indocrm.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.indocrm.indocrm.model.LeadActivity;

import java.util.*;

/**
 * A presentation-only view of the immutable lead audit records.
 * MongoDB retains the complete original audit for other workflows.
 * Do not serialize arbitrary old/new Excel cell snapshots into the pipeline UI.
 */
public final class PipelineHistory {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TRANSITIONS = Set.of(
            "status", "salesstage", "calloutcome", "assignedto", "tcnextrefollowupdate",
            "tcnextfollowupstatus", "followupstatus", "demostatus", "quotationstatus", "agreementstatus", "paymentstatus"
    );
    private static final Set<String> INTERNAL = Set.of(
            "exceldata", "excelrowkey", "updates", "activityhistory", "callhistory",
            "salesstageat", "calloutcomeat", "createdat", "updatedat", "assigneddate", "uploadbatch", "slno"
    );

    private PipelineHistory() {}

    public record Item(String id, String kind, String title, String previousValue,
                       String newValue, String description, String updatedBy, Date createdAt) {}

    private static String key(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static String text(String s) {
        if (s == null) return "";
        String v = s.strip();
        if (v.equalsIgnoreCase("null") || v.equalsIgnoreCase("undefined") || v.equalsIgnoreCase("n/a") || v.equals("--")) return "";
        // Suppress serialized object/array snapshots including malformed or truncated JSON.
        if (v.startsWith("{") || v.startsWith("[") || v.matches("(?s).*[\"'][^\r\n]{1,80}[\"']\\s*:\\s*[\"'].*[\"']\\s*:\\s*.*")) return "";
        return v.length() > 2000 ? v.substring(0, 1999) + "…" : v;
    }

    private static String shortValue(String s) {
        String v = text(s);
        return v.length() > 160 ? v.substring(0, 159) + "…" : v;
    }

    private static String label(String field) {
        return switch (key(field)) {
            case "status", "salesstage" -> "Sales stage updated";
            case "calloutcome" -> "Call outcome updated";
            case "assignedto" -> "Employee assigned";
            case "tcnextrefollowupdate" -> "Follow-up date updated";
            case "tcnextfollowupstatus", "followupstatus" -> "Follow-up status updated";
            case "demostatus" -> "Demo status updated";
            case "quotationstatus" -> "Quotation status updated";
            case "agreementstatus" -> "Agreement status updated";
            case "paymentstatus" -> "Payment status updated";
            default -> "Lead updated";
        };
    }

    private static String noteLabel(String k) {
        if (k.matches("(?:mtu|directvisit)?up[0-9]+")) return "Telecaller update";
        if (Set.of("tcnextfollowupnote", "contactremarks", "remarks", "remark", "notes", "note", "legacynote").contains(k))
            return "Remark added";
        return "";
    }

    private static Map<String, String> noteFields(String value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value == null || value.isBlank()) return out;
        try {
            JsonNode n = JSON.readTree(value);
            if (n != null && n.isObject()) {
                n.fields().forEachRemaining(entry -> {
                    String k = key(entry.getKey());
                    JsonNode v = entry.getValue();
                    if (!noteLabel(k).isEmpty() && v != null && v.isTextual()) {
                        String cleaned = text(v.asText());
                        if (!cleaned.isEmpty()) out.put(k, cleaned);
                    }
                });
                return out;
            }
        } catch (Exception ignored) { /* legacy plain-text notes */ }
        String plain = text(value);
        if (!plain.isEmpty()) out.put("note", plain);
        return out;
    }

    private static Item item(LeadActivity h, String suffix, String kind, String title, String old, String now, String description) {
        String id = h.getId() == null || h.getId().isBlank() ? "activity-" + Objects.hash(h.getCreatedAt(), h.getUpdatedBy(), h.getType(), h.getField(), h.getAction()) : h.getId();
        return new Item(id + suffix, kind, title, shortValue(old), shortValue(now), text(description), shortValue(h.getUpdatedBy()), h.getCreatedAt());
    }

    private static void append(List<Item> out, LeadActivity h) {
        if (h == null) return;
        String field = key(h.getField()), type = key(h.getType()), action = key(h.getAction());
        if (INTERNAL.contains(field)) return;

        // JSON notes are Excel snapshots, not a message. Only emit new/changed human notes.
        if ("notes".equals(field)) {
            Map<String, String> before = noteFields(h.getPreviousValue()), after = noteFields(h.getNewValue());
            after.forEach((k, v) -> {
                if (!Objects.equals(before.get(k), v))
                    out.add(item(h, "-" + k, "remark", noteLabel(k), "", "", v));
            });
            if (after.isEmpty() && !before.isEmpty() && (h.getNewValue() == null || h.getNewValue().isBlank() || "null".equalsIgnoreCase(h.getNewValue().strip()))) {
                out.add(item(h, "-cleared", "remark", "Remarks cleared", "", "", ""));
            }
            return;
        }

        String remark = noteLabel(field);
        if (!remark.isEmpty() || "remark".equals(action) || "telecallerupdate".equals(type)) {
            String note = text(h.getNewValue());
            if (note.isEmpty()) note = text(h.getDescription());
            if (!note.isEmpty()) out.add(item(h, "", "remark", remark.isEmpty() ? "Remark added" : remark, "", "", note));
            return;
        }

        if ("followup".equals(type)) {
            String title = switch (action) {
                case "scheduled" -> "Follow-up scheduled";
                case "completed" -> "Follow-up completed";
                case "cancelled" -> "Follow-up cancelled";
                default -> "Follow-up updated";
            };
            out.add(item(h, "", "followup", title, h.getPreviousValue(), h.getNewValue(), h.getDescription()));
            return;
        }

        if (TRANSITIONS.contains(field)) {
            String kind = field.equals("assignedto") ? "assignment" : field.contains("followup") ? "followup" : "status";
            String title = label(h.getField());
            // Old status records may reflect a call result instead of a sales stage.
            if (field.equals("status") && !PipelineStatus.outcome(h.getNewValue()).isEmpty() && PipelineStatus.stage(h.getNewValue()).isEmpty()) title = "Call outcome updated";
            String old = shortValue(h.getPreviousValue()), now = shortValue(h.getNewValue());
            if (old.isEmpty() && now.isEmpty()) return;
            String desc = "leadfieldupdated".equals(action) || "excelfieldupdated".equals(action) ? "" : h.getDescription();
            out.add(item(h, "", kind, title, old, now, desc));
            return;
        }

        // Retain useful milestones, but leave raw profile/Excel field diffs in the full audit.
        if (type.equals("leadcreated") || action.equals("leadcreated")) {
            out.add(item(h, "", "activity", "Lead created", "", "", h.getDescription()));
        } else if (action.equals("leadimportedfromexcel") || action.equals("excelrowupdated")) {
            out.add(item(h, "", "activity", action.equals("excelrowupdated") ? "Lead data refreshed" : "Lead imported", "", "", ""));
        } else if (type.equals("phonenumbersupdated")) {
            out.add(item(h, "", "activity", "Contact numbers updated", "", "", ""));
        } else if (type.equals("call") && field.isEmpty() && !text(h.getDescription()).isEmpty()) {
            String title = shortValue(h.getAction());
            out.add(item(h, "", "activity", title.isEmpty() ? "Call activity" : title, "", "", h.getDescription()));
        }
    }

    public static List<Item> present(List<LeadActivity> audit) {
        if (audit == null || audit.isEmpty()) return List.of();
        List<Item> out = new ArrayList<>();
        for (LeadActivity activity : audit) append(out, activity);
        out.sort(Comparator.comparing(Item::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        // Remove identical display events from adjacent field/notes audit records in the same second.
        Set<String> seen = new HashSet<>();
        return out.stream().filter(i -> seen.add(i.kind() + "|" + i.title() + "|" + i.previousValue() + "|" +
                i.newValue() + "|" + i.description() + "|" + i.updatedBy() + "|" +
                (i.createdAt() == null ? i.id() : i.createdAt().getTime() / 1000))).toList();
    }
}
