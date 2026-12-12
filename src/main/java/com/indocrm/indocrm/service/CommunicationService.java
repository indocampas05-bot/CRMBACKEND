package com.indocrm.indocrm.service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bson.Document;
import org.bson.types.ObjectId;

import org.springframework.core.io.Resource;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.gridfs.GridFsResource;
import org.springframework.data.mongodb.gridfs.GridFsTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.mongodb.client.gridfs.model.GridFSFile;

import com.indocrm.indocrm.model.CommunicationMessage;
import com.indocrm.indocrm.model.Employee;
import com.indocrm.indocrm.model.Telecaller;
import com.indocrm.indocrm.model.User;
import com.indocrm.indocrm.repository.CommunicationMessageRepository;
import com.indocrm.indocrm.repository.EmployeeRepository;
import com.indocrm.indocrm.repository.TelecallerRepository;
import com.indocrm.indocrm.repository.UserRepository;

@Service
public class CommunicationService {

    private static final String GROUP_ALL = "GROUP-ALL";

    // Participant cache: 10 s — the poll loop hits this every 5–30 s, so it
    // collapses N unread queries + N user lookups into 1 DB roundtrip.
    private static final long PARTICIPANT_CACHE_TTL_MS = 10_000L;
    private final Map<String, CachedParticipants> participantCache = new HashMap<>();

    private final CommunicationMessageRepository messageRepository;
    private final TelecallerRepository telecallerRepository;
    private final UserRepository userRepository;
    private final EmployeeRepository employeeRepository;
    private final GridFsTemplate gridFsTemplate;
    private final MongoTemplate mongoTemplate;

    public CommunicationService(
            CommunicationMessageRepository messageRepository,
            TelecallerRepository telecallerRepository,
            UserRepository userRepository,
            EmployeeRepository employeeRepository,
            GridFsTemplate gridFsTemplate, MongoTemplate mongoTemplate) {
        this.messageRepository = messageRepository;
        this.telecallerRepository = telecallerRepository;
        this.userRepository = userRepository;
        this.employeeRepository = employeeRepository;
        this.gridFsTemplate = gridFsTemplate;
        this.mongoTemplate = mongoTemplate;
    }

    private static class CachedParticipants {
        final long at;
        final List<Map<String, Object>> data;
        CachedParticipants(long at, List<Map<String, Object>> data) {
            this.at = at;
            this.data = data;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Auth / roles (unchanged)
    // ═══════════════════════════════════════════════════════════

    private Authentication authentication() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated() || a.getName() == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return a;
    }

    public String currentUsername() {
        return authentication().getName();
    }

    private boolean isAdmin() {
        return authentication().getAuthorities().stream().anyMatch(a -> {
            String r = a.getAuthority();
            return "ROLE_ADMIN".equals(r) || "ROLE_SUPER_ADMIN".equals(r);
        });
    }

    private boolean isTelecaller() {
        return authentication().getAuthorities().stream()
                .anyMatch(a -> "ROLE_TELECALLER".equals(a.getAuthority()));
    }

    // ═══════════════════════════════════════════════════════════
    // PARTICIPANTS — cached 10 s
    // ═══════════════════════════════════════════════════════════

    public List<Map<String, Object>> getParticipants() {
        String username = currentUsername();
        long now = System.currentTimeMillis();

        synchronized (participantCache) {
            CachedParticipants cp = participantCache.get(username);
            if (cp != null && now - cp.at < PARTICIPANT_CACHE_TTL_MS) {
                return cp.data;
            }
        }

        List<Map<String, Object>> result = buildParticipants(username);

        synchronized (participantCache) {
            participantCache.put(username, new CachedParticipants(now, result));
            // Drop expired entries
            participantCache.entrySet().removeIf(e -> now - e.getValue().at > PARTICIPANT_CACHE_TTL_MS * 5);
        }

        return result;
    }

    private List<Map<String, Object>> buildParticipants(String username) {
        List<Map<String, Object>> result = new ArrayList<>();

        Map<String, Object> group = new HashMap<>();
        group.put("id", GROUP_ALL);
        group.put("username", GROUP_ALL);
        group.put("name", "All Telecallers + Admins");
        group.put("role", "GROUP");
        group.put("group", true);
        group.put("chatCategory", "GROUP");
        group.put("unreadCount", unreadGroupCount(username));
        result.add(group);

        // Mirror the login service's precedence so duplicate employee mirror rows
        // cannot hide or change the role of the real account.
        Set<String> seen = new HashSet<>();
        seen.add(username);
        seen.add(GROUP_ALL);
        for (User user : userRepository.findAll()) {
            addParticipant(result, seen, username, user.getUsername(), user.getFullName(),
                normalizeRole(user.getRole()), user.isEnabled());
        }
        for (Telecaller tc : telecallerRepository.findAll()) {
            String role = com.indocrm.indocrm.security.RoleUtil.normalize(tc.getRole(), "TELECALLER");
            addParticipant(result, seen, username, tc.getUsername(), tc.getFullName(),
                role, tc.isEnabled());
        }
        for (Employee employee : employeeRepository.findAll()) {
            addParticipant(result, seen, username, employee.getUsername(), employee.getFullName(),
                normalizeRole(employee.getRole()), employee.isEnabled());
        }
        result.subList(1, result.size()).sort(
            Comparator.<Map<String,Object>,String>comparing(x -> String.valueOf(x.get("chatCategory")))
                .thenComparing(x -> String.valueOf(x.get("name")), String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private void addParticipant(List<Map<String,Object>> result, Set<String> seen,
                                String reader, String account, String name, String role, boolean enabled) {
        if (account == null || account.isBlank() || !seen.add(account) || !enabled) return;
        boolean administrator = isAdminRole(role);
        boolean telecaller = com.indocrm.indocrm.security.RoleUtil.isTelecallerFamily(role);
        if (!administrator && !telecaller) return;
        Map<String,Object> item = new HashMap<>();
        item.put("id", account);
        item.put("username", account);
        item.put("name", name == null || name.isBlank() ? account : name);
        item.put("role", role);
        item.put("group", false);
        // SUPER_ADMIN is the existing frontend category for both administrator roles.
        item.put("chatCategory", administrator ? "SUPER_ADMIN" : "TELECALLER");
        item.put("unreadCount", unreadDirectCount(account, reader));
        result.add(item);
    }

    // ═══════════════════════════════════════════════════════════
    // Messages
    // ═══════════════════════════════════════════════════════════

    public List<CommunicationMessage> getMessages(String chatId) {
        if (chatId == null || chatId.isBlank()) chatId = GROUP_ALL;
        String current = currentUsername();

        List<CommunicationMessage> messages;
        if (GROUP_ALL.equals(chatId)) {
            messages = messageRepository.findByRecipientTypeOrderByCreatedAtAsc("GROUP");
        } else {
            validateDirectChatAccess(chatId);
            messages = messageRepository.findDirectConversation(current, chatId);
            messages.sort(Comparator.comparing(CommunicationMessage::getCreatedAt,
                    Comparator.nullsLast(Comparator.naturalOrder())));
        }
        return messages;
    }

    public CommunicationMessage send(String recipientType, String recipientUsername,
                                     String text, String type, String attachmentId,
                                     String attachmentName, String attachmentContentType,
                                     Integer durationSeconds, Long attachmentSizeBytes) {

        String current = currentUsername();
        boolean group = "GROUP".equalsIgnoreCase(recipientType);
        if (type == null || type.isBlank()) type = "CHAT";

        if (group) {
            if ("ANNOUNCEMENT".equalsIgnoreCase(type) && !isAdmin()) {
                throw new AccessDeniedException("Only Super Admin/Admin can send announcements");
            }
        } else {
            recipientType = "DIRECT";
            if (recipientUsername == null || recipientUsername.isBlank()) {
                throw new IllegalArgumentException("Recipient is required");
            }
            validateDirectChatAccess(recipientUsername);
        }

        boolean hasText = text != null && !text.trim().isEmpty();
        boolean hasAttachment = attachmentId != null && !attachmentId.isBlank();
        if (!hasText && !hasAttachment) {
            throw new IllegalArgumentException("Message or attachment is required");
        }

        CommunicationMessage m = new CommunicationMessage();
        m.setSenderUsername(current);
        m.setSenderName(getDisplayName(current));
        m.setSenderRole(getCurrentRole());
        m.setRecipientType(group ? "GROUP" : "DIRECT");
        m.setRecipientUsername(group ? null : recipientUsername);
        m.setType(type.toUpperCase());
        m.setText(hasText ? text.trim() : "");
        m.setAttachmentId(attachmentId);
        m.setAttachmentName(attachmentName);
        m.setAttachmentContentType(attachmentContentType);
        m.setDurationSeconds(durationSeconds);
        m.setAttachmentSizeBytes(attachmentSizeBytes);
        m.setCreatedAt(Instant.now());
        m.setReadBy(new ArrayList<>(List.of(current)));

        CommunicationMessage saved = messageRepository.save(m);
        invalidateParticipantCache();
        return saved;
    }

    public CommunicationMessage announcement(String text) {
        if (!isAdmin()) throw new AccessDeniedException("Only Super Admin/Admin can send announcements");
        return send("GROUP", null, text, "ANNOUNCEMENT", null, null, null, null, null);
    }

    public CommunicationMessage markRead(String messageId) {
        String current = currentUsername();
        CommunicationMessage m = messageRepository.findById(messageId)
                .orElseThrow(() -> new IllegalArgumentException("Message not found"));
        assertMessageAccess(m);
        // Monitoring somebody else's direct messages must not mark them read.
        if ("DIRECT".equalsIgnoreCase(m.getRecipientType()) && !current.equals(m.getRecipientUsername())) return m;
        // Atomic update: two readers of a group message cannot lose each other's receipts.
        if (m.getReadBy() == null || !m.getReadBy().contains(current)) {
            Query query = Query.query(Criteria.where("_id").is(messageId));
            // Legacy documents may have explicit null rather than a missing readBy field.
            mongoTemplate.updateFirst(Query.query(new Criteria().andOperator(
                Criteria.where("_id").is(messageId), Criteria.where("readBy").is(null))),
                new Update().set("readBy", new ArrayList<String>()), CommunicationMessage.class);
            mongoTemplate.updateFirst(query, new Update().addToSet("readBy", current), CommunicationMessage.class);
            invalidateParticipantCache();
            return messageRepository.findById(messageId).orElse(m);
        }
        return m;
    }

    // ═══════════════════════════════════════════════════════════
    // File upload / download (unchanged)
    // ═══════════════════════════════════════════════════════════

    public Map<String, Object> upload(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("File is required");
        if (file.getSize() > 50L * 1024L * 1024L) {
            throw new IllegalArgumentException("Maximum file size is 50 MB");
        }
        String contentType = file.getContentType();
        if (contentType == null) contentType = "application/octet-stream";
        if (!isAllowedFileType(contentType, file.getOriginalFilename())) {
            throw new IllegalArgumentException("Unsupported file type");
        }
        String filename = file.getOriginalFilename();
        if (filename == null || filename.isBlank()) filename = "attachment";

        Document metadata = new Document();
        metadata.put("uploader", currentUsername());
        metadata.put("contentType", contentType);

        ObjectId id = gridFsTemplate.store(file.getInputStream(), filename, contentType, metadata);

        GridFSFile storedFile = gridFsTemplate.findOne(Query.query(Criteria.where("_id").is(id)));
        if (storedFile == null || storedFile.getLength() != file.getSize()) {
            try { gridFsTemplate.delete(Query.query(Criteria.where("_id").is(id))); } catch (Exception ignored) {}
            throw new IllegalStateException("Attachment upload incomplete");
        }

        Map<String, Object> result = new HashMap<>();
        result.put("attachmentId", id.toHexString());
        result.put("fileName", filename);
        result.put("contentType", contentType);
        result.put("sizeBytes", file.getSize());
        return result;
    }

    public AttachmentData getAttachment(String attachmentId) {
        if (attachmentId == null || attachmentId.isBlank()) {
            throw new IllegalArgumentException("Attachment ID is required");
        }
        CommunicationMessage message = messageRepository.findByAttachmentId(attachmentId)
                .orElseThrow(() -> new AccessDeniedException("Attachment not found"));
        assertMessageAccess(message);

        ObjectId objectId;
        try { objectId = new ObjectId(attachmentId); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid attachment ID"); }

        GridFSFile file = gridFsTemplate.findOne(Query.query(Criteria.where("_id").is(objectId)));
        if (file == null) throw new IllegalArgumentException("Attachment file not found");

        Long expectedSize = message.getAttachmentSizeBytes();
        if (expectedSize != null && expectedSize > 0 && file.getLength() != expectedSize) {
            throw new IllegalStateException("Stored attachment is incomplete");
        }

        GridFsResource resource = gridFsTemplate.getResource(file);
        String contentType = "application/octet-stream";
        if (file.getMetadata() != null) {
            String m = file.getMetadata().getString("contentType");
            if (m != null && !m.isBlank()) contentType = m;
        }
        return new AttachmentData(resource, message.getAttachmentName(), contentType, file.getLength());
    }

    // ═══════════════════════════════════════════════════════════
    // Unread counters — single-query, index-backed
    // ═══════════════════════════════════════════════════════════

    private long unreadGroupCount(String username) {
        try {
            return messageRepository.countUnreadGroup(username);
        } catch (Exception e) {
            return 0L;
        }
    }

    private long unreadDirectCount(String sender, String reader) {
        try {
            return messageRepository.countUnreadDirect(sender, reader);
        } catch (Exception e) {
            return 0L;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Super Admin monitoring
    // ═══════════════════════════════════════════════════════════

    public List<Map<String, Object>> getMonitorConversations() {
        if (!isAdmin()) throw new AccessDeniedException("Admin only");
        Map<String, Map<String, Object>> grouped = new java.util.LinkedHashMap<>();
        List<CommunicationMessage> directMessages =
                messageRepository.findByRecipientTypeOrderByCreatedAtAsc("DIRECT");
        for (CommunicationMessage m : directMessages) {
            String first = m.getSenderUsername();
            String second = m.getRecipientUsername();
            if (first == null || second == null) continue;
            if (telecallerRepository.findByUsername(first).isEmpty()) continue;
            if (telecallerRepository.findByUsername(second).isEmpty()) continue;

            String a = first.compareToIgnoreCase(second) <= 0 ? first : second;
            String b = first.compareToIgnoreCase(second) <= 0 ? second : first;
            String key = a + "::" + b;

            Map<String, Object> item = grouped.computeIfAbsent(key, k -> {
                Map<String, Object> map = new HashMap<>();
                map.put("id", key);
                map.put("firstUsername", a);
                map.put("secondUsername", b);
                map.put("firstName", getDisplayName(a));
                map.put("secondName", getDisplayName(b));
                return map;
            });
            item.put("lastMessageId", m.getId());
            item.put("lastMessageType", m.getType());
            item.put("lastMessageText", m.getText());
            item.put("lastMessageAt", m.getCreatedAt());
            item.put("lastSender", m.getSenderUsername());
        }
        return new ArrayList<>(grouped.values());
    }

    public List<CommunicationMessage> getMonitorMessages(String a, String b) {
        if (!isAdmin()) throw new AccessDeniedException("Admin only");
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            throw new IllegalArgumentException("Both usernames are required");
        }
        return messageRepository.findDirectConversation(a, b);
    }

    // ═══════════════════════════════════════════════════════════
    // Access / role helpers (unchanged)
    // ═══════════════════════════════════════════════════════════

    private void validateDirectChatAccess(String otherUsername) {
        if (otherUsername == null || otherUsername.isBlank()) {
            throw new IllegalArgumentException("Recipient is required");
        }
        String current = currentUsername();
        if (current.equals(otherUsername)) {
            throw new IllegalArgumentException("Cannot send a message to yourself");
        }
        boolean known =
                telecallerRepository.findByUsername(otherUsername).isPresent()
                        || userRepository.findByUsername(otherUsername).isPresent()
                        || employeeRepository.findByUsername(otherUsername).isPresent();
        if (!known) throw new IllegalArgumentException("Recipient not found");
    }

    private void assertMessageAccess(CommunicationMessage m) {
        String current = currentUsername();
        if (isAdmin()) return;
        if ("GROUP".equalsIgnoreCase(m.getRecipientType())) return;
        if (current.equals(m.getSenderUsername())) return;
        if (current.equals(m.getRecipientUsername())) return;
        throw new AccessDeniedException("You do not have access to this message");
    }

    private String getDisplayName(String username) {
        return userRepository.findByUsername(username)
                .map(User::getFullName)
                .filter(n -> n != null && !n.isBlank())
                .orElseGet(() -> telecallerRepository.findByUsername(username)
                        .map(Telecaller::getFullName)
                        .filter(n -> n != null && !n.isBlank())
                        .orElseGet(() -> employeeRepository.findByUsername(username)
                            .map(Employee::getFullName).filter(n -> n != null && !n.isBlank()).orElse(username)));
    }

    private String getCurrentRole() {
        String role = authentication().getAuthorities().stream()
                .findFirst().map(a -> a.getAuthority()).orElse("ROLE_USER");
        if (role.startsWith("ROLE_")) role = role.substring(5);
        return role;
    }

    private boolean isAdminRole(String role) {
        if (role == null) return false;
        String n = normalizeRole(role);
        return "ADMIN".equals(n) || "SUPER_ADMIN".equals(n);
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) return "USER";
        String n = role.trim().toUpperCase().replace("-", "_").replace(" ", "_");
        if (n.startsWith("ROLE_")) n = n.substring(5);
        return n;
    }

    private boolean isAllowedFileType(String contentType, String filename) {
        return contentType != null && !contentType.isBlank();
    }

    private void invalidateParticipantCache() {
        synchronized (participantCache) {
            participantCache.clear();
        }
    }

    // ═══════════════════════════════════════════════════════════
    // Attachment DTO
    // ═══════════════════════════════════════════════════════════

    public static class AttachmentData {
        private final Resource resource;
        private final String fileName;
        private final String contentType;
        private final long sizeBytes;

        public AttachmentData(Resource resource, String fileName, String contentType, long sizeBytes) {
            this.resource = resource;
            this.fileName = fileName;
            this.contentType = contentType;
            this.sizeBytes = sizeBytes;
        }

        public Resource getResource() { return resource; }
        public String getFileName() { return fileName; }
        public String getContentType() { return contentType; }
        public long getSizeBytes() { return sizeBytes; }
    }
}