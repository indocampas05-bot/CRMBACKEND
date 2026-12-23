package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Lead;
import java.util.Date;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PipelineStatusTest {
    @Test void missedCallDoesNotEraseSalesStage() {
        Lead lead = new Lead();
        PipelineStatus.apply(lead, "Interested", new Date(1000));
        PipelineStatus.apply(lead, "Demo", new Date(2000));
        PipelineStatus.apply(lead, "No Answer", new Date(3000));
        assertEquals("Demo", lead.getSalesStage());
        assertEquals("Not Answering", lead.getCallOutcome());
        assertEquals(new Date(2000), lead.getSalesStageAt());
    }
    @Test void legacySalesStageSurvivesNextCall() {
        Lead lead = new Lead();
        lead.setStatus("Converted");
        PipelineStatus.apply(lead,"No Answer",new Date());
        assertEquals("Client", lead.getSalesStage());
        assertEquals("Not Answering", lead.getCallOutcome());
    }
    @Test void salesAndOutcomeLabelsStaySeparate() {
        Lead lead = new Lead();
        PipelineStatus.apply(lead,"Answering",new Date());
        PipelineStatus.apply(lead,"Quotation",new Date());
        assertEquals("Answering",lead.getCallOutcome());
        assertEquals("Quotation",lead.getSalesStage());
        assertEquals("Not Interested",PipelineStatus.stage("Not Interested"));
        assertEquals("Not Answering",PipelineStatus.outcome("no_answer"));
    }
}
