package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.Lead;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import java.util.Date;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CrmNotificationServiceTest {
    @Test void idsAreStableAndScopedToUserAndSchedule() {
        String first = CrmNotificationService.eventId("agent-a","followup","lead-1","2026-12-30");
        assertEquals(first,CrmNotificationService.eventId("agent-a","followup","lead-1","2026-12-30"));
        assertNotEquals(first,CrmNotificationService.eventId("agent-b","followup","lead-1","2026-12-30"));
        assertNotEquals(first,CrmNotificationService.eventId("agent-a","followup","lead-1","2026-12-31"));
    }

    @Test void dueFollowupAndIncomingAreRealAndReadReceiptIsApplied() {
        MongoTemplate mongo=mock(MongoTemplate.class);
        Lead lead=new Lead();
        lead.setId("row-1"); lead.setName("Test School"); lead.setAssignedTo("agent-a");
        lead.setTcNextRefollowupDate("2020-01-01");
        Call call=new Call(); call.setRequestId("incoming-test"); call.setLeadMobile("9000000000"); call.setEndedAt(new Date());
        when(mongo.find(any(Query.class),eq(Lead.class))).thenReturn(List.of(lead));
        when(mongo.find(any(Query.class),eq(Call.class))).thenReturn(List.of(call));
        String readId=CrmNotificationService.eventId("agent-a","followup","row-1","2020-01-01");
        when(mongo.find(any(Query.class),eq(Document.class),eq("crm_notification_reads"))).thenReturn(List.of(new Document("_id",readId)));
        var rows=new CrmNotificationService(mongo).list("agent-a");
        assertEquals(2,rows.size());
        assertTrue(rows.stream().anyMatch(r->readId.equals(r.get("id"))&&Boolean.TRUE.equals(r.get("read"))));
        assertTrue(rows.stream().anyMatch(r->"Incoming call outcome pending".equals(r.get("title"))&&Boolean.FALSE.equals(r.get("read"))));
        verify(mongo).find(argThat(q->q.getQueryObject().toJson().contains("agent-a")),eq(Lead.class));
        verify(mongo).find(argThat(q->q.getQueryObject().toJson().contains("agent-a")),eq(Call.class));
        verify(mongo).find(argThat(q->q.getQueryObject().toJson().contains("agent-a")),eq(Document.class),eq("crm_notification_reads"));
    }
}
