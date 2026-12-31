package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.Lead;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
public class CrmNotificationService {
    private static final String READ_COLLECTION = "crm_notification_reads";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final MongoTemplate mongo;

    public CrmNotificationService(MongoTemplate mongo) { this.mongo = mongo; }

    // These are live reminders from actual CRM data, not fabricated notification rows.
    // Read acknowledgements are persisted per account and per event.
    private record Reminder(String id, String title, String message, Date createdAt) {}
    static String eventId(String username, String kind, String source, String occurrence) {
        // The key includes the authenticated user so no other user can acknowledge the event.
        return UUID.nameUUIDFromBytes((username + "\u0000" + kind + "\u0000" + source
                + "\u0000" + occurrence).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private List<Reminder> reminders(String username) {
        List<Reminder> rows = new ArrayList<>();
        LocalDate today = LocalDate.now(IST);
        // Follow-ups belong to the user assigned to schedule them; do not include somebody else's leads.
        Query leads = new Query(new Criteria().andOperator(Criteria.where("assignedTo").is(username),
            Criteria.where("tcNextRefollowupDate").nin(Arrays.asList(null, ""))));
        for (String f : List.of("name","school","leadId","tcNextRefollowupDate","notes")) leads.fields().include(f);
        for (Lead lead : mongo.find(leads, Lead.class)) {
            LocalDate due = PipelineService.day(lead.getTcNextRefollowupDate());
            if (due == null || due.isAfter(today) || !DashboardService.isOpenFollowup(lead)) continue;
            String id = eventId(username, "followup", lead.getId(), lead.getTcNextRefollowupDate());
            String name = lead.getSchool() != null && !lead.getSchool().isBlank() ? lead.getSchool() : Objects.toString(lead.getName(),"School");
            rows.add(new Reminder(id, due.isBefore(today) ? "Overdue follow-up" : "Follow-up today",
                name + " — " + due, Date.from(due.atStartOfDay(IST).toInstant())));
        }
        Query incoming = new Query(new Criteria().andOperator(
            Criteria.where("agentUsername").is(username), Criteria.where("requestId").regex("^incoming-"),
            Criteria.where("serverFinalized").is(true), Criteria.where("incomingDispositionSaved").ne(true)))
            .with(Sort.by(Sort.Direction.DESC,"endedAt")).limit(25);
        for (String f : List.of("requestId","endedAt","startedAt","leadMobile")) incoming.fields().include(f);
        for (Call c : mongo.find(incoming,Call.class)) {
            Date ended = c.getEndedAt() == null ? c.getStartedAt() : c.getEndedAt();
            if (ended == null) continue;
            rows.add(new Reminder(eventId(username,"incoming",c.getRequestId(),""),
                "Incoming call outcome pending", "Save the outcome for " + Objects.toString(c.getLeadMobile(),"the incoming caller"),
                ended));
        }
        rows.sort(Comparator.comparing(Reminder::createdAt).reversed().thenComparing(Reminder::id));
        return rows;
    }

    public List<Map<String,Object>> list(String username) {
        List<Reminder> reminders = reminders(username);
        if (reminders.isEmpty()) return List.of();
        List<String> ids = reminders.stream().map(Reminder::id).toList();
        Query query = new Query(new Criteria().andOperator(Criteria.where("username").is(username), Criteria.where("_id").in(ids)));
        query.fields().include("_id");
        Set<String> readIds = new HashSet<>();
        for (Document d : mongo.find(query, Document.class, READ_COLLECTION)) readIds.add(d.getString("_id"));
        return reminders.stream().map(r -> {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("id",r.id()); result.put("title",r.title()); result.put("message",r.message());
            result.put("createdAt",r.createdAt()); result.put("read",readIds.contains(r.id()));
            return result;
        }).toList();
    }

    private void acknowledge(String username, String id) {
        mongo.upsert(new Query(Criteria.where("_id").is(id).and("username").is(username)),
            new Update().setOnInsert("username", username).setOnInsert("readAt",new Date()), READ_COLLECTION);
    }
    public boolean markRead(String username, String id) {
        boolean exists = reminders(username).stream().anyMatch(r -> r.id().equals(id));
        if (exists) acknowledge(username,id);
        return exists;
    }
    public void markAllRead(String username) {
        for (Map<String,Object> row : list(username)) {
            if (!Boolean.TRUE.equals(row.get("read"))) acknowledge(username, String.valueOf(row.get("id")));
        }
    }
}
