package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.bson.Document;
import org.bson.types.Binary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Isolated Field Executive API. No changes to existing CRM controllers or collections. */
@RestController
@RequestMapping("/api/field")
public class FieldDataController {
    private static final String RECORDS="field_records_v2", ASSETS="field_assets_v2";
    private static final Set<String> KINDS=Set.of("schools","followups","calls","complimentary","history","gps","attendance-in","attendance-out","visit-in","visit-out","visit-feedback","meter","leave","targets");
    private final MongoTemplate mongo;
    private final ObjectMapper json;
    private final FieldTeamController team;
    public FieldDataController(MongoTemplate mongo,ObjectMapper json,FieldTeamController team){this.mongo=mongo;this.json=json;this.team=team;}
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> fieldError(ResponseStatusException ex){
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message",Objects.toString(ex.getReason(),"Field request failed")));
    }
    private void checkKind(String kind){if(!KINDS.contains(kind)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown field record type");}
    private String key(String owner,String kind,String id){
        if(id==null || !id.matches("[A-Za-z0-9_-]{1,160}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid record ID");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(owner.getBytes(StandardCharsets.UTF_8))+":"+kind+":"+id;
    }
    private Map<String,Object> write(String owner,String kind,String id,JsonNode data){
        checkKind(kind); if(data==null || !data.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected an object");
        String payload=data.toString(); if(payload.getBytes(StandardCharsets.UTF_8).length>4_000_000) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Record too large");
        Document record=new Document("_id",key(owner,kind,id)).append("owner",owner).append("kind",kind).append("recordId",id).append("payload",payload).append("updatedAt",new Date());
        String day=team.recordDate(data);if(!day.isBlank())record.put("recordDay",day);
        mongo.save(record,RECORDS);
        return Map.of("id",id,"saved",true);
    }
    private Map<String,Object> view(Document d){
        try {
            JsonNode data=json.readTree(d.getString("payload"));
            // Preserve the original missing-at-checkout audit flag, while exposing the current update state.
            if("visit-out".equals(d.getString("kind")) && data.isObject() && data.path("updateMissingAtCheckout").asBoolean(false)){
                Document feedback=mongo.findById(key(d.getString("owner"),"visit-feedback",d.getString("recordId")),Document.class,RECORDS);
                if(feedback!=null){
                    JsonNode update=json.readTree(feedback.getString("payload"));
                    if("SAVED".equals(update.path("updateStatus").asText()) && update.path("schoolId").asText().equals(data.path("schoolId").asText())){
                        ((ObjectNode)data).put("updateStatus","SAVED");
                    }
                }
            }
            return Map.of("id",d.getString("recordId"),"owner",d.getString("owner"),"kind",d.getString("kind"),"data",data,"updatedAt",d.getDate("updatedAt"));
        }catch(Exception e){throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,"Invalid stored record");}
    }
    private List<Map<String,Object>> list(String owner,String kind){checkKind(kind);return mongo.find(Query.query(Criteria.where("owner").is(owner).and("kind").is(kind)),Document.class,RECORDS).stream().map(this::view).toList();}
    private boolean validKm(JsonNode n){return n.isNumber()&&Double.isFinite(n.asDouble())&&n.asDouble()>=0&&n.asDouble()<10000000;}
    private boolean validCoords(JsonNode n){return n.path("lat").isNumber()&&n.path("lng").isNumber()&&Math.abs(n.path("lat").asDouble())<=90&&Math.abs(n.path("lng").asDouble())<=180;}
    private double distance(double a,double b,double c,double d){double h=Math.pow(Math.sin(Math.toRadians(c-a)/2),2)+Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(c))*Math.pow(Math.sin(Math.toRadians(d-b)/2),2);return 12742000*Math.asin(Math.sqrt(Math.max(0,Math.min(1,h))));}
    // Compact history endpoint. Never fetch photo bytes or another executive's records.
    @GetMapping("/workdays")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public List<Map<String,Object>> workdays(Authentication auth){
        return team.workdays(auth.getName());
    }
    @GetMapping("/status")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public Map<String,Object> status(){return Map.of("module","field","version",9,"ready",true,"recordPut",true,"recordPost",true,"gpsRecords",true);}
    @GetMapping("/records/{kind}")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public List<Map<String,Object>> mine(Authentication auth,@PathVariable String kind){return list(auth.getName(),kind);}
    // Alternate transport for proxies that do not forward PUT to the field record handler.
    @PostMapping("/records/sync")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public Map<String,Object> sync(Authentication auth,@RequestBody JsonNode envelope){
        if(envelope==null||!envelope.isObject()||!envelope.path("kind").isTextual()||!envelope.path("id").isTextual())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected kind, id and data");
        return put(auth,envelope.path("kind").asText(),envelope.path("id").asText(),envelope.path("data"));
    }
    @PutMapping("/records/{kind}/{id}")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public Map<String,Object> put(Authentication auth,@PathVariable String kind,@PathVariable String id,@RequestBody JsonNode data){
        checkKind(kind);key(auth.getName(),kind,id);
        if(data==null || !data.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected an object");
        if("targets".equals(kind)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Only administrators assign targets");
        if(Set.of("attendance-in","visit-in").contains(kind) && (data.path("workflowVersion").asInt()>=5 || data.path("at").isTextual())){
            long at;try{at=java.time.Instant.parse(data.path("at").asText()).toEpochMilli();}catch(Exception e){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid check-in time");}
            int version=data.path("workflowVersion").asInt();
            if("attendance-in".equals(kind)){
                if(version>=6 && (at<=0||at>System.currentTimeMillis()+300000||data.path("dayIn").asLong()!=at||
                   !validCoords(data)||!validKm(data.path("startKm"))||!data.path("selfie").has("__fieldAsset")||!data.path("meter").has("__fieldAsset")))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Attendance requires valid current GPS, selfie and starting meter photo/reading");
            } else {
                team.validateCheckin(auth.getName(),data.path("attendance-in".equals(kind)?"firstSchoolId":"schoolId").asText(),at,version);
                if("visit-in".equals(kind)&&version>=6){
                    long shift=data.path("dayIn").asLong();
                    Document start=mongo.findById(key(auth.getName(),"attendance-in",Long.toString(shift)),Document.class,RECORDS);
                    if(shift<=0||shift>at||start==null||!validCoords(data))
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Valid attendance check-in required before school visit");
                    if(version>=7){
                        Document pin=team.assignedPin(auth.getName(),data.path("schoolId").asText(),at);
                        double lat=((Number)pin.get("lat")).doubleValue(),lng=((Number)pin.get("lng")).doubleValue();
                        if(Math.abs(data.path("schoolLat").asDouble()-lat)>0.000001||Math.abs(data.path("schoolLng").asDouble()-lng)>0.000001||
                            distance(data.path("lat").asDouble(),data.path("lng").asDouble(),lat,lng)>100)
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"School check-in requires GPS within 100 m of the assigned school location");
                    }
                    if(!data.path("schoolLat").isNumber()||!data.path("schoolLng").isNumber()||
                       Math.abs(data.path("schoolLat").asDouble())>90||Math.abs(data.path("schoolLng").asDouble())>180||
                       distance(data.path("lat").asDouble(),data.path("lng").asDouble(),data.path("schoolLat").asDouble(),data.path("schoolLng").asDouble())>100)
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"School check-in requires GPS within 100 m");
                }
            }
        }
        if("leave".equals(kind)) {
            if(data.toString().getBytes(StandardCharsets.UTF_8).length>4_000_000)throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Record too large");
            String recordId=key(auth.getName(),kind,id);
            if(mongo.findById(recordId,Document.class,RECORDS)!=null)return Map.of("id",id,"saved",true);
            // Preserve legacy offline leave records: new clients send version 2 with ISO dates.
            String type=data.path("type").asText().trim(),from=data.path("from").asText().trim(),to=data.path("to").asText().trim(),reason=data.path("reason").asText().trim();
            if(data.path("leaveVersion").asInt()>=2){
                try{if(java.time.LocalDate.parse(to).isBefore(java.time.LocalDate.parse(from)))throw new IllegalArgumentException();}
                catch(Exception ex){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Use valid YYYY-MM-DD dates in order");}
                if(!Set.of("Casual Leave","Medical Leave","Sick Leave","Earned Leave","Half Day","Permission").contains(type)||reason.isEmpty()||reason.length()>1000)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose leave type and enter a reason of up to 1000 characters");
            }
            String permissionFrom=data.path("permissionFrom").asText(),permissionTo=data.path("permissionTo").asText();
            if(data.path("leaveVersion").asInt()>=3){
                if(("Half Day".equals(type)||"Permission".equals(type))&&!from.equals(to))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Half day and permission must be for one date");
                if("Permission".equals(type)){
                    try{if(!java.time.LocalTime.parse(permissionFrom).isBefore(java.time.LocalTime.parse(permissionTo)))throw new IllegalArgumentException();}
                    catch(Exception ex){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose valid permission start and end times");}
                }
            }
            ObjectNode leave=json.createObjectNode();leave.put("id",id);leave.put("type",type);leave.put("from",from);leave.put("to",to);leave.put("reason",reason);if("Permission".equals(type)){leave.put("permissionFrom",permissionFrom);leave.put("permissionTo",permissionTo);}
            leave.put("at",data.path("at").isNumber()?data.path("at").asLong():System.currentTimeMillis());leave.put("status","PENDING");
            // Insert-only resolves the offline retry vs administrator review race.
            try{mongo.insert(new Document("_id",recordId).append("owner",auth.getName()).append("kind","leave").append("recordId",id).append("payload",leave.toString()).append("updatedAt",new Date()),RECORDS);}
            catch(org.springframework.dao.DuplicateKeyException ignored){}
            return Map.of("id",id,"saved",true);
        }
        return write(auth.getName(),kind,id,data);
    }
    @PutMapping("/assets/{id}")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public Map<String,Object> assetPut(Authentication auth,@PathVariable String id,@RequestBody Map<String,String> body){
        String raw=body.get("base64"); if(raw==null || raw.length()>8_388_608) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,"Photo above 6 MB");
        byte[] bytes; try{bytes=Base64.getDecoder().decode(raw);}catch(IllegalArgumentException e){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid photo encoding");}
        if(bytes.length==0 || bytes.length>6*1024*1024) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid photo size");
        mongo.save(new Document("_id",key(auth.getName(),"asset",id)).append("owner",auth.getName()).append("bytes",new Binary(bytes)).append("updatedAt",new Date()),ASSETS);
        return Map.of("id",id,"saved",true);
    }
    private Map<String,String> asset(String owner,String id){Document d=mongo.findById(key(owner,"asset",id),Document.class,ASSETS);if(d==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Photo not found");return Map.of("base64",Base64.getEncoder().encodeToString(d.get("bytes",Binary.class).getData()));}
    @GetMapping("/assets/{id}")
    @PreAuthorize("hasRole('MARKETING_EXECUTIVE')")
    public Map<String,String> assetGet(Authentication auth,@PathVariable String id){return asset(auth.getName(),id);}
    @GetMapping("/admin/records/{kind}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public List<Map<String,Object>> adminList(@PathVariable String kind,@RequestParam String username){return list(username,kind);}
    @GetMapping("/admin/assets/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public Map<String,String> adminAsset(@PathVariable String id,@RequestParam String username){return asset(username,id);}
    @PutMapping("/admin/targets/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public Map<String,Object> assign(@PathVariable String id,@RequestParam String username,@RequestBody JsonNode data){if(data==null || !data.isObject()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected an object"); ObjectNode target=(ObjectNode)data.deepCopy(); target.put("id",id); return write(username,"targets",id,target);}
    @PatchMapping("/admin/leave/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public Map<String,Object> review(Authentication auth,@PathVariable String id,@RequestParam String username,@RequestBody Map<String,String> body){
        // Same atomic decision path as the field-team leave queue.
        return team.reviewLeave(auth,username,id,body);
    }
}
