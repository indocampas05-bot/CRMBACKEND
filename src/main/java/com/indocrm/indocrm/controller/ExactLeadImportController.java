package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.indocrm.indocrm.model.*;
import com.indocrm.indocrm.repository.*;
import com.indocrm.indocrm.service.ExactLeadRows;
import com.indocrm.indocrm.service.LeadService;
import com.indocrm.indocrm.service.PipelineStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
@RequestMapping("/api/super-admin/lead-import")
@PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
public class ExactLeadImportController {
    private final LeadRepository leads;
    private final DistrictRepository districts;
    private final UploadHistoryRepository history;
    private final LeadService leadService;
    private final ObjectMapper json;

    public ExactLeadImportController(LeadRepository leads, DistrictRepository districts,
            UploadHistoryRepository history, LeadService leadService, ObjectMapper json) {
        this.leads=leads; this.districts=districts; this.history=history; this.leadService=leadService; this.json=json;
    }

    public record Row(Integer rowNumber, List<String> cells) {}
    public record Payload(String district, String batchId, String fileName, List<String> columns, List<Row> rows) {}

    @PostMapping("/rows")
    public synchronized ResponseEntity<Map<String,Object>> upload(@RequestBody Payload body, Authentication auth) throws Exception {
        if (body == null || body.district()==null || body.district().isBlank() ||
            body.batchId()==null || !body.batchId().matches("[0-9a-fA-F-]{36}") ||
            body.fileName()==null || body.fileName().isBlank() || body.fileName().length()>255 ||
            body.columns()==null || body.columns().isEmpty() || body.columns().size()>1000 ||
            body.rows()==null || body.rows().isEmpty() || body.rows().size()>20000) {
            return ResponseEntity.badRequest().body(Map.of("message","Select a district and a valid Excel sheet (1–20,000 rows, up to 1,000 columns)."));
        }
        try { UUID.fromString(body.batchId()); }
        catch (IllegalArgumentException ex) { return ResponseEntity.badRequest().body(Map.of("message","Invalid upload identity.")); }
        String district=body.district().trim();
        District target=districts.findByName(district).orElse(null);
        // Legacy districts may be derived from existing leads instead of District records.
        if(target==null && leads.countByDistrict(district)==0)
            return ResponseEntity.badRequest().body(Map.of("message","District not found. Add the district first."));
        String owner=target==null?"Unassigned":target.getAssignedTo();
        if(owner==null||owner.isBlank())owner="Unassigned";

        Set<String> columns=new HashSet<>();
        for(String col:body.columns()) {
            if(col==null||col.isBlank()||col.length()>1000||!columns.add(col))
                return ResponseEntity.badRequest().body(Map.of("message","Each detected column must have its own unique heading."));
        }
        // Validate the complete payload before writing any row. Empty cells are not errors.
        Set<Integer> rowNumbers=new HashSet<>();
        for(Row row:body.rows()) {
            if(row==null||row.rowNumber()==null||row.rowNumber()<1||!rowNumbers.add(row.rowNumber())||
               row.cells()==null||row.cells().size()!=body.columns().size())
                return ResponseEntity.badRequest().body(Map.of("message","Sheet structure changed. Select the file again."));
        }

        String batchId="EXCEL-"+body.batchId().toLowerCase(Locale.ROOT);
        List<Lead> previous=leads.findByDistrictAndUploadBatch(district,batchId);
        Map<Integer,Lead> byRow=new HashMap<>();
        for(Lead lead:previous) {
            if(!Objects.equals(lead.getExcelColumns(),body.columns())||!rowNumbers.contains(lead.getExcelRowNumber()))
                return ResponseEntity.status(409).body(Map.of("message","That upload identity is already associated with a different sheet."));
            byRow.put(lead.getExcelRowNumber(),lead);
        }
        Date uploadDate=previous.isEmpty()?new Date():previous.get(0).getExcelBatchAt();
        if(uploadDate==null)uploadDate=new Date();
        int saved=0;
        for(Row row:body.rows()) {
            if(byRow.containsKey(row.rowNumber())) { saved++; continue; } // retry without overwriting call updates
            LinkedHashMap<String,String> snapshot=new LinkedHashMap<>();
            for(int col=0;col<body.columns().size();col++)
                snapshot.put(body.columns().get(col),Objects.toString(row.cells().get(col),""));
            // JSON string protects original headers containing periods or other Mongo map-key characters.
            String notes=json.writeValueAsString(snapshot);
            // Fail explicitly rather than truncate an oversized row.
            if(notes.getBytes(StandardCharsets.UTF_8).length>8_000_000)
                return ResponseEntity.badRequest().body(Map.of("message","Excel row "+row.rowNumber()+" is too large; no text was truncated.","savedRows",saved));
            Lead lead=new Lead();
            // Stable identity per upload and source row, never based on phone number.
            String identity=district+"\n"+batchId+"\n"+row.rowNumber();
            lead.setLeadId("SCH-X-"+UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)));
            lead.setDistrict(district);
            lead.setUploadBatch(batchId);
            lead.setExcelColumns(new ArrayList<>(body.columns()));
            lead.setExcelRowNumber(row.rowNumber());
            lead.setExcelBatchAt(uploadDate);
            lead.setNotes(notes);
            // Existing services also consume excelData. Keep a safe mirror; the
            // complete original row (including Mongo-unsafe headings) lives in notes.
            Map<String,Object> excelData=new LinkedHashMap<>();
            snapshot.forEach((key,value)->{
                if(!key.contains(".") && !key.startsWith("$") && key.indexOf((char)0)<0) excelData.put(key,value);
            });
            lead.setExcelData(excelData);
            String school=ExactLeadRows.school(snapshot);
            lead.setSchool(school);
            lead.setName(school.isBlank()?"Unnamed school (Excel row "+row.rowNumber()+")":school);
            lead.setSchoolAddress(ExactLeadRows.field(snapshot,"schooladdress","address","fulladdress","postaladdress"));
            lead.setArea(ExactLeadRows.field(snapshot,"areatown","area","town","city","locality"));
            lead.setSchoolCurrentLocation(ExactLeadRows.field(snapshot,"schoolcurrentlocation","location"));
            // Keep existing update fields in sync for the legacy Call Panel.
            lead.setUp1(ExactLeadRows.field(snapshot,"up1")); lead.setUp2(ExactLeadRows.field(snapshot,"up2"));
            lead.setUp3(ExactLeadRows.field(snapshot,"up3")); lead.setUp4(ExactLeadRows.field(snapshot,"up4"));
            lead.setUp5(ExactLeadRows.field(snapshot,"up5"));
            lead.setEmail(ExactLeadRows.field(snapshot,"email","emailid"));
            lead.setCategory("School"); lead.setCampaign(district); lead.setSource("Excel");
            List<String> phones=ExactLeadRows.numbers(snapshot);
            lead.setMobile(phones.isEmpty()?"":phones.get(0));
            lead.setPhoneNumber(phones.size()>1?phones.get(1):phones.isEmpty()?"":phones.get(0));
            lead.setAdditionalMobiles(phones.size()>2?new ArrayList<>(phones.subList(2,phones.size())):new ArrayList<>());
            lead.setAssignedTo(owner);
            lead.setLastContact("--"); lead.setCreatedAt(uploadDate); lead.setUpdatedAt(uploadDate);
            lead.setCallHistory(new CallHistory());
            PipelineStatus.apply(lead,"New",uploadDate);
            try { lead.setSlNo(Integer.valueOf(ExactLeadRows.field(snapshot,"sno","slno","serialnumber","srno"))); }
            catch(NumberFormatException ignored) {}
            leadService.recordActivity(lead,"EXCEL_IMPORT","Excel Import","Lead imported",null,null,null,
                "Imported source row "+row.rowNumber(),auth.getName());
            try { leads.insert(lead); saved++; }
            catch(Exception ex) {
                // Caller can retry the same preview: already-inserted rows have stable identities.
                return ResponseEntity.status(500).body(Map.of("message","Could not save Excel row "+row.rowNumber()+". Retry this same upload; existing rows will not be duplicated.","savedRows",saved));
            }
        }
        int confirmed=leads.findByDistrictAndUploadBatch(district,batchId).size();
        if(confirmed!=body.rows().size())
            return ResponseEntity.status(500).body(Map.of("message","Upload not fully confirmed. Retry the same preview.","savedRows",confirmed));
        UploadHistory h=new UploadHistory();
        h.setId(batchId); h.setDistrict(district); h.setFileName(body.fileName()); h.setUploadedBy(auth.getName());
        h.setUploadedAt(uploadDate); h.setTotalRecords(body.rows().size()); h.setImportedRecords(confirmed);
        h.setStatus("SUCCESS"); h.setErrors(new ArrayList<>());
        history.save(h);
        return ResponseEntity.ok(Map.of("batchId",batchId,"importedRecords",confirmed,"totalRecords",body.rows().size()));
    }
}
