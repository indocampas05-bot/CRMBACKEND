package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.indocrm.indocrm.model.User;
import com.indocrm.indocrm.repository.*;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FieldTeamReassignmentTest {
    private static final String LINKS="field_team_links_v1";
    private MongoTemplate mongo;
    private UserDetailsService identities;
    private FieldTeamController api;
    private final Date initial=new Date(1700000000000L);
    private Authentication admin(){return new UsernamePasswordAuthenticationToken("admin","n/a",List.of(new SimpleGrantedAuthority("ROLE_SUPER_ADMIN")));}
    private Authentication caller(){return new UsernamePasswordAuthenticationToken("tc1","n/a",List.of(new SimpleGrantedAuthority("ROLE_TELECALLER")));}
    @BeforeEach void prepare(){
        mongo=mock(MongoTemplate.class);
        identities=mock(UserDetailsService.class);
        api=new FieldTeamController(mongo,new ObjectMapper(),mock(UserRepository.class),mock(EmployeeRepository.class),mock(TelecallerRepository.class),mock(LeadRepository.class),identities);
        account("tc1","TELECALLER");account("tc2","TELECALLER");account("me1","MARKETING_EXECUTIVE");account("me2","MARKETING_EXECUTIVE");
    }
    private void account(String username,String role){User u=new User();u.setUsername(username);u.setRole(role);u.setEnabled(true);when(identities.loadUserByUsername(username)).thenReturn(u);}
    private Document link(String exec,String tc){return new Document("_id",exec).append("telecaller",tc).append("linkedAt",initial).append("updatedAt",initial);}
    private Map<String,String> request(String tc,String previousCaller,String previousExec){return Map.of("telecaller",tc,"reason","Team rotation","expectedTelecaller",previousCaller,"expectedExecutive",previousExec);}
    @Test void ordinaryAssignStillRejectsConflictingPair(){
        when(mongo.findById("me1",Document.class,LINKS)).thenReturn(link("me1","tc1"));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->api.link(admin(),"me1",Map.of("telecaller","tc2"))).getStatusCode().value());
        verify(mongo,never()).save(any(Document.class),eq(LINKS));
    }
    @Test void executiveCanMoveToDifferentTelecaller(){
        when(mongo.findById("me1",Document.class,LINKS)).thenReturn(link("me1","tc1"));
        assertEquals(true,api.reassign(admin(),"me1",request("tc2","tc1","")).get("saved"));
        var cap=ArgumentCaptor.forClass(Document.class);
        verify(mongo).save(cap.capture(),eq(LINKS));
        Document saved=cap.getValue();
        assertEquals("tc2",saved.getString("telecaller"));
        assertEquals(initial,saved.getDate("linkedAt"));
        Document h=saved.getList("assignmentHistory",Document.class).get(0);
        assertEquals("tc1",h.getString("fromTelecaller"));assertEquals("tc2",h.getString("toTelecaller"));assertEquals("admin",h.getString("changedBy"));
    }
    @Test void telecallerCanReplaceTheirExecutiveWithoutDeletingOldLink(){
        Document prior=link("me1","tc1");
        when(mongo.findOne(any(Query.class),eq(Document.class),eq(LINKS))).thenReturn(prior);
        assertEquals("me1",api.reassign(admin(),"me2",request("tc1","","me1")).get("releasedExecutive"));
        var cap=ArgumentCaptor.forClass(Document.class);
        verify(mongo,times(2)).save(cap.capture(),eq(LINKS));
        List<Document> rows=cap.getAllValues();
        assertEquals("me1",rows.get(0).getString("_id"));assertEquals("",rows.get(0).getString("telecaller"));
        assertEquals(initial,rows.get(0).getDate("linkedAt"));
        assertEquals("me2",rows.get(1).getString("_id"));assertEquals("tc1",rows.get(1).getString("telecaller"));
        verify(mongo,never()).remove(any(Query.class),eq(LINKS));
    }
    @Test void replacingTwoLinkedPairsReleasesDisplacedEmployees(){
        when(mongo.findById("me2",Document.class,LINKS)).thenReturn(link("me2","tc2"));
        when(mongo.findOne(any(Query.class),eq(Document.class),eq(LINKS))).thenReturn(link("me1","tc1"));
        Map<String,Object> result=api.reassign(admin(),"me2",request("tc1","tc2","me1"));
        assertEquals("tc2",result.get("previousTelecaller"));assertEquals("me1",result.get("releasedExecutive"));
        var cap=ArgumentCaptor.forClass(Document.class);
        verify(mongo,times(2)).save(cap.capture(),eq(LINKS));
        assertEquals("",cap.getAllValues().get(0).getString("telecaller"));
        assertEquals("tc1",cap.getAllValues().get(1).getString("telecaller"));
    }
    @Test void staleReviewCannotOverwriteChangedPair(){
        when(mongo.findById("me1",Document.class,LINKS)).thenReturn(link("me1","tc2"));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->api.reassign(admin(),"me1",request("tc1","tc1",""))).getStatusCode().value());
        verify(mongo,never()).save(any(Document.class),eq(LINKS));
    }
    @Test void telecallerCannotReassignTeam(){
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.reassign(caller(),"me2",request("tc1","","me1"))).getStatusCode().value());
        verifyNoInteractions(mongo);
    }
    @Test void failedSecondWriteRestoresPreviousExecutive(){
        Document prior=link("me1","tc1");
        when(mongo.findOne(any(Query.class),eq(Document.class),eq(LINKS))).thenReturn(prior);
        when(mongo.save(any(Document.class),eq(LINKS))).thenAnswer(invocation->{
            Document row=invocation.getArgument(0);
            if("me2".equals(row.getString("_id")))throw new IllegalStateException("simulated DB write failure");
            return row;
        });
        assertEquals(503,assertThrows(ResponseStatusException.class,()->api.reassign(admin(),"me2",request("tc1","","me1"))).getStatusCode().value());
        var cap=ArgumentCaptor.forClass(Document.class);
        verify(mongo,times(3)).save(cap.capture(),eq(LINKS));
        assertEquals("tc1",cap.getAllValues().get(2).getString("telecaller"));
    }
}
