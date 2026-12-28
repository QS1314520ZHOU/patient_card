package com.patientcard.patient_card_backend.controller;

import com.patientcard.patient_card_backend.service.DepartmentGroupMappingService;
import com.patientcard.patient_card_backend.service.OpoMarkService;
import org.bson.Document;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * OPO 占床标记接口：病人卡片页读写，科室大屏只经快照只读反映。
 * 日常操作不设口令；保存带 revision 乐观锁，冲突返回 409 由前端提示重开。
 */
@RestController
@RequestMapping("/api/opo-marks")
@CrossOrigin
public class OpoMarkController {
    private final OpoMarkService service;

    public OpoMarkController(OpoMarkService service) {
        this.service = service;
    }

    @GetMapping("/{dept}")
    public Map<String, Object> get(@PathVariable String dept) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        Document doc = service.read(deptCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revision", ((Number) doc.get("revision")).longValue());
        body.put("presetBeds", doc.get("presetBeds"));
        body.put("marks", doc.get("marks"));
        return body;
    }

    public static class SaveRequest {
        public long revision;
        public List<String> presetBeds;
        public List<Map<String, String>> marks;
        public String operator;
    }

    @PutMapping("/{dept}")
    public ResponseEntity<?> save(@PathVariable String dept, @RequestBody SaveRequest req) {
        if (req == null) return ResponseEntity.badRequest().body(Map.of("error", "保存内容为空"));
        try {
            long revision = service.save(dept, req.revision, req.presetBeds, req.marks, req.operator);
            return ResponseEntity.ok(Map.of("saved", true, "revision", revision));
        } catch (ConcurrentModificationException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }
}
