package com.indocrm.indocrm.controller;

import com.indocrm.indocrm.service.PipelineService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/pipeline")
@PreAuthorize("hasAnyRole('TELECALLER','SUPER_ADMIN','ADMIN')")
public class PipelineController {
    private final PipelineService pipeline;
    public PipelineController(PipelineService pipeline) { this.pipeline=pipeline; }
    @GetMapping("/employees") public List<Map<String,String>> employees(Authentication a) { return pipeline.options(a); }
    @GetMapping("/leads") public Map<String,Object> leads(Authentication a,@RequestParam(defaultValue="") String employee,@RequestParam String column,
        @RequestParam(defaultValue="") String search,@RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,@RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to,
        @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="25") int size) {
        return pipeline.list(a,employee,column,search,from,to,page,size);
    }
    @GetMapping("/followups") public List<Map<String,Object>> followups(Authentication a,@RequestParam(defaultValue="") String employee,
        @RequestParam(defaultValue="") String search,@RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,@RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to,@RequestParam(defaultValue="") String status) {
        return pipeline.followups(a,employee,search,from,to,status);
    }
    @GetMapping("/leads/{id}") public Map<String,Object> detail(Authentication a,@PathVariable String id) {return pipeline.detail(a,id);}
    @PutMapping("/leads/{id}") public Map<String,Object> mutate(Authentication a,@PathVariable String id,@RequestBody Map<String,String> data) {return pipeline.mutate(a,id,data);}
    @GetMapping("/report") public Map<String,Object> report(Authentication a,@RequestParam(defaultValue="") String employee,@RequestParam(defaultValue="MONTH") String period,
        @RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,@RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to) {return pipeline.report(a,employee,period,from,to);}
}
