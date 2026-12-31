package com.indocrm.indocrm.service;

import com.indocrm.indocrm.model.Call;
import com.indocrm.indocrm.repository.CallRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Date;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class LocalSimCallService {

    private static final Set<String> ALLOWED_ACTIONS = Set.of(
            "DIAL", "ANSWER", "REJECT", "HANGUP", "HOLD", "RESUME", "MUTE", "UNMUTE");

    /** In-call controls: only valid while the call is CONNECTED or ON_HOLD. */
    private static final Set<String> CONTROL_ACTIONS = Set.of("HOLD", "RESUME", "MUTE", "UNMUTE");

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            "PENDING", "DISPATCHED", "RINGING", "CONNECTED", "ON_HOLD",
            "COMPLETED", "REJECTED", "FAILED", "BUSY",
            "NO_ANSWER", "CANCELLED");

    private static final Set<String> TERMINAL = Set.of(
            "COMPLETED", "REJECTED", "FAILED", "BUSY", "NO_ANSWER", "CANCELLED", "INTERRUPTED");

    private static final long PENDING_TTL_SECONDS = 90;
    private static final long DISPATCHED_TTL_SECONDS = 60;
    private static final long COMPANION_ONLINE_SECONDS = 20;
    private static final long BT_STICKY_SECONDS = 30;
    private static final long FINISHED_RETENTION_SECONDS = 3600;
    private static final long DUPLICATE_WINDOW_SECONDS = 15;

    private final Map<String, Map<String, Object>> commands = new ConcurrentHashMap<>();
    private final Map<String, Companion> companions = new ConcurrentHashMap<>();
    private final ObjectProvider<SimpMessagingTemplate> messagingProvider;

    private static final class Companion {
        volatile String deviceId = "";
        volatile long lastSeenMs = 0;
        volatile boolean btConnected = false;
        volatile long lastBtTrueMs = 0;
    }

    private final CallRepository callRepository;
    private final IncomingDispositionService incomingDisposition;
    private final CallRecordingService recordings;
    private final CompanionAgentIdentity identities;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LocalSimCallService.class);
    private void recordingEvent(Runnable action) {
        try { action.run(); } catch (RuntimeException e) {
            LOG.warn("Call recording metadata operation failed", e);
        }
    }

    public LocalSimCallService(ObjectProvider<SimpMessagingTemplate> messagingProvider,
                               CallRepository callRepository, IncomingDispositionService incomingDisposition, CallRecordingService recordings, CompanionAgentIdentity identities) {
        this.messagingProvider = messagingProvider;
        this.callRepository = callRepository;
        this.incomingDisposition = incomingDisposition;
        this.recordings = recordings;
        this.identities = identities;
    }

    public Map<String, Object> createCommand(Map<String, Object> request) {
        return createCommand(request, null, true);
    }

    public Map<String, Object> createCommand(Map<String, Object> request, String actingUser, boolean admin) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required.");
        }

        String action = normalize(request.get("action"));
        if (action.isBlank()) throw new IllegalArgumentException("action is required.");
        if (!ALLOWED_ACTIONS.contains(action)) throw new IllegalArgumentException("Unsupported action: " + action);

        if ("DIAL".equals(action)) return createDial(request);
        return createFollowUp(action, request, actingUser, admin);
    }

    /** Register an unsolicited incoming call from the authenticated companion, not a DIAL command. */
    public Map<String, Object> registerIncoming(Map<String, Object> request) {
        if (request == null) throw new IllegalArgumentException("Missing incoming call");
        String id = stringValue(request.get("requestId"));
        String agent = identities.resolve(stringValue(request.get("agentUsername")));
        String device = stringValue(request.get("deviceId"));
        String number = stringValue(request.get("phoneNumber"));
        if (!id.matches("incoming-[0-9a-fA-F-]{36}") || agent.isBlank() || device.isBlank())
            throw new IllegalArgumentException("Invalid incoming call identity");
        if (number.length() > 64) number = number.substring(0, 64);
        long now = System.currentTimeMillis();
        synchronized (commands) {
            Companion c = companions.get(agent);
            if (c == null || !device.equals(c.deviceId) || !c.btConnected ||
                    now - c.lastSeenMs > COMPANION_ONLINE_SECONDS * 1000)
                throw new IllegalArgumentException("Companion for " + agent + " must register its connected heartbeat first");
            Map<String, Object> existing = commands.get(id);
            if (existing != null) {
                if (!agent.equals(read(existing, "agentUsername")) ||
                        !device.equals(read(existing, "deviceId")) ||
                        !"INCOMING".equals(read(existing, "action")))
                    throw new IllegalArgumentException("Incoming call identity conflict");
                return snapshot(existing);
            }
            Map<String, Object> cmd = Collections.synchronizedMap(new LinkedHashMap<>());
            cmd.put("requestId", id);
            cmd.put("parentRequestId", "");
            cmd.put("action", "INCOMING");
            cmd.put("direction", "incoming");
            cmd.put("status", "RINGING");
            cmd.put("leadId", "");
            cmd.put("leadName", "");
            cmd.put("leadMobile", number);
            cmd.put("agentUsername", agent);
            cmd.put("deviceId", device);
            cmd.put("message", "Incoming SIM call");
            cmd.put("createdAtMs", now);
            cmd.put("updatedAtMs", now);
            cmd.put("createdAt", Instant.ofEpochMilli(now).toString());
            cmd.put("updatedAt", Instant.ofEpochMilli(now).toString());
            recordingEvent(() -> recordings.register(cmd));
            commands.put(id, cmd);
            // Caller number is only retrieved through the authenticated owner endpoint.
            return snapshot(cmd);
        }
    }

    public Map<String, Object> activeRecordingCall(String agent) {
        if (agent == null || agent.isBlank()) return Collections.emptyMap();
        expireStale(System.currentTimeMillis());
        return commands.values().stream()
            .filter(c -> Set.of("INCOMING", "DIAL").contains(read(c, "action")))
            .filter(c -> agent.equals(read(c, "agentUsername")))
            .filter(c -> Set.of("CONNECTED", "ON_HOLD").contains(read(c, "status")))
            .filter(c -> !Boolean.TRUE.equals(c.get("recoveryRequired")))
            .max((l, r) -> Long.compare(readLong(l, "createdAtMs"), readLong(r, "createdAtMs")))
            .map(LocalSimCallService::snapshot).orElse(Collections.emptyMap());
    }

    public Map<String, Object> activeIncoming(String agent) {
        if (agent == null || agent.isBlank()) return Collections.emptyMap();
        expireStale(System.currentTimeMillis());
        return commands.values().stream()
            .filter(c -> "INCOMING".equals(read(c, "action")))
            .filter(c -> agent.equals(read(c, "agentUsername")))
            .filter(c -> isActive(read(c, "status")))
            .max((l, r) -> Long.compare(readLong(l, "createdAtMs"), readLong(r, "createdAtMs")))
            .map(LocalSimCallService::snapshot).orElse(Collections.emptyMap());
    }

    /** Recover the same user's existing outgoing call after a browser reload. */
    public Map<String, Object> activeOutgoing(String agent) {
        if (agent == null || agent.isBlank()) return Collections.emptyMap();
        expireStale(System.currentTimeMillis());
        return commands.values().stream()
            .filter(c -> "DIAL".equals(read(c, "action")))
            .filter(c -> agent.equals(read(c, "agentUsername")))
            .filter(c -> isActive(read(c, "status")))
            .max((l, r) -> Long.compare(readLong(l, "createdAtMs"), readLong(r, "createdAtMs")))
            .map(LocalSimCallService::snapshot).orElse(Collections.emptyMap());
    }

    /**
     * Owner-only recovery when the agent has checked the phone and confirmed there is no live call.
     * No new call is created; queued controls for this specific call are cancelled.
     */
    public Map<String, Object> recoverEndedCall(String agent, String requestId) {
        if (agent == null || agent.isBlank()) return Collections.emptyMap();
        synchronized (commands) {
            expireStale(System.currentTimeMillis());
            Map<String, Object> c = commands.get(requestId);
            if (c == null || !agent.equals(read(c, "agentUsername")) ||
                !Set.of("DIAL", "INCOMING").contains(read(c, "action"))) return Collections.emptyMap();
            synchronized (c) {
                String status = read(c, "status");
                if (TERMINAL.contains(status)) return snapshot(c);
                long now = System.currentTimeMillis();
                // A command already dispatched may still reach the phone. Don't race it with a new dial.
                if ("DISPATCHED".equals(status) && now - readLong(c, "updatedAtMs") < DISPATCHED_TTL_SECONDS * 1000)
                    throw new IllegalStateException("A dial command may still be reaching the phone. Wait for it to settle and check the phone again.");
                for (Map<String, Object> child : commands.values()) {
                    if (requestId.equals(read(child, "parentRequestId")) &&
                        "DISPATCHED".equals(read(child, "status")))
                        throw new IllegalStateException("A phone control is still in progress. Wait for it to finish, then confirm again.");
                }
                for (Map<String, Object> child : commands.values()) {
                    if (requestId.equals(read(child, "parentRequestId"))) synchronized (child) {
                        if ("PENDING".equals(read(child, "status")))
                            finish(child, "CANCELLED", "Previous call was recovered.", null);
                    }
                }
                if ("PENDING".equals(status)) {
                    finish(c, "CANCELLED", "Cancelled before dialing.", null);
                } else {
                    // A manual confirmation is not an exact call log. Keep only already observed talk time.
                    if (!Boolean.TRUE.equals(c.get("recoveryRequired"))) {
                        markConnectionLost(c, Math.max(readLong(c,"updatedAtMs"), readLong(c,"connectedAtMs")));
                    }
                    finish(c, "INTERRUPTED", "Phone confirmed idle by the telecaller. Call duration may be incomplete.", null);
                }
                return snapshot(c);
            }
        }
    }

    private void markConnectionLost(Map<String,Object> c, long lastEvidenceMs) {
        if (Boolean.TRUE.equals(c.get("recoveryRequired"))) return;
        long segment = readLong(c,"talkSegmentStartedAtMs");
        long accumulated = readLong(c,"talkAccumulatedMs");
        if (segment > 0) accumulated += Math.max(0L, lastEvidenceMs - segment);
        c.put("talkAccumulatedMs", accumulated);
        c.put("talkSegmentStartedAtMs", 0L);
        c.put("recoveryRequired", true);
        c.put("durationUncertain", true);
        c.put("message", "Phone connection was interrupted. If the call has ended on the phone, confirm recovery.");
    }

    private Map<String, Object> createDial(Map<String, Object> request) {
        String mobile = stringValue(request.get("leadMobile"));
        if (mobile.isBlank()) mobile = stringValue(request.get("phoneNumber"));
        if (mobile.isBlank()) throw new IllegalArgumentException("leadMobile is required for DIAL.");

        String agent = identities.resolve(stringValue(request.get("agentUsername")));

        long nowMs = System.currentTimeMillis();
        expireStale(nowMs);

        Map<String, Object> health = companionStatus(agent);
        String state = String.valueOf(health.get("state"));
        if ("OFFLINE".equals(state)) {
            throw new IllegalStateException(String.valueOf(health.get("message")));
        }

        synchronized (commands) {
            for (Map<String, Object> c : commands.values()) {
                if ("INCOMING".equals(read(c, "action")) &&
                        agent.equals(read(c, "agentUsername")) && isActive(read(c, "status")))
                    throw new IllegalStateException("An incoming call is active. End it before dialing.");
            }
            for (Map<String, Object> c : commands.values()) {
                synchronized (c) {
                    if ("DIAL".equals(read(c, "action"))
                            && agent.equals(read(c, "agentUsername"))
                            && mobile.equals(read(c, "leadMobile"))
                            && stringValue(request.get("leadId")).equals(read(c, "leadId"))
                            && isActive(read(c, "status"))
                            && !Boolean.TRUE.equals(c.get("recoveryRequired"))
                            && nowMs - readLong(c, "createdAtMs") < DUPLICATE_WINDOW_SECONDS * 1000) {
                        return snapshot(c);
                    }
                }
            }

            for (Map<String, Object> c : commands.values()) {
                synchronized (c) {
                    if ("DIAL".equals(read(c, "action"))
                            && agent.equals(read(c, "agentUsername"))
                            && isActive(read(c, "status"))) {
                        throw new IllegalStateException("A call is already pending or active. End it before dialing.");
                    }
                }
            }

            String requestId = UUID.randomUUID().toString();
            Instant now = Instant.ofEpochMilli(nowMs);

            Map<String, Object> cmd = Collections.synchronizedMap(new LinkedHashMap<>());
            cmd.put("requestId", requestId);
            cmd.put("parentRequestId", "");
            cmd.put("action", "DIAL");
            cmd.put("status", "PENDING");
            cmd.put("leadId", stringValue(request.get("leadId")));
            cmd.put("leadName", stringValue(request.get("leadName")));
            cmd.put("leadMobile", mobile);
            cmd.put("agentUsername", agent);
            cmd.put("message", "Call queued. Waiting for your Windows companion to pick it up.");
            cmd.put("createdAt", now.toString());
            cmd.put("updatedAt", now.toString());
            cmd.put("createdAtMs", nowMs);
            cmd.put("updatedAtMs", nowMs);
            recordingEvent(() -> recordings.register(cmd));
            commands.put(requestId, cmd);
            return snapshot(cmd);
        }
    }

    private Map<String, Object> createFollowUp(String action, Map<String, Object> request,
                                               String actingUser, boolean admin) {
        String parentId = stringValue(request.get("parentRequestId"));
        if (parentId.isBlank()) parentId = stringValue(request.get("requestId"));
        if (parentId.isBlank()) throw new IllegalArgumentException("parentRequestId is required for " + action + ".");

        Map<String, Object> parent = commands.get(parentId);
        if (parent == null) throw new IllegalArgumentException("Call not found (it may have expired).");

        long nowMs = System.currentTimeMillis();
        expireStale(nowMs);

        synchronized (commands) {
            String owner;
            String parentStatus;
            synchronized (parent) {
                owner = read(parent, "agentUsername");
                parentStatus = read(parent, "status");
            }

            if (!admin && actingUser != null && !actingUser.equals(owner)) {
                throw new IllegalArgumentException("Call not found (it may have expired).");
            }

            if (TERMINAL.contains(parentStatus)) return snapshot(parent);
            if (("ANSWER".equals(action) || "REJECT".equals(action)) &&
                    (!"INCOMING".equals(read(parent, "action")) || !"RINGING".equals(parentStatus)))
                throw new IllegalArgumentException("A ringing incoming call is required for " + action);
            if (!"DIAL".equals(read(parent, "action")) && !"INCOMING".equals(read(parent, "action")))
                throw new IllegalArgumentException("Only an original call can receive call controls.");

            if (CONTROL_ACTIONS.contains(action)) {
                if (!"CONNECTED".equals(parentStatus) && !"ON_HOLD".equals(parentStatus)) {
                    throw new IllegalArgumentException(
                            action + " is only possible while the call is connected.");
                }
                // Already in the requested state -> nothing to send to the phone.
                if (("HOLD".equals(action) && "ON_HOLD".equals(parentStatus))
                        || ("RESUME".equals(action) && "CONNECTED".equals(parentStatus))) {
                    return snapshot(parent);
                }
            }

            if ("PENDING".equals(parentStatus) && "HANGUP".equals(action)) {
                synchronized (parent) {
                    if ("PENDING".equals(read(parent, "status"))) {
                        finish(parent, "CANCELLED", "Cancelled before dialing.", null);
                    }
                }
                return snapshot(parent);
            }

            for (Map<String, Object> c : commands.values()) {
                synchronized (c) {
                    if (action.equals(read(c, "action"))
                            && parentId.equals(read(c, "parentRequestId"))
                            && isActive(read(c, "status"))) {
                        Map<String, Object> out = snapshot(parent);
                        out.put("followUpRequestId", read(c, "requestId"));
                        return out;
                    }
                }
            }

            String requestId = UUID.randomUUID().toString();
            Instant now = Instant.ofEpochMilli(nowMs);
            Map<String, Object> cmd = Collections.synchronizedMap(new LinkedHashMap<>());
            cmd.put("requestId", requestId);
            cmd.put("parentRequestId", parentId);
            cmd.put("action", action);
            cmd.put("status", "PENDING");
            cmd.put("leadId", read(parent, "leadId"));
            cmd.put("leadName", read(parent, "leadName"));
            cmd.put("leadMobile", read(parent, "leadMobile"));
            cmd.put("agentUsername", owner);
            cmd.put("message", action + " queued for the phone.");
            cmd.put("createdAt", now.toString());
            cmd.put("updatedAt", now.toString());
            cmd.put("createdAtMs", nowMs);
            cmd.put("updatedAtMs", nowMs);
            commands.put(requestId, cmd);

            Map<String, Object> out = snapshot(parent);
            out.put("followUpRequestId", requestId);
            return out;
        }
    }

    public Map<String, Object> getCommand(String requestId) {
        if (requestId == null || requestId.isBlank()) return Collections.emptyMap();
        Map<String, Object> command = commands.get(requestId);
        if (command == null) return Collections.emptyMap();
        expireStale(System.currentTimeMillis());
        return snapshot(command);
    }

    public Map<String, Object> claimNextPendingCommand(String deviceId) {
        throw new IllegalArgumentException("agentUsername is required.");
    }

    public Map<String, Object> claimNextPendingCommand(String deviceId, String agentUsername) {
        return claimNextPendingCommand(deviceId, agentUsername, true);
    }

    public Map<String, Object> claimNextPendingCommand(String deviceId, String agentUsername, boolean btConnected) {
        if (deviceId == null || deviceId.isBlank()) throw new IllegalArgumentException("deviceId is required.");
        String wantedUser = identities.resolve(agentUsername);
        String device = deviceId.trim();
        long nowMs = System.currentTimeMillis();

        synchronized (commands) {
            expireStale(nowMs);
            // Never let a copied configuration silently steal another live user's call session.
            for (var entry : companions.entrySet()) {
                Companion old = entry.getValue();
                if (!device.equals(old.deviceId) || wantedUser.equals(entry.getKey())) continue;
                boolean active = commands.values().stream().anyMatch(c ->
                    entry.getKey().equals(read(c, "agentUsername")) &&
                    device.equals(read(c, "deviceId")) && isActive(read(c, "status")));
                if (active || nowMs - old.lastSeenMs <= COMPANION_ONLINE_SECONDS * 1000)
                    throw new IllegalArgumentException("This device is still bound to another telecaller. Close the old Companion, end active calls, and wait 20 seconds.");
                companions.remove(entry.getKey(), old);
            }
            Companion companion = companions.computeIfAbsent(wantedUser, k -> new Companion());
            if (!companion.deviceId.isEmpty() && !device.equals(companion.deviceId)) {
                boolean active = commands.values().stream().anyMatch(c ->
                    wantedUser.equals(read(c, "agentUsername")) &&
                    companion.deviceId.equals(read(c, "deviceId")) && isActive(read(c, "status")));
                if (active || nowMs - companion.lastSeenMs <= COMPANION_ONLINE_SECONDS * 1000)
                    throw new IllegalArgumentException("Another PC is registered for this telecaller. Close its Companion and wait 20 seconds.");
                companion.lastBtTrueMs = 0;
            }
            if (!btConnected && companion.btConnected) {
                for (Map<String, Object> c : commands.values()) synchronized (c) {
                    if (wantedUser.equals(read(c,"agentUsername")) && device.equals(read(c,"deviceId")) &&
                        Set.of("DIAL","INCOMING").contains(read(c,"action")) &&
                        Set.of("RINGING","CONNECTED","ON_HOLD").contains(read(c,"status")))
                        markConnectionLost(c, companion.lastBtTrueMs);
                }
            }
            companion.deviceId = device;
            companion.btConnected = btConnected;
            companion.lastSeenMs = nowMs;
            if (btConnected) companion.lastBtTrueMs = nowMs;
            if (!btConnected) return Map.of("available", false, "agentUsername", wantedUser);

            Map<String, Object> next = commands.values().stream()
                    .filter(c -> "PENDING".equals(read(c, "status")))
                    .filter(c -> wantedUser.equals(read(c, "agentUsername")))
                    .filter(c -> {
                        Map<String, Object> parent = commands.get(read(c, "parentRequestId"));
                        return read(c,"parentRequestId").isBlank() ||
                                (parent != null && isActive(read(parent,"status")) &&
                                 (read(parent,"deviceId").isBlank() || device.equals(read(parent,"deviceId"))));
                    })
                    .min((l, r) -> {
                        int lp = "HANGUP".equals(read(l, "action")) ? 0 : 1;
                        int rp = "HANGUP".equals(read(r, "action")) ? 0 : 1;
                        if (lp != rp) return Integer.compare(lp, rp);
                        return Long.compare(readLong(l, "createdAtMs"), readLong(r, "createdAtMs"));
                    })
                    .orElse(null);

            if (next == null) return Map.of("available", false, "agentUsername", wantedUser);

            synchronized (next) {
                long t = System.currentTimeMillis();
                next.put("status", "DISPATCHED");
                next.put("deviceId", deviceId.trim());
                next.put("message", "Picked up by your Windows companion. Dialing...");
                next.put("updatedAt", Instant.ofEpochMilli(t).toString());
                next.put("updatedAtMs", t);
                Map<String, Object> result = snapshot(next);
                result.put("available", true);
                publish(next);
                return result;
            }
        }
    }

    public Map<String, Object> companionStatus(String agentUsername) {
        String user = agentUsername == null ? "" : agentUsername.trim();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("agentUsername", user);

        Companion c = user.isEmpty() ? null : companions.get(user);
        long nowMs = System.currentTimeMillis();
        long ageSec = c == null ? Long.MAX_VALUE : (nowMs - c.lastSeenMs) / 1000;
        boolean btLive = c != null && (c.btConnected || (nowMs - c.lastBtTrueMs) < BT_STICKY_SECONDS * 1000);

        if (c == null || ageSec > COMPANION_ONLINE_SECONDS) {
            r.put("state", "OFFLINE");
            r.put("online", false);
            r.put("bluetoothConnected", false);
            r.put("message", "Your Windows companion is offline. Open IndoCRM Companion on your PC and make sure "
                    + "its Telecaller Username is exactly \"" + user + "\".");
            return r;
        }

        r.put("online", true);
        r.put("deviceId", c.deviceId);
        r.put("lastSeenSecondsAgo", ageSec);
        r.put("bluetoothConnected", btLive);

        if (!btLive) {
            r.put("state", "PHONE_NOT_CONNECTED");
            r.put("message", "Companion is online. Windows Bluetooth pairing is not enough — keep the IndoCRM Bridge app open on the phone so the command link can open.");
        } else {
            r.put("state", "READY");
            r.put("message", "Phone bridge is ready.");
        }
        return r;
    }

    public Map<String, Object> updateStatus(String requestId, String status, String message) {
        return updateStatus(requestId, status, message, null);
    }

    public Map<String, Object> updateStatus(String requestId, String status, String message, Integer duration) {
        return updateStatus(requestId, status, message, duration, false);
    }

    /**
     * @param exact true when {@code duration} was read from the Android call log (the phone's own record of
     *              the call). That value is the truth: it wins over every timer, and 0 means "never answered".
     */
    public Map<String, Object> updateStatus(String requestId, String status, String message, Integer duration,
                                            boolean exact) {
        if (requestId == null || requestId.isBlank()) throw new IllegalArgumentException("requestId is required.");

        String normalizedStatus = normalize(status);
        if (normalizedStatus.isBlank()) throw new IllegalArgumentException("status is required.");
        if (!ALLOWED_STATUSES.contains(normalizedStatus)) {
            throw new IllegalArgumentException("Unsupported status: " + normalizedStatus);
        }

        Map<String, Object> command = commands.get(requestId);
        if (command == null) return Collections.emptyMap();

        String cleanMessage = message == null || message.isBlank() ? "" : message.trim();
        String action;
        String parentId;

        synchronized (command) {
            String current = read(command, "status");

            if (TERMINAL.contains(current)) {
                // The call was already closed (e.g. the CRM pressed End and the server finished it from
                // its own timers). The phone reads the REAL talk time from its call log a moment later:
                // accept it, otherwise duration stays wrong (often 0 => answered call shown as not answering).
                // Any final status is accepted here (the call may have been closed as FAILED / NO_ANSWER by a
                // timeout while the phone really talked).
                if (Set.of("DIAL", "INCOMING").contains(read(command, "action")) && duration != null && (duration > 0 || (exact && duration == 0))) {
                    applyLateDuration(command, duration, exact);
                }
                return snapshot(command);
            }
            // Ignore stale regressions, but allow CONNECTED <-> ON_HOLD transitions.
            if (rank(normalizedStatus) < rank(current)) return snapshot(command);

            if (TERMINAL.contains(normalizedStatus)) {
                finish(command, normalizedStatus, cleanMessage, duration, exact);
            } else {
                long t = System.currentTimeMillis();
                command.put("status", normalizedStatus);
                if (Set.of("RINGING", "CONNECTED", "ON_HOLD").contains(normalizedStatus))
                    command.remove("recoveryRequired");
                if (!cleanMessage.isEmpty()) command.put("message", cleanMessage);
                if ("CONNECTED".equals(normalizedStatus)) {
                    if (readLong(command, "connectedAtMs") == 0) {
                        command.put("connectedAtMs", t);
                        if (Set.of("DIAL", "INCOMING").contains(read(command, "action")))
                            recordingEvent(() -> { recordings.register(command); recordings.connected(requestId); });
                    }
                    if (readLong(command, "talkSegmentStartedAtMs") == 0) command.put("talkSegmentStartedAtMs", t);
                } else if ("ON_HOLD".equals(normalizedStatus)) {
                    long segmentStart = readLong(command, "talkSegmentStartedAtMs");
                    if (segmentStart > 0) {
                        command.put("talkAccumulatedMs", readLong(command, "talkAccumulatedMs") + Math.max(0L, t - segmentStart));
                        command.put("talkSegmentStartedAtMs", 0L);
                    }
                }
                command.put("updatedAt", Instant.ofEpochMilli(t).toString());
                command.put("updatedAtMs", t);
                publish(command);
                if ("DIAL".equals(read(command, "action"))) syncLiveOutgoingRecord(command);
            }
            action = read(command, "action");
            parentId = read(command, "parentRequestId");
        }

        if (CONTROL_ACTIONS.contains(action) && !parentId.isEmpty() && "COMPLETED".equals(normalizedStatus)) {
            applyControlResultToParent(action, parentId);
        }

        if ("HANGUP".equals(action) && !parentId.isEmpty()) {
            Map<String, Object> parent = commands.get(parentId);
            if (parent != null) {
                synchronized (parent) {
                    if (TERMINAL.contains(read(parent, "status"))) {
                        if ("COMPLETED".equals(normalizedStatus) && duration != null && (duration > 0 || (exact && duration == 0))) {
                            applyLateDuration(parent, duration, exact);
                        }
                    } else {
                        if ("COMPLETED".equals(normalizedStatus)) {
                            if (exact && duration != null && duration >= 0) {
                                finish(parent, "COMPLETED", "Phone confirmed call ended.", duration, true);
                            } else {
                                parent.put("message", "Hang-up requested. Waiting for phone end event.");
                            }
                        } else if ("FAILED".equals(normalizedStatus)) {
                            parent.put("message", "Could not end the call from the CRM: "
                                    + (cleanMessage.isEmpty() ? "phone did not respond." : cleanMessage)
                                    + " End it on the phone.");
                        }
                    }
                }
            }
        }
        return snapshot(command);
    }

    /**
     * The phone confirmed a HOLD / RESUME / MUTE / UNMUTE. Reflect it on the parent call so the
     * CRM page (which polls the parent call) shows the real state and the talk timer pauses/resumes.
     */
    private void applyControlResultToParent(String action, String parentId) {
        Map<String, Object> parent = commands.get(parentId);
        if (parent == null) return;

        switch (action) {
            case "MUTE":
            case "UNMUTE":
                synchronized (parent) {
                    if (TERMINAL.contains(read(parent, "status"))) return;
                    long t = System.currentTimeMillis();
                    parent.put("muted", "MUTE".equals(action));
                    parent.put("updatedAt", Instant.ofEpochMilli(t).toString());
                    parent.put("updatedAtMs", t);
                }
                break;
            case "HOLD":
                updateStatus(parentId, "ON_HOLD", "Call on hold", null);
                break;
            case "RESUME":
                updateStatus(parentId, "CONNECTED", "Call resumed", null);
                break;
            default:
                break;
        }
    }

    private void finish(Map<String, Object> c, String status, String message, Integer duration) {
        finish(c, status, message, duration, false);
    }

    private void finish(Map<String, Object> c, String status, String message, Integer duration, boolean exact) {
        long t = System.currentTimeMillis();
        boolean uncertain = Boolean.TRUE.equals(c.get("durationUncertain"));
        if (uncertain && !(exact && duration != null && duration >= 0)
                && Set.of("DIAL","INCOMING").contains(read(c,"action"))) {
            status = "INTERRUPTED";
            duration = null;
        }
        c.put("status", status);
        c.remove("recoveryRequired");
        if (message != null && !message.isEmpty()) c.put("message", message);
        long segmentStart = readLong(c, "talkSegmentStartedAtMs");
        long accumulated = readLong(c, "talkAccumulatedMs");
        if (segmentStart > 0) accumulated += Math.max(0L, t - segmentStart);
        int secs = (int) (accumulated / 1000L);
        // The phone reads the real talk time from its call log, so its value wins over our timestamps.
        if (exact && duration != null && duration >= 0) {
            secs = duration;
            accumulated = duration * 1000L;
            c.put("durationFromPhone", true);
            c.put("durationExact", true);
            c.remove("durationUncertain");
        } else if (duration != null && duration > 0) {
            secs = duration;
            accumulated = duration * 1000L;
            c.put("durationFromPhone", true);
        }
        // A connection under one second is answered, but it does not manufacture a second of talk time.
        c.put("answered", secs > 0 || (!exact && readLong(c, "connectedAtMs") > 0));
        c.put("talkAccumulatedMs", accumulated);
        c.put("talkSegmentStartedAtMs", 0L);
        c.put("duration", secs);
        c.put("updatedAt", Instant.ofEpochMilli(t).toString());
        c.put("updatedAtMs", t);
        publish(c);
        persistFinalCall(c, status, secs);
    }

    /**
     * Writes the final status + talk time of a finished DIAL into MongoDB (calls collection) from the
     * server itself, so the duration is stored even if the telecaller refreshes the page, closes the
     * browser or logs out while / right after the call.
     */
    private void persistFinalCall(Map<String, Object> c, String status, int secs) {
        if (Set.of("DIAL", "INCOMING").contains(read(c, "action")))
            recordingEvent(() -> { recordings.register(c); recordings.ended(read(c, "requestId"), status, secs); });
        try {
            if ("INCOMING".equals(read(c, "action"))) {
                c.put("incomingPersisted", false);
                incomingDisposition.persist(c, status, secs);
                c.put("incomingPersisted", true);
                return;
            }
            if (!"DIAL".equals(read(c, "action"))) return;
            String requestId = read(c, "requestId");
            if (requestId.isEmpty()) return;
            boolean fromPhone = Boolean.TRUE.equals(c.get("durationFromPhone"));
            callRepository.findFirstByRequestId(requestId).ifPresent(call -> {
                int old = call.getDuration() == null ? 0 : call.getDuration();
                // phone call-log value is exact, so it may also correct a wrong (larger) older value
                call.setDuration(fromPhone || "INTERRUPTED".equals(status) ? secs : Math.max(old, secs));
                int finalSecs = call.getDuration() == null ? 0 : call.getDuration();
                // talk time > 0 = answered. COMPLETED with no talk time = the client never picked up
                call.setCallStatus("INTERRUPTED".equals(status)
                        ? (Boolean.TRUE.equals(c.get("answered")) ? "interrupted_answered" : "interrupted")
                        : finalSecs > 0 ? "ended"
                        : Boolean.TRUE.equals(c.get("answered")) ? "answered"
                        : "COMPLETED".equals(status) ? "no_answer" : status.toLowerCase());
                if (call.getEndedAt() == null) call.setEndedAt(new Date());
                call.setServerFinalized(Boolean.TRUE);
                call.setUpdatedAt(new Date());
                callRepository.save(call);
            });
        } catch (Exception ex) {
            // The terminal incoming command remains eligible for persistence retry.
            LOG.warn("Could not persist finalized SIM call ({}): {}", read(c,"action"), ex.getClass().getSimpleName());
        }
    }

    /** Phone sent the real talk time after the call was already closed: store it and re-save the call. */
    private void applyLateDuration(Map<String, Object> c, int duration, boolean exact) {
        long t = System.currentTimeMillis();
        boolean alreadyExact = Boolean.TRUE.equals(c.get("durationExact"));
        // an exact call-log value is never replaced by a timer estimate
        if ((alreadyExact || Boolean.TRUE.equals(c.get("durationUncertain"))) && !exact) return;
        int current = (int) (readLong(c, "talkAccumulatedMs") / 1000L);
        if (duration == current && (alreadyExact || (!exact && Boolean.TRUE.equals(c.get("answered"))))) return;
        c.put("durationFromPhone", true);
        if (exact) {
            c.put("durationExact", true);
            c.remove("durationUncertain");
            c.remove("recoveryRequired");
            if ("INTERRUPTED".equals(read(c,"status"))) c.put("status","COMPLETED");
        }
        c.put("talkAccumulatedMs", duration * 1000L);
        c.put("duration", duration);
        c.put("answered", duration > 0);
        c.put("updatedAt", Instant.ofEpochMilli(t).toString());
        c.put("updatedAtMs", t);
        publish(c);
        persistFinalCall(c, read(c, "status"), duration);
    }

    /**
     * The browser saves the call record a moment AFTER the call request is created. A very short call
     * (busy / rejected / not reachable) can finish before that record exists, so persistFinalCall found
     * nothing to update. CallService calls this right after saving the record to copy the final result.
     */
    private void syncLiveOutgoingRecord(Map<String,Object> command) {
        String status = read(command, "status");
        if (!Set.of("RINGING","CONNECTED","ON_HOLD").contains(status)) return;
        try {
            callRepository.findFirstByRequestId(read(command,"requestId")).ifPresent(call -> {
                if (Boolean.TRUE.equals(call.getServerFinalized())) return;
                call.setCallStatus(status.toLowerCase(java.util.Locale.ROOT));
                call.setUpdatedAt(new Date());
                callRepository.save(call);
            });
        } catch (RuntimeException e) { LOG.warn("Could not sync live outgoing call status", e); }
    }

    public void syncCallRecord(String requestId) {
        if (requestId == null || requestId.isBlank()) return;
        Map<String, Object> c = commands.get(requestId);
        if (c == null) return;
        synchronized (c) {
            String status = read(c, "status");
            if (!"DIAL".equals(read(c, "action"))) return;
            if (TERMINAL.contains(status)) persistFinalCall(c, status, (int) readLong(c, "duration"));
            else syncLiveOutgoingRecord(c);
        }
    }

    private void expireStale(long nowMs) {
        for (Map<String, Object> c : commands.values()) {
            synchronized (c) {
                String status = read(c, "status");
                if ("INCOMING".equals(read(c, "action")) && TERMINAL.contains(status) && !Boolean.TRUE.equals(c.get("incomingPersisted"))) {
                    persistFinalCall(c, status, (int) readLong(c, "duration"));
                }
                long age = (nowMs - readLong(c, "updatedAtMs")) / 1000;
                long createdAge = (nowMs - readLong(c, "createdAtMs")) / 1000;

                if (Set.of("DIAL","INCOMING").contains(read(c,"action")) &&
                    Set.of("RINGING","CONNECTED","ON_HOLD").contains(status)) {
                    Companion device = companions.get(read(c,"agentUsername"));
                    if (device == null || !read(c,"deviceId").equals(device.deviceId) ||
                        nowMs - device.lastSeenMs > COMPANION_ONLINE_SECONDS * 1000 ||
                        !device.btConnected) {
                        long evidence = device == null ? readLong(c,"updatedAtMs") : device.lastBtTrueMs;
                        markConnectionLost(c, Math.max(readLong(c,"connectedAtMs"), evidence));
                    }
                }
                if ("PENDING".equals(status) && "DIAL".equals(read(c,"action"))) {
                    Companion owner = companions.get(read(c,"agentUsername"));
                    if (owner == null || nowMs - owner.lastSeenMs > COMPANION_ONLINE_SECONDS * 1000) {
                        finish(c, "CANCELLED", "Connection lost before dialing. Start a new call when the phone is ready.", null);
                        continue;
                    }
                }
                if ("PENDING".equals(status) && createdAge > PENDING_TTL_SECONDS) {
                    String agent = read(c, "agentUsername");
                    Companion companion = agent.isEmpty() ? null : companions.get(agent);
                    boolean online = companion != null
                            && (nowMs - companion.lastSeenMs) / 1000 <= COMPANION_ONLINE_SECONDS;
                    if (online && companion.btConnected && createdAge <= PENDING_TTL_SECONDS + 15) {
                        continue;
                    }
                    finish(c, "CANCELLED",
                            "Your Windows companion did not pick this up in time. Check that it is running, "
                          + "the IndoCRM Bridge app is open on the phone, and the Telecaller Username matches your CRM login.",
                            null);
                } else if ("DISPATCHED".equals(status) && age > DISPATCHED_TTL_SECONDS) {
                    finish(c, "FAILED", "The phone did not confirm the call. Keep the IndoCRM Bridge app open and wait until Companion shows Bluetooth Connected.", null);
                } else if (TERMINAL.contains(status) && age > FINISHED_RETENTION_SECONDS) {
                    commands.remove(read(c, "requestId"));
                }
            }
        }
    }

    private void publish(Map<String, Object> c) {
        try {
            SimpMessagingTemplate template = messagingProvider.getIfAvailable();
            if (template == null) return;
            String raw = read(c, "status");
            Map<String, Object> msg = new HashMap<>();
            msg.put("requestId", read(c, "requestId"));
            msg.put("parentRequestId", read(c, "parentRequestId"));
            msg.put("callMethod", "local_sim");
            msg.put("status", crmStatus(raw));
            msg.put("localStatus", raw);
            msg.put("leadId", read(c, "leadId"));
            msg.put("agentUsername", read(c, "agentUsername"));
            msg.put("message", read(c, "message"));
            Object d = c.get("duration");
            long accumulated = readLong(c, "talkAccumulatedMs");
            long segmentStart = readLong(c, "talkSegmentStartedAtMs");
            if (segmentStart > 0) accumulated += Math.max(0L, System.currentTimeMillis() - segmentStart);
            msg.put("duration", (int) (accumulated / 1000L));
            msg.put("timestamp", System.currentTimeMillis());
            template.convertAndSend("/topic/call-status", msg);
        } catch (Exception ignored) {
        }
    }

    private static String crmStatus(String s) {
        switch (s) {
            case "PENDING":
            case "DISPATCHED": return "initiating";
            case "RINGING": return "ringing";
            case "CONNECTED": return "connected";
            case "ON_HOLD": return "on_hold";
            case "COMPLETED": return "completed";
            case "NO_ANSWER": return "no_answer";
            case "BUSY": return "busy";
            case "REJECTED": return "rejected";
            default: return "failed";
        }
    }

    private static int rank(String status) {
        switch (status) {
            case "PENDING": return 0;
            case "DISPATCHED": return 1;
            case "RINGING": return 2;
            case "CONNECTED":
            case "ON_HOLD": return 3;
            default: return 4;
        }
    }

    private static boolean isActive(String status) { return !TERMINAL.contains(status); }

    private static String normalize(Object value) {
        return value == null ? "" : String.valueOf(value).trim().toUpperCase();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String read(Map<String, Object> map, String key) {
        synchronized (map) {
            Object value = map.get(key);
            return value == null ? "" : String.valueOf(value);
        }
    }

    private static long readLong(Map<String, Object> map, String key) {
        synchronized (map) {
            Object value = map.get(key);
            return value instanceof Number ? ((Number) value).longValue() : 0L;
        }
    }

    public java.util.List<Call> liveReportingCalls(String agent) {
        java.util.List<Call> out = new java.util.ArrayList<>();
        expireStale(System.currentTimeMillis());
        for (Map<String,Object> raw : commands.values()) {
            Map<String,Object> c = snapshot(raw);
            String action = read(c,"action"), status = read(c,"status"), owner = read(c,"agentUsername");
            if (!Set.of("DIAL","INCOMING").contains(action) ||
                !Set.of("RINGING","CONNECTED","ON_HOLD").contains(status) ||
                owner.isBlank() || (agent != null && !agent.equals(owner))) continue;
            Call row = new Call();
            row.setRequestId(read(c,"requestId")); row.setAgentUsername(owner);
            row.setDirection("INCOMING".equals(action) ? "incoming" : "outgoing");
            row.setLeadId(read(c,"leadId")); row.setLeadName(read(c,"leadName")); row.setLeadMobile(read(c,"leadMobile"));
            row.setCallStatus(status.toLowerCase(java.util.Locale.ROOT));
            row.setDuration((int) readLong(c,"duration")); row.setStartedAt(new Date(readLong(c,"createdAtMs")));
            row.setCreatedAt(row.getStartedAt()); row.setUpdatedAt(new Date());
            out.add(row);
        }
        return out;
    }

    private static Map<String, Object> snapshot(Map<String, Object> source) {
        synchronized (source) {
            Map<String, Object> copy = new LinkedHashMap<>(source);
            // live talk time (hold time excluded) so the CRM timer always matches the server
            String st = read(source, "status");
            if ("CONNECTED".equals(st) || "ON_HOLD".equals(st)) {
                long acc = readLong(source, "talkAccumulatedMs");
                long seg = readLong(source, "talkSegmentStartedAtMs");
                if (seg > 0) acc += Math.max(0L, System.currentTimeMillis() - seg);
                copy.put("duration", (int) (acc / 1000L));
            }
            return copy;
        }
    }
}


