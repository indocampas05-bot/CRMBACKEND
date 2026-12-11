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
        if (e == null) return error(HttpStatus.NOT_FOUND, "Only employee accounts have a profile");
        return ResponseEntity.ok(view(e));
    }

    @PutMapping("/me")
    public ResponseEntity<?> update(Authentication auth, @RequestBody Map<String, String> body) {
        Employee e = employees.findByUsername(auth.getName()).orElse(null);
        if (e == null) return error(HttpStatus.NOT_FOUND, "Only employee accounts have a profile");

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

    private static String clean(String s) {
        return s == null ? "" : s.trim();
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}