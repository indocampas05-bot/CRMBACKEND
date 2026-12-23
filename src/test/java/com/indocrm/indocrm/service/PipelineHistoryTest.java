package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.LeadActivity;
import org.junit.jupiter.api.Test;
import java.util.Date;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PipelineHistoryTest {
    private LeadActivity activity(String field, String type, String action, String before, String after, String note, long at) {
        LeadActivity h = new LeadActivity();
        h.setField(field); h.setType(type); h.setAction(action); h.setPreviousValue(before);
        h.setNewValue(after); h.setDescription(note); h.setUpdatedBy("Agent");
        h.setCreatedAt(new Date(at)); return h;
    }

    @Test void showsOnlyChangedHumanNotesNotExcelSnapshots() {
        String oldValue = "{\"School\":\"Sample School\",\"Phone Number\":\"0000000000\",\"UP1\":\"Old note\"}";
        String newValue = "{\"School\":\"Sample School\",\"Phone Number\":\"1111111111\",\"UP1\":\"Old note\",\"UP2\":\"Call tomorrow\"}";
        var items = PipelineHistory.present(List.of(
                activity("notes", "CALL", "Lead field updated", oldValue, newValue, "notes changed", 2000),
                activity("excelData", "CALL", "Lead field updated", oldValue, newValue, "excelData changed", 2000)
        ));
        assertEquals(1, items.size());
        assertEquals("remark", items.get(0).kind());
        assertEquals("Call tomorrow", items.get(0).description());
        assertFalse(items.toString().contains("Phone Number"));
        assertFalse(items.toString().contains("School"));
    }

    @Test void showsDatedStatusAndFollowupWithoutOldSnapshots() {
        var result = PipelineHistory.present(List.of(
                activity("tcNextRefollowupDate", "FOLLOWUP", "Scheduled", "", "2026-12-23T18:00", "Call after school", 3000),
                activity("salesStage", "PIPELINE", "Stage changed", "Agreement", "Payment", "", 2000)
        ));
        assertEquals("Follow-up scheduled", result.get(0).title());
        assertEquals("2026-12-23T18:00", result.get(0).newValue());
        assertEquals("Agreement", result.get(1).previousValue());
        assertEquals("Payment", result.get(1).newValue());
    }

    @Test void ignoresMalformedSerializedNotes() {
        assertTrue(PipelineHistory.present(List.of(
                activity("notes", "CALL", "Lead field updated", "Old note", "{\"School\":\"broken", "", 1000)
        )).isEmpty());
    }
}
