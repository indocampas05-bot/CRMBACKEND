package com.indocrm.indocrm.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.indocrm.indocrm.model.Payment;
import com.indocrm.indocrm.repository.PaymentRepository;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.query.*;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/task-master")
public class TaskMasterController {
    private static final String TASKS="field_tasks_v1", LINKS="field_team_links_v1";
    private static final ZoneId IST=ZoneId.of("Asia/Kolkata");
    private static final Set<String> TYPES=Set.of("VISIT","FOLLOW_UP","PAYMENT_COLLECTION");
    private static final Set<String> STATES=Set.of("PENDING","IN_PROGRESS","COMPLETED","CANCELLED","OVERDUE");
    private final MongoTemplate mongo;
    private final FieldTeamController field;
    private final ObjectMapper json;
    private final PaymentRepository payments;
    private final UserDetailsService identities;
    public TaskMasterController(MongoTemplate mongo,FieldTeamController field,ObjectMapper json,PaymentRepository payments,UserDetailsService identities){
        this.mongo=mongo;this.field=field;this.json=json;this.payments=payments;this.identities=identities;
    }
    private static String str(Object v){return Objects.toString(v,"").trim();}
    private static ResponseStatusException fail(HttpStatus status,String message){return new ResponseStatusException(status,message);}
    private static void require(boolean ok){if(!ok)throw fail(HttpStatus.FORBIDDEN,"Not authorized for this task");}
    private static boolean role(Authentication a,String... roles){return a!=null&&a.isAuthenticated()&&a.getAuthorities().stream().anyMatch(x->Arrays.stream(roles).anyMatch(r->("ROLE_"+r).equals(x.getAuthority())));}
    private static boolean admin(Authentication a){return role(a,"SUPER_ADMIN","ADMIN");}
    private static boolean caller(Authentication a){return role(a,"TELECALLER","TELE_CALLER");}
    private static boolean executive(Authentication a){return role(a,"MARKETING_EXECUTIVE");}
    private static String today(){return LocalDate.now(IST).toString();}
    private static String date(String value){try{return LocalDate.parse(value).toString();}catch(Exception e){throw fail(HttpStatus.BAD_REQUEST,"Use YYYY-MM-DD date");}}
    private static String value(JsonNode body,String key,int max,boolean required){
        String v=str(body.path(key).asText(""));
        if(v.length()>max||required&&v.isBlank())throw fail(HttpStatus.BAD_REQUEST,"Invalid "+key);
        return v;
    }
    private String name(String username){
        try{
            UserDetails u=identities.loadUserByUsername(username);
            if(u instanceof com.indocrm.indocrm.model.User x)return str(x.getFullName()).isBlank()?username:x.getFullName();
            if(u instanceof com.indocrm.indocrm.model.Telecaller x)return str(x.getFullName()).isBlank()?username:x.getFullName();
            if(u instanceof com.indocrm.indocrm.model.Employee x)return str(x.getFullName()).isBlank()?username:x.getFullName();
        }catch(UsernameNotFoundException ignored){}
        return username;
    }
    private static long cents(Double amount){
        if(amount==null||!Double.isFinite(amount)||amount<=0)return 0;
        try{return BigDecimal.valueOf(amount).movePointRight(2).setScale(0,RoundingMode.HALF_UP).longValueExact();}
        catch(ArithmeticException ex){throw fail(HttpStatus.BAD_REQUEST,"Payment amount exceeds supported range");}
    }
    private static long amount(JsonNode body,String field){
        try{
            BigDecimal n=new BigDecimal(body.path(field).asText(""));
            long p=n.movePointRight(2).longValueExact();
            if(p<0||p>100000000000L)throw new ArithmeticException();
            return p;
        }catch(Exception e){throw fail(HttpStatus.BAD_REQUEST,"Enter a valid "+field+" (maximum two decimal places)");}
    }
    private static long money(Document task,String key){Object n=task.get(key);return n instanceof Number x?x.longValue():0;}
    private static double rupees(long p){return p/100.0;}
    private static boolean active(String status){return "PENDING".equals(status)||"IN_PROGRESS".equals(status);}
    private static String effective(Document d){String status=d.getString("status");return active(status)&&d.getString("scheduledDate").compareTo(today())<0?"OVERDUE":status;}
    private static Document view(Document d){
        Document row=new Document(d);
        row.put("id",d.getString("_id"));row.remove("_id");
        row.put("effectiveStatus",effective(d));
        row.put("expectedAmount",rupees(money(d,"expectedPaisa")));
        row.put("collectedAmount",rupees(money(d,"collectedPaisa")));
        return row;
    }
    private static Document event(String by,String status,String note,long collected){return new Document("by",by).append("status",status).append("note",note).append("collectedAmount",rupees(collected)).append("at",System.currentTimeMillis());}
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String,String>> error(ResponseStatusException ex){return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message",Objects.toString(ex.getReason(),"Request failed")));}
    @GetMapping("/options")
    public Map<String,Object> options(Authentication auth){return field.directory(auth);}
    @GetMapping("/schools")
    public List<Map<String,Object>> schools(Authentication auth,@RequestParam(defaultValue="") String search,@RequestParam(defaultValue="0") int page){return field.taskSchools(auth,search,page);}
    @GetMapping("/payment-due")
    public List<Map<String,Object>> due(Authentication auth,@RequestParam String leadId){
        field.taskSchool(auth,leadId);
        return payments.findByLeadId(leadId).stream().filter(p->cents(p.getBalanceAmount())>0)
            .map(p->Map.<String,Object>of("paymentId",p.getId(),"balance",rupees(cents(p.getBalanceAmount())),"date",str(p.getPaymentDate()),"total",rupees(cents(p.getTotalAmount())))).toList();
    }
    @GetMapping
    public Map<String,Object> list(Authentication auth,
        @RequestParam(defaultValue="") String telecaller,@RequestParam(defaultValue="") String executive,
        @RequestParam(defaultValue="") String from,@RequestParam(defaultValue="") String to,
        @RequestParam(defaultValue="") String search,@RequestParam(defaultValue="") String type,
        @RequestParam(defaultValue="") String status,@RequestParam(defaultValue="0") int page){
        require(admin(auth)||caller(auth)||executive(auth));
        if(page<0||page>10000||search.length()>200||telecaller.length()>200||executive.length()>200||
           !type.isBlank()&&!TYPES.contains(type)||!status.isBlank()&&!STATES.contains(status))throw fail(HttpStatus.BAD_REQUEST,"Invalid filter");
        List<Criteria> base=new ArrayList<>();
        if(caller(auth))base.add(Criteria.where("assignedBy").is(auth.getName()));
        if(executive(auth))base.add(Criteria.where("executive").is(auth.getName()));
        if(!telecaller.isBlank())base.add(Criteria.where("assignedBy").is(telecaller));
        if(!executive.isBlank())base.add(Criteria.where("executive").is(executive));
        if(!from.isBlank())base.add(Criteria.where("scheduledDate").gte(date(from)));
        if(!to.isBlank())base.add(Criteria.where("scheduledDate").lte(date(to)));
        if(!from.isBlank()&&!to.isBlank()&&from.compareTo(to)>0)throw fail(HttpStatus.BAD_REQUEST,"Invalid date range");
        if(!type.isBlank())base.add(Criteria.where("type").is(type));
        if(!search.isBlank()){
            Pattern p=Pattern.compile(Pattern.quote(search),Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
            base.add(new Criteria().orOperator(Criteria.where("school").regex(p),Criteria.where("leadId").regex(p),Criteria.where("district").regex(p),Criteria.where("telecallerName").regex(p),Criteria.where("executiveName").regex(p)));
        }
        Map<String,Long> counts=new LinkedHashMap<>();
        for(String state:List.of("PENDING","IN_PROGRESS","OVERDUE","COMPLETED","CANCELLED")){
            List<Criteria> c=new ArrayList<>(base);c.add(statusFilter(state));
            counts.put(state,mongo.count(query(c),TASKS));
        }
        if(!status.isBlank())base.add(statusFilter(status));
        Query q=query(base);
        long total=mongo.count(q,TASKS);
        q.with(Sort.by(Sort.Order.desc("scheduledDate"),Sort.Order.asc("scheduledTime"),Sort.Order.desc("createdAt"),Sort.Order.asc("_id"))).skip((long)page*50).limit(50);
        return Map.of("tasks",mongo.find(q,Document.class,TASKS).stream().map(TaskMasterController::view).toList(),"counts",counts,"total",total,"today",today(),"page",page,"pageSize",50);
    }
    private static Query query(List<Criteria> criteria){return criteria.isEmpty()?new Query():Query.query(new Criteria().andOperator(criteria.toArray(new Criteria[0])));}
    private static Criteria statusFilter(String state){
        if("OVERDUE".equals(state))return new Criteria().andOperator(Criteria.where("status").in("PENDING","IN_PROGRESS"),Criteria.where("scheduledDate").lt(today()));
        if(active(state))return new Criteria().andOperator(Criteria.where("status").is(state),Criteria.where("scheduledDate").gte(today()));
        return Criteria.where("status").is(state);
    }
    @PostMapping
    public synchronized Document create(Authentication auth,@RequestBody JsonNode body){
        require(caller(auth));
        String tc=auth.getName(),exec=value(body,"executive",200,true),leadId=value(body,"leadId",200,true);
        String type=value(body,"type",40,true),day=date(value(body,"scheduledDate",20,true)),time=value(body,"scheduledTime",5,false),notes=value(body,"notes",2000,false);
        if(!TYPES.contains(type)||day.compareTo(today())<0)throw fail(HttpStatus.BAD_REQUEST,"Choose a valid task type and today or a future date");
        if(!time.isBlank()&&!time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))throw fail(HttpStatus.BAD_REQUEST,"Use HH:mm time");
        Document link=mongo.findById(exec,Document.class,LINKS);
        require(link!=null&&tc.equals(link.getString("telecaller")));
        Map<String,Object> school=field.taskSchool(auth,leadId);
        String paymentId="";long expected=0;
        if("PAYMENT_COLLECTION".equals(type)){
            paymentId=value(body,"paymentId",200,true);
            Payment p=payments.findById(paymentId).orElseThrow(()->fail(HttpStatus.NOT_FOUND,"Payment record not found"));
            if(!leadId.equals(p.getLeadId())||cents(p.getBalanceAmount())<=0)throw fail(HttpStatus.BAD_REQUEST,"Selected school does not have this pending payment");
            expected=amount(body,"expectedAmount");
            if(expected<=0||expected>cents(p.getBalanceAmount()))throw fail(HttpStatus.BAD_REQUEST,"Collection amount must be positive and cannot exceed current pending balance");
            // Reserve active collections for this payment to avoid over-allocation.
            List<Document> existing=mongo.find(Query.query(Criteria.where("paymentId").is(paymentId).and("status").in("PENDING","IN_PROGRESS")),Document.class,TASKS);
            long reserved=existing.stream().mapToLong(d->money(d,"expectedPaisa")).sum();
            if(expected+reserved>cents(p.getBalanceAmount()))throw fail(HttpStatus.CONFLICT,"Pending amount is already allocated to an active collection task");
        }
        String unique=exec+"\n"+leadId+"\n"+day+"\n"+type+"\n"+paymentId;
        String id=UUID.nameUUIDFromBytes(unique.getBytes(StandardCharsets.UTF_8)).toString();
        Document prior=mongo.findById(id,Document.class,TASKS);
        if(prior!=null)throw fail(HttpStatus.CONFLICT,"A matching task already exists for this executive, school, date and type");
        // Reuse existing assignment workflow: school appears in mobile Assigned Schools on this date.
        Map<String,Object> plan=field.assign(auth,exec,day,json.createObjectNode().set("leadIds",json.createArrayNode().add(leadId)));
        long now=System.currentTimeMillis();
        Document d=new Document("_id",id).append("leadId",leadId).append("schoolId",school.get("schoolId"))
            .append("school",school.get("name")).append("address",school.get("address")).append("district",school.get("city"))
            .append("contact",school.get("contact")).append("phone",school.get("phone"))
            .append("assignedBy",tc).append("telecallerName",name(tc)).append("executive",exec).append("executiveName",name(exec))
            .append("type",type).append("scheduledDate",day).append("scheduledTime",time).append("notes",notes)
            .append("paymentId",paymentId).append("expectedPaisa",expected).append("collectedPaisa",0L)
            .append("status","PENDING").append("completionNotes","").append("createdAt",now).append("updatedAt",now).append("version",0L)
            .append("history",List.of(event(tc,"PENDING",notes,0)));
        try{mongo.insert(d,TASKS);}catch(DuplicateKeyException e){throw fail(HttpStatus.CONFLICT,"Task already exists");}
        Document result=view(d);result.put("planUnresolved",plan.get("unresolved"));return result;
    }
    @PutMapping("/{id}/status")
    public Document update(Authentication auth,@PathVariable String id,@RequestBody JsonNode body){
        Document d=mongo.findById(id,Document.class,TASKS);
        if(d==null)throw fail(HttpStatus.NOT_FOUND,"Task not found");
        boolean assigned=executive(auth)&&auth.getName().equals(d.getString("executive"));
        boolean owner=caller(auth)&&auth.getName().equals(d.getString("assignedBy"));
        String next=value(body,"status",30,true),note=value(body,"note",2000,false),current=d.getString("status");
        if("CANCELLED".equals(next))require(owner||admin(auth));else require(assigned);
        if(!active(current))throw fail(HttpStatus.CONFLICT,"This task is already closed");
        if(!Set.of("IN_PROGRESS","COMPLETED","CANCELLED").contains(next))throw fail(HttpStatus.BAD_REQUEST,"Invalid task status");
        if(assigned&&d.getString("scheduledDate").compareTo(today())>0)throw fail(HttpStatus.BAD_REQUEST,"Task is scheduled for a future date");
        if(("COMPLETED".equals(next)||"CANCELLED".equals(next))&&note.isBlank())throw fail(HttpStatus.BAD_REQUEST,"Please enter remarks");
        long collected=money(d,"collectedPaisa");
        if(assigned&&"PAYMENT_COLLECTION".equals(d.getString("type"))){
            if(body.hasNonNull("collectedAmount")){long reported=amount(body,"collectedAmount");if(reported<collected||reported>money(d,"expectedPaisa"))throw fail(HttpStatus.BAD_REQUEST,"Reported cumulative amount must be between previous amount and target");collected=reported;}
            if("COMPLETED".equals(next)&&collected!=money(d,"expectedPaisa"))throw fail(HttpStatus.BAD_REQUEST,"Collect the assigned amount before marking completed. Report partial collection as In Progress.");
        }
        long version;
        try{version=body.path("version").asLong(-1);}catch(Exception ex){version=-1;}
        if(version!=money(d,"version"))throw fail(HttpStatus.CONFLICT,"Task changed. Refresh before updating.");
        long now=System.currentTimeMillis();
        Update update=new Update().set("status",next).set("updatedAt",now).set("completionNotes",note).set("collectedPaisa",collected).inc("version",1L)
            .push("history",event(auth.getName(),next,note,collected));
        if("COMPLETED".equals(next))update.set("completedAt",now);
        Document saved=mongo.findAndModify(Query.query(Criteria.where("_id").is(id).and("version").is(version).and("status").is(current)),update,FindAndModifyOptions.options().returnNew(true),Document.class,TASKS);
        if(saved==null)throw fail(HttpStatus.CONFLICT,"Task changed. Refresh before updating.");
        return view(saved);
    }
}
