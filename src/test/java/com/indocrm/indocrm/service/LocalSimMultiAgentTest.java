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
    @Test void recoverOwnPendingCallAndCancelWithoutDialing() {
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        var call = calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne","leadMobile","9000000000","leadId","LD-1"));
        String id = (String)call.get("requestId");
        assertEquals(id,calls.activeOutgoing("AgentOne").get("requestId"));
        assertTrue(calls.activeOutgoing("agenttwo").isEmpty());
        assertThrows(IllegalStateException.class, () -> calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne","leadMobile","9000000001")));
        // A retry for the same number on another school is not the same call.
        assertThrows(IllegalStateException.class, () -> calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne","leadMobile","9000000000","leadId","LD-2")));
        assertEquals("CANCELLED",calls.createCommand(Map.of("action","HANGUP","parentRequestId",id),"AgentOne",false).get("status"));
        assertTrue(calls.activeOutgoing("AgentOne").isEmpty());
    }

    @Test void hangupAcknowledgementDoesNotPretendPhoneEndedButExactLogCanFinalize() {
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        var call = calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne","leadMobile","9000000000","leadId","LD-1"));
        String id = (String)call.get("requestId");
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        calls.updateStatus(id,"CONNECTED","");
        var hangup = calls.createCommand(Map.of("action","HANGUP","parentRequestId",id),"AgentOne",false);
        calls.updateStatus((String)hangup.get("followUpRequestId"),"COMPLETED","");
        assertEquals(id,calls.activeOutgoing("AgentOne").get("requestId"));
        var second = calls.createCommand(Map.of("action","HANGUP","parentRequestId",id),"AgentOne",false);
        calls.updateStatus((String)second.get("followUpRequestId"),"COMPLETED","Phone log",12,true);
        assertTrue(calls.activeOutgoing("AgentOne").isEmpty());
        assertEquals(12,calls.getCommand(id).get("duration"));
    }


    @SuppressWarnings("unchecked")
    @Test void powerLossReconnectFreezesTimerUntilOwnerConfirmsPhoneIdle() throws Exception {
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        calls.claimNextPendingCommand("pc-two","agenttwo",true);
        String id = (String) calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne",
            "leadMobile","9000000000","leadId","LD-1")).get("requestId");
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        calls.updateStatus(id,"CONNECTED","");
        long now = System.currentTimeMillis();
        var commandsField = LocalSimCallService.class.getDeclaredField("commands");
        commandsField.setAccessible(true);
        var command = ((Map<String,Map<String,Object>>)commandsField.get(calls)).get(id);
        command.put("connectedAtMs",now-120000);
        command.put("talkSegmentStartedAtMs",now-120000);
        command.put("updatedAtMs",now-120000);
        var companionsField = LocalSimCallService.class.getDeclaredField("companions");
        companionsField.setAccessible(true);
        Object pc = ((Map<?,?>)companionsField.get(calls)).get("AgentOne");
        for (String field : List.of("lastSeenMs","lastBtTrueMs")) {
            var f = pc.getClass().getDeclaredField(field);
            f.setAccessible(true); f.setLong(pc,now-60000);
        }
        calls.claimNextPendingCommand("pc-one","AgentOne",true);
        var old = calls.activeOutgoing("AgentOne");
        assertEquals(true,old.get("recoveryRequired"));
        assertEquals(60,old.get("duration"));
        assertTrue(calls.recoverEndedCall("agenttwo",id).isEmpty());
        assertThrows(IllegalStateException.class,() -> calls.createCommand(Map.of("action","DIAL",
            "agentUsername","AgentOne","leadMobile","9000000001")));
        var ended = calls.recoverEndedCall("AgentOne",id);
        assertEquals("INTERRUPTED",ended.get("status"));
        assertEquals(true,ended.get("durationUncertain"));
        assertEquals(60,ended.get("duration"));
        assertTrue(calls.activeOutgoing("AgentOne").isEmpty());
        assertNotEquals(id,calls.createCommand(Map.of("action","DIAL","agentUsername","AgentOne",
            "leadMobile","9000000001")).get("requestId"));
        calls.updateStatus(id,"COMPLETED","stale timer",999,false);
        assertEquals(60,calls.getCommand(id).get("duration"));
        calls.updateStatus(id,"COMPLETED","phone log",85,true);
        assertEquals(85,calls.getCommand(id).get("duration"));
        assertEquals("COMPLETED",calls.getCommand(id).get("status"));
    }
}
