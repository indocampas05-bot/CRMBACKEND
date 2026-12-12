package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Telecaller;
import com.indocrm.indocrm.repository.TelecallerRepository;
import com.indocrm.indocrm.repository.CallRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalSimMultiAgentTest {
    private LocalSimCallService calls;
    private CallRecordingService recordings;
    private TelecallerRepository accounts;
    private static final String A = "incoming-11111111-1111-4111-8111-111111111111";
    private static final String B = "incoming-22222222-2222-4222-8222-222222222222";

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        accounts = mock(TelecallerRepository.class);
        Telecaller first = mock(Telecaller.class), second = mock(Telecaller.class);
        when(first.getUsername()).thenReturn("AgentOne");
        when(second.getUsername()).thenReturn("agenttwo");
        when(first.isEnabled()).thenReturn(true);
        when(second.isEnabled()).thenReturn(true);
        when(accounts.findAllByUsernameIgnoreCase("AGENTONE")).thenReturn(List.of(first));
        when(accounts.findAllByUsernameIgnoreCase("AgentOne")).thenReturn(List.of(first));
        when(accounts.findAllByUsernameIgnoreCase("agenttwo")).thenReturn(List.of(second));
        recordings = mock(CallRecordingService.class);
        calls = new LocalSimCallService(mock(ObjectProvider.class), mock(CallRepository.class),
            mock(IncomingDispositionService.class), recordings, new CompanionAgentIdentity(accounts));
    }

    private void incoming(String id, String username, String device) {
        calls.registerIncoming(Map.of("requestId", id, "agentUsername", username,
            "deviceId", device, "phoneNumber", "9000000000"));
    }

    @Test void twoAgentsReceiveOnlyOwnIncomingAndRecordingSession() {
        calls.claimNextPendingCommand("pc-one", "AGENTONE", true);
        calls.claimNextPendingCommand("pc-two", "agenttwo", true);
        incoming(A, "AGENTONE", "pc-one");
        incoming(B, "agenttwo", "pc-two");
        assertEquals(A, calls.activeIncoming("AgentOne").get("requestId"));
        assertEquals(B, calls.activeIncoming("agenttwo").get("requestId"));
        assertTrue(calls.activeIncoming("unrelated").isEmpty());
        calls.updateStatus(A, "CONNECTED", "");
        calls.updateStatus(B, "CONNECTED", "");
        assertEquals("AgentOne", calls.activeRecordingCall("AgentOne").get("agentUsername"));
        assertEquals("agenttwo", calls.activeRecordingCall("agenttwo").get("agentUsername"));
        verify(recordings).connected(A);
        verify(recordings).connected(B);
        assertTrue(calls.activeRecordingCall("AGENTONE").isEmpty());
    }

    @Test void twoLivePcsCannotOverwriteOneAccount() {
        calls.claimNextPendingCommand("pc-one", "AgentOne", true);
        assertThrows(IllegalArgumentException.class, () -> calls.claimNextPendingCommand("pc-two", "AgentOne", true));
        assertEquals("pc-one", calls.companionStatus("AgentOne").get("deviceId"));
    }

    @Test void copiedDeviceCannotClaimTwoLiveAccounts() {
        calls.claimNextPendingCommand("pc-one", "AgentOne", true);
        assertThrows(IllegalArgumentException.class, () -> calls.claimNextPendingCommand("pc-one", "agenttwo", true));
        assertEquals("OFFLINE", calls.companionStatus("agenttwo").get("state"));
    }

    @Test void incomingFromWrongDeviceAndUnknownAccountRejected() {
        calls.claimNextPendingCommand("pc-one", "AgentOne", true);
        assertThrows(IllegalArgumentException.class, () -> incoming(A, "AgentOne", "other-pc"));
        assertThrows(IllegalArgumentException.class, () -> calls.claimNextPendingCommand("other-pc", "unknown", true));
    }

    @Test void duplicateIncomingPreservesSameCall() {
        calls.claimNextPendingCommand("pc-one", "AgentOne", true);
        incoming(A, "AgentOne", "pc-one");
        incoming(A, "AgentOne", "pc-one");
        verify(recordings, times(1)).register(anyMap());
    }

    @Test void outgoingCallsAlsoUseCanonicalOwners() {
        calls.claimNextPendingCommand("pc-one", "AGENTONE", true);
        calls.claimNextPendingCommand("pc-two", "agenttwo", true);
        var first = calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne","leadMobile","9000000000"));
        var second = calls.createCommand(Map.of("action","DIAL","agentUsername","agenttwo","leadMobile","9000000001"));
        assertEquals(first.get("requestId"),calls.claimNextPendingCommand("pc-one","AGENTONE",true).get("requestId"));
        assertEquals(second.get("requestId"),calls.claimNextPendingCommand("pc-two","agenttwo",true).get("requestId"));
    }
}
