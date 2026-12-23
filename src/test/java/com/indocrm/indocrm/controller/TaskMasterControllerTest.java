package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.indocrm.indocrm.repository.PaymentRepository;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TaskMasterControllerTest {
    private static final String TASKS="field_tasks_v1";
    private MongoTemplate mongo;
    private FieldTeamController field;
    private PaymentRepository payments;
    private TaskMasterController api;
    private ObjectMapper json;
    private final String today=LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
    private Authentication auth(String name,String role){return new UsernamePasswordAuthenticationToken(name,"n/a",List.of(new SimpleGrantedAuthority("ROLE_"+role)));}
    @BeforeEach void setup(){
        mongo=mock(MongoTemplate.class);field=mock(FieldTeamController.class);payments=mock(PaymentRepository.class);
        json=new ObjectMapper();
        api=new TaskMasterController(mongo,field,json,payments,mock(UserDetailsService.class));
    }
    private Document task(String status,String type,long expected){
        return new Document("_id","task-1").append("assignedBy","caller-1").append("executive","executive-1")
            .append("status",status).append("type",type).append("scheduledDate",today)
            .append("expectedPaisa",expected).append("collectedPaisa",0L).append("version",0L);
    }
    @Test void unrelatedExecutiveCannotUpdate(){
        when(mongo.findById("task-1",Document.class,TASKS)).thenReturn(task("PENDING","VISIT",0));
        ResponseStatusException error=assertThrows(ResponseStatusException.class,()->api.update(auth("executive-2","MARKETING_EXECUTIVE"),"task-1",json.createObjectNode().put("status","IN_PROGRESS").put("version",0)));
        assertEquals(403,error.getStatusCode().value());
    }
    @Test void telecallerCannotMarkExecutiveTaskCompleted(){
        when(mongo.findById("task-1",Document.class,TASKS)).thenReturn(task("PENDING","VISIT",0));
        ResponseStatusException error=assertThrows(ResponseStatusException.class,()->api.update(auth("caller-1","TELECALLER"),"task-1",json.createObjectNode().put("status","COMPLETED").put("note","Done").put("version",0)));
        assertEquals(403,error.getStatusCode().value());
    }
    @Test void partialPaymentCannotComplete(){
        when(mongo.findById("task-1",Document.class,TASKS)).thenReturn(task("IN_PROGRESS","PAYMENT_COLLECTION",100000));
        ResponseStatusException error=assertThrows(ResponseStatusException.class,()->api.update(auth("executive-1","MARKETING_EXECUTIVE"),"task-1",json.createObjectNode().put("status","COMPLETED").put("note","Partial payment").put("collectedAmount","500.00").put("version",0)));
        assertEquals(400,error.getStatusCode().value());
        verifyNoInteractions(payments);
    }
    @Test void staleStatusUpdateIsRejected(){
        when(mongo.findById("task-1",Document.class,TASKS)).thenReturn(task("IN_PROGRESS","VISIT",0).append("version",2L));
        ResponseStatusException error=assertThrows(ResponseStatusException.class,()->api.update(auth("executive-1","MARKETING_EXECUTIVE"),"task-1",json.createObjectNode().put("status","COMPLETED").put("note","Visited").put("version",0)));
        assertEquals(409,error.getStatusCode().value());
    }
    @Test void validCompletionUpdatesSharedDocument(){
        Document row=task("PENDING","VISIT",0);when(mongo.findById("task-1",Document.class,TASKS)).thenReturn(row);
        when(mongo.findAndModify(any(Query.class),any(Update.class),any(FindAndModifyOptions.class),eq(Document.class),eq(TASKS))).thenReturn(new Document(row).append("status","COMPLETED").append("version",1L));
        Document result=api.update(auth("executive-1","MARKETING_EXECUTIVE"),"task-1",json.createObjectNode().put("status","COMPLETED").put("note","Visited school").put("version",0));
        assertEquals("COMPLETED",result.getString("status"));assertEquals("task-1",result.getString("id"));
        verify(mongo).findAndModify(argThat(q->q.getQueryObject().toJson().contains("version")),any(Update.class),any(FindAndModifyOptions.class),eq(Document.class),eq(TASKS));
    }
    @Test void rejectsUnlinkedAssignment(){
        var body=json.createObjectNode().put("executive","executive-2").put("leadId","SCH-1").put("type","FOLLOW_UP").put("scheduledDate",today);
        ResponseStatusException error=assertThrows(ResponseStatusException.class,()->api.create(auth("caller-1","TELECALLER"),body));
        assertEquals(403,error.getStatusCode().value());verifyNoInteractions(field);
    }
    @Test void assignmentReusesFieldPlanAndLead(){
        Authentication a=auth("caller-1","TELECALLER");
        when(mongo.findById("executive-1",Document.class,"field_team_links_v1")).thenReturn(new Document("telecaller","caller-1"));
        when(field.taskSchool(a,"SCH-1")).thenReturn(Map.of("schoolId","lead-1","name","School","city","District","address","Address","contact","Contact","phone",""));
        when(field.assign(eq(a),eq("executive-1"),eq(today),any())).thenReturn(Map.of("saved",true,"unresolved",0));
        Document result=api.create(a,json.createObjectNode().put("executive","executive-1").put("leadId","SCH-1").put("type","FOLLOW_UP").put("scheduledDate",today));
        assertEquals("PENDING",result.getString("status"));assertEquals("SCH-1",result.getString("leadId"));
        verify(field).assign(eq(a),eq("executive-1"),eq(today),argThat(body->"SCH-1".equals(body.path("leadIds").get(0).asText())));
        verify(mongo).insert(any(Document.class),eq(TASKS));
    }
    @Test void callerFilterCannotOverrideIdentity(){
        when(mongo.find(any(Query.class),eq(Document.class),eq(TASKS))).thenReturn(List.of());
        api.list(auth("caller-1","TELECALLER"),"caller-2","","","","","","",0);
        verify(mongo).find(argThat(q->{String s=q.getQueryObject().toJson();return s.contains("caller-1")&&s.contains("caller-2");}),eq(Document.class),eq(TASKS));
    }
}
