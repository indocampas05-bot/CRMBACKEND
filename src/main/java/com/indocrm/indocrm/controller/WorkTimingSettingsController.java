package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.service.WorkTimingPolicy;
import java.time.Instant;
import java.util.*;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** A single persisted company-wide telecaller schedule, not a browser-local setting. */
@RestController
@RequestMapping("/api")
public class WorkTimingSettingsController {
    private static final String COLLECTION="work_timing_settings_v1", ID="telecaller-default";
    private final MongoTemplate mongo;
    public WorkTimingSettingsController(MongoTemplate mongo){this.mongo=mongo;}

    private Document stored(){return mongo.findById(ID,Document.class,COLLECTION);}
    private static long revision(Document d){return d==null?0:((Number)d.get("revision")).longValue();}
    private Map<String,Object> response(Document d,boolean admin){
        Map<String,Object> settings=d==null?WorkTimingPolicy.defaults():WorkTimingPolicy.validate(d.get("schedule",Document.class));
        Map<String,Object> result=new LinkedHashMap<>(WorkTimingPolicy.status(settings,Instant.now()));
        result.put("schedule",settings);result.put("configured",d!=null);result.put("revision",revision(d));result.put("updatedAt",d==null?null:d.getDate("updatedAt").getTime());
        if(admin)result.put("updatedBy",d==null?null:d.getString("updatedBy"));
        return result;
    }
    @GetMapping("/super-admin/work-timings")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public Map<String,Object> get(){return response(stored(),true);}

    @GetMapping("/work-timings/mine")
    @PreAuthorize("hasAnyRole('TELECALLER','TELE_CALLER')")
    public Map<String,Object> mine(){return response(stored(),false);}

    @PutMapping("/super-admin/work-timings")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN','ADMIN')")
    public Map<String,Object> save(Authentication auth,@RequestBody Map<String,Object> body){
        if(body==null||!(body.get("schedule") instanceof Map<?,?> input)||!(body.get("revision") instanceof Number raw)
            ||!Double.isFinite(raw.doubleValue())||raw.longValue()<0||raw.doubleValue()!=raw.longValue()){
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Schedule and revision are required. Refresh work timings.");
        }
        Map<String,Object> schedule;
        try{schedule=WorkTimingPolicy.validate(input);}
        catch(IllegalArgumentException ex){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,ex.getMessage());}
        long expected=raw.longValue();
        Document current=stored();
        if(revision(current)!=expected)throw new ResponseStatusException(HttpStatus.CONFLICT,"Work timings changed in another session. Reload before saving.");
        Date at=new Date();String actor=auth.getName();long next=expected+1;
        if(current==null){
            try{mongo.insert(new Document("_id",ID).append("schedule",new Document(schedule)).append("revision",next).append("updatedAt",at).append("updatedBy",actor),COLLECTION);}
            catch(DuplicateKeyException ex){throw new ResponseStatusException(HttpStatus.CONFLICT,"Work timings changed in another session. Reload before saving.");}
        }else{
            Query q=Query.query(Criteria.where("_id").is(ID).and("revision").is(expected));
            Update u=new Update().set("schedule",new Document(schedule)).set("revision",next).set("updatedAt",at).set("updatedBy",actor);
            if(mongo.updateFirst(q,u,COLLECTION).getMatchedCount()!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"Work timings changed in another session. Reload before saving.");
        }
        return response(stored(),true);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> error(ResponseStatusException ex){
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message",Objects.toString(ex.getReason(),"Work timings request failed.")));
    }
}
