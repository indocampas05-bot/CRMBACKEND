package com.indocrm.indocrm.controller;

import java.util.Locale;

/** Dedicated server key only. Never return the key or raw provider error to the client. */
public final class FieldGeocodingConfig {
    private FieldGeocodingConfig(){}
    public static String key(String environment,String property) {
        String e=environment==null?"":environment.trim();
        return e.isEmpty()?(property==null?"":property.trim()):e;
    }
    public static boolean configured(String key){
        if(key==null||key.isBlank()||key.startsWith("${"))return false;
        String x=key.toLowerCase(Locale.ROOT);
        return !x.contains("your_api_key")&&!x.contains("your_google")&&!x.contains("paste_key")&&!x.contains("replace_me")&&!x.contains("replace_with")&&!key.matches(".*\\s+.*");
    }
    public static String code(String status,String error) {
        String reason=error==null?"":error.toLowerCase(Locale.ROOT);
        return switch(status==null?"":status){
            case "OK" -> "OK";
            case "ZERO_RESULTS" -> "ADDRESS_NOT_FOUND";
            case "OVER_QUERY_LIMIT","OVER_DAILY_LIMIT","RESOURCE_EXHAUSTED" -> "QUOTA_OR_BILLING";
            case "REQUEST_DENIED","PERMISSION_DENIED","UNAUTHENTICATED" -> {
                if(reason.contains("referer")||reason.contains("referrer")||reason.contains("android")||reason.contains("ios app")||reason.contains("api_key_android_app_blocked")||reason.contains("api_key_ios_app_blocked"))yield "WRONG_APPLICATION_RESTRICTION";
                if(reason.contains("billing"))yield "BILLING_DISABLED";
                if(reason.contains("api_key_invalid")||reason.contains("invalid api key")||reason.contains("api key is invalid")||reason.contains("key")&&reason.contains("missing")||status.equals("UNAUTHENTICATED"))yield "INVALID_KEY";
                if(reason.contains("ip")&&(reason.contains("restrict")||reason.contains("authorized")||reason.contains("address")||reason.contains("blocked")))yield "OUTBOUND_IP_NOT_ALLOWED";
                if(reason.contains("not authorized")||reason.contains("not enabled")||reason.contains("not activated")||reason.contains("not been used")||reason.contains("service_disabled")||reason.contains("api_key_service_blocked"))yield "API_NOT_ALLOWED";
                yield "GOOGLE_DENIED";
            }
            case "INVALID_REQUEST" -> "INVALID_REQUEST";
            case "UNKNOWN_ERROR" -> "GOOGLE_UNAVAILABLE";
            default -> "UNEXPECTED_RESPONSE";
        };
    }
    public static String message(String code) {
        return switch(code){
            case "OK" -> "Geocoding API connection verified.";
            case "ADDRESS_NOT_FOUND" -> "Address not found. Check the full street address and PIN.";
            case "WRONG_APPLICATION_RESTRICTION" -> "Server Geocoding key has a website or Android/iOS restriction. Configure a separate IP-restricted backend key, then retry.";
            case "OUTBOUND_IP_NOT_ALLOWED" -> "The backend public outbound IP is not allowed by the Geocoding key. Ask the administrator to allow the backend egress IP.";
            case "BILLING_DISABLED" -> "Enable billing on the Google Cloud project that owns the Geocoding key.";
            case "API_NOT_ALLOWED" -> "Enable Geocoding API and allow Geocoding API in the backend key's API restrictions.";
            case "INVALID_KEY" -> "Invalid or missing Geocoding API key. Check the backend key configuration.";
            case "KEY_MISSING" -> "Configure GOOGLE_GEOCODING_API_KEY on the backend, using a dedicated Geocoding server key.";
            case "QUOTA_OR_BILLING" -> "Google Geocoding quota or billing limit reached. Check the project before retrying.";
            case "GOOGLE_DENIED" -> "Google denied the server request. Check Geocoding API, billing and the backend public outbound IP.";
            case "INVALID_REQUEST" -> "Google Geocoding rejected the address request.";
            case "GOOGLE_UNAVAILABLE" -> "Google Geocoding temporarily unavailable. Retry after checking the backend connection.";
            default -> "Unexpected Google Geocoding response. Check the server connection.";
        };
    }
}
