package com.indocrm.indocrm.service;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;

final class LeadUpdateText {
    private static final DateTimeFormatter STAMP = DateTimeFormatter
            .ofPattern("dd-MM-yyyy hh:mm:ss a", Locale.ENGLISH).withZone(ZoneId.of("Asia/Kolkata"));
    private LeadUpdateText() {}
    static String at(Date when, String text) {
        return "[" + STAMP.format(when.toInstant()) + " IST] " + text.trim();
    }
    static String number(String raw) {
        if (raw == null || !raw.matches("[+0-9() .-]+")) return "";
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() == 14 && digits.startsWith("0091")) digits = digits.substring(4);
        else if (digits.length() == 12 && digits.startsWith("91")) digits = digits.substring(2);
        else if (digits.length() == 11 && digits.startsWith("0")) digits = digits.substring(1);
        return digits.matches("[1-9]\\d{9}") ? digits : "";
    }
    static String clean(String v) { return v == null ? "" : v.trim(); }
}
