package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.*;
import com.indocrm.indocrm.repository.TelecallerRepository;
import com.indocrm.indocrm.security.RoleUtil;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class PipelineService {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final List<String> COLUMNS = List.of("Not Answering","Answering","Not Interested","Interested","Demo","Quotation","Agreement","Payment","Client");
    private final MongoTemplate mongo;
    private final TelecallerRepository people;
    public PipelineService(MongoTemplate mongo, TelecallerRepository people) { this.mongo=mongo; this.people=people; }

    public static boolean admin(Authentication a) {
        return a != null && a.getAuthorities().stream().anyMatch(r -> Set.of("ROLE_ADMIN","ROLE_SUPER_ADMIN").contains(r.getAuthority()));
    }
    private void authorize(Authentication a) {
        if (a == null || !a.isAuthenticated() || (!admin(a) && a.getAuthorities().stream().noneMatch(r -> r.getAuthority().equals("ROLE_TELECALLER"))))
            throw new AccessDeniedException("CRM access required");
    }
    private String scope(Authentication a, String employee) {
        authorize(a);
        return admin(a) ? clean(employee) : a.getName();
    }
    private static String clean(Object x) { return x == null ? "" : x.toString().trim(); }
    private static String first(String... values) { for(String s:values) if(!clean(s).isEmpty()) return s; return ""; }
    private static Date date(Instant i) { return i == null ? null : Date.from(i); }
    private static Date nz(Date d) { return d == null ? new Date(0) : d; }
    public static LocalDate day(String raw) {
        if (clean(raw).isEmpty()) return null;
        for (DateTimeFormatter f : List.of(DateTimeFormatter.ISO_LOCAL_DATE, DateTimeFormatter.ofPattern("dd-MM-uuuu").withResolverStyle(ResolverStyle.STRICT),
                DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT), DateTimeFormatter.ofPattern("uuuu/MM/dd").withResolverStyle(ResolverStyle.STRICT))) {
            try { return LocalDate.parse(raw.trim(), f); } catch (DateTimeParseException ignored) {}
        }
        try { return Instant.parse(raw).atZone(IST).toLocalDate(); } catch(Exception ignored) {}
        try { return LocalDateTime.parse(raw.trim().replace(' ', 'T')).toLocalDate(); } catch(Exception ignored) {}
        return null;
    }
    private static String rawFollowup(String value) {
        try { return LocalDateTime.parse(value.trim().replace(' ', 'T')).toString(); } catch(Exception ignored) {}
        try { return Instant.parse(value.trim()).atZone(IST).toLocalDateTime().toString(); } catch(Exception ignored) {}
        LocalDate d=day(value); return d==null?"":d.toString();
    }
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private static Map<String,Object> notes(Lead l) {
        try {
            if(l.getNotes()!=null && !l.getNotes().isBlank())
                { Map<String,Object> parsed=JSON.readValue(l.getNotes(),new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String,Object>>(){}); if(parsed!=null)return parsed; }
        } catch(Exception ignored) {}
        Map<String,Object> m=new LinkedHashMap<>(); if(!clean(l.getNotes()).isEmpty())m.put("Legacy Note",l.getNotes()); return m;
    }
    private static String json(Map<String,Object> m) {
        try{return JSON.writeValueAsString(m);}catch(Exception e){throw bad("Could not store follow-up note");}
    }
    private static LocalDate day(Date d) { return d == null ? null : d.toInstant().atZone(IST).toLocalDate(); }
    private static boolean in(LocalDate day, LocalDate from, LocalDate to) {
        return day != null && (from==null || !day.isBefore(from)) && (to==null || !day.isAfter(to));
    }
    private static void validate(LocalDate from,LocalDate to) {
        if(from!=null && to!=null && from.isAfter(to)) throw bad("From date must be before end date");
    }
    private static ResponseStatusException bad(String msg) {return new ResponseStatusException(HttpStatus.BAD_REQUEST,msg);}
    private List<Telecaller> employees() {
        return people.findAll().stream().filter(t -> RoleUtil.isTelecallerFamily(RoleUtil.normalize(t.getRole(),"TELECALLER")))
                .filter(t -> !clean(t.getUsername()).isEmpty()).toList();
    }
    public List<Map<String,String>> options(Authentication a) {
        authorize(a);
        if(!admin(a)) return List.of();
        return employees().stream().map(t -> Map.of("username",t.getUsername(),"fullName",first(t.getFullName(),t.getUsername()))).sorted(Comparator.comparing(t -> t.get("fullName"),String.CASE_INSENSITIVE_ORDER)).toList();
    }
    private Map<String,String> names() {
        Map<String,String> out=new HashMap<>();
        for(Telecaller t:employees()) out.put(t.getUsername(),first(t.getFullName(),t.getUsername()));
        return out;
    }
    private Query scopedLeads(String user) {
        Query q = new Query();
        if(!user.isEmpty()) q.addCriteria(Criteria.where("assignedTo").is(user));
        return q;
    }
    private List<Lead> leads(String user, boolean history) {
        Query q=scopedLeads(user);
        q.fields().exclude("excelData").exclude("callHistory");
        if(!history) q.fields().exclude("activityHistory");
        return mongo.find(q,Lead.class);
    }
    private record Event(String stage, Date at, String actor) {}
    private static class Row {
        Lead lead;
        List<Event> events=new ArrayList<>();
        String outcome="", stage="";
        Date outcomeAt, stageAt;
        Row(Lead lead) {
            this.lead=lead;
            outcome=first(lead.getCallOutcome(),PipelineStatus.outcome(lead.getStatus()));
            stage=first(lead.getSalesStage(),PipelineStatus.stage(lead.getStatus()));
            outcomeAt=lead.getCallOutcomeAt(); stageAt=lead.getSalesStageAt();
            if(outcomeAt!=null && !outcome.isEmpty()) events.add(new Event(outcome,outcomeAt,lead.getAssignedTo()));
            if(stageAt!=null && !stage.isEmpty()) events.add(new Event(stage,stageAt,lead.getAssignedTo()));
            if(lead.getActivityHistory()!=null) for(LeadActivity h:lead.getActivityHistory()) {
                if(h==null || h.getCreatedAt()==null) continue;
                if(Set.of("status","salesStage","callOutcome").contains(clean(h.getField()))) {
                    String s=PipelineStatus.stage(h.getNewValue()), o=PipelineStatus.outcome(h.getNewValue());
                    if(!s.isEmpty())events.add(new Event(s,h.getCreatedAt(),h.getUpdatedBy()));
                    if(!o.isEmpty())events.add(new Event(o,h.getCreatedAt(),h.getUpdatedBy()));
                }
            }
        }
        void evidence(String s,Date at,String actor) {
            if(s.isEmpty() || at==null)return;
            events.add(new Event(s,at,actor));
            if(PipelineStatus.OUTCOMES.contains(s)) {
                if(outcomeAt==null || !at.before(outcomeAt)){outcome=s;outcomeAt=at;}
            } else if(stageAt==null ? stage.isEmpty() || !"Client".equals(stage) : at.after(stageAt)) {
                stage=s;stageAt=at;
            }
        }
    }
    private Map<String,Row> snapshot(String owner, boolean history) {
        Map<String,Row> rows=new LinkedHashMap<>();
        Map<String,Row> aliases=new HashMap<>();
        for(Lead l:leads(owner,history)) {
            Row r=new Row(l); rows.put(l.getId(),r); aliases.put(l.getId(),r);
            if(!clean(l.getLeadId()).isEmpty()) aliases.put(l.getLeadId(),r);
        }
        // Query only existing lead IDs. No new lead rows are created for pipeline stages.
        List<String> ids=new ArrayList<>(aliases.keySet());
        for(int i=0;i<ids.size();i+=1000) {
            List<String> batch=ids.subList(i,Math.min(i+1000,ids.size()));
            Query cq=Query.query(Criteria.where("leadId").in(batch));
            cq.fields().include("leadId").include("agentUsername").include("outcome").include("callStatus").include("duration").include("createdAt").include("startedAt").include("updatedAt");
            for(Call c:mongo.find(cq,Call.class)) {
                Row r=aliases.get(c.getLeadId());
                if(r==null || (!owner.isEmpty() && !owner.equals(c.getAgentUsername())))continue;
                Date at=c.getUpdatedAt()!=null?c.getUpdatedAt():c.getStartedAt()!=null?c.getStartedAt():c.getCreatedAt();
                String o=PipelineStatus.outcome(c.getOutcome());
                if(o.isEmpty()) o=CallMetrics.answered(c)?"Answering":CallMetrics.missed(c)?"Not Answering":"";
                r.evidence(o,at,c.getAgentUsername());
                r.evidence(PipelineStatus.stage(c.getOutcome()),at,c.getAgentUsername());
            }
            Query dq=Query.query(Criteria.where("leadId").in(batch)); dq.fields().include("leadId").include("createdBy").include("createdAt").include("status");
            for(Demo d:mongo.find(dq,Demo.class)) if(!"Cancelled".equalsIgnoreCase(d.getStatus())) aliases.get(d.getLeadId()).evidence("Demo",date(d.getCreatedAt()),d.getCreatedBy());
            for(Quotation q:mongo.find(dq,Quotation.class)) aliases.get(q.getLeadId()).evidence("Quotation",date(q.getCreatedAt()),q.getCreatedBy());
            for(Agreement a:mongo.find(dq,Agreement.class)) aliases.get(a.getLeadId()).evidence("Agreement",date(a.getCreatedAt()),a.getCreatedBy());
            for(Payment p:mongo.find(dq,Payment.class)) aliases.get(p.getLeadId()).evidence("Payment",date(p.getCreatedAt()),p.getCreatedBy());
        }
        return rows;
    }
    private Map<String,Object> view(Row r,Map<String,String> names) {
        Lead l=r.lead; Map<String,Object> m=new LinkedHashMap<>();
        m.put("id",l.getId()); m.put("leadId",l.getLeadId()); m.put("name",first(l.getSchool(),l.getName(),l.getLeadId()));
        m.put("contactPerson",l.getName());m.put("mobile",first(l.getMobile(),l.getPhoneNumber()));m.put("district",l.getDistrict());
        m.put("employee",l.getAssignedTo());m.put("employeeName",names.getOrDefault(clean(l.getAssignedTo()),first(l.getAssignedTo(),"Unassigned")));
        m.put("callOutcome",r.outcome);m.put("salesStage",r.stage);m.put("callOutcomeAt",r.outcomeAt);m.put("salesStageAt",r.stageAt);
        m.put("followupDate",day(l.getTcNextRefollowupDate()));m.put("rawFollowupDate",rawFollowup(l.getTcNextRefollowupDate()));m.put("updatedAt",l.getUpdatedAt());
        String note=clean(notes(l).get("TC_NEXT_FOLLOWUP_NOTE"));
        if(l.getActivityHistory()!=null) for(LeadActivity h:l.getActivityHistory()) if(h!=null && "FOLLOWUP".equals(h.getType()) && "Scheduled".equals(h.getAction())) note=clean(h.getDescription());
        m.put("remarks",note);
        return m;
    }
    private static boolean matches(Lead l,String search) {
        String needle=clean(search).toLowerCase(Locale.ROOT);
        return needle.isEmpty() || Arrays.asList(l.getName(),l.getSchool(),l.getLeadId(),l.getMobile(),l.getPhoneNumber(),l.getDistrict()).stream().anyMatch(s -> clean(s).toLowerCase(Locale.ROOT).contains(needle));
    }
    public Map<String,Object> list(Authentication a,String employee,String column,String search,LocalDate from,LocalDate to,int page,int size) {
        validate(from,to);if(!COLUMNS.contains(column)&&!"All Leads".equals(column))throw bad("Invalid lead stage");
        Map<String,String> names=names();
        List<Row> filtered=snapshot(scope(a,employee),false).values().stream()
            .filter(r->"All Leads".equals(column)||column.equals(r.outcome)||column.equals(r.stage)).filter(r->matches(r.lead,search))
            .filter(r-> (from==null&&to==null)||in(day(column.equals(r.outcome)?r.outcomeAt:r.stageAt),from,to))
            .sorted(Comparator.comparing((Row r)->nz(column.equals(r.outcome)?r.outcomeAt:r.stageAt)).reversed().thenComparing(r->r.lead.getId())).toList();
        int bounded=Math.min(100,Math.max(1,size)); int start=(int)Math.min((long)Math.max(page,0)*bounded,filtered.size());
        return Map.of("total",filtered.size(),"items",filtered.subList(start,Math.min(start+bounded,filtered.size())).stream().map(r->view(r,names)).toList());
    }
    private Lead requireLead(Authentication a,String id) {
        authorize(a);
        Query q=Query.query(Criteria.where("_id").is(id));
        if(!admin(a)) q.addCriteria(Criteria.where("assignedTo").is(a.getName()));
        Lead l=mongo.findOne(q,Lead.class);
        if(l==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Lead not found or not assigned to you");
        return l;
    }
    public Map<String,Object> detail(Authentication a,String id) {
        Lead l=requireLead(a,id);
        Map<String,Object> result=view(new Row(l),names());
        result.put("history",PipelineHistory.present(l.getActivityHistory()));
        result.put("historyFormat","timeline-v1");
        return result;
    }
    private LeadActivity activity(Authentication a,String type,String action,String field,String old,String value,String note) {
        LeadActivity h=new LeadActivity();h.setId(UUID.randomUUID().toString());h.setType(type);h.setSource("CRM Pipeline");
        h.setAction(action);h.setField(field);h.setPreviousValue(old);h.setNewValue(value);h.setDescription(note);h.setUpdatedBy(a.getName());h.setCreatedAt(new Date());return h;
    }
    public Map<String,Object> mutate(Authentication a,String id,Map<String,String> data) {
        Lead l=requireLead(a,id);
        String action=clean(data.get("action")), value=clean(data.get("value")), note=clean(data.get("remarks"));
        if(note.length()>2000)throw bad("Remarks max 2000 characters");
        Update update=new Update().set("updatedAt",new Date());
        LeadActivity h;
        Query condition=Query.query(Criteria.where("_id").is(id).and("assignedTo").is(l.getAssignedTo()));
        switch(action) {
            case "stage" -> {
                if(!PipelineStatus.STAGES.contains(value))throw bad("Invalid stage");
                update.set("salesStage",value).set("salesStageAt",new Date()).set("status",value);
                h=activity(a,"PIPELINE","Stage changed","salesStage",first(l.getSalesStage(),PipelineStatus.stage(l.getStatus())),value,note);
            }
            case "outcome" -> {
                if(!PipelineStatus.OUTCOMES.contains(value))throw bad("Invalid call outcome");
                update.set("callOutcome",value).set("callOutcomeAt",new Date()).set("status",value);
                h=activity(a,"PIPELINE","Call outcome changed","callOutcome",first(l.getCallOutcome(),PipelineStatus.outcome(l.getStatus())),value,note);
                if(l.getSalesStage()==null && !PipelineStatus.stage(l.getStatus()).isEmpty())update.set("salesStage",PipelineStatus.stage(l.getStatus()));
            }
            case "assign" -> {
                if(!admin(a))throw new AccessDeniedException("Only admin can assign leads");
                Telecaller t=employees().stream().filter(e->e.getUsername().equals(value)).findFirst().orElseThrow(()->bad("Unknown telecaller"));
                if(t.getDistricts()==null || t.getDistricts().stream().noneMatch(d->clean(d).equalsIgnoreCase(clean(l.getDistrict()))))throw bad("Assign the lead district to this telecaller first");
                update.set("assignedTo",value).set("assignedDate",LocalDate.now(IST).toString());
                h=activity(a,"PIPELINE","Employee assigned","assignedTo",l.getAssignedTo(),value,note);
            }
            case "schedule" -> {
                LocalDate due=day(value);if(due==null)throw bad("Valid follow-up date required");
                String raw=rawFollowup(value);
                Map<String,Object> n=notes(l);n.put("TC_NEXT_FOLLOWUP_STATUS","Pending");n.put("TC_NEXT_FOLLOWUP_NOTE",note);
                update.set("tcNextRefollowupDate",raw).set("notes",json(n));
                h=activity(a,"FOLLOWUP","Scheduled","tcNextRefollowupDate",l.getTcNextRefollowupDate(),raw,note);
            }
            case "complete", "cancel" -> {
                LocalDate due=day(l.getTcNextRefollowupDate());if(due==null)throw bad("No open follow-up");
                condition.addCriteria(Criteria.where("tcNextRefollowupDate").is(l.getTcNextRefollowupDate()));
                String state="complete".equals(action)?"Completed":"Cancelled";
                Map<String,Object> n=notes(l);n.put("TC_NEXT_FOLLOWUP_STATUS",state);
                update.set("tcNextRefollowupDate","").set("notes",json(n));
                h=activity(a,"FOLLOWUP",state,"tcNextRefollowupDate",l.getTcNextRefollowupDate(),"",note);
            }
            case "remark" -> {
                if(note.isEmpty())throw bad("Enter remarks");
                h=activity(a,"PIPELINE","Remark","remarks","","",note);
            }
            default -> throw bad("Unknown action");
        }
        update.push("activityHistory",h);
        if(mongo.updateFirst(condition,update,Lead.class).getMatchedCount()!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"Lead changed. Refresh and retry.");
        return detail(a,id);
    }
    public List<Map<String,Object>> followups(Authentication a,String employee,String search,LocalDate from,LocalDate to,String status) {
        validate(from,to);String user=scope(a,employee);Map<String,String> names=names();
        List<Map<String,Object>> result=new ArrayList<>();LocalDate now=LocalDate.now(IST);
        for(Lead l:leads(user,true)) {
            if(!matches(l,search))continue;
            Row r=new Row(l);
            LocalDate scheduled=day(l.getTcNextRefollowupDate());
            if(scheduled!=null) {
                String legacy=clean(notes(l).get("TC_NEXT_FOLLOWUP_STATUS"));
                String state=Set.of("Completed","Cancelled","Missed").contains(legacy)?legacy:scheduled.isBefore(now)?"Overdue":scheduled.equals(now)?"Pending":"Upcoming";
                if(in(scheduled,from,to)&&(clean(status).isEmpty()||state.equalsIgnoreCase(status))) {
                    Map<String,Object> m=view(r,names);m.put("date",scheduled);m.put("status",state);m.put("eventId","open-"+l.getId());result.add(m);
                }
            }
            if(l.getActivityHistory()!=null) {
                for(LeadActivity h:l.getActivityHistory()) {
                    if(h==null || !"FOLLOWUP".equals(h.getType())||!Set.of("Completed","Cancelled").contains(clean(h.getAction()))||(!clean(status).isEmpty()&&!status.equalsIgnoreCase(h.getAction())))continue;
                    LocalDate due=day(h.getPreviousValue());
                    if(!in(due,from,to))continue;
                    Map<String,Object> m=view(r,names);m.put("date",due);m.put("status",h.getAction());m.put("rawFollowupDate",rawFollowup(h.getPreviousValue()));m.put("eventId",h.getId());m.put("remarks",h.getDescription());result.add(m);
                }
            }
        }
        result.sort(Comparator.comparing((Map<String,Object> m)->String.valueOf(m.get("date"))).thenComparing(m->String.valueOf(m.get("employeeName"))));
        return result;
    }
    public List<Map<String,Object>> calendar(Authentication a,LocalDate from,LocalDate to) {
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> f:followups(a,"","",from,to,"")) {
            Map<String,Object> m=new LinkedHashMap<>();
            m.put("id","followup-"+f.get("eventId"));m.put("date",f.get("date").toString());m.put("type","FOLLOWUP");
            String raw=clean(f.get("rawFollowupDate"));
            if(raw.contains("T"))m.put("time",raw.substring(raw.indexOf('T')+1,Math.min(raw.length(),raw.indexOf('T')+6)));
            m.put("title",Set.of("Completed","Cancelled","Missed").contains(clean(f.get("status")))?f.get("status")+" follow-up: "+f.get("name"):"Follow-up: "+f.get("name"));
            m.put("assignedTo",f.get("employee"));m.put("employeeName",f.get("employeeName"));m.put("leadId",f.get("leadId"));m.put("readOnly",true);result.add(m);
        }
        String username=scope(a,"");
        Query q=new Query(); if(!username.isEmpty())q.addCriteria(Criteria.where("createdBy").is(username));
        Map<String,String> names=names();
        for(Demo d:mongo.find(q,Demo.class)) {
            LocalDate due=day(d.getDate());
            if(!in(due,from,to)||"Cancelled".equalsIgnoreCase(d.getStatus()))continue;
            Map<String,Object> m=new LinkedHashMap<>();m.put("id","demo-"+d.getId());m.put("date",due.toString());m.put("type","DEMO");
            m.put("title","Demo: "+first(d.getOrganization(),d.getContactPerson(),d.getLeadId()));m.put("time",d.getTime());m.put("link",d.getMeetLink());
            m.put("assignedTo",d.getCreatedBy());m.put("employeeName",names.getOrDefault(clean(d.getCreatedBy()),clean(d.getCreatedBy())));m.put("leadId",d.getLeadId());m.put("readOnly",true);result.add(m);
        }
        return result;
    }
    public Map<String,Object> report(Authentication a,String employee,String period,LocalDate from,LocalDate to) {
        LocalDate now=LocalDate.now(IST);
        if(from==null) {
            from=switch(clean(period).toUpperCase(Locale.ROOT)){
                case "TODAY"->now;case "WEEK"->now.minusDays(now.getDayOfWeek().getValue()-1);case "YEAR"->now.withDayOfYear(1);case "ALL"->LocalDate.of(1900,1,1);default->now.withDayOfMonth(1);};
            if(to==null) to=now;
        } else if(to==null)to=from;
        validate(from,to);String user=scope(a,employee);
        Map<String,Row> rows=snapshot("",true);
        List<Telecaller> agents=employees();
        Set<String> agentNames=agents.stream().map(Telecaller::getUsername).collect(Collectors.toSet());
        Map<String,Object> result=reportRows(rows.values(),user,from,to,agentNames);
        if(admin(a)&&user.isEmpty()) {
            List<Map<String,Object>> byEmployee=new ArrayList<>();
            for(Telecaller t:agents) {
                String u=t.getUsername();
                Map<String,Object> item=reportRows(rows.values(),u,from,to,agentNames);
                item.put("username",u);item.put("name",first(t.getFullName(),u));byEmployee.add(item);
            }
            result.put("employees",byEmployee);
        }
        result.put("from",from);result.put("to",to);return result;
    }
    private Map<String,Object> reportRows(Collection<Row> rows,String user,LocalDate from,LocalDate to,Set<String> agentNames) {
        Map<String,Set<String>> counts=new LinkedHashMap<>();for(String s:COLUMNS)counts.put(s,new HashSet<>());
        Set<String> touched=new HashSet<>(), dueFollowups=new HashSet<>(), completedFollowups=new HashSet<>();
        for(Row r:rows) {
            String leadId=r.lead.getId();
            for(Event e:r.events) {
                if(!counts.containsKey(e.stage)||!in(day(e.at),from,to))continue;
                // An admin's change is attributed to the currently assigned employee.
                if(!user.isEmpty() && (agentNames.contains(clean(e.actor)) ? !user.equals(e.actor) : !user.equals(r.lead.getAssignedTo())))continue;
                counts.get(e.stage).add(leadId);touched.add(leadId);
            }
            LocalDate due=day(r.lead.getTcNextRefollowupDate());
            if((user.isEmpty()||user.equals(r.lead.getAssignedTo()))&&in(due,from,to)) dueFollowups.add(leadId+"|"+due);
            if(r.lead.getActivityHistory()!=null) for(LeadActivity h:r.lead.getActivityHistory()) {
                if(h==null || !"FOLLOWUP".equals(h.getType()))continue;
                if("Completed".equals(h.getAction())) {
                    LocalDate original=day(h.getPreviousValue());
                    if((user.isEmpty()||user.equals(h.getUpdatedBy())||(!agentNames.contains(clean(h.getUpdatedBy()))&&user.equals(r.lead.getAssignedTo())))){
                        if(in(original,from,to))dueFollowups.add(leadId+"|"+original);
                        if(in(day(h.getCreatedAt()),from,to))completedFollowups.add(leadId+"|"+original);
                    }
                }
            }
        }
        Map<String,Object> result=new LinkedHashMap<>();for(String s:COLUMNS)result.put(s,counts.get(s).size());
        result.put("followupsDue",dueFollowups.size());result.put("followupsCompleted",completedFollowups.size());
        result.put("distinctLeads",touched.size());result.put("conversionRate",touched.isEmpty()?0d:Math.round(10000d*counts.get("Client").size()/touched.size())/100d);
        return result;
    }
}
