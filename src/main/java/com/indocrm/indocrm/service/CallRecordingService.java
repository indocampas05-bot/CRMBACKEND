package com.indocrm.indocrm.service;

import com.mongodb.client.gridfs.model.GridFSFile;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.data.mongodb.gridfs.GridFsTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.util.Date;
import java.util.List;
import java.util.Map;

@Service
public class CallRecordingService {
    private static final String COLLECTION = "call_recordings";
    private static final long MAX_BYTES = 100L * 1024 * 1024;
    private final MongoTemplate mongo;
    private final GridFsTemplate grid;

    public CallRecordingService(MongoTemplate mongo, GridFsTemplate grid) {
        this.mongo = mongo;
        this.grid = grid;
    }

    private Query byId(String id) {
        return Query.query(Criteria.where("_id").is(id));
    }

    private Criteria owner(String id, String username) {
        return Criteria.where("_id").is(id).and("agentUsername").is(username);
    }

    // Persist a durable session before the DIAL command becomes available to the companion.
    public void register(Map<String, Object> command) {
        Document d = new Document("_id", command.get("requestId"))
            .append("agentUsername", command.get("agentUsername"))
            .append("direction", "INCOMING".equals(command.get("action")) ? "incoming" : "outgoing")
            .append("leadId", command.get("leadId"))
            .append("leadName", command.get("leadName"))
            .append("leadMobile", command.get("leadMobile"))
            .append("createdAt", new Date())
            .append("callStatus", "PENDING")
            .append("recordingStatus", "WAITING_FOR_CONNECTION");
        // A reconnect or duplicate event must never reset consent, ownership or uploaded audio.
        Update initial = new Update();
        d.forEach((key, value) -> { if (!"_id".equals(key)) initial.setOnInsert(key, value); });
        mongo.upsert(byId(String.valueOf(command.get("requestId"))), initial, COLLECTION);
    }

    public void connected(String id) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)
            .and("recordingStatus").is("WAITING_FOR_CONNECTION")),
            new Update().set("connectedAt", new Date())
                .set("callStatus", "CONNECTED")
                .set("recordingStatus", "AWAITING_CONSENT"), COLLECTION);
    }

    // Called only after the notice has actually been delivered and agreement obtained.
    // This is an attestation by the authenticated agent; do not invoke automatically on CONNECTED.
    public void confirmConsent(String id, String username) {
        var result = mongo.updateFirst(Query.query(owner(id, username)
                .and("recordingStatus").is("AWAITING_CONSENT").and("endedAt").exists(false)),
            new Update().set("consentConfirmedAt", new Date())
                .set("recordingStatus", "RECORDING_AUTHORIZED"), COLLECTION);
        if (result.getMatchedCount() == 0) {
            Document existing = mongo.findOne(Query.query(owner(id, username)), Document.class, COLLECTION);
            if (existing == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            if (!"RECORDING_AUTHORIZED".equals(existing.getString("recordingStatus"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Call is not eligible for recording");
            }
        }
    }

    // Call end and upload are separate events. Do not require the in-memory command to still exist.
    public void ended(String id, String status, int seconds) {
        Date now = new Date();
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("endedAt").exists(false)),
            new Update().set("endedAt", now).set("duration", seconds).set("callStatus", status), COLLECTION);
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("endedAt").exists(true)),
            new Update().set("duration", seconds).set("callStatus", status), COLLECTION);
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)
                .and("recordingStatus").is("RECORDING_AUTHORIZED").and("endedAt").exists(true)),
            new Update().set("recordingStatus", "AWAITING_UPLOAD"), COLLECTION);
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)
                .and("recordingStatus").in("WAITING_FOR_CONNECTION", "AWAITING_CONSENT")
                .and("endedAt").exists(true)),
            new Update().set("recordingStatus", "NOT_RECORDED"), COLLECTION);
    }

    public void abandon(String id, String username) {
        mongo.updateFirst(Query.query(owner(id, username).and("recordingStatus")
                .in("RECORDING_AUTHORIZED", "AWAITING_UPLOAD")),
            new Update().set("recordingStatus", "NOT_RECORDED"), COLLECTION);
    }

    public Document mine(String id, String username) {
        Document d = mongo.findOne(Query.query(owner(id, username)), Document.class, COLLECTION);
        if (d == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        d.remove("gridFsId");
        return d;
    }

    public Document upload(String id, String username, MultipartFile audio) throws IOException {
        Document current = mine(id, username);
        if ("READY".equals(current.getString("recordingStatus"))) return current;
        if (audio.isEmpty() || audio.getSize() < 44 || audio.getSize() > MAX_BYTES)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a WAV file, up to 100 MiB");

        try (BufferedInputStream stream = new BufferedInputStream(audio.getInputStream())) {
            stream.mark(12);
            byte[] h = stream.readNBytes(12);
            stream.reset();
            if (h.length != 12 || h[0] != 'R' || h[1] != 'I' || h[2] != 'F' || h[3] != 'F'
                    || h[8] != 'W' || h[9] != 'A' || h[10] != 'V' || h[11] != 'E')
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid WAV header");

            var claim = mongo.updateFirst(Query.query(owner(id, username)
                    .and("recordingStatus").is("AWAITING_UPLOAD")
                    .and("consentConfirmedAt").exists(true).and("endedAt").exists(true)),
                new Update().set("recordingStatus", "UPLOADING").set("uploadStartedAt", new Date()), COLLECTION);
            if (claim.getMatchedCount() == 0) {
                Document again = mine(id, username);
                if ("READY".equals(again.getString("recordingStatus"))) return again;
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Recording is not ready for upload or upload is in progress");
            }

            ObjectId fileId;
            try {
                fileId = grid.store(stream, id + ".wav", "audio/wav",
                        new Document("requestId", id));
            } catch (RuntimeException failure) {
                mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("recordingStatus").is("UPLOADING")),
                    new Update().set("recordingStatus", "AWAITING_UPLOAD").unset("uploadStartedAt"), COLLECTION);
                throw failure;
            }

            // If this update fails ambiguously, retain the file for reconciliation instead of deleting audio.
            var complete = mongo.updateFirst(Query.query(Criteria.where("_id").is(id)
                    .and("recordingStatus").is("UPLOADING")),
                new Update().set("recordingStatus", "READY").set("gridFsId", fileId)
                    .set("mimeType", "audio/wav").set("sizeBytes", audio.getSize())
                    .set("uploadedAt", new Date()).unset("uploadStartedAt"), COLLECTION);
            if (complete.getMatchedCount() == 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Upload needs reconciliation");
        }
        return mine(id, username);
    }

    public List<Document> list(String agent, String status, int page, int size) {
        Query q = new Query();
        if (agent != null && !agent.isBlank()) q.addCriteria(Criteria.where("agentUsername").is(agent.trim()));
        if (status != null && !status.isBlank()) q.addCriteria(Criteria.where("recordingStatus").is(status.trim()));
        q.with(Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("_id")));
        q.skip((long) Math.max(0, page) * size).limit(size);
        q.fields().exclude("gridFsId");
        return mongo.find(q, Document.class, COLLECTION);
    }

    public GridFSFile readyFile(String id) {
        Document d = mongo.findOne(byId(id), Document.class, COLLECTION);
        if (d == null || !"READY".equals(d.getString("recordingStatus")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Recording is not available");
        GridFSFile file = grid.findOne(Query.query(Criteria.where("_id").is(d.getObjectId("gridFsId"))));
        if (file == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Audio file is missing");
        return file;
    }
}
