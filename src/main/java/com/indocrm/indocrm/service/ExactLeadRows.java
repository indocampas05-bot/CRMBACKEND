package com.indocrm.indocrm.service;

import java.util.*;
import java.util.regex.Pattern;

/** Pure mapping: the row snapshot is never changed to make a phone dialable. */
public final class ExactLeadRows {
    private ExactLeadRows() {}
    public static String key(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
    public static boolean phoneColumn(String h) {
        // Do not map "NO NUMBER", "Not Exist Number", call counters or contact names.
        String k = key(h);
        return k.matches("(?:phone(?:number|no)?|mobile(?:number|no)?|contact(?:number|no)|cantact(?:number|no)|telephone(?:number|no)?|tel(?:number|no)?|whatsapp(?:number|no)?|ph(?:number|no)|landline(?:number|no)?)[0-9]*");
    }
    public static String field(Map<String,String> row, String... aliases) {
        for (String alias : aliases) {
            for (var e : row.entrySet()) {
                if (key(e.getKey()).equals(alias) && e.getValue() != null && !e.getValue().isBlank())
                    return e.getValue().trim();
            }
        }
        return "";
    }
    public static List<String> numbers(Map<String,String> row) {
        Set<String> result = new LinkedHashSet<>();
        for (var entry : row.entrySet()) {
            if (!phoneColumn(entry.getKey()) || entry.getValue() == null) continue;
            for (String piece : entry.getValue().split("[/,;\\n\\r|]+")) {
                String v = piece.trim();
                if (!v.matches("[+0-9() .-]+") || v.isEmpty()) continue;
                String d = v.replaceAll("\\D", "");
                // Preserve Indian landline trunk prefix. Normalize Indian mobiles.
                if (d.startsWith("0091") && d.length()==14) d=d.substring(4);
                if (d.startsWith("91") && d.length()==12) d=d.substring(2);
                if (d.startsWith("0") && d.length()==11 && d.substring(1).matches("[6-9][0-9]{9}")) d=d.substring(1);
                if (d.matches("[1-9][0-9]{9}") || d.matches("0[1-9][0-9]{9}")) result.add(d);
            }
        }
        return new ArrayList<>(result);
    }
    public static String school(Map<String,String> row) {
        return field(row,"schoolname","school","schooltotal277","schooltotal","institutionname","institution","organizationname","organization","companyname","company","name");
    }
}
