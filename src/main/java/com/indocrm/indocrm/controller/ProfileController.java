package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.model.Employee;
import com.indocrm.indocrm.repository.EmployeeRepository;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Logged-in employee's own profile. The user comes from the JWT, never from the request. */
@RestController
@RequestMapping("/api/profile")
public class ProfileController {

    private static final String COLLECTION = "employee_profiles";
    private static final List<String> EXTRA = List.of(
            "dob", "gender", "address", "empId", "vehicle", "joined", "experience", "manager");

    private final EmployeeRepository employees;
    private final MongoTemplate mongo;

    public ProfileController(EmployeeRepository employees, MongoTemplate mongo) {
        this.employees = employees;
        this.mongo = mongo;
    }

    @GetMapping("/me")
    public ResponseEntity<?> get(Authentication auth) {
        Employee e = employees.findByUsername(auth.getName()).orElse(null);
        if (e == null) return fieldAccountProfile(auth, null);
        return ResponseEntity.ok(view(e));
    }

    @PutMapping("/me")
    public ResponseEntity<?> update(Authentication auth, @RequestBody Map<String, String> body) {
        Employee e = employees.findByUsername(auth.getName()).orElse(null);
        if (e == null) return fieldAccountProfile(auth, body);

        String name = clean(body.get("name"));
        String email = clean(body.get("email"));
        if (name.isEmpty() || email.isEmpty()) return error(HttpStatus.BAD_REQUEST, "Name and email are required");
        if (!email.equalsIgnoreCase(e.getEmail()) && employees.existsByEmail(email))
            return error(HttpStatus.CONFLICT, "Email already exists");

        e.setFullName(name);
        e.setEmail(email);
        e.setPhone(clean(body.get("mobile")));
        e.setAssignedDistrict(clean(body.get("district")));
        e.setUpdatedAt(new Date());
        employees.save(e);

        Document extra = new Document("_id", e.getId());
        EXTRA.forEach(k -> extra.put(k, clean(body.get(k))));
        mongo.save(extra, COLLECTION);

        return ResponseEntity.ok(view(e));
    }

    private Map<String, Object> view(Employee e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", clean(e.getFullName()));
        out.put("email", clean(e.getEmail()));
        out.put("mobile", clean(e.getPhone()));
        out.put("district", clean(e.getAssignedDistrict()));
        Document extra = mongo.findById(e.getId(), Document.class, COLLECTION);
        EXTRA.forEach(k -> out.put(k, extra == null ? "" : clean(extra.getString(k))));
        out.put("complete", extra != null);
        return out;
    }


    // Profile support for authenticated Marketing Executives
    // whose login account has no Employee mirror.

    private ResponseEntity<?> fieldAccountProfile(
            Authentication auth,
            Map<String, String> body) {

        if (auth == null || !auth.isAuthenticated()) {
            return error(
                HttpStatus.UNAUTHORIZED,
                "Please sign in again"
            );
        }

        boolean marketing = auth.getAuthorities()
            .stream()
            .anyMatch(a ->
                "ROLE_MARKETING_EXECUTIVE"
                    .equals(a.getAuthority())
            );

        if (!marketing) {
            return error(
                HttpStatus.FORBIDDEN,
                "Employee profile is not available for this account"
            );
        }

        String profileId;
        String name = "";
        String email = "";
        String mobile = "";
        String district = "";
        String empId = "";

        Object principal = auth.getPrincipal();

        if (principal instanceof
                com.indocrm.indocrm.model.User) {

            com.indocrm.indocrm.model.User user =
                (com.indocrm.indocrm.model.User) principal;

            if (clean(user.getId()).isEmpty()) {
                return error(
                    HttpStatus.NOT_FOUND,
                    "Account identity not found"
                );
            }

            profileId = "user:" + user.getId();

            name = clean(user.getFullName());
            email = clean(user.getEmail());

        } else if (principal instanceof
                com.indocrm.indocrm.model.Telecaller) {

            com.indocrm.indocrm.model.Telecaller user =
                (com.indocrm.indocrm.model.Telecaller)
                    principal;

            if (clean(user.getId()).isEmpty()) {
                return error(
                    HttpStatus.NOT_FOUND,
                    "Account identity not found"
                );
            }

            profileId = "field:" + user.getId();

            name = clean(user.getFullName());
            email = clean(user.getEmail());
            mobile = clean(user.getMobile());
            empId = clean(user.getEmployeeId());

            if (user.getDistricts() != null &&
                !user.getDistricts().isEmpty()) {

                district = clean(
                    user.getDistricts().get(0)
                );
            }

        } else {

            return error(
                HttpStatus.NOT_FOUND,
                "Marketing Executive account not found"
            );
        }

        String collection = "field_account_profiles";

        Document saved = mongo.findById(
            profileId,
            Document.class,
            collection
        );

        Map<String, Object> profile =
            new LinkedHashMap<>();

        profile.put("name", name);
        profile.put("email", email);
        profile.put("mobile", mobile);
        profile.put("district", district);

        EXTRA.forEach(k -> profile.put(k, ""));

        profile.put("empId", empId);

        // Restore previously saved profile values.

        if (saved != null) {

            for (String field : profile.keySet()) {

                Object value = saved.get(field);

                if (value instanceof String) {
                    profile.put(field, value);
                }
            }
        }

        // GET /api/profile/me

        if (body == null) {

            profile.put("complete", saved != null);

            return ResponseEntity.ok(profile);
        }

        // PUT /api/profile/me

        for (String field : profile.keySet()) {

            if (body.containsKey(field)) {

                profile.put(
                    field,
                    clean(body.get(field))
                );
            }
        }

        String updatedName =
            clean((String) profile.get("name"));

        String updatedEmail =
            clean((String) profile.get("email"));

        String updatedMobile =
            clean((String) profile.get("mobile"));

        String updatedDistrict =
            clean((String) profile.get("district"));

        String updatedEmpId =
            clean((String) profile.get("empId"));

        if (updatedName.isEmpty() ||
            updatedEmail.isEmpty() ||
            updatedMobile.isEmpty() ||
            updatedDistrict.isEmpty() ||
            updatedEmpId.isEmpty()) {

            return error(
                HttpStatus.BAD_REQUEST,
                "Complete all required profile details"
            );
        }

        if (!updatedMobile.matches("[6-9]\\d{9}")) {

            return error(
                HttpStatus.BAD_REQUEST,
                "Enter a valid 10-digit mobile number"
            );
        }

        if (!updatedEmail.matches(
                "^\\S+@\\S+\\.\\S+$")) {

            return error(
                HttpStatus.BAD_REQUEST,
                "Enter a valid email address"
            );
        }

        Document record =
            new Document("_id", profileId);

        record.putAll(profile);

        record.put("username", auth.getName());
        record.put("updatedAt", new Date());

        mongo.save(record, collection);

        profile.put("complete", true);

        return ResponseEntity.ok(profile);
    }

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}