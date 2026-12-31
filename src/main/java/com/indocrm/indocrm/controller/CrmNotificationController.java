package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.service.CrmNotificationService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/notifications")
@PreAuthorize("hasAnyRole('TELECALLER','SUPER_ADMIN','ADMIN')")
public class CrmNotificationController {
    private final CrmNotificationService notifications;
    public CrmNotificationController(CrmNotificationService notifications) { this.notifications = notifications; }

    @GetMapping
    public List<Map<String,Object>> list(Authentication auth) {
        return notifications.list(auth.getName());
    }
    @GetMapping("/unread-count")
    public Map<String,Long> unread(Authentication auth) {
        return Map.of("count", notifications.list(auth.getName()).stream().filter(n -> !Boolean.TRUE.equals(n.get("read"))).count());
    }
    @PutMapping("/{id}/read")
    public ResponseEntity<Void> read(Authentication auth, @PathVariable String id) {
        return notifications.markRead(auth.getName(),id) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }
    @PutMapping("/read-all")
    public ResponseEntity<Void> allRead(Authentication auth) {
        notifications.markAllRead(auth.getName());
        return ResponseEntity.noContent().build();
    }
}
