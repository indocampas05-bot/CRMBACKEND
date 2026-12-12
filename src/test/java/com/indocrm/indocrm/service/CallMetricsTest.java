package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Call;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CallMetricsTest {
    private Call call(String status, int seconds, String outcome) {
        Call c = new Call(); c.setCallStatus(status); c.setDuration(seconds); c.setOutcome(outcome); return c;
    }
    @Test void completedWithoutTalkTimeIsNotAnswered() {
        Call c = call("completed",0,"Not Answered");
        assertTrue(CallMetrics.real(c)); assertFalse(CallMetrics.answered(c)); assertTrue(CallMetrics.missed(c));
    }
    @Test void actualPhoneDurationWinsOverIncorrectStatus() {
        Call c = call("no_answer",74,"Not Answered");
        assertTrue(CallMetrics.answered(c)); assertFalse(CallMetrics.missed(c));
    }
    @Test void connectedAndHeldCallsAreAnsweredEvenBeforeFirstSecond() {
        assertTrue(CallMetrics.answered(call("CONNECTED",0,null)));
        assertTrue(CallMetrics.answered(call("on_hold",0,null)));
    }
    @Test void failedRequestsAndOutcomeOnlyRowsAreNotCalls() {
        assertFalse(CallMetrics.real(call("failed",0,null)));
        assertFalse(CallMetrics.real(call("cancelled",0,null)));
        assertFalse(CallMetrics.real(call("outcome_only",0,"Interested")));
    }
    @Test void incomingMissedCallsAndPendingCallsAreDistinct() {
        Call missed = call("no_answer",0,"Missed"); missed.setDirection("incoming");
        assertTrue(CallMetrics.missed(missed));
        assertFalse(CallMetrics.missed(call("ringing",0,null)));
        assertFalse(CallMetrics.answered(call("ringing",0,null)));
        assertFalse(CallMetrics.real(call("initiated",0,null)));
        assertFalse(CallMetrics.real(call("pending",0,null)));
    }
}
