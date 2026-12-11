package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.service.CallRecordingService;
import com.mongodb.client.gridfs.model.GridFSFile;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.gridfs.GridFsTemplate;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/call-recordings")
public class CallRecordingController {
    private final CallRecordingService service;
    private final GridFsTemplate grid;
    private static final Logger LOG = LoggerFactory.getLogger(CallRecordingController.class);

    public CallRecordingController(CallRecordingService service, GridFsTemplate grid) {
        this.service = service;
        this.grid = grid;
    }

    @GetMapping("/{id}/status")
    @PreAuthorize("hasAnyRole('TELECALLER','EMPLOYEE','ADMIN','SUPER_ADMIN')")
    public Document mine(@PathVariable String id, Authentication auth) {
        return service.mine(id, auth.getName());
    }

    @PostMapping("/{id}/consent")
    @PreAuthorize("hasAnyRole('TELECALLER','EMPLOYEE','ADMIN','SUPER_ADMIN')")
    public Map<String, String> consent(@PathVariable String id, Authentication auth) {
        service.confirmConsent(id, auth.getName());
        return Map.of("status", "RECORDING_AUTHORIZED");
    }

    @PostMapping("/{id}/abandon")
    @PreAuthorize("hasAnyRole('TELECALLER','EMPLOYEE','ADMIN','SUPER_ADMIN')")
    public Map<String, String> abandon(@PathVariable String id, Authentication auth) {
        service.abandon(id, auth.getName());
        return Map.of("status", "NOT_RECORDED");
    }

    @PostMapping(value = "/{id}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyRole('TELECALLER','EMPLOYEE','ADMIN','SUPER_ADMIN')")
    public Document upload(@PathVariable String id, @RequestParam("audio") MultipartFile audio,
                           Authentication auth) throws IOException {
        return service.upload(id, auth.getName(), audio);
    }

    @GetMapping("/admin")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public List<Document> list(@RequestParam(required = false) String agent,
                               @RequestParam(required = false) String status,
                               @RequestParam(defaultValue = "0") int page,
                               @RequestParam(defaultValue = "25") int size,
                               Authentication auth) {
        LOG.info("Recording list accessed by {}", auth.getName());
        return service.list(agent, status, page, Math.max(1, Math.min(100, size)));
    }

    @GetMapping("/admin/{id}/audio")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ResponseEntity<StreamingResponseBody> audio(@PathVariable String id,
                     @RequestParam(defaultValue = "false") boolean download, Authentication auth) {
        GridFSFile f = service.readyFile(id);
        LOG.info("Recording {} accessed by {} (download={})", id, auth.getName(), download);
        StreamingResponseBody body = out -> {
            try (var in = grid.getResource(f).getInputStream()) { in.transferTo(out); }
        };
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("audio/wav"))
            .contentLength(f.getLength()).cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.builder(download ? "attachment" : "inline").filename(id + ".wav").build().toString())
            .body(body);
    }
}
