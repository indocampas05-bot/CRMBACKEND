package com.indocrm.indocrm.controller;

import java.time.*;
import java.util.*;

/** IST workday, 09:30–18:30. Recorded attendance intervals, not GPS or school visit time. */
public final class FieldAttendancePolicy {
    public static final ZoneId IST=ZoneId.of("Asia/Kolkata");
    public static final long FULL=9*60*60*1000L, HALF=FULL/2;
    public record Shift(long in,long out){}
    public static Map<String,Object> row(LocalDate d,List<Shift> shifts,List<String> approved,long now,LocalDate enrolled){
        long start=d.atStartOfDay(IST).toInstant().toEpochMilli(),end=d.plusDays(1).atStartOfDay(IST).toInstant().toEpochMilli();
        long cutoff=d.atTime(18,30).atZone(IST).toInstant().toEpochMilli();
        LocalDate today=Instant.ofEpochMilli(now).atZone(IST).toLocalDate();
        List<Shift> closed=new ArrayList<>();
        List<Shift> active=new ArrayList<>();
        long first=0,last=0; boolean open=false;
        for(Shift s:shifts){
            if(s.in()<start||s.in()>=end||s.in()>now)continue;
            first=first==0?s.in():Math.min(first,s.in());
            if(s.out()>=s.in()&&s.out()<=now&&s.out()<=end){closed.add(new Shift(s.in(),Math.min(end,s.out())));last=Math.max(last,s.out());}
            else {open=true;if(today.equals(d))active.add(new Shift(s.in(),Math.min(now,end)));}
        }
        long worked=sum(closed);List<Shift> live=new ArrayList<>(closed);live.addAll(active);
        String leave=approved.stream().filter(x->!x.equals("Permission")).findFirst().orElse("");
        String status;
        if(d.isAfter(today))status=leave.isEmpty()?"FUTURE":leaveStatus(leave);
        else if(open)status=today.equals(d)?"IN_PROGRESS":"CHECKOUT_MISSING";
        else if(worked>=FULL)status="PRESENT";
        else if(worked>=HALF)status="HALF_DAY";
        else if(!leave.isEmpty())status=leaveStatus(leave);
        else if(worked>0||first>0)status="SHORT_HOURS";
        else if(enrolled==null||d.isBefore(enrolled))status="NOT_MARKED";
        else if(d.getDayOfWeek()==DayOfWeek.SUNDAY)status="WEEKLY_OFF";
        else if(now>=cutoff)status="ABSENT";
        else status="NOT_MARKED";
        Map<String,Object> r=new LinkedHashMap<>();
        r.put("date",d.toString());r.put("status",status);r.put("workedMs",worked);r.put("liveMs",sum(live));r.put("firstIn",first);r.put("lastOut",last);r.put("approvedLeave",approved);r.put("late",first>d.atTime(9,30).atZone(IST).toInstant().toEpochMilli());return r;
    }
    private static String leaveStatus(String type){return switch(type){case "Casual Leave"->"CASUAL_LEAVE";case "Medical Leave"->"MEDICAL_LEAVE";case "Sick Leave"->"SICK_LEAVE";case "Half Day"->"HALF_DAY_LEAVE";default->"APPROVED_LEAVE";};}
    private static long sum(List<Shift> list){
        long total=0,start=0,end=0;
        for(Shift s:list.stream().sorted(Comparator.comparingLong(Shift::in)).toList()){
            if(s.in()>=end){total+=end-start;start=s.in();end=s.out();}
            else end=Math.max(end,s.out());
        }
        return total+end-start;
    }
}
