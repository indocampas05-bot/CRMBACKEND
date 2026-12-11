package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.model.Lead;
import com.indocrm.indocrm.repository.CallRepository;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class IncomingDispositionService {
    private final MongoTemplate mongo;
    private final CallRepository calls;
    private final TelecallerAccessService access;
    private static final Set<String> OUTCOMES = Set.of("Interested", "Not Interested", "Call Back",
        "General Enquiry", "Existing Customer", "Wrong Number", "Personal / Other", "Missed", "Rejected");
    public IncomingDispositionService(MongoTemplate mongo, CallRepository calls, TelecallerAccessService access) {
        this.mongo = mongo; this.calls = calls; this.access = access;
    }
    private static String text(Object v) { return v == null ? "" : String.valueOf(v).trim(); }
    private static Pattern exact(String s) { return Pattern.compile("^" + Pattern.quote(s) + "$", Pattern.CASE_INSENSITIVE); }
    private static String number(Object raw) {
        String d = text(raw).replaceAll("[^0-9]", "");
        if (d.length() == 14 && d.startsWith("0091")) d = d.substring(4);
        else if (d.length() == 12 && d.startsWith("91")) d = d.substring(2);
        else if (d.length() == 11 && d.startsWith("0")) d = d.substring(1);
        return d;
    }
    private static String bounded(Map<String,Object> data, String key, int max) {
        String v = text(data.get(key));
        if (v.length() > max) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " is too long");
        return v;
    }
    // Only exact number matches in the logged-in telecaller's assigned districts.
    private List<Lead> matches(String raw) {
        String digits = number(raw);
        if (digits.length() != 10) return List.of();
        List<Pattern> districts = access.assignedDistricts().stream().map(IncomingDispositionService::exact).toList();
        if (districts.isEmpty()) return List.of();
        String sep = "[ +().-]*";
        String pattern = "^" + sep + "(?:(?:0|91|0091)" + sep + ")?"
            + String.join(sep, digits.split("")) + sep + "$";
        Pattern p = Pattern.compile(pattern);
        Query q = Query.query(new Criteria().andOperator(Criteria.where("district").in(districts),
            new Criteria().orOperator(Criteria.where("mobile").regex(p), Criteria.where("phoneNumber").regex(p),
                Criteria.where("additionalMobiles").regex(p)))).limit(30);
        return mongo.find(q, Lead.class);
    }
    private static Map<String,Object> leadView(Lead l) {
        Map<String,Object> r = new LinkedHashMap<>();
        r.put("leadId", l.getLeadId()); r.put("name", text(l.getName())); r.put("school", text(l.getSchool()));
        r.put("district", text(l.getDistrict())); return r;
    }
    // Save the call itself independently of the browser; later duration updates do not overwrite notes.
    public synchronized void persist(Map<String,Object> c, String status, int seconds) {
        String id = text(c.get("requestId")), agent = text(c.get("agentUsername")), phone = text(c.get("leadMobile"));
        if (!id.startsWith("incoming-") || agent.isBlank()) throw new IllegalArgumentException("Invalid incoming identity");
        Date started = new Date(((Number)c.get("createdAtMs")).longValue());
        Date now = new Date();
        String result = switch(status) {
            case "REJECTED" -> "rejected"; case "FAILED" -> "failed"; case "CANCELLED" -> "cancelled";
            default -> seconds > 0 ? "ended" : "no_answer";
        };
        Optional<Call> old = calls.findFirstByRequestId(id);
        String rowId = old.map(Call::getId).orElse(id);
        Update u = new Update().set("requestId",id).set("agentUsername",agent).set("direction","incoming")
            .set("callerNumber",phone).set("leadMobile",phone).set("callMethod","local_sim")
            .set("callStatus",result).set("duration",seconds).set("serverFinalized",true)
            .set("updatedAt",now).setOnInsert("startedAt",started).setOnInsert("createdAt",started)
            .setOnInsert("endedAt",now).setOnInsert("incomingDispositionSaved",false);
        mongo.upsert(Query.query(Criteria.where("_id").is(rowId)),u,Call.class);
        // Metadata only. Never claim audio was captured. Preserve any actual recording already present.
        mongo.upsert(Query.query(Criteria.where("_id").is(id)),
            new Update().set("agentUsername",agent).set("leadMobile",phone).set("direction","incoming")
              .set("duration",seconds).set("callStatus",result).setOnInsert("createdAt",started)
              .setOnInsert("endedAt",now).setOnInsert("recordingStatus","NOT_RECORDED"),"call_recordings");
    }
    private Criteria own(String username) {
        return new Criteria().andOperator(Criteria.where("agentUsername").regex(exact(username)),
            Criteria.where("requestId").regex("^incoming-"), Criteria.where("serverFinalized").is(true));
    }
    private Map<String,Object> view(Call c, boolean includeMatches) {
        Map<String,Object> r = new LinkedHashMap<>();
        r.put("requestId",c.getRequestId()); r.put("leadMobile",text(c.getLeadMobile()));
        r.put("leadName",text(c.getLeadName())); r.put("contactPerson",text(c.getContactPerson()));
        r.put("duration",c.getDuration()); r.put("status",c.getCallStatus()); r.put("startedAt",c.getStartedAt());
        r.put("endedAt",c.getEndedAt()); r.put("outcome",text(c.getOutcome())); r.put("notes",text(c.getNotes()));
        if (includeMatches) r.put("matches",matches(c.getLeadMobile()).stream().map(IncomingDispositionService::leadView).toList());
        return r;
    }
    public List<Map<String,Object>> pending(String username) {
        Query q = Query.query(new Criteria().andOperator(own(username), Criteria.where("incomingDispositionSaved").ne(true)))
            .with(Sort.by(Sort.Direction.ASC,"endedAt")).limit(25);
        List<Call> rows = mongo.find(q,Call.class);
        List<Map<String,Object>> result = new ArrayList<>();
        for (int i=0; i<rows.size(); i++) result.add(view(rows.get(i), i==0));
        return result;
    }
    public List<Map<String,Object>> history(String username) {
        Query q=Query.query(own(username)).with(Sort.by(Sort.Direction.DESC,"endedAt")).limit(100);
        return mongo.find(q,Call.class).stream().map(c -> view(c,false)).toList();
    }
    public Map<String,Object> save(String username, String id, Map<String,Object> data) {
        if (data == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Missing details");
        Query q = Query.query(new Criteria().andOperator(own(username),Criteria.where("requestId").is(id)));
        Call existing = mongo.findOne(q,Call.class);
        if (existing == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Incoming call not found");
        String leadId = bounded(data,"leadId",150), name = bounded(data,"callerName",150),
            organisation = bounded(data,"organisation",200), outcome = bounded(data,"outcome",100),
            notes = bounded(data,"notes",2000);
        if (!OUTCOMES.contains(outcome)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a valid outcome");
        if (name.isBlank() && organisation.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter caller name or organisation (Unknown is allowed)");
        if (!leadId.isBlank()) {
            Lead lead = matches(existing.getLeadMobile()).stream().filter(l -> leadId.equals(l.getLeadId())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,"Lead is not an accessible number match"));
            if (organisation.isBlank()) organisation = text(lead.getSchool());
        }
        String display = organisation.isBlank() ? name : organisation;
        Update u = new Update().set("leadId",leadId).set("leadName",display).set("contactPerson",name)
            .set("outcome",outcome).set("notes",notes).set("incomingDispositionSaved",true)
            .set("incomingDispositionSavedAt",new Date()).set("updatedAt",new Date());
        // Idempotent submit: one call row, no second call and no overwrite of finalized timing.
        Query unsaved=Query.query(new Criteria().andOperator(own(username),Criteria.where("requestId").is(id),
            Criteria.where("incomingDispositionSaved").ne(true)));
        mongo.updateFirst(unsaved,u,Call.class);
        Call saved=mongo.findOne(q,Call.class);
        mongo.upsert(Query.query(Criteria.where("_id").is(id)),
            new Update().set("agentUsername",saved.getAgentUsername()).set("direction","incoming")
              .set("leadMobile",saved.getLeadMobile()).set("duration",saved.getDuration()).set("callStatus",saved.getCallStatus())
              .setOnInsert("createdAt",saved.getCreatedAt()).setOnInsert("endedAt",saved.getEndedAt())
              .setOnInsert("recordingStatus","NOT_RECORDED")
              .set("leadId",saved.getLeadId()).set("leadName",saved.getLeadName())
              .set("contactPerson",saved.getContactPerson()).set("outcome",saved.getOutcome()).set("notes",saved.getNotes()),
            "call_recordings");
        return view(saved,false);
    }
}
