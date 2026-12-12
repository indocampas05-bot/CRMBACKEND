package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.*;
import com.indocrm.indocrm.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.gridfs.GridFsTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.access.AccessDeniedException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommunicationServiceTest {
    CommunicationService service;
    UserRepository users;
    TelecallerRepository callers;
    EmployeeRepository employees;
    CommunicationMessageRepository messages;
    MongoTemplate mongo;

    @BeforeEach void setup() {
        users = mock(UserRepository.class);
        callers = mock(TelecallerRepository.class);
        employees = mock(EmployeeRepository.class);
        messages = mock(CommunicationMessageRepository.class);
        mongo = mock(MongoTemplate.class);
        User superAdmin = user("owner", "SUPER_ADMIN", true);
        User admin = user("admin1", "Admin", true);
        Telecaller caller = caller("agent1", "Senior Telecaller", true);
        Telecaller disabled = caller("disabled", "Telecaller", false);
        Employee mirror = mock(Employee.class);
        when(mirror.getUsername()).thenReturn("agent1");
        when(mirror.getRole()).thenReturn("Admin");
        when(mirror.isEnabled()).thenReturn(true);
        Employee adminEmployee = mock(Employee.class);
        when(adminEmployee.getUsername()).thenReturn("admin2");
        when(adminEmployee.getRole()).thenReturn("Admin");
        when(adminEmployee.isEnabled()).thenReturn(true);
        when(users.findAll()).thenReturn(List.of(superAdmin, admin));
        when(callers.findAll()).thenReturn(List.of(caller, disabled));
        when(employees.findAll()).thenReturn(List.of(mirror, adminEmployee));
        when(users.findByUsername("owner")).thenReturn(Optional.of(superAdmin));
        when(users.findByUsername("admin1")).thenReturn(Optional.of(admin));
        when(callers.findByUsername("agent1")).thenReturn(Optional.of(caller));
        when(messages.save(any(CommunicationMessage.class))).thenAnswer(inv -> inv.getArgument(0));
        service = new CommunicationService(messages, callers, users, employees, mock(GridFsTemplate.class), mongo);
    }

    private User user(String name, String role, boolean enabled) {
        User u = mock(User.class);
        when(u.getUsername()).thenReturn(name);
        when(u.getFullName()).thenReturn(name);
        when(u.getRole()).thenReturn(role);
        when(u.isEnabled()).thenReturn(enabled);
        return u;
    }

    private Telecaller caller(String name, String role, boolean enabled) {
        Telecaller t = mock(Telecaller.class);
        when(t.getUsername()).thenReturn(name);
        when(t.getFullName()).thenReturn(name);
        when(t.getRole()).thenReturn(role);
        when(t.isEnabled()).thenReturn(enabled);
        return t;
    }

    private void login(String username, String role) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(username, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @AfterEach void logout() { SecurityContextHolder.clearContext(); }

    private Map<String, Object> categories() {
        Map<String,Object> result = new HashMap<>();
        for (var row : service.getParticipants()) {
            assertNull(result.put((String)row.get("id"),row.get("chatCategory")), "duplicate contact");
        }
        return result;
    }

    @Test void superAdminSeesAdminsAndTelecallers() {
        login("owner", "SUPER_ADMIN");
        assertEquals(Map.of("GROUP-ALL","GROUP","admin1","SUPER_ADMIN","admin2","SUPER_ADMIN","agent1","TELECALLER"), categories());
    }

    @Test void adminSeesSuperAdminAndTelecallers() {
        login("admin1", "ADMIN");
        assertEquals(Map.of("GROUP-ALL","GROUP","owner","SUPER_ADMIN","admin2","SUPER_ADMIN","agent1","TELECALLER"), categories());
    }

    @Test void telecallerSeesBothAdminRolesButNotSelf() {
        login("agent1", "TELECALLER");
        assertEquals(Map.of("GROUP-ALL","GROUP","owner","SUPER_ADMIN","admin1","SUPER_ADMIN","admin2","SUPER_ADMIN"), categories());
    }

    @Test void administratorsCanSendDirectMessagesBothWays() {
        login("owner", "SUPER_ADMIN");
        var first = service.send("DIRECT","admin1","Hello","CHAT",null,null,null,null,null);
        assertEquals("owner", first.getSenderUsername());
        assertEquals("admin1", first.getRecipientUsername());
        login("admin1", "ADMIN");
        var reply = service.send("DIRECT","owner","Reply","CHAT",null,null,null,null,null);
        assertEquals("owner", reply.getRecipientUsername());
        assertEquals("admin1", reply.getSenderUsername());
        verify(messages,times(2)).save(any(CommunicationMessage.class));
    }

    @Test void groupAnnouncementsRetainAdministratorPermission() {
        login("admin1","ADMIN");
        assertEquals("ANNOUNCEMENT",service.announcement("Team update").getType());
        login("agent1","TELECALLER");
        assertThrows(AccessDeniedException.class, () -> service.announcement("Not allowed"));
    }

    @Test void monitorDoesNotMarkOtherUsersDirectMessageRead() {
        login("owner","SUPER_ADMIN");
        CommunicationMessage m = new CommunicationMessage();
        m.setRecipientType("DIRECT"); m.setSenderUsername("agent1"); m.setRecipientUsername("admin1");
        when(messages.findById("m1")).thenReturn(Optional.of(m));
        service.markRead("m1");
        verifyNoInteractions(mongo);
    }
}
