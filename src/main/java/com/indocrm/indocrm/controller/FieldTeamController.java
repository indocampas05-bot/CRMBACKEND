package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.indocrm.indocrm.model.*;
import com.indocrm.indocrm.repository.*;
import org.bson.Document;
import org.bson.types.Binary;
import com.indocrm.indocrm.service.FieldAssignmentAccess;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/field-team")
public class FieldTeamController {
    private static final String LINKS="field_team_links_v1", PLANS="field_team_daily_plans_v1";
    private static final String RECORDS="field_records_v2", ASSETS="field_assets_v2";
    private static final ZoneId IST=ZoneId.of("Asia/Kolkata");
    private final MongoTemplate mongo;
    private final ObjectMapper json;
    private final UserRepository users;
    private final EmployeeRepository employees;
    private final TelecallerRepository telecallers;
    private final LeadRepository leads;
    private final UserDetailsService identities;
    @org.springframework.beans.factory.annotation.Value("${GOOGLE_GEOCODING_API_KEY:}")
    private String geocodingEnvKey;
    @org.springframework.beans.factory.annotation.Value("${indocrm.google.geocoding-api-key:}")
    private String geocodingPropertyKey;
    private String geocodingKey(){return FieldGeocodingConfig.key(geocodingEnvKey,geocodingPropertyKey);}
    private Map<String,Object> lastGeoCheck=Map.of();
    private long lastGeoCheckAt=0;
    private final java.net.http.HttpClient geoHttp=java.net.http.HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> fieldTeamError(ResponseStatusException ex){
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message",Objects.toString(ex.getReason(),"Request failed")));
    }
    public FieldTeamController(MongoTemplate mongo,ObjectMapper json,UserRepository users,EmployeeRepository employees,
            TelecallerRepository telecallers,LeadRepository leads,UserDetailsService identities) {
        this.mongo=mongo;this.json=json;this.users=users;this.employees=employees;this.telecallers=telecallers;this.leads=leads;this.identities=identities;
    }
    private static ResponseStatusException fail(HttpStatus s,String m){return new ResponseStatusException(s,m);}
    private static String str(Object x){return x==null?"":x.toString().trim();}
    private static boolean role(Authentication a,String r){return a!=null && a.isAuthenticated() && a.getAuthorities().stream().anyMatch(x->("ROLE_"+r).equals(x.getAuthority()));}
    private static boolean admin(Authentication a){return role(a,"SUPER_ADMIN")||role(a,"ADMIN");}
    private static boolean caller(Authentication a){return role(a,"TELECALLER")||role(a,"TELE_CALLER");}
    private static void require(boolean ok){if(!ok)throw fail(HttpStatus.FORBIDDEN,"Not authorized for this field team");}
    private static String today(){return LocalDate.now(IST).toString();}
    private static String date(String value){try{return LocalDate.parse(value).toString();}catch(Exception e){throw fail(HttpStatus.BAD_REQUEST,"Use YYYY-MM-DD date");}}
    private static String day(long ms){return Instant.ofEpochMilli(ms).atZone(IST).toLocalDate().toString();}
    private static String normalized(String r){return str(r).toUpperCase(Locale.ROOT).replaceAll("[\\s-]+","_").replaceFirst("^ROLE_","");}
    private UserDetails account(String username) {
        try {UserDetails u=identities.loadUserByUsername(username);if(!u.isEnabled()||!u.isAccountNonLocked())throw fail(HttpStatus.BAD_REQUEST,"Account disabled");return u;}
        catch(org.springframework.security.core.userdetails.UsernameNotFoundException e){throw fail(HttpStatus.NOT_FOUND,"Account not found");}
    }
    private String accountRole(UserDetails u){
        if(u instanceof User x)return normalized(x.getRole());
        if(u instanceof Telecaller x)return normalized(x.getRole());
        if(u instanceof Employee x)return normalized(x.getRole());
        return "";
    }
    private String name(UserDetails u){
        String n=u instanceof User x?x.getFullName():u instanceof Telecaller x?x.getFullName():u instanceof Employee x?x.getFullName():"";
        return str(n).isEmpty()?u.getUsername():n;
    }
    private Map<String,Object> person(UserDetails u){return Map.of("username",u.getUsername(),"name",name(u),"role",accountRole(u));}
    private List<Map<String,Object>> directory(){
        Set<String> names=new TreeSet<>();
        users.findAll().stream()
    .map(x -> x.getUsername())
    .filter(Objects::nonNull)
    .filter(n -> !n.isBlank())
    .forEach(names::add);
        employees.findAll().stream()
    .map(x -> x.getUsername())
    .filter(Objects::nonNull)
    .filter(n -> !n.isBlank())
    .forEach(names::add);
        telecallers.findAll().stream()
    .map(x -> x.getUsername())
    .filter(Objects::nonNull)
    .filter(n -> !n.isBlank())
    .forEach(names::add);
        List<Map<String,Object>> result=new ArrayList<>();
        for(String n:names){try{UserDetails u=account(n);if(Set.of("TELECALLER","TELE_CALLER","MARKETING_EXECUTIVE").contains(accountRole(u)))result.add(person(u));}catch(ResponseStatusException ignored){}}
        return result;
    }
    private Document rawLink(String executive){return mongo.findById(executive,Document.class,LINKS);}
    private Document link(String executive){
        Document l=rawLink(executive);
        return l==null||str(l.get("telecaller")).isBlank()?null:l;
    }
    private Document executiveFor(String tc){
        if(tc.isBlank())return null;
        return mongo.findOne(Query.query(Criteria.where("telecaller").is(tc)),Document.class,LINKS);
    }
    private static String linkedCaller(Document link){return link==null?"":str(link.get("telecaller"));}
    private static String linkedExecutive(Document link){return link==null?"":str(link.get("_id"));}
    private void mayView(Authentication auth,String executive){
        require(admin(auth)||(caller(auth)&&Objects.equals(auth.getName(), Optional.ofNullable(link(executive)).map(x->x.getString("telecaller")).orElse(null))));
    }
    @GetMapping("/directory")
    public Map<String,Object> directory(Authentication auth){
        require(admin(auth)||caller(auth));
        List<Document> all=admin(auth)?mongo.findAll(Document.class,LINKS):mongo.find(Query.query(Criteria.where("telecaller").is(auth.getName())),Document.class,LINKS);
        List<Document> links=all.stream().filter(x->!linkedCaller(x).isBlank()).map(x->{
            Document row=new Document(x);row.remove("assignmentHistory");return row;
        }).toList();
        List<Map<String,Object>> people=admin(auth)?directory():links.stream().map(x->{try{return person(account(x.getString("_id")));}catch(ResponseStatusException ex){return Map.<String,Object>of("username",x.getString("_id"),"name",x.getString("_id"),"role","MARKETING_EXECUTIVE");}}).toList();
        Map<String,Object> result=new LinkedHashMap<>();result.put("people",people);result.put("links",links);result.put("today",today());
        // Link history is admin-only, including executives who are currently unassigned.
        if(admin(auth))result.put("assignmentHistory",all.stream().flatMap(x->x.getList("assignmentHistory",Document.class,List.of()).stream())
            .sorted(Comparator.comparing((Document x)->Optional.ofNullable(x.getDate("at")).orElse(new Date(0))).reversed()).limit(100).toList());
        return result;
    }
    private void validateEmployees(String e,String t){
        UserDetails executive=account(e),tc=account(t);
        if(!e.equals(executive.getUsername())||!t.equals(tc.getUsername())||!"MARKETING_EXECUTIVE".equals(accountRole(executive))||!Set.of("TELECALLER","TELE_CALLER").contains(accountRole(tc)))
            throw fail(HttpStatus.BAD_REQUEST,"Select a Marketing Executive and a Telecaller");
    }
    private Document changedLink(Document previous,String executive,String newCaller,String actor,String reason,String operation,Date now){
        Document result=previous==null?new Document("_id",executive):new Document(previous);
        List<Document> history=new ArrayList<>(result.getList("assignmentHistory",Document.class,List.of()));
        history.add(new Document("executive",executive).append("fromTelecaller",linkedCaller(previous)).append("toTelecaller",newCaller)
            .append("changedBy",actor).append("reason",reason).append("operation",operation).append("at",now));
        result.put("assignmentHistory",history);
        result.put("telecaller",newCaller);result.put("assignedBy",actor);result.put("updatedAt",now);
        // Preserve first enrollment for offline GPS check-in enforcement and attendance.
        if(result.getDate("linkedAt")==null){Date old=previous==null?null:previous.getDate("updatedAt");result.put("linkedAt",old==null?now:old);}
        if(!newCaller.isBlank())result.put("currentLinkedAt",now);
        else result.remove("currentLinkedAt");
        return result;
    }
    @PutMapping("/links/{executive}")
    public synchronized Map<String,Object> link(Authentication auth,@PathVariable String executive,@RequestBody Map<String,String> body){
        require(admin(auth));
        String tc=str(body.get("telecaller"));validateEmployees(executive,tc);
        Document existing=rawLink(executive),other=executiveFor(tc);
        String current=linkedCaller(existing);
        if(!current.isBlank()&&!tc.equals(current))throw fail(HttpStatus.CONFLICT,"Executive already linked. Use Reassign.");
        if(other!=null&&!executive.equals(linkedExecutive(other)))throw fail(HttpStatus.CONFLICT,"Telecaller already has an executive. Use Reassign.");
        if(tc.equals(current))return Map.of("saved",true);
        mongo.save(changedLink(existing,executive,tc,auth.getName(),"Initial team assignment","ASSIGN",new Date()),LINKS);
        return Map.of("saved",true);
    }
    @PutMapping("/links/{executive}/reassign")
    public synchronized Map<String,Object> reassign(Authentication auth,@PathVariable String executive,@RequestBody Map<String,String> body){
        require(admin(auth));
        String tc=str(body.get("telecaller")),reason=str(body.get("reason"));
        if(reason.isBlank()||reason.length()>500)throw fail(HttpStatus.BAD_REQUEST,"Enter a reassignment reason (1–500 characters)");
        if(!body.containsKey("expectedTelecaller")||!body.containsKey("expectedExecutive"))throw fail(HttpStatus.BAD_REQUEST,"Refresh team assignments before reassigning");
        validateEmployees(executive,tc);
        Document existing=rawLink(executive),other=executiveFor(tc);
        String priorCaller=linkedCaller(existing),priorExecutive=linkedExecutive(other);
        if(!priorCaller.equals(str(body.get("expectedTelecaller")))||!priorExecutive.equals(str(body.get("expectedExecutive"))))
            throw fail(HttpStatus.CONFLICT,"Team assignment changed. Refresh and review the reassignment again.");
        if(tc.equals(priorCaller)&&executive.equals(priorExecutive))return Map.of("saved",true,"changed",false);
        boolean detach=other!=null&&!executive.equals(priorExecutive);
        if(priorCaller.isBlank()&&!detach)throw fail(HttpStatus.BAD_REQUEST,"This is a new team. Use Assign team.");
        Date now=new Date();
        Document replacement=changedLink(existing,executive,tc,auth.getName(),reason,"REASSIGN",now);
        // Old tasks, payments, school records, and attendance remain linked to their original IDs.
        // Keep the displaced executive's document/audit, but clear its active telecaller.
        // Within a single backend instance, serialize all link/plan changes and roll back a failed second write.
        try{
            if(detach)mongo.save(changedLink(other,priorExecutive,"",auth.getName(),reason,"UNLINK_FOR_REASSIGN",now),LINKS);
            mongo.save(replacement,LINKS);
        }
        catch(RuntimeException ex){
            // If the server acknowledged neither success nor failure, inspect before restoring.
            if(detach){
                try{
                    Document saved=rawLink(executive);
                    if(!tc.equals(linkedCaller(saved)))mongo.save(other,LINKS);
                }catch(RuntimeException rollback){ex.addSuppressed(rollback);}
            }
            throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Reassignment could not be confirmed. Refresh the directory before retrying.");
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("saved",true);result.put("changed",true);
        result.put("executive",executive);result.put("telecaller",tc);
        result.put("previousTelecaller",priorCaller);result.put("releasedExecutive",detach?priorExecutive:"");
        return result;
    }
    private Telecaller callerRecord(String n){return telecallers.findByUsername(n).orElseThrow(()->fail(HttpStatus.NOT_FOUND,"Telecaller has no CRM district record"));}
    private List<String> assignedDistricts(Telecaller t){
        return t.getDistricts()==null?List.of():t.getDistricts().stream()
            .map(FieldTeamController::str).filter(x->!x.isEmpty()).distinct().toList();
    }
    private static Pattern exactDistrict(String value){
        return Pattern.compile("^\\s*"+Pattern.quote(value)+"\\s*$",Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
    }
    private static final Pattern NONBLANK=Pattern.compile("\\S");
    private static final Pattern SCHOOL_CATEGORY=Pattern.compile("^\\s*schools?\\s*$",Pattern.CASE_INSENSITIVE);
    private String schoolName(Lead l){
        String school=str(l.getSchool());
        return !school.isEmpty()?school:SCHOOL_CATEGORY.matcher(str(l.getCategory())).matches()?str(l.getName()):"";
    }
    private boolean eligible(Lead l,Telecaller t){
        return !str(l.getLeadId()).isEmpty()&&!schoolName(l).isEmpty()&&assignedDistricts(t).stream()
            .anyMatch(d->d.equalsIgnoreCase(str(l.getDistrict())));
    }
    private Map<String,Object> leadView(Lead l){
        Map<String,Object> v=new LinkedHashMap<>();
        v.put("leadId",l.getLeadId());v.put("name",schoolName(l));String[] address=schoolAddressInfo(l);v.put("address",address[0]);v.put("addressSource",address[1]);v.put("city",str(l.getDistrict()));v.put("area",str(l.getArea()));v.put("contact",str(l.getName()));v.put("phone",str(l.getMobile()).isEmpty()?str(l.getPhoneNumber()):str(l.getMobile()));v.put("extra",l.getAdditionalMobiles()==null?List.of():l.getAdditionalMobiles());
        // Do not interpret an address, URL, or arbitrary numbers as a verified pin.
        String raw=str(l.getSchoolCurrentLocation());
        if(raw.matches("[-+]?\\d+(?:\\.\\d+)?\\s*,\\s*[-+]?\\d+(?:\\.\\d+)?")){
            try{String[] p=raw.split(",");double lat=Double.parseDouble(p[0].trim()),lng=Double.parseDouble(p[1].trim());
                if(Math.abs(lat)<=90&&Math.abs(lng)<=180&&(lat!=0||lng!=0)){v.put("lat",lat);v.put("lng",lng);}
            }catch(NumberFormatException ignored){}
        }
        return v;
    }

    // Read-only live CRM context. Assignment IDs and snapshots are never rewritten.
    private static final List<String> ADDRESS_KEYS=List.of(
        "schooladdress","schoolfulladdress","fullschooladdress","schoolpostaladdress","schooladress",
        "address","fulladdress","clientaddress","postaladdress","completeaddress","institutionaddress","address1","addressline1");
    private static final List<String> LOCATION_KEYS=List.of(
        "schoolcurrentlocation","schoollocation","currentlocation","location");
    private static String addressKey(Object key){
        return str(key).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","");
    }
    private static String addressText(Object value){
        if(!(value instanceof CharSequence))return "";
        String v=str(value);
        String low=v.toLowerCase(Locale.ROOT);
        if(v.isBlank()||Set.of("-","--","—","n/a","na","nil","null","none","not available","not provided","address missing","unknown").contains(low))return "";
        // A maps URL or numeric coordinate is not a postal address.
        if(low.contains("http://")||low.contains("https://")||low.startsWith("www.")||
            low.contains("maps.app.goo.gl")||low.contains("goo.gl/maps")||low.contains("google.com/maps")||
            v.matches("[-+]?\\d+(?:\\.\\d+)?(?:\\s*[,;]\\s*[-+]?\\d+(?:\\.\\d+)?)*")||
            v.codePoints().noneMatch(Character::isLetter))return "";
        return v;
    }
    private static String excelAddress(Map<?,?> data,List<String> keys,int depth){
        if(data==null||depth>4)return "";
        // Prefer canonical header aliases, regardless of the imported column ordering.
        for(String key:keys)for(var cell:data.entrySet()){
            if(key.equals(addressKey(cell.getKey()))){
                String text=addressText(cell.getValue());
                if(!text.isEmpty())return text;
            }
        }
        for(Object value:data.values())if(value instanceof Map<?,?>){
            String text=excelAddress((Map<?,?>)value,keys,depth+1);
            if(!text.isEmpty())return text;
        }
        return "";
    }
    // The web Leads importer stores the original CSV/Excel row in notes JSON.
    // Never treat plain discussion notes as a school address.
    private Map<?,?> importedNotes(Lead l){
        try{
            JsonNode node=json.readTree(str(l.getNotes()));
            if(node!=null&&node.isObject())return json.convertValue(node,Map.class);
        }catch(Exception ignored){}
        return Collections.emptyMap();
    }
    private String[] schoolAddressInfo(Lead l){
        Map<?,?> notes=importedNotes(l);
        // Current dynamic Leads row takes precedence over older import snapshots.
        String text=excelAddress(notes,ADDRESS_KEYS,0);
        if(!text.isEmpty())return new String[]{text,"CRM Leads / Excel row"};
        text=addressText(l.getSchoolAddress());
        if(!text.isEmpty())return new String[]{text,"CRM school address"};
        text=excelAddress(l.getExcelData(),ADDRESS_KEYS,0);
        if(!text.isEmpty())return new String[]{text,"Imported address"};
        text=excelAddress(notes,LOCATION_KEYS,0);
        if(!text.isEmpty())return new String[]{text,"CRM Leads / school location"};
        text=addressText(l.getSchoolCurrentLocation());
        if(!text.isEmpty())return new String[]{text,"CRM school location"};
        text=excelAddress(l.getExcelData(),LOCATION_KEYS,0);
        if(!text.isEmpty())return new String[]{text,"Imported school location"};
        return new String[]{"",""};
    }
    private static final Pattern UP_KEY=Pattern.compile("^\\s*up\\s*[-_ ]?\\s*(\\d{1,4})\\s*$",Pattern.CASE_INSENSITIVE);
    private void addUp(Map<Integer,String> map,String key,Object value){
        var m=UP_KEY.matcher(str(key));String text=str(value);
        if(m.matches()&&!text.isEmpty()&&!"null".equalsIgnoreCase(text))map.put(Integer.parseInt(m.group(1)),text);
    }
    private SortedMap<Integer,String> crmUps(Lead l){
        SortedMap<Integer,String> values=new TreeMap<>();
        addUp(values,"UP1",l.getUp1());addUp(values,"UP2",l.getUp2());addUp(values,"UP3",l.getUp3());
        addUp(values,"UP4",l.getUp4());addUp(values,"UP5",l.getUp5());
        if(l.getExcelData()!=null)l.getExcelData().forEach((k,v)->addUp(values,k,v));
        // The current notes JSON wins over an older imported Excel snapshot.
        try{
            JsonNode n=json.readTree(str(l.getNotes()));
            if(n!=null&&n.isObject())n.fields().forEachRemaining(e->{
                if(!e.getValue().isNull())addUp(values,e.getKey(),e.getValue().isTextual()?e.getValue().asText():e.getValue().toString());
            });
        }catch(Exception ignored){}
        return values;
    }
    private Map<String,Object> leadListView(Lead l){
        Map<String,Object> v=leadView(l);
        v.put("email",str(l.getEmail()));v.put("status",str(l.getStatus()));
        LinkedHashSet<String> phones=new LinkedHashSet<>();
        for(String phone:List.of(str(l.getMobile()),str(l.getPhoneNumber())))if(!phone.isBlank())phones.add(phone);
        if(l.getAdditionalMobiles()!=null)for(String phone:l.getAdditionalMobiles())if(!str(phone).isEmpty())phones.add(str(phone));
        phones.remove(str(v.get("phone")));v.put("extra",new ArrayList<>(phones));
        v.put("category",str(l.getCategory()));v.put("assignedTo",str(l.getAssignedTo()));
        v.put("tcNextRefollowupDate",str(l.getTcNextRefollowupDate()));
        v.put("meNextVisitDate",str(l.getMeNextVisitDate()));
        SortedMap<Integer,String> ups=crmUps(l);
        v.put("latestUp",ups.isEmpty()?"":ups.get(ups.lastKey()));
        v.put("latestUpKey",ups.isEmpty()?"":"UP"+ups.lastKey());
        return v;
    }
    private String assignedCaller(Document plan,Document school){
        String owner=str(school.get("assignedBy"));
        return owner.isBlank()?(plan==null?"":str(plan.get("telecaller"))):owner;
    }
    private boolean ownsAssignedLead(Authentication auth,Document plan,String leadId){
        if(!caller(auth)||plan==null)return false;
        String executive=str(plan.get("executive"));
        Document current=link(executive);
        return current!=null&&Objects.equals(auth.getName(),current.getString("telecaller"))&&
            schools(plan).stream().anyMatch(row->leadId.equals(str(row.get("leadId")))&&auth.getName().equals(assignedCaller(plan,row)));
    }
    private List<Document> liveSchoolSummaries(Authentication auth,Document plan){
        List<Document> saved=schools(plan);
        if(saved.isEmpty())return saved;
        List<String> ids=saved.stream().map(x->str(x.get("leadId"))).filter(x->!x.isEmpty()).distinct().toList();
        if(ids.isEmpty())return saved;
        Query q=Query.query(Criteria.where("leadId").in(ids));
        q.fields().exclude("activityHistory").exclude("callHistory");
        Map<String,Lead> current=new HashMap<>();
        for(Lead lead:mongo.find(q,Lead.class))current.put(lead.getLeadId(),lead);
        Telecaller t=admin(auth)?null:telecallers.findByUsername(auth.getName()).orElse(null);
        List<Document> result=new ArrayList<>();
        for(Document school:saved){
            Document row=new Document(school);
            row.put("assignedBy",assignedCaller(plan,school));
            Lead lead=current.get(str(school.get("leadId")));
            // A currently linked caller may read a lead in their own recorded assignment,
            // even if CRM district allocation changed later. Unassigned leads still require district access.
            if(lead!=null&&(admin(auth)||ownsAssignedLead(auth,plan,str(school.get("leadId")))||(t!=null&&eligible(lead,t)&&taskOwnerAllowed(lead,auth.getName()))))row.put("currentLead",leadListView(lead));
            result.add(row);
        }
        return result;
    }
    private String activityActorRole(String username,Map<String,String> cache){
        if(username.isBlank())return "";
        return cache.computeIfAbsent(username,u->{
            try{return accountRole(identities.loadUserByUsername(u));}
            catch(org.springframework.security.core.userdetails.UsernameNotFoundException ignored){return "";}
        });
    }
    @GetMapping("/lead-detail")
    public Map<String,Object> leadDetail(Authentication auth,@RequestParam String leadId,
            @RequestParam(defaultValue="") String executive,@RequestParam String day){
        require(admin(auth)||caller(auth));
        String d=date(day);
        if(str(leadId).isEmpty()||leadId.length()>200)throw fail(HttpStatus.BAD_REQUEST,"Invalid lead ID");
        if(!admin(auth)){
            if(executive.isBlank())throw fail(HttpStatus.BAD_REQUEST,"Choose your linked executive");
            mayView(auth,executive);
        }
        Document selectedPlan=executive.isBlank()?null:mongo.findById(planId(executive,d),Document.class,PLANS);
        boolean assigned=ownsAssignedLead(auth,selectedPlan,leadId);
        Lead l=leads.findByLeadId(leadId).orElse(null);
        if(!admin(auth)&&!assigned){
            boolean inherited=selectedPlan!=null&&schools(selectedPlan).stream().anyMatch(row->leadId.equals(str(row.get("leadId")))&&!auth.getName().equals(assignedCaller(selectedPlan,row)));
            require(l!=null&&eligible(l,callerRecord(auth.getName()))&&(!inherited||taskOwnerAllowed(l,auth.getName())));
        }
        Document snapshot=schools(selectedPlan).stream().filter(x->leadId.equals(str(x.get("leadId")))).findFirst().orElse(null);
        if(l==null&&snapshot==null)throw fail(HttpStatus.NOT_FOUND,"Lead no longer exists in CRM");
        // An authorized deleted lead still has its historical assignment snapshot.
        com.fasterxml.jackson.databind.node.ObjectNode detail=json.valueToTree(l==null?snapshot:l);
        detail.remove(List.of("id","excelRowKey","activityHistory"));
        if(l==null){detail.put("school",str(snapshot.get("name")));detail.put("schoolAddress",str(snapshot.get("address")));detail.put("mobile",str(snapshot.get("phone")));detail.put("district",str(snapshot.get("city")));}
        List<Map<String,Object>> tcAudit=new ArrayList<>(),otherAudit=new ArrayList<>();
        Map<String,String> actorRoles=new HashMap<>();
        if(l!=null&&l.getActivityHistory()!=null){
            List<LeadActivity> events=new ArrayList<>(l.getActivityHistory());
            events.removeIf(Objects::isNull);
            events.sort(Comparator.comparing(LeadActivity::getCreatedAt,Comparator.nullsLast(Comparator.reverseOrder())));
            for(LeadActivity event:events){
                String actorRole=activityActorRole(str(event.getUpdatedBy()),actorRoles);
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("id",str(event.getId()));row.put("type",str(event.getType()));
                row.put("source",str(event.getSource()));row.put("action",str(event.getAction()));
                row.put("field",str(event.getField()));row.put("previousValue",str(event.getPreviousValue()));
                row.put("newValue",str(event.getNewValue()));row.put("description",str(event.getDescription()));
                row.put("updatedBy",str(event.getUpdatedBy()));row.put("createdAt",event.getCreatedAt());row.put("currentActorRole",actorRole);
                // Legacy events can have an inaccurate source label. Never infer a role from UP text.
                if(Set.of("TELECALLER","TELE_CALLER").contains(actorRole))tcAudit.add(row);else otherAudit.add(row);
            }
        }
        List<Map<String,Object>> ups=new ArrayList<>();
        if(l!=null)crmUps(l).forEach((n,text)->ups.add(Map.of("field","UP"+n,"text",text)));
        // Field records are matched using the same immutable business lead ID as the mobile plan.
        // Admin may browse all executives assigned this lead on the chosen date.
        // A caller can only see the executive currently linked to that caller.
        Criteria criteria=Criteria.where("date").is(d).and("schools.leadId").is(leadId);
        if(!executive.isBlank())criteria=criteria.and("executive").is(executive);
        List<Document> plans=mongo.find(Query.query(criteria),Document.class,PLANS);
        List<Map<String,Object>> field=new ArrayList<>();
        Set<String> processed=new HashSet<>();
        for(Document p:plans){
            String e=str(p.get("executive"));
            if(e.isEmpty()||!processed.add(e))continue;
            mayView(auth,e);
            if(!admin(auth)&&!ownsAssignedLead(auth,p,leadId))continue;
            Set<String> schoolIds=new HashSet<>();
            for(Document s:schools(p))if(leadId.equals(str(s.get("leadId")))&&!str(s.get("id")).isEmpty())schoolIds.add(str(s.get("id")));
            if(schoolIds.isEmpty())continue;
            Map<String,Object> r=reportInternal(auth,e,d,false);
            @SuppressWarnings("unchecked") Map<String,List<JsonNode>> groups=(Map<String,List<JsonNode>>)r.get("records");
            List<Map<String,Object>> records=new ArrayList<>();
            for(String kind:List.of("history","visit-in","visit-out","visit-feedback")){
                for(JsonNode n:groups.getOrDefault(kind,List.of())){
                    if(!n.isObject()||!schoolIds.contains(n.path("schoolId").asText()))continue;
                    // Large GPS trails and asset bytes are not duplicated in the lead detail panel.
                    com.fasterxml.jackson.databind.node.ObjectNode data=n.deepCopy();
                    data.remove(List.of("track","route"));
                    records.add(Map.of("kind",kind,"data",data));
                }
            }
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("executive",e);row.put("telecaller",str(p.get("telecaller")));
            row.put("date",d);row.put("records",records);
            field.add(row);
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("lead",detail);result.put("summary",l==null?snapshot:leadListView(l));result.put("snapshotOnly",l==null);
        result.put("crmUpdates",ups);result.put("telecallerActivity",tcAudit);result.put("otherActivity",otherAudit);
        result.put("fieldUpdates",field);result.put("date",d);
        return result;
    }

    @GetMapping("/telecaller-activity")
    public List<Document> telecallerActivity(Authentication auth,@RequestParam String from,@RequestParam String to,
            @RequestParam(defaultValue="") String actor,@RequestParam(defaultValue="0") int page){
        require(admin(auth));LocalDate start=LocalDate.parse(date(from)),end=LocalDate.parse(date(to));
        if(start.isAfter(end)||java.time.temporal.ChronoUnit.DAYS.between(start,end)>366||page<0||page>10000)
            throw fail(HttpStatus.BAD_REQUEST,"Invalid date range or page");
        List<String> callers=directory().stream().filter(x->Set.of("TELECALLER","TELE_CALLER").contains(x.get("role")))
            .map(x->str(x.get("username"))).filter(x->actor.isBlank()||actor.equals(x)).toList();
        if(callers.isEmpty())return List.of();
        Date lower=Date.from(start.atStartOfDay(IST).toInstant()),upper=Date.from(end.plusDays(1).atStartOfDay(IST).toInstant());
        Document criteria=new Document("activityHistory.updatedBy",new Document("$in",callers))
            .append("activityHistory.createdAt",new Document("$gte",lower).append("$lt",upper));
        List<Document> stages=List.of(new Document("$match",criteria),new Document("$unwind","$activityHistory"),
            new Document("$match",criteria),new Document("$sort",new Document("activityHistory.createdAt",-1).append("_id",1).append("activityHistory.id",1)),
            new Document("$skip",page*100),new Document("$limit",100),
            new Document("$project",new Document("_id",0).append("leadId",1).append("school",1).append("name",1).append("district",1).append("activityHistory",1)));
        return mongo.getCollection(mongo.getCollectionName(Lead.class)).aggregate(stages).into(new ArrayList<>());
    }
    @GetMapping("/lead-districts")
    public List<String> leadDistricts(Authentication auth){
        require(caller(auth));
        return assignedDistricts(callerRecord(auth.getName()));
    }
    @GetMapping("/leads")
    public List<Map<String,Object>> available(Authentication auth,
            @RequestParam(defaultValue="") String search,
            @RequestParam(defaultValue="") String district,
            @RequestParam(defaultValue="0") int page,
            @RequestParam(defaultValue="") String actor){
        return availableSchools(auth,search,district,page,actor,false);
    }
    // Task Master uses the same district and school eligibility as daily field plans,
    // but does not allow a caller to assign another caller's allocated lead.
    public List<Map<String,Object>> taskSchools(Authentication auth,String search,int page){
        require(caller(auth));
        return availableSchools(auth,search,"",page,"",true);
    }
    public Map<String,Object> taskSchool(Authentication auth,String leadId){
        require(caller(auth));
        Lead lead=leads.findByLeadId(leadId).orElseThrow(()->fail(HttpStatus.NOT_FOUND,"School not found"));
        require(eligible(lead,callerRecord(auth.getName()))&&taskOwnerAllowed(lead,auth.getName()));
        Map<String,Object> row=leadView(lead);
        row.put("schoolId",schoolId(leadId));
        return row;
    }
    private boolean taskOwnerAllowed(Lead l,String caller){
        String assignee=str(l.getAssignedTo());
        return assignee.isEmpty()||"Unassigned".equalsIgnoreCase(assignee)||caller.equals(assignee);
    }
    private List<Map<String,Object>> availableSchools(Authentication auth,String search,String district,int page,String actor,boolean taskOnly){
        require(admin(auth)||caller(auth));
        boolean all=admin(auth);
        Telecaller t=all?null:callerRecord(auth.getName());
        List<String> districts=all?List.of():assignedDistricts(t);
        if(!all&&districts.isEmpty())return List.of();
        if(!district.isBlank()&&!all){
            districts=districts.stream().filter(d->d.equalsIgnoreCase(district.trim())).toList();
            require(!districts.isEmpty());
        }
        if(!actor.isBlank()&&!all)throw fail(HttpStatus.FORBIDDEN,"Actor filter is for admin only");
        if(actor.length()>200)throw fail(HttpStatus.BAD_REQUEST,"Invalid actor");
        if(page<0||page>10000||search.length()>200)throw fail(HttpStatus.BAD_REQUEST,"Invalid search or page");
        List<Criteria> filters=new ArrayList<>();
        if(!all)filters.add(Criteria.where("district").in(districts.stream().map(FieldTeamController::exactDistrict).toList()));
        else if(!district.isBlank())filters.add(Criteria.where("district").regex(exactDistrict(district.trim())));
        if(all&&!actor.isBlank())filters.add(Criteria.where("activityHistory.updatedBy").is(actor));
        if(taskOnly)filters.add(new Criteria().orOperator(Criteria.where("assignedTo").is(auth.getName()),
            Criteria.where("assignedTo").in(Arrays.asList(null,"","Unassigned")),
            Criteria.where("assignedTo").regex(Pattern.compile("^\\s*(?:Unassigned)?\\s*$",Pattern.CASE_INSENSITIVE))));
        filters.add(Criteria.where("leadId").regex(NONBLANK));
        filters.add(new Criteria().orOperator(
            Criteria.where("school").regex(NONBLANK),
            new Criteria().andOperator(Criteria.where("category").regex(SCHOOL_CATEGORY),Criteria.where("name").regex(NONBLANK))));
        if(!search.isBlank()){
            Pattern p=Pattern.compile(Pattern.quote(search.trim()),Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
            filters.add(new Criteria().orOperator(
                Criteria.where("school").regex(p),Criteria.where("name").regex(p),
                Criteria.where("schoolAddress").regex(p),Criteria.where("schoolCurrentLocation").regex(p),Criteria.where("leadId").regex(p),
                Criteria.where("district").regex(p),Criteria.where("area").regex(p),
                Criteria.where("mobile").regex(p),Criteria.where("phoneNumber").regex(p)));
        }
        Query q=Query.query(new Criteria().andOperator(filters.toArray(new Criteria[0])));
        q.with(org.springframework.data.domain.Sort.by("school","leadId","_id")).skip((long)page*150).limit(150);
        q.fields().exclude("activityHistory").exclude("callHistory");
        return mongo.find(q,Lead.class).stream().filter(l->all||eligible(l,t)).map(this::leadListView).toList();
    }
    private String planId(String e,String d){return e+"|"+d;}
    private String schoolId(String lead){return "lead-"+Base64.getUrlEncoder().withoutPadding().encodeToString(lead.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    private List<Document> schools(Document plan){return plan==null?List.of():plan.getList("schools",Document.class,List.of());}
    // The full postal address is authoritative; CRM allocation district may differ.
    // Never use a locality centroid or a partial/ambiguous address as a school entrance.
    @GetMapping("/status")
    public Map<String,Object> fieldTeamStatus(Authentication auth){
        require(admin(auth)||caller(auth));return Map.of("module","field-team","version",12,"ready",true,
            "geocodingKeyConfigured",FieldGeocodingConfig.configured(geocodingKey()));
    }
    private String geocodingCode(JsonNode root){
        String status=root.path("status").asText(root.path("error").path("status").asText(""));
        String raw=root.path("error_message").asText(root.path("error").path("message").asText(""));
        // Error details are used only internally for classification.
        if(root.path("error").path("details").isArray())raw+=" "+root.path("error").path("details").toString();
        return FieldGeocodingConfig.code(status,raw);
    }
    private String geocodingReason(JsonNode root){return FieldGeocodingConfig.message(geocodingCode(root));}
    private JsonNode queryGeocoding(String address) throws Exception {
        String key=geocodingKey();
        if(!FieldGeocodingConfig.configured(key))
            throw fail(HttpStatus.SERVICE_UNAVAILABLE,FieldGeocodingConfig.message("KEY_MISSING"));
        String url="https://maps.googleapis.com/maps/api/geocode/json?address="+
            java.net.URLEncoder.encode(address,java.nio.charset.StandardCharsets.UTF_8)+
            "&components=country%3AIN&key="+java.net.URLEncoder.encode(key,java.nio.charset.StandardCharsets.UTF_8);
        var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
        var response=geoHttp.send(req,java.net.http.HttpResponse.BodyHandlers.ofString());
        JsonNode root;
        try{root=json.readTree(response.body());}
        catch(Exception ex){throw fail(HttpStatus.BAD_GATEWAY,"Google Geocoding HTTP "+response.statusCode());}
        if(root==null||!root.isObject())throw fail(HttpStatus.BAD_GATEWAY,"Unexpected Google Geocoding response");
        if(response.statusCode()!=200&&!root.has("error")&&!root.has("status"))throw fail(HttpStatus.BAD_GATEWAY,"Google Geocoding HTTP "+response.statusCode());
        return root;
    }
    @GetMapping("/geocoding-status")
    public synchronized Map<String,Object> testGeocoding(Authentication auth){
        require(admin(auth)||caller(auth)); // Explicit operator check; shared cooldown prevents repeat paid requests.
        long now=System.currentTimeMillis();
        if(!lastGeoCheck.isEmpty()&&now-lastGeoCheckAt<15_000)return lastGeoCheck;
        String code;
        if(!FieldGeocodingConfig.configured(geocodingKey()))code="KEY_MISSING";
        else try{code=geocodingCode(queryGeocoding("Chennai, Tamil Nadu, India"));}
        catch(InterruptedException ex){Thread.currentThread().interrupt();code="GOOGLE_UNAVAILABLE";}
        catch(Exception ex){code="GOOGLE_UNAVAILABLE";}
        lastGeoCheck=Map.of("ok","OK".equals(code),"code",code,"message",FieldGeocodingConfig.message(code),"checkedAt",System.currentTimeMillis());
        lastGeoCheckAt=System.currentTimeMillis();return lastGeoCheck;
    }
    private void resolvePin(Document row){
        String label=str(row.get("name"));
        String address=str(row.get("address"));
        if(address.length()<12||address.equalsIgnoreCase(str(row.get("city")))||address.equalsIgnoreCase(str(row.get("area"))))
            throw fail(HttpStatus.UNPROCESSABLE_ENTITY,label+": detailed street address required. Correct the lead first.");
        try{
            JsonNode root=queryGeocoding(address);
            String status=root.path("status").asText();
            if(!"OK".equals(status)){
                HttpStatus code="ZERO_RESULTS".equals(status)?HttpStatus.UNPROCESSABLE_ENTITY:
                    Set.of("OVER_QUERY_LIMIT","OVER_DAILY_LIMIT").contains(status)?HttpStatus.TOO_MANY_REQUESTS:HttpStatus.BAD_GATEWAY;
                throw fail(code,label+": "+geocodingReason(root));
            }
            var postal=Pattern.compile("\\b[1-9][0-9]{5}\\b").matcher(address);
            String expectedPin=postal.find()?postal.group():"";
            List<JsonNode> matches=new ArrayList<>();
            for(JsonNode candidate:root.path("results")){
                if(candidate.path("partial_match").asBoolean(false))continue;
                String accuracy=candidate.path("geometry").path("location_type").asText();
                if(!Set.of("ROOFTOP","RANGE_INTERPOLATED").contains(accuracy))continue;
                boolean india=false,pinMatch=expectedPin.isEmpty();
                for(JsonNode part:candidate.path("address_components"))for(JsonNode type:part.path("types")){
                    if("country".equals(type.asText())&&"IN".equals(part.path("short_name").asText()))india=true;
                    if("postal_code".equals(type.asText())&&expectedPin.equals(part.path("long_name").asText()))pinMatch=true;
                }
                JsonNode loc=candidate.path("geometry").path("location");
                if(india&&pinMatch&&loc.path("lat").isNumber()&&loc.path("lng").isNumber()&&
                    loc.path("lat").asDouble()>=6&&loc.path("lat").asDouble()<=38&&loc.path("lng").asDouble()>=68&&loc.path("lng").asDouble()<=98)
                    matches.add(candidate);
            }
            if(matches.size()!=1)throw fail(HttpStatus.UNPROCESSABLE_ENTITY,label+": no unique street-level address match with the correct PIN. Correct the lead address and retry.");
            JsonNode match=matches.get(0),geometry=match.path("geometry"),loc=geometry.path("location");
            row.put("lat",loc.path("lat").asDouble());row.put("lng",loc.path("lng").asDouble());
            row.put("locationStatus","RESOLVED");row.put("locationSource","GOOGLE_GEOCODING");
            row.put("locationAccuracy",geometry.path("location_type").asText());
            row.put("formattedAddress",match.path("formatted_address").asText());
            row.put("locationResolvedAt",System.currentTimeMillis());
        }catch(ResponseStatusException ex){throw ex;}
        catch(InterruptedException ex){Thread.currentThread().interrupt();throw fail(HttpStatus.SERVICE_UNAVAILABLE,"Location lookup interrupted.");}
        catch(Exception ex){throw fail(HttpStatus.BAD_GATEWAY,"School geocoding unavailable. Retry after checking the server.");
        }
    }
    private boolean resolved(Document row){return "RESOLVED".equals(row.get("locationStatus"))&&row.get("lat") instanceof Number&&row.get("lng") instanceof Number;}
    // Server assignment coordinates are authoritative, not the phone's editable school cache.
    public Document assignedPin(String executive,String school,long at){
        Document p=mongo.findById(planId(executive,day(at)),Document.class,PLANS);
        Document row=schools(p).stream().filter(x->school.equals(x.getString("id"))).findFirst()
            .orElseThrow(()->fail(HttpStatus.UNPROCESSABLE_ENTITY,"School location has not been resolved by the assigning telecaller."));
        // A delayed offline check-in recorded BEFORE an address edit keeps its original geofence.
        List<Document> revisions=row.getList("pinRevisions",Document.class,List.of());
        for(Document revision:revisions){
            if(revision.get("validUntil") instanceof Number end && at<end.longValue()){
                row=revision;break;
            }
        }
        if(!resolved(row))throw fail(HttpStatus.UNPROCESSABLE_ENTITY,"School location has not been resolved by the assigning telecaller.");
        return row;
    }
    private boolean visitAlreadyRecorded(String executive,String school,String day){
        for(Document r:mongo.find(Query.query(Criteria.where("owner").is(executive).and("kind").in("visit-in","visit-out","history")),Document.class,RECORDS)){
            JsonNode n=payload(r);
            if(school.equals(n.path("schoolId").asText())&&day.equals(recordDate(n)))return true;
        }
        return false;
    }
    // A current linked caller may correct the destination of an exact pending assignment.
    // A separate district check is still required to change the shared CRM lead master.
    private boolean canCorrectAssignment(Authentication auth,Document plan,String executive,String d,String leadId){
        boolean exact=plan!=null&&executive.equals(str(plan.get("executive")))&&d.equals(str(plan.get("date")))&&
            schools(plan).stream().anyMatch(row->leadId.equals(str(row.get("leadId"))));
        if(!exact||d.compareTo(today())<0)return false;
        Document current=admin(auth)?null:link(executive);
        boolean own=admin(auth)||schools(plan).stream().anyMatch(row->leadId.equals(str(row.get("leadId")))&&auth.getName().equals(assignedCaller(plan,row)));
        return own&&FieldAssignmentAccess.mayCorrect(admin(auth),caller(auth),auth.getName(),current==null?null:current.getString("telecaller"),exact,true);
    }
    @PostMapping("/plans/{executive}/{day}/edit-address")
    public synchronized Map<String,Object> editAssignedAddress(Authentication auth,@PathVariable String executive,@PathVariable String day,@RequestBody Map<String,String> body){
        require(admin(auth)||caller(auth));mayView(auth,executive);String d=date(day);
        if(d.compareTo(today())<0)throw fail(HttpStatus.BAD_REQUEST,"Cannot edit a past assignment.");
        String id=str(body.get("leadId")),address=addressText(body.get("address"));
        if(address.length()<12||address.length()>500)throw fail(HttpStatus.BAD_REQUEST,"Enter a full street address, locality, city and PIN code (12–500 characters).");
        Document plan=mongo.findById(planId(executive,d),Document.class,PLANS);
        List<Document> rows=new ArrayList<>(schools(plan));
        Document prior=rows.stream().filter(x->id.equals(x.getString("leadId"))).findFirst().orElseThrow(()->fail(HttpStatus.NOT_FOUND,"Assigned school not found"));
        require(canCorrectAssignment(auth,plan,executive,d,id));
        if(visitAlreadyRecorded(executive,prior.getString("id"),d))throw fail(HttpStatus.CONFLICT,"A school visit is already recorded. Its original address cannot be changed.");
        Lead lead=leads.findByLeadId(id).orElse(null);
        Telecaller t=admin(auth)?null:telecallers.findByUsername(auth.getName()).orElse(null);
        boolean crmUpdated=FieldAssignmentAccess.mayUpdateMaster(admin(auth),lead!=null&&t!=null&&eligible(lead,t),lead!=null);
        if(address.equalsIgnoreCase(str(prior.get("city")))||address.equalsIgnoreCase(str(prior.get("area"))))throw fail(HttpStatus.BAD_REQUEST,"Enter a detailed street address, not only the city or area.");
        List<Document> revisions=new ArrayList<>(prior.getList("pinRevisions",Document.class,List.of()));
        if(revisions.size()>=50)throw fail(HttpStatus.CONFLICT,"Address revision limit reached. Contact the administrator.");
        long editedAt=System.currentTimeMillis();
        Document revision=new Document("validUntil",editedAt).append("locationStatus",prior.get("locationStatus"));
        if(resolved(prior)){revision.put("lat",prior.get("lat"));revision.put("lng",prior.get("lng"));}
        revisions.add(revision);
        // Preserve the Excel/notes data and other concurrent CRM updates. Canonical address is
        // updated in both the structured field and a JSON-imported row so old aliases cannot win.
        if(crmUpdated){
            Update change=new Update().set("schoolAddress",address).set("updatedAt",new Date());
            try{
                JsonNode note=json.readTree(str(lead.getNotes()));
                if(note instanceof com.fasterxml.jackson.databind.node.ObjectNode object){
                    List<String> addressFields=new ArrayList<>();
                    object.fieldNames().forEachRemaining(k->{if(ADDRESS_KEYS.contains(addressKey(k)))addressFields.add(k);});
                    for(String field:addressFields)object.put(field,address);
                    if(addressFields.isEmpty())object.put("School Address",address);
                    change.set("notes",json.writeValueAsString(object));
                }
            }catch(Exception ignored){/* plain discussion notes remain unchanged */}
            LeadActivity audit=new LeadActivity();
            audit.setId(UUID.randomUUID().toString());audit.setType("UPDATE");audit.setSource("FIELD_TEAM");audit.setAction("EDIT_ADDRESS");audit.setField("schoolAddress");
            audit.setPreviousValue(schoolAddressInfo(lead)[0]);audit.setNewValue(address);audit.setDescription("School address corrected from Field Team");audit.setUpdatedBy(auth.getName());audit.setCreatedAt(new Date());
            change.push("activityHistory",audit);
            Query leadQuery=Query.query(Criteria.where("leadId").is(id).and("notes").is(lead.getNotes()).and("schoolAddress").is(lead.getSchoolAddress()));
            if(mongo.updateFirst(leadQuery,change,Lead.class).getMatchedCount()!=1)throw fail(HttpStatus.CONFLICT,"Lead changed; refresh and retry.");
        }
        Document updated=new Document(prior);
        updated.put("address",address);updated.put("addressSource",crmUpdated?"CRM address edited by field team":"Assigned address corrected by linked telecaller");
        updated.put("crmAddressUpdated",crmUpdated);
        updated.put("addressEditedAt",editedAt);updated.put("addressEditedBy",auth.getName());updated.put("pinRevisions",revisions);
        for(String field:List.of("lat","lng","locationAccuracy","locationSource","formattedAddress","locationResolvedAt","locationError"))updated.remove(field);
        updated.put("locationStatus","NEEDS_RESOLUTION");
        rows.set(rows.indexOf(prior),updated);plan.put("schools",rows);plan.put("updatedAt",new Date());mongo.save(plan,PLANS);
        // Even on Google denial, persist the corrected text and explicitly invalidate old coordinates.
        Map<String,Object> result=new LinkedHashMap<>(resolveAssigned(auth,executive,d,Map.of("leadId",id)));
        result.put("crmUpdated",crmUpdated);
        if(!crmUpdated)result.put("addressNotice","Assigned school address saved. CRM master unchanged; ask Super Admin to update it if needed.");
        return result;
    }
    @PostMapping("/plans/{executive}/{day}/resolve-location")
    public synchronized Map<String,Object> resolveAssigned(Authentication auth,@PathVariable String executive,@PathVariable String day,@RequestBody Map<String,String> body){
        require(admin(auth)||caller(auth));mayView(auth,executive);String d=date(day);
        if(d.compareTo(today())<0)throw fail(HttpStatus.BAD_REQUEST,"Cannot change past assignments");
        Document plan=mongo.findById(planId(executive,d),Document.class,PLANS);
        String id=str(body.get("leadId"));
        List<Document> rows=new ArrayList<>(schools(plan));
        Document prior=rows.stream().filter(x->id.equals(x.getString("leadId"))).findFirst().orElseThrow(()->fail(HttpStatus.NOT_FOUND,"Assigned school not found"));
        require(canCorrectAssignment(auth,plan,executive,d,id));
        if(resolved(prior))return Map.of("saved",true,"resolved",true,"school",prior);
        if(visitAlreadyRecorded(executive,prior.getString("id"),d))throw fail(HttpStatus.CONFLICT,"A school visit is already recorded. Its original location cannot be changed.");
        Lead lead=leads.findByLeadId(id).orElse(null);
        Document updated=new Document(prior);
        if(lead!=null&&!updated.containsKey("addressEditedAt")){
            String[] address=schoolAddressInfo(lead);
            if(!address[0].isBlank()){updated.put("address",address[0]);updated.put("addressSource",address[1]);}
        }
        try{resolvePin(updated);updated.remove("locationError");}
        catch(ResponseStatusException ex){
            updated.remove("lat");updated.remove("lng");updated.put("locationStatus","NEEDS_RESOLUTION");
            updated.put("locationError",Objects.toString(ex.getReason(),"Geocoding unavailable"));
            rows.set(rows.indexOf(prior),updated);plan.put("schools",rows);plan.put("updatedAt",new Date());mongo.save(plan,PLANS);
            return Map.of("saved",true,"resolved",false,"school",updated,"message",updated.getString("locationError"),"retryBlocked",ex.getStatusCode().is5xxServerError()||ex.getStatusCode().value()==429);
        }
        rows.set(rows.indexOf(prior),updated);plan.put("schools",rows);plan.put("updatedAt",new Date());mongo.save(plan,PLANS);
        return Map.of("saved",true,"resolved",true,"school",updated);
    }
    @PostMapping("/plans/{executive}/{day}")
    public synchronized Map<String,Object> assign(Authentication auth,@PathVariable String executive,@PathVariable String day,@RequestBody JsonNode body){
        require(caller(auth));mayView(auth,executive);
        if(!"MARKETING_EXECUTIVE".equals(accountRole(account(executive))))throw fail(HttpStatus.BAD_REQUEST,"Not an executive");
        String d=date(day);if(d.compareTo(today())<0)throw fail(HttpStatus.BAD_REQUEST,"Cannot change past assignments");
        JsonNode ids=body.path("leadIds");if(!ids.isArray()||ids.isEmpty()||ids.size()>10)throw fail(HttpStatus.BAD_REQUEST,"Select 1 to 10 leads per location lookup");
        Telecaller t=callerRecord(auth.getName());
        Document old=mongo.findById(planId(executive,d),Document.class,PLANS);
        Map<String,Document> items=new LinkedHashMap<>();
        schools(old).forEach(x->{Document row=new Document(x);row.put("assignedBy",assignedCaller(old,x));items.put(row.getString("leadId"),row);});
        String outage=null;
        for(JsonNode id:ids){
            String leadId=id.asText("");
            Lead l=leads.findByLeadId(leadId).orElseThrow(()->fail(HttpStatus.NOT_FOUND,"Lead not found"));
            require(eligible(l,t));
            if(!items.containsKey(leadId)){
                Document row=new Document(leadView(l));row.put("id",schoolId(leadId));row.put("assignedAt",System.currentTimeMillis());row.put("assignedBy",auth.getName());
                if(outage!=null){row.put("locationStatus","NEEDS_RESOLUTION");row.put("locationError",outage);}
                else try{resolvePin(row);}catch(ResponseStatusException ex){
                    row.remove("lat");row.remove("lng");row.put("locationStatus","NEEDS_RESOLUTION");row.put("locationError",Objects.toString(ex.getReason(),"Geocoding unavailable"));
                    if(ex.getStatusCode().is5xxServerError()||ex.getStatusCode().value()==429)outage="Geocoding unavailable; retry address resolution after server configuration is corrected.";
                }
                items.put(leadId,row);
            }
        }
        if(items.size()>200)throw fail(HttpStatus.BAD_REQUEST,"Maximum 200 schools per day");
        mongo.save(new Document("_id",planId(executive,d)).append("executive",executive).append("date",d).append("telecaller",auth.getName()).append("schools",new ArrayList<>(items.values())).append("updatedAt",new Date()),PLANS);
        long unresolved=items.values().stream().filter(x->!resolved(x)).count();
        return Map.of("saved",true,"count",items.size(),"unresolved",unresolved);
    }
    // Fill missing destination addresses on today's already-assigned schools.
    // Read only: keep stable IDs, stored snapshots and any saved server pin.
    // Only use current CRM data while the assigning caller is still linked
    // and authorized for that lead's district.
    private List<Document> mobileSchoolAddresses(String executive,Document plan){
        List<Document> saved=schools(plan);
        if(saved.isEmpty())return saved;
        Document currentLink=link(executive);
        String callerName=currentLink==null?"":str(currentLink.get("telecaller"));
        if(callerName.isEmpty())return saved;
        Telecaller t=telecallers.findByUsername(callerName).orElse(null);
        if(t==null||!t.isEnabled())return saved;
        List<String> ids=saved.stream()
            .filter(x->callerName.equals(assignedCaller(plan,x))&&addressText(x.get("address")).isEmpty()&&x.get("lat")==null&&x.get("lng")==null)
            .map(x->str(x.get("leadId"))).filter(x->!x.isEmpty()).distinct().toList();
        if(ids.isEmpty())return saved;
        Query q=Query.query(Criteria.where("leadId").in(ids));
        q.fields().exclude("activityHistory").exclude("callHistory");
        Map<String,Lead> current=new HashMap<>();
        for(Lead lead:mongo.find(q,Lead.class))if(eligible(lead,t))current.put(lead.getLeadId(),lead);
        List<Document> result=new ArrayList<>();
        for(Document school:saved){
            Document row=new Document(school);
            Lead lead=current.get(str(row.get("leadId")));
            if(lead!=null&&callerName.equals(assignedCaller(plan,school))&&addressText(row.get("address")).isEmpty()&&row.get("lat")==null&&row.get("lng")==null){
                String[] address=schoolAddressInfo(lead);
                if(!address[0].isEmpty()){
                    row.put("address",address[0]);row.put("addressSource",address[1]);
                }
            }
            result.add(row);
        }
        return result;
    }
    @GetMapping("/mine")
    public Map<String,Object> mine(Authentication auth){
        require(role(auth,"MARKETING_EXECUTIVE"));
        String d=today();Document p=mongo.findById(planId(auth.getName(),d),Document.class,PLANS);
        List<Document> rows=mobileSchoolAddresses(auth.getName(),p).stream().map(x->{
            Document row=new Document(x);
            row.remove("pinRevisions");
            if(!resolved(row)){row.remove("lat");row.remove("lng");row.put("locationStatus","NEEDS_RESOLUTION");}
            return row;
        }).toList();
        return Map.of("date",d,"schools",rows,"telecaller",Optional.ofNullable(link(auth.getName())).map(x->x.getString("telecaller")).orElse(""));
    }
    // Old offline events before linking remain compatible. New linked-account check-ins
    // cannot bypass the assigned-school check merely by changing workflowVersion.
    public void validateCheckin(String executive,String school,long at,int version){
        Document l=rawLink(executive);
        Date since=l==null?null:Optional.ofNullable(l.getDate("linkedAt")).orElse(l.getDate("updatedAt"));
        if(version>=5 || (l!=null && (since==null || at>=since.getTime())))requireAssigned(executive,school,at);
    }
    // Used by the existing write endpoint for assigned-school check-ins.
    public void requireAssigned(String executive,String school,long at){
        if(at<=0||at>System.currentTimeMillis()+300000)throw fail(HttpStatus.BAD_REQUEST,"Invalid assignment check-in timestamp");
        Document p=mongo.findById(planId(executive,day(at)),Document.class,PLANS);
        if(schools(p).stream().noneMatch(x->Objects.equals(x.getString("id"),school)))throw fail(HttpStatus.FORBIDDEN,"School not assigned for this date");
    }
    @GetMapping("/overview/{day}")
    public List<Map<String,Object>> overview(Authentication auth,@PathVariable String day){
        require(admin(auth));String d=date(day);
        List<Map<String,Object>> rows=new ArrayList<>();
        for(Map<String,Object> p:directory()){
            if(!"MARKETING_EXECUTIVE".equals(p.get("role")))continue;
            String e=(String)p.get("username");
            Map<String,Object> r=reportInternal(auth,e,d,false);
            Document l=link(e);
            Map<String,Object> row=new LinkedHashMap<>(p);
            row.put("telecaller",l==null?"":l.getString("telecaller"));
            for(String k:List.of("assigned","visited","completed","pending","updates","missingUpdates","distanceKm","distanceFinal","lastPointAt"))row.put(k,r.get(k));
            @SuppressWarnings("unchecked") Map<String,List<JsonNode>> records=(Map<String,List<JsonNode>>)r.get("records");
            row.put("attendanceIn",records.getOrDefault("attendance-in",List.of()).size());
            row.put("attendanceOut",records.getOrDefault("attendance-out",List.of()).size());
            rows.add(row);
        }
        return rows;
    }
    private Map<String,Object> workProfile(String executive){
        Map<String,Object> v=new LinkedHashMap<>();
        try{
            UserDetails u=account(executive);v.putAll(person(u));
            Employee e=employees.findByUsername(executive).orElse(null);
            Document extra=e==null?null:mongo.findById(e.getId(),Document.class,"employee_profiles");
            Document fallback=null;
            if(e==null&&u instanceof User x)fallback=mongo.findById("user:"+x.getId(),Document.class,"field_account_profiles");
            if(e==null&&u instanceof Telecaller x)fallback=mongo.findById("field:"+x.getId(),Document.class,"field_account_profiles");
            if(e!=null){v.put("mobile",str(e.getPhone()));v.put("district",str(e.getAssignedDistrict()));}
            if(u instanceof Telecaller x){
                v.putIfAbsent("mobile",str(x.getMobile()));v.putIfAbsent("empId",str(x.getEmployeeId()));
                v.putIfAbsent("district",x.getDistricts()==null?"":String.join(", ",x.getDistricts()));
            }
            if(extra!=null)for(String k:List.of("empId","vehicle","joined","manager"))v.put(k,str(extra.get(k)));
            if(fallback!=null)for(String k:List.of("name","mobile","district","empId","vehicle","joined","manager"))if(fallback.containsKey(k))v.put(k,str(fallback.get(k)));
        }catch(ResponseStatusException ignored){v.put("username",executive);}
        return v;
    }
    private JsonNode payload(Document d){try{return json.readTree(d.getString("payload"));}catch(Exception e){throw fail(HttpStatus.INTERNAL_SERVER_ERROR,"Invalid stored field record");}}
    String recordDate(JsonNode n){
        try{
            if(n.path("dayIn").isNumber())return day(n.path("dayIn").asLong());
            if(n.path("date").isTextual()&&n.path("date").asText().matches("\\d{4}-\\d{2}-\\d{2}"))return n.path("date").asText();
            if(n.path("inAt").isNumber())return day(n.path("inAt").asLong());
            if(n.path("at").isNumber())return day(n.path("at").asLong());
            if(n.path("at").isTextual())return day(Instant.parse(n.path("at").asText()).toEpochMilli());
        }catch(Exception ignored){}
        return "";
    }
    private long millis(JsonNode node){
        try {return node.isNumber()?node.asLong():Instant.parse(node.asText()).toEpochMilli();}
        catch(Exception e){return 0;}
    }
    private Double nonnegative(JsonNode node){
        try {double value=Double.parseDouble(node.asText());return Double.isFinite(value)&&value>=0?value:null;}
        catch(Exception e){return null;}
    }
    // Only called by authenticated executive's own /field/workdays endpoint.
    List<Map<String,Object>> workdays(String executive){
        TreeMap<Long,Map<String,Object>> shifts=new TreeMap<>(Comparator.reverseOrder());
        List<Document> all=mongo.find(Query.query(Criteria.where("owner").is(executive).and("kind").in("attendance-in","attendance-out","gps")),Document.class,RECORDS);
        for(Document r:all){
            String k=r.getString("kind");JsonNode n=payload(r);
            if(!"attendance-in".equals(k))continue;
            long shift=n.path("dayIn").asLong();if(shift<=0)shift=millis(n.path("at"));if(shift<=0)continue;
            Map<String,Object> row=shifts.computeIfAbsent(shift,x->new LinkedHashMap<>());row.put("dayIn",shift);row.put("final",false);
            Double start=nonnegative(n.path("startKm"));if(start!=null)row.put("startKm",start);
        }
        for(Document r:all){
            String k=r.getString("kind");JsonNode n=payload(r);long shift=n.path("dayIn").asLong();
            if(!"gps".equals(k)||shift<=0)continue;
            Map<String,Object> row=shifts.computeIfAbsent(shift,x->new LinkedHashMap<>());row.put("dayIn",shift);row.putIfAbsent("final",false);
            Double km=nonnegative(n.path("totalKm"));if(km!=null)row.merge("totalDistanceKm",km,(a,b)->Math.max(((Number)a).doubleValue(),((Number)b).doubleValue()));
            for(JsonNode p:n.path("points")){long t=p.path("t").asLong();if(t>0)row.merge("lastPointAt",t,(a,b)->Math.max(((Number)a).longValue(),((Number)b).longValue()));}
        }
        // When old checkout lacks dayIn, associate only with the latest prior recorded shift.
        for(Document r:all){
            if(!"attendance-out".equals(r.getString("kind")))continue;JsonNode n=payload(r);
            long finish=millis(n.path("at"));if(finish<=0)continue;
            long shift=n.path("dayIn").asLong();
            if(shift<=0){shift=shifts.keySet().stream().filter(x->x<=finish&&day(x).equals(day(finish))).findFirst().orElse(0L);}
            if(shift<=0||finish<shift)continue;
            Map<String,Object> row=shifts.computeIfAbsent(shift,x->new LinkedHashMap<>());row.put("dayIn",shift);
            if(row.get("dayOut") instanceof Number prev && prev.longValue()>finish)continue;
            row.put("dayOut",finish);row.put("final",true);
            Double km=nonnegative(n.path("totalDistanceKm"));if(km==null)km=nonnegative(n.path("kmGps"));
            if(km!=null)row.put("totalDistanceKm",km);
            for(String field:List.of("startKm","endKm","gpsGapCount","pointCount","visitsCompleted")){
                Double v=nonnegative(n.path(field));if(v!=null)row.put(field,v);
            }
            if(n.path("distanceBreakdown").isArray())row.put("distanceBreakdown",n.path("distanceBreakdown"));
        }
        return new ArrayList<>(shifts.values());
    }
    // Pair records by visit ID, not school ID. A second visit to the same school is a separate visit.
    private List<Map<String,Object>> visitTimings(List<Document> all,String start,String end){
        Map<String,Map<String,JsonNode>> byVisit=new LinkedHashMap<>();
        for(Document record:all){
            String kind=record.getString("kind");
            if(!Set.of("history","visit-in","visit-out","visit-feedback").contains(kind))continue;
            JsonNode n=payload(record);
            String id=n.path("visitId").asText(n.path("vid").asText(str(record.get("recordId"))));
            if(id.isBlank())continue;
            byVisit.computeIfAbsent(id,x->new LinkedHashMap<>()).put(kind,n);
        }
        List<Map<String,Object>> result=new ArrayList<>();
        for(var entry:byVisit.entrySet()){
            Map<String,JsonNode> parts=entry.getValue();
            JsonNode empty=json.createObjectNode(),hist=parts.getOrDefault("history",empty),in=parts.getOrDefault("visit-in",empty),out=parts.getOrDefault("visit-out",empty),feedback=parts.getOrDefault("visit-feedback",empty);
            if(hist.isEmpty()&&in.isEmpty()&&out.isEmpty())continue;
            long inAt=millis(in.path("at")),outAt=millis(out.path("at"));
            if(inAt<=0)inAt=millis(hist.path("inAt"));
            if(outAt<=0)outAt=millis(hist.path("outAt"));
            String d=recordDate(in);if(d.isBlank())d=recordDate(hist);if(d.isBlank())d=recordDate(out);
            if(d.compareTo(start)<0||d.compareTo(end)>0)continue;
            String school=hist.path("schoolId").asText(in.path("schoolId").asText(out.path("schoolId").asText()));
            String how=out.path("how").asText(hist.path("how").asText(""));
            String status=outAt>0?("auto".equalsIgnoreCase(how)||"auto".equals(hist.path("status").asText())?"auto":"completed"):"in_progress";
            Map<String,Object> row=new LinkedHashMap<>();
            row.put("id",entry.getKey());row.put("vid",entry.getKey());row.put("date",d);row.put("schoolId",school);row.put("schoolName",hist.path("schoolName").asText(in.path("schoolName").asText(out.path("schoolName").asText(""))));
            row.put("inAt",inAt);row.put("outAt",outAt);
            // A stored duration alone cannot establish the exact start or end timestamp.
            row.put("durationMs",inAt>0&&outAt>=inAt?outAt-inAt:null);
            Double travel=nonnegative(out.path("travelKm")),atSchool=nonnegative(out.path("atSchoolKm"));
            row.put("travelKm",travel!=null?travel:nonnegative(hist.path("travelKm")));row.put("atSchoolKm",atSchool!=null?atSchool:nonnegative(hist.path("atSchoolKm")));
            row.put("status",status);row.put("how",how);
            boolean saved="SAVED".equals(feedback.path("updateStatus").asText())||"SAVED".equals(hist.path("updateStatus").asText())||"SAVED".equals(out.path("updateStatus").asText());
            row.put("updateStatus",saved?"SAVED":hist.path("updateStatus").asText(out.path("updateStatus").asText("")));
            row.put("updateMissingAtCheckout",out.path("updateMissingAtCheckout").asBoolean(false)||hist.path("updateMissingAtCheckout").asBoolean(false));
            row.put("feedback",hist.path("feedback"));
            result.add(row);
        }
        result.sort(Comparator.comparing((Map<String,Object> r)->((Number)r.get("inAt")).longValue()).reversed());
        return result;
    }
    @GetMapping("/period/{executive}")
    public Map<String,Object> period(Authentication auth,@PathVariable String executive,@RequestParam String from,@RequestParam String to){
        mayView(auth,executive);String start=date(from),end=date(to);
        if(start.compareTo(end)>0||java.time.temporal.ChronoUnit.DAYS.between(LocalDate.parse(start),LocalDate.parse(end))>366)
            throw fail(HttpStatus.BAD_REQUEST,"Choose a period of up to one year.");
        List<Map<String,Object>> shifts=workdays(executive).stream()
            .filter(x->{String d=day(((Number)x.get("dayIn")).longValue());return d.compareTo(start)>=0&&d.compareTo(end)<=0;}).toList();
        List<Document> all=mongo.find(Query.query(Criteria.where("owner").is(executive).and("kind").in("history","visit-in","visit-out","visit-feedback")),Document.class,RECORDS);
        List<Map<String,Object>> visitRows=visitTimings(all,start,end);
        Map<String,Map<String,String>> planNames=new HashMap<>();
        for(Document plan:mongo.find(Query.query(Criteria.where("executive").is(executive).and("date").gte(start).lte(end)),Document.class,PLANS)){
            Map<String,String> names=new HashMap<>();for(Document school:schools(plan))names.put(str(school.get("id")),str(school.get("name")));
            planNames.put(str(plan.get("date")),names);
        }
        for(Map<String,Object> visit:visitRows)if(str(visit.get("schoolName")).isBlank()){
            String id=str(visit.get("schoolId"));visit.put("schoolName",planNames.getOrDefault(str(visit.get("date")),Map.of()).getOrDefault(id,id));
        }
        long completed=visitRows.stream().filter(v->((Number)v.get("outAt")).longValue()>0).count();
        double total=0;long known=0;
        for(Map<String,Object> row:shifts){if(row.get("totalDistanceKm") instanceof Number v){total+=v.doubleValue();known++;}}
        Map<String,Object> response=new LinkedHashMap<>();
        response.put("from",start);response.put("to",end);response.put("shifts",shifts);response.put("visits",visitRows);
        response.put("completedVisits",completed);response.put("distanceKm",known==0?null:total);
        response.put("shiftsWithDistance",known);return response;
    }

    private static final String SCHOOL_REQUESTS="field_school_requests_v1";
    private List<String> schoolDistricts(String executive){
        Document l=link(executive);if(l==null)return List.of();
        return telecallers.findByUsername(str(l.get("telecaller"))).filter(Telecaller::isEnabled).map(this::assignedDistricts).orElse(List.of());
    }
    @GetMapping("/school-requests/mine")
    public Map<String,Object> mySchoolRequests(Authentication auth){
        require(role(auth,"MARKETING_EXECUTIVE"));
        return Map.of("districts",schoolDistricts(auth.getName()),"items",mongo.find(Query.query(Criteria.where("executive").is(auth.getName())).with(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC,"createdAt")),Document.class,SCHOOL_REQUESTS));
    }
    @GetMapping("/school-requests")
    public Map<String,Object> schoolRequests(Authentication auth,@RequestParam(defaultValue="") String executive,@RequestParam(defaultValue="") String from,@RequestParam(defaultValue="") String to,@RequestParam(defaultValue="ALL") String status,@RequestParam(defaultValue="0") int page){
        require(admin(auth)||caller(auth));Criteria c;
        if(page<0||page>10000||!Set.of("ALL","PENDING","APPROVED","REJECTED","PROCESSING").contains(status))throw fail(HttpStatus.BAD_REQUEST,"Invalid submission filter");
        if(!executive.isBlank()){mayView(auth,executive);c=Criteria.where("executive").is(executive);}
        else if(admin(auth))c=new Criteria();
        else c=Criteria.where("executive").in(mongo.find(Query.query(Criteria.where("telecaller").is(auth.getName())),Document.class,LINKS).stream().map(x->x.getString("_id")).toList());
        if(!from.isBlank()&&!to.isBlank())c.and("date").gte(date(from)).lte(date(to));
        if(!"ALL".equals(status))c.and("status").is(status);
        long total=mongo.count(Query.query(c),SCHOOL_REQUESTS);
        return Map.of("items",mongo.find(Query.query(c).with(org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC,"createdAt","_id")).skip((long)page*50).limit(50),Document.class,SCHOOL_REQUESTS),"total",total,"page",page);
    }
    @PostMapping("/school-requests/mine")
    public synchronized Document addSchoolRequest(Authentication auth,@RequestBody Map<String,String> body){
        require(role(auth,"MARKETING_EXECUTIVE"));String e=auth.getName(),id=str(body.get("id")),mode=str(body.get("mode"));
        if(!id.matches("[A-Za-z0-9_-]{8,100}")||!Set.of("DIRECT","REVIEW").contains(mode))throw fail(HttpStatus.BAD_REQUEST,"Invalid school request");
        String pk=e+"|"+id;
        Document existing=mongo.findById(pk,Document.class,SCHOOL_REQUESTS);
        if(existing!=null)return existing;
        String name=str(body.get("name")),contact=str(body.get("contact")),phone=str(body.get("phone")),address=str(body.get("address")),district=str(body.get("district")),notes=str(body.get("notes"));
        if(name.isBlank()||name.length()>180||contact.isBlank()||contact.length()>150||!phone.matches("\\+?[0-9]{10,15}")||address.length()<12||address.length()>500||notes.length()>1500)throw fail(HttpStatus.BAD_REQUEST,"Enter valid school name, contact name, phone, full address and notes");
        String canonical=schoolDistricts(e).stream().filter(x->x.equalsIgnoreCase(district)).findFirst().orElseThrow(()->fail(HttpStatus.FORBIDDEN,"Select a district assigned to your telecaller"));
        Document req=new Document("_id",pk).append("executive",e).append("id",id).append("mode",mode).append("name",name).append("contact",contact).append("phone",phone).append("address",address).append("district",canonical).append("notes",notes).append("date",today()).append("createdAt",new Date()).append("status","PENDING");
        try{mongo.insert(req,SCHOOL_REQUESTS);}catch(org.springframework.dao.DuplicateKeyException ex){return mongo.findById(pk,Document.class,SCHOOL_REQUESTS);}
        if("DIRECT".equals(mode))return approveSchoolRequest(req,e);
        return req;
    }
    @PatchMapping("/school-requests")
    public synchronized Document decideSchool(Authentication auth,@RequestBody Map<String,String> body){
        require(admin(auth)||caller(auth));String executive=str(body.get("executive"));mayView(auth,executive);
        String id=str(body.get("id"));if(!id.matches("[A-Za-z0-9_-]{8,100}"))throw fail(HttpStatus.BAD_REQUEST,"Invalid request ID");
        Document req=mongo.findById(executive+"|"+id,Document.class,SCHOOL_REQUESTS);
        if(req==null)throw fail(HttpStatus.NOT_FOUND,"School request not found");
        if(!"PENDING".equals(req.getString("status")))throw fail(HttpStatus.CONFLICT,"School already reviewed or processing");
        String decision=str(body.get("status"));if("APPROVED".equals(decision)){
            String corrected=str(body.get("address"));
            if(!corrected.isEmpty()&&!corrected.equals(req.getString("address"))){
                if(corrected.length()<12||corrected.length()>500)throw fail(HttpStatus.BAD_REQUEST,"Enter a full corrected school address");
                var changed=mongo.updateFirst(Query.query(Criteria.where("_id").is(req.get("_id")).and("status").is("PENDING").and("address").is(req.getString("address"))),new Update().set("address",corrected).set("originalAddress",req.getString("address")).set("addressEditedBy",auth.getName()),SCHOOL_REQUESTS);
                if(changed.getModifiedCount()!=1)throw fail(HttpStatus.CONFLICT,"Request changed; refresh");
                req.put("address",corrected);
            }
            return approveSchoolRequest(req,auth.getName());
        }
        if(!"REJECTED".equals(decision))throw fail(HttpStatus.BAD_REQUEST,"Choose approve or reject");
        String note=str(body.get("note"));if(note.length()>500)throw fail(HttpStatus.BAD_REQUEST,"Review note too long");
        var update=mongo.updateFirst(Query.query(Criteria.where("_id").is(req.get("_id")).and("status").is("PENDING")),new Update().set("status","REJECTED").set("reviewedBy",auth.getName()).set("reviewedAt",new Date()).set("reviewNote",note),SCHOOL_REQUESTS);
        if(update.getModifiedCount()!=1)throw fail(HttpStatus.CONFLICT,"Another reviewer updated this request");
        return mongo.findById(req.get("_id"),Document.class,SCHOOL_REQUESTS);
    }
    private Document approveSchoolRequest(Document req,String reviewer){
        String e=req.getString("executive"),district=req.getString("district");
        if(schoolDistricts(e).stream().noneMatch(district::equalsIgnoreCase))throw fail(HttpStatus.FORBIDDEN,"School district no longer assigned to this telecaller");
        String callerName=link(e).getString("telecaller"),d=today();
        Object pk=req.get("_id");
        // Resolve before changing state. Failed lookup stays pending and can be retried by the reviewer.
        String leadId="MESCH"+UUID.nameUUIDFromBytes(str(pk).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-","");
        Query duplicate=Query.query(Criteria.where("leadId").ne(leadId).and("school").regex(exactDistrict(req.getString("name"))).and("district").regex(exactDistrict(district)).and("schoolAddress").regex(exactDistrict(req.getString("address"))));
        if(mongo.exists(duplicate,Lead.class)){
            mongo.updateFirst(Query.query(Criteria.where("_id").is(pk).and("status").is("PENDING")),new Update().set("locationError","Matching school already exists in CRM. Assign the existing lead instead of creating a duplicate."),SCHOOL_REQUESTS);
            return mongo.findById(pk,Document.class,SCHOOL_REQUESTS);
        }
        Document row=new Document("leadId",leadId).append("id",schoolId(leadId)).append("name",req.getString("name")).append("contact",req.getString("contact")).append("phone",req.getString("phone")).append("address",req.getString("address")).append("city",district).append("area","").append("extra",List.of()).append("addressSource","Mobile school submission").append("assignedAt",System.currentTimeMillis()).append("assignedBy",callerName);
        try{resolvePin(row);}catch(ResponseStatusException ex){
            mongo.updateFirst(Query.query(Criteria.where("_id").is(pk).and("status").is("PENDING")),new Update().set("locationError",Objects.toString(ex.getReason(),"Location unavailable")),SCHOOL_REQUESTS);
            return mongo.findById(pk,Document.class,SCHOOL_REQUESTS);
        }
        var claim=mongo.updateFirst(Query.query(Criteria.where("_id").is(pk).and("status").is("PENDING")),new Update().set("status","PROCESSING"),SCHOOL_REQUESTS);
        if(claim.getModifiedCount()!=1)throw fail(HttpStatus.CONFLICT,"Another reviewer updated this request");
        try{
            Document plan=mongo.findById(planId(e,d),Document.class,PLANS);
            if(schools(plan).size()>=200&&schools(plan).stream().noneMatch(x->leadId.equals(x.getString("leadId"))))throw fail(HttpStatus.BAD_REQUEST,"Daily school limit reached");
            Lead lead=leads.findByLeadId(leadId).orElse(null);
            if(lead==null){
                lead=new Lead();lead.setLeadId(leadId);lead.setSchool(req.getString("name"));lead.setName(req.getString("contact"));lead.setMobile(req.getString("phone"));lead.setPhoneNumber(req.getString("phone"));lead.setSchoolAddress(req.getString("address"));lead.setDistrict(district);lead.setCategory("School");lead.setStatus("New");lead.setAssignedTo(callerName);lead.setAssignedDate(d);lead.setSource("Marketing Executive");lead.setNotes(req.getString("notes"));lead.setCreatedAt(new Date());lead.setUpdatedAt(new Date());
                LeadActivity audit=new LeadActivity();audit.setId(UUID.randomUUID().toString());audit.setType("CREATE");audit.setSource("FIELD_TEAM");audit.setAction("ADD_SCHOOL");audit.setField("school");audit.setNewValue(req.getString("name"));audit.setDescription("School submitted by "+e+"; approved/assigned by "+reviewer);audit.setUpdatedBy(reviewer);audit.setCreatedAt(new Date());lead.getActivityHistory().add(audit);
                leads.save(lead);
            }
            if(plan==null){try{mongo.insert(new Document("_id",planId(e,d)).append("executive",e).append("date",d).append("telecaller",callerName).append("schools",new ArrayList<Document>()).append("updatedAt",new Date()),PLANS);}catch(org.springframework.dao.DuplicateKeyException ignored){}}
            mongo.updateFirst(Query.query(Criteria.where("_id").is(planId(e,d)).and("schools.leadId").ne(leadId)),new Update().push("schools",row).set("updatedAt",new Date()),PLANS);
            mongo.updateFirst(Query.query(Criteria.where("_id").is(pk).and("status").is("PROCESSING")),new Update().set("status","APPROVED").set("leadId",leadId).set("assignedDate",d).set("lat",row.get("lat")).set("lng",row.get("lng")).set("formattedAddress",row.get("formattedAddress")).set("reviewedBy",reviewer).set("reviewedAt",new Date()).unset("locationError"),SCHOOL_REQUESTS);
        }catch(RuntimeException ex){
            // Deterministic lead ID and conditional plan insert make retry safe even after a partial write.
            mongo.updateFirst(Query.query(Criteria.where("_id").is(pk).and("status").is("PROCESSING")),new Update().set("status","PENDING").set("locationError","Assignment could not be completed. Retry from school requests."),SCHOOL_REQUESTS);
            throw ex;
        }
        return mongo.findById(pk,Document.class,SCHOOL_REQUESTS);
    }
    @GetMapping("/attendance/{executive}")
    public Map<String,Object> attendanceCalendar(Authentication auth,@PathVariable String executive,@RequestParam String from,@RequestParam String to){
        if(role(auth,"MARKETING_EXECUTIVE"))require(auth.getName().equals(executive));else mayView(auth,executive);
        return attendanceCalendar(executive,from,to);
    }
    @GetMapping("/my-attendance")
    public Map<String,Object> myAttendanceCalendar(Authentication auth,@RequestParam String from,@RequestParam String to){
        require(role(auth,"MARKETING_EXECUTIVE"));return attendanceCalendar(auth.getName(),from,to);
    }
    private Map<String,Object> attendanceCalendar(String executive,String from,String to){
        LocalDate start=LocalDate.parse(date(from)),end=LocalDate.parse(date(to));
        if(end.isBefore(start)||java.time.temporal.ChronoUnit.DAYS.between(start,end)>365)throw fail(HttpStatus.BAD_REQUEST,"Choose up to one year");
        List<Document> records=mongo.find(Query.query(Criteria.where("owner").is(executive).and("kind").in("attendance-in","attendance-out","leave")),Document.class,RECORDS);
        TreeMap<Long,Long> shifts=new TreeMap<>();
        List<JsonNode> approved=new ArrayList<>();
        LocalDate enrolled=null;
        Document l=rawLink(executive);
        if(l!=null){Date t=l.getDate("linkedAt");if(t==null)t=l.getDate("updatedAt");if(t!=null)enrolled=t.toInstant().atZone(IST).toLocalDate();}
        for(Document r:records){
            JsonNode n=payload(r);String kind=r.getString("kind");
            if("leave".equals(kind)&&"APPROVED".equals(leaveStatus(n)))approved.add(n);
            if(!"attendance-in".equals(kind))continue;
            long in=millis(n.path("at"));if(in<=0)continue;shifts.put(in,0L);
            LocalDate d=LocalDate.parse(day(in));if(enrolled==null||d.isBefore(enrolled))enrolled=d;
        }
        for(Document r:records){
            if(!"attendance-out".equals(r.getString("kind")))continue;
            JsonNode n=payload(r);long out=millis(n.path("at")),in=n.path("dayIn").asLong();
            if(out<=0)continue;
            if(in<=0){Long candidate=shifts.floorKey(out);if(candidate!=null&&day(candidate).equals(day(out)))in=candidate;}
            if(shifts.containsKey(in)&&out>=in)shifts.merge(in,out,Math::max);
        }
        Map<String,List<FieldAttendancePolicy.Shift>> grouped=new HashMap<>();
        shifts.forEach((in,out)->grouped.computeIfAbsent(day(in),x->new ArrayList<>()).add(new FieldAttendancePolicy.Shift(in,out)));
        List<Map<String,Object>> rows=new ArrayList<>();long now=System.currentTimeMillis();
        for(LocalDate d=start;!d.isAfter(end);d=d.plusDays(1)){
            String key=d.toString();List<String> types=approved.stream().filter(n->n.path("from").asText().compareTo(key)<=0&&n.path("to").asText().compareTo(key)>=0&&!n.path("from").asText().isBlank()).map(n->n.path("type").asText()).distinct().sorted().toList();
            rows.add(FieldAttendancePolicy.row(d,grouped.getOrDefault(key,List.of()),types,now,enrolled));
        }
        return Map.of("days",rows,"fullHours",9,"halfHours",4.5,"startTime","09:30","endTime","18:30","timezone","Asia/Kolkata");
    }
    private String leaveStatus(JsonNode n){String status=n.path("status").asText("PENDING").toUpperCase(Locale.ROOT);return Set.of("APPROVED","REJECTED","PENDING").contains(status)?status:"PENDING";}
    private Map<String,Object> leaveRow(Document record){
        JsonNode data=payload(record);Map<String,Object> row=new LinkedHashMap<>();
        row.put("id",record.getString("recordId"));row.put("executive",record.getString("owner"));
        for(String f:List.of("type","from","to","reason","permissionFrom","permissionTo","reviewedBy","reviewedRole","reviewedAt","reviewNote"))row.put(f,data.path(f).asText(""));
        row.put("status",leaveStatus(data));row.put("at",millis(data.path("at")));
        return row;
    }
    @GetMapping("/leaves")
    public Map<String,Object> leaves(Authentication auth,@RequestParam(defaultValue="") String executive,
            @RequestParam(defaultValue="ALL") String status,@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="") String from,@RequestParam(defaultValue="") String to){
        require(admin(auth)||caller(auth));
        if(page<0||page>10000||!Set.of("ALL","APPROVED","REJECTED","PENDING").contains(status))throw fail(HttpStatus.BAD_REQUEST,"Invalid leave filters");
        List<String> allowed;
        if(!executive.isBlank()){mayView(auth,executive);allowed=List.of(executive);}
        else if(admin(auth)){allowed=null;}
        else {allowed=mongo.find(Query.query(Criteria.where("telecaller").is(auth.getName())),Document.class,LINKS).stream().map(x->str(x.get("_id"))).toList();}
        Criteria criteria=Criteria.where("kind").is("leave");if(allowed!=null)criteria.and("owner").in(allowed);
        List<Map<String,Object>> rows=allowed!=null&&allowed.isEmpty()?List.of():mongo.find(Query.query(criteria),Document.class,RECORDS).stream()
            .map(this::leaveRow).sorted(Comparator.comparing((Map<String,Object> r)->((Number)r.get("at")).longValue()).reversed().thenComparing(r->str(r.get("id")))).toList();
        if(!from.isBlank()&&!to.isBlank()){
            String first=date(from),last=date(to);
            if(first.compareTo(last)>0)throw fail(HttpStatus.BAD_REQUEST,"Invalid date range");
            rows=rows.stream().filter(x->!str(x.get("from")).isBlank()&&str(x.get("from")).compareTo(last)<=0&&str(x.get("to")).compareTo(first)>=0).toList();
        }
        long pending=rows.stream().filter(x->"PENDING".equals(x.get("status"))).count();
        List<Map<String,Object>> filtered=rows.stream().filter(x->"ALL".equals(status)||status.equals(x.get("status"))).toList();
        int start=Math.min(filtered.size(),page*50),end=Math.min(filtered.size(),start+50);
        return Map.of("items",filtered.subList(start,end),"total",filtered.size(),"pending",pending,"page",page);
    }
    @PatchMapping("/leaves/{executive}/{id}")
    public Map<String,Object> reviewLeave(Authentication auth,@PathVariable String executive,@PathVariable String id,@RequestBody Map<String,String> body){
        require(admin(auth)||caller(auth));mayView(auth,executive);
        if(id==null||!id.matches("[A-Za-z0-9_-]{1,160}"))throw fail(HttpStatus.BAD_REQUEST,"Invalid leave ID");
        String status=str(body.get("status")),note=str(body.get("note"));
        if(!Set.of("APPROVED","REJECTED").contains(status)||note.length()>500)throw fail(HttpStatus.BAD_REQUEST,"Invalid leave decision or note");
        Document old=mongo.findOne(Query.query(Criteria.where("owner").is(executive).and("kind").is("leave").and("recordId").is(id)),Document.class,RECORDS);
        if(old==null)throw fail(HttpStatus.NOT_FOUND,"Leave request not found");
        JsonNode prior=payload(old);
        if(!"PENDING".equals(leaveStatus(prior)))throw fail(HttpStatus.CONFLICT,"Leave already reviewed. Refresh to see the decision.");
        com.fasterxml.jackson.databind.node.ObjectNode data=prior.deepCopy();
        data.put("status",status);data.put("reviewedBy",auth.getName());data.put("reviewedRole",role(auth,"SUPER_ADMIN")?"SUPER_ADMIN":admin(auth)?"ADMIN":"TELECALLER");
        data.put("reviewedAt",Instant.now().toString());data.put("reviewNote",note);
        // Compare the exact original payload: concurrent reviewers cannot overwrite each other's decision.
        var result=mongo.updateFirst(Query.query(Criteria.where("_id").is(old.get("_id")).and("owner").is(executive).and("kind").is("leave").and("payload").is(old.getString("payload"))),
            new org.springframework.data.mongodb.core.query.Update().set("payload",data.toString()).set("updatedAt",new Date()),RECORDS);
        if(result.getModifiedCount()!=1)throw fail(HttpStatus.CONFLICT,"Another reviewer updated this request. Refresh.");
        old.put("payload",data.toString());return leaveRow(old);
    }
    // Lightweight work-day tracking; includes complete chronological accepted trail within a bounded response.
    @GetMapping("/tracking/{executive}/{day}")
    public Map<String,Object> tracking(Authentication auth,@PathVariable String executive,@PathVariable String day){
        mayView(auth,executive);String d=date(day);
        Criteria selection=Criteria.where("owner").is(executive).and("kind").in("gps","attendance-in","attendance-out")
            .orOperator(Criteria.where("recordDay").is(d),Criteria.where("recordDay").exists(false));
        List<Document> source=mongo.find(Query.query(selection),Document.class,RECORDS);
        TreeMap<Long,Map<String,Object>> points=new TreeMap<>();
        TreeMap<Long,Double> km=new TreeMap<>(),finalKm=new TreeMap<>();
        Set<Long> starts=new HashSet<>(),ends=new HashSet<>();
        int rejected=0;
        for(Document r:source)if("attendance-in".equals(r.getString("kind"))){
            JsonNode n=payload(r);if(d.equals(recordDate(n))){long shift=n.path("dayIn").asLong();if(shift<=0)shift=millis(n.path("at"));if(shift>0)starts.add(shift);}
        }
        for(Document r:source){
            JsonNode n=payload(r);if(!d.equals(recordDate(n)))continue;
            String kind=r.getString("kind");long shift=n.path("dayIn").asLong();if(shift<=0)shift=millis(n.path("at"));
            if("attendance-in".equals(kind)){if(shift>0)starts.add(shift);continue;}
            if("attendance-out".equals(kind)){
                long end=millis(n.path("at"));
                if(shift>0&&n.path("dayIn").isNumber())ends.add(shift);
                else if(end>0){long prev=starts.stream().filter(x->x<=end).mapToLong(Long::longValue).max().orElse(0);if(prev>0){shift=prev;ends.add(prev);}}
                Double total=nonnegative(n.path("totalDistanceKm"));if(total==null)total=nonnegative(n.path("kmGps"));
                if(shift>0&&total!=null)finalKm.put(shift,total);
                continue;
            }
            if(shift<=0)continue;
            Double total=nonnegative(n.path("totalKm"));if(total!=null)km.merge(shift,total,Math::max);
            for(JsonNode p:n.path("points")){
                long t=p.path("t").asLong();double lat=p.path("lat").asDouble(Double.NaN),lng=p.path("lng").asDouble(Double.NaN);
                if(t<shift||t>System.currentTimeMillis()+60000||!Double.isFinite(lat)||!Double.isFinite(lng)||Math.abs(lat)>90||Math.abs(lng)>180){rejected++;continue;}
                Map<String,Object> point=new LinkedHashMap<>();
                point.put("t",t);point.put("shift",shift);point.put("lat",lat);point.put("lng",lng);
                point.put("acc",nonnegative(p.path("acc")));point.put("speedKmh",nonnegative(p.path("speedKmh")));point.put("heading",nonnegative(p.path("heading")));
                point.put("gap",p.path("gap").asBoolean(false));point.put("distanceM",nonnegative(p.path("distanceM")));
                point.put("phase",p.path("ph").asText("transit"));point.put("visitId",p.path("vid").asText(""));
                points.put(t,point);
            }
        }
        km.putAll(finalKm);
        long newestShift=starts.stream().mapToLong(Long::longValue).max().orElse(0);
        boolean active=newestShift>0&&!ends.contains(newestShift);
        Map<String,Object> response=new LinkedHashMap<>();
        response.put("date",d);response.put("executive",executive);response.put("serverAt",System.currentTimeMillis());
        response.put("distanceKm",km.isEmpty()?null:km.values().stream().mapToDouble(Double::doubleValue).sum());
        response.put("shiftOpen",active);response.put("openShift",active?newestShift:null);response.put("shiftCount",starts.size());response.put("distanceFinal",!km.isEmpty()&&!active&&finalKm.keySet().containsAll(km.keySet()));
        response.put("pointCount",points.size());response.put("rejectedPoints",rejected);
        response.put("firstPoint",points.isEmpty()?null:points.firstEntry().getValue());
        response.put("lastPoint",points.isEmpty()?null:points.lastEntry().getValue());
        // 12,000 is enough for an approximately 10h shift at one point per 3 seconds.
        // If a longer day exceeds the cap, omit oldest points, disclose this, keep total distance.
        int count=points.size();while(points.size()>12000)points.pollFirstEntry();
        response.put("truncated",count>points.size());response.put("points",new ArrayList<>(points.values()));return response;
    }
    @GetMapping("/report/{executive}/{day}")
    public Map<String,Object> report(Authentication auth,@PathVariable String executive,@PathVariable String day){
        return reportInternal(auth,executive,day,true);
    }
    private Map<String,Object> reportInternal(Authentication auth,String executive,String day,boolean includeLiveLeads){
        mayView(auth,executive);
        String d=date(day);
        Document plan=mongo.findById(planId(executive,d),Document.class,PLANS);
        List<Document> all=mongo.find(Query.query(Criteria.where("owner").is(executive).and("kind").in("attendance-in","attendance-out","history","visit-in","visit-out","visit-feedback","gps")),Document.class,RECORDS);
        Map<String,List<JsonNode>> groups=new LinkedHashMap<>();
        Set<String> visited=new HashSet<>(), completed=new HashSet<>(), updated=new HashSet<>();
        // feedback may not contain a date, so join by visit ID from that day's history/check-in
        Set<String> visitIds=new HashSet<>();
        for(Document r:all){JsonNode n=payload(r);if(recordDate(n).equals(d)&&Set.of("history","visit-in","visit-out").contains(r.getString("kind")))visitIds.add(r.getString("recordId"));}
        Map<Long,Double> km=new HashMap<>(); Map<Long,Double> finalKm=new HashMap<>();
        JsonNode latestPoint=null;long latestAt=0;
        TreeMap<Long,JsonNode> recentPoints=new TreeMap<>();
        for(Document r:all){
            JsonNode n=payload(r);String k=r.getString("kind");
            if(!recordDate(n).equals(d)&&!(Set.of("history","visit-in","visit-out","visit-feedback").contains(k)&&visitIds.contains(r.getString("recordId"))))continue;
            if("gps".equals(k)){
                long shift=n.path("dayIn").asLong(); if(n.path("totalKm").isNumber())km.merge(shift,n.path("totalKm").asDouble(),Math::max);
                for(JsonNode p:n.path("points")){
                    long t=p.path("t").asLong();
                    if(t<=0)continue;
                    recentPoints.put(t,p);if(recentPoints.size()>500)recentPoints.pollFirstEntry();
                    if(t>latestAt){latestAt=t;latestPoint=p;}
                }
                continue;
            }
            groups.computeIfAbsent(k,x->new ArrayList<>()).add(n);
            String school=n.path("schoolId").asText("");
            if(!school.isEmpty()){
                if(Set.of("visit-in","history","visit-out").contains(k))visited.add(school);
                if("visit-out".equals(k)||("history".equals(k)&&Set.of("completed","auto").contains(n.path("status").asText())))completed.add(school);
                if("visit-feedback".equals(k)&&"SAVED".equals(n.path("updateStatus").asText()))updated.add(school);
                if("history".equals(k)&&"SAVED".equals(n.path("updateStatus").asText()))updated.add(school);
            }
            if("attendance-out".equals(k)){
                JsonNode v=n.path("totalDistanceKm");if(!v.isNumber())v=n.path("kmGps");
                try{double x=Double.parseDouble(v.asText());if(Double.isFinite(x)&&x>=0)finalKm.put(n.path("dayIn").asLong(),x);}catch(Exception ignored){}
            }
        }
        km.putAll(finalKm);double total=km.values().stream().mapToDouble(Double::doubleValue).sum();
        Set<String> assigned=new HashSet<>();schools(plan).forEach(x->assigned.add(x.getString("id")));
        long done=completed.stream().filter(assigned::contains).count();
        Map<String,Object> response=new LinkedHashMap<>();
        // Normalize late feedback state for the dashboard without erasing the original audit flag.
        Set<String> savedVisits=new HashSet<>();
        for(JsonNode n:groups.getOrDefault("visit-feedback",List.of()))if("SAVED".equals(n.path("updateStatus").asText()))savedVisits.add(n.path("visitId").asText());
        Set<String> missingVisits=new HashSet<>();
        for(String kind:List.of("history","visit-out"))for(JsonNode n:groups.getOrDefault(kind,List.of())){
            String vid=n.path("visitId").asText(n.path("vid").asText());
            if(savedVisits.contains(vid)&&n instanceof com.fasterxml.jackson.databind.node.ObjectNode o)o.put("updateStatus","SAVED");
            if(!vid.isEmpty()&&n.path("updateMissingAtCheckout").asBoolean(false)&&!"SAVED".equals(n.path("updateStatus").asText()))missingVisits.add(vid);
        }
        response.put("visitTimings",visitTimings(all,d,d));
        response.put("date",d);response.put("executive",executive);response.put("profile",workProfile(executive));response.put("schools",includeLiveLeads?liveSchoolSummaries(auth,plan):schools(plan));response.put("records",groups);
        response.put("assigned",assigned.size());response.put("visited",visited.size());response.put("completed",done);response.put("pending",assigned.size()-done);response.put("updates",updated.size());response.put("missingUpdates",missingVisits.size());
        response.put("distanceKm",km.isEmpty()?null:total);response.put("lastPoint",latestPoint);response.put("lastPointAt",latestAt);
        response.put("recentGpsPoints",new ArrayList<>(recentPoints.values()));
        response.put("distanceFinal",!km.isEmpty()&&finalKm.keySet().containsAll(km.keySet()));
        return response;
    }
    @GetMapping("/photo/{executive}/{id}")
    public Map<String,String> photo(Authentication auth,@PathVariable String executive,@PathVariable String id){
        mayView(auth,executive);
        if(!id.matches("[A-Za-z0-9_-]{1,160}"))throw fail(HttpStatus.BAD_REQUEST,"Invalid photo ID");
        String key=Base64.getUrlEncoder().withoutPadding().encodeToString(executive.getBytes(java.nio.charset.StandardCharsets.UTF_8))+":asset:"+id;
        Document doc=mongo.findById(key,Document.class,ASSETS);
        if(doc==null)throw fail(HttpStatus.NOT_FOUND,"Photo not synced");
        return Map.of("base64",Base64.getEncoder().encodeToString(doc.get("bytes",Binary.class).getData()));
    }
}
