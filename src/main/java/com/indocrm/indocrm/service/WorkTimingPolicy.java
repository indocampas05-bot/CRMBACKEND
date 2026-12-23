package com.indocrm.indocrm.service;

import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

/** Shared daily telecaller schedule. Pure validation and IST clock calculations. */
public final class WorkTimingPolicy {
    public static final ZoneId ZONE=ZoneId.of("Asia/Kolkata");
    private static final Set<String> SHIFT_NAMES=Set.of("Morning Shift","Afternoon Shift","Evening Shift","Night Shift","Flexible Shift");
    private static final Pattern CLOCK=Pattern.compile("(?:[01][0-9]|2[0-3]):[0-5][0-9]");
    private static final List<String> TIMES=List.of("shiftStart","shiftEnd","lunchStart","lunchEnd","morningTeaStart","morningTeaEnd","eveningTeaStart","eveningTeaEnd");
    private static final List<String> FLAGS=List.of("enableLunch","enableTeaBreak","lockDuringBreak","showBreakTimer","autoResume");
    private WorkTimingPolicy(){}
    public static Map<String,Object> defaults(){
        Map<String,Object> m=new LinkedHashMap<>();
        m.put("shiftName","Morning Shift");m.put("shiftStart","09:00");m.put("shiftEnd","18:00");
        m.put("graceTime",15);m.put("workingHours",8.0);m.put("enableLunch",true);
        m.put("lunchStart","13:00");m.put("lunchEnd","13:45");m.put("enableTeaBreak",true);
        m.put("morningTeaStart","10:30");m.put("morningTeaEnd","10:45");m.put("eveningTeaStart","16:30");m.put("eveningTeaEnd","16:45");
        m.put("lockDuringBreak",true);m.put("showBreakTimer",true);m.put("autoResume",true);
        return m;
    }
    private static String clock(Object value,String field){
        if(!(value instanceof String s)||!CLOCK.matcher(s).matches())throw new IllegalArgumentException(field+" must be a valid HH:mm time.");
        return s;
    }
    private static int minute(String time){LocalTime t=LocalTime.parse(time);return t.getHour()*60+t.getMinute();}
    private static int offset(int time,int from){return Math.floorMod(time-from,1440);}
    private static double number(Object value,String field){
        if(!(value instanceof Number n)||!Double.isFinite(n.doubleValue()))throw new IllegalArgumentException(field+" must be numeric.");
        return n.doubleValue();
    }
    private record Break(String label,String start,String end,int from,int to){}
    private static void addBreak(List<Break> result,Map<String,Object> m,String label,String prefix,int shiftStart,int shiftLength){
        String s=(String)m.get(prefix+"Start"),e=(String)m.get(prefix+"End");
        int start=offset(minute(s),shiftStart),end=start+offset(minute(e),minute(s));
        if(end<=start||start>=shiftLength||end>shiftLength)throw new IllegalArgumentException(label+" must have a positive duration and be inside the shift.");
        result.add(new Break(label,s,e,start,end));
    }
    private static List<Break> breaks(Map<String,Object> m){
        int start=minute((String)m.get("shiftStart")),length=offset(minute((String)m.get("shiftEnd")),start);
        List<Break> result=new ArrayList<>();
        if(Boolean.TRUE.equals(m.get("enableLunch")))addBreak(result,m,"Lunch","lunch",start,length);
        if(Boolean.TRUE.equals(m.get("enableTeaBreak"))){
            addBreak(result,m,"Morning tea","morningTea",start,length);
            addBreak(result,m,"Evening tea","eveningTea",start,length);
        }
        result.sort(Comparator.comparingInt(Break::from));
        for(int i=1;i<result.size();i++)if(result.get(i).from()<result.get(i-1).to())throw new IllegalArgumentException("Break times must not overlap.");
        return result;
    }
    /** All fields are required; never silently coerce invalid values or round half hours. */
    public static Map<String,Object> validate(Map<?,?> input){
        if(input==null)throw new IllegalArgumentException("Work timings are required.");
        Map<String,Object> m=new LinkedHashMap<>();
        if(!(input.get("shiftName") instanceof String name)||!SHIFT_NAMES.contains(name))throw new IllegalArgumentException("Select a valid shift name.");
        m.put("shiftName",name);
        for(String field:TIMES)m.put(field,clock(input.get(field),field));
        double grace=number(input.get("graceTime"),"Grace time"),hours=number(input.get("workingHours"),"Working hours");
        if(grace<0||grace>60||grace!=Math.rint(grace))throw new IllegalArgumentException("Grace time must be a whole number from 0 to 60 minutes.");
        if(hours<4||hours>12||hours*2!=Math.rint(hours*2))throw new IllegalArgumentException("Working hours must be from 4 to 12 in half-hour steps.");
        int shiftLength=offset(minute((String)m.get("shiftEnd")),minute((String)m.get("shiftStart")));
        if(shiftLength==0||hours*60>shiftLength)throw new IllegalArgumentException("Shift end must differ from shift start and allow the configured working hours.");
        m.put("graceTime",(int)grace);m.put("workingHours",hours);
        for(String field:FLAGS){
            if(!(input.get(field) instanceof Boolean value))throw new IllegalArgumentException(field+" must be Yes or No.");
            m.put(field,value);
        }
        breaks(m);
        return m;
    }
    /** Actual server-clock schedule state. Includes overnight shifts and next-day break. */
    public static Map<String,Object> status(Map<String,Object> schedule,Instant now){
        ZonedDateTime local=now.atZone(ZONE);
        long current=now.toEpochMilli();
        int shiftStart=minute((String)schedule.get("shiftStart"));
        int shiftLength=offset(minute((String)schedule.get("shiftEnd")),shiftStart);
        List<Break> breaks=breaks(schedule);
        Map<String,Object> active=null,next=null;
        long nextStart=Long.MAX_VALUE;
        boolean inShift=false;
        for(int day=-1;day<=1;day++){
            ZonedDateTime anchor=local.toLocalDate().plusDays(day).atStartOfDay(ZONE).plusMinutes(shiftStart);
            long shiftAt=anchor.toInstant().toEpochMilli(),endAt=anchor.plusMinutes(shiftLength).toInstant().toEpochMilli();
            if(current>=shiftAt&&current<endAt)inShift=true;
            for(Break b:breaks){
                long start=anchor.plusMinutes(b.from()).toInstant().toEpochMilli(),end=anchor.plusMinutes(b.to()).toInstant().toEpochMilli();
                Map<String,Object> item=Map.of("label",b.label(),"start",b.start(),"end",b.end(),"startAt",start,"endAt",end);
                if(current>=start&&current<end)active=item;
                if(start>current&&start<nextStart){nextStart=start;next=item;}
            }
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("serverNow",current);result.put("timezone",ZONE.getId());result.put("inShift",inShift);
        result.put("activeBreak",active);result.put("nextBreak",next);
        return result;
    }
}
