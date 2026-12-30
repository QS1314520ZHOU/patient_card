package com.patientcard.patient_card_backend.controller;

import com.patientcard.patient_card_backend.service.DepartmentGroupMappingService;
import com.patientcard.patient_card_backend.service.OpoMarkService;
import org.bson.Document;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 其他占床标记接口：病人卡片页读写，科室大屏只经快照只读反映。
 * 日常操作不设口令；保存带 revision 乐观锁，冲突返回 409 由前端提示重开。
 * 响应含患者标识，禁止缓存；跨域由全局配置统一管理，本接口不单独放开。
 */
@RestController
@RequestMapping("/api/opo-marks")
public class OpoMarkController {
    private final OpoMarkService service;

    public OpoMarkController(OpoMarkService service) {
        this.service = service;
    }

    @GetMapping("/{dept}")
    public ResponseEntity<?> get(@PathVariable String dept) {
        try {
            String deptCode = DepartmentGroupMappingService.deptCode(dept);
            Document doc = service.read(deptCode);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("revision", ((Number) doc.get("revision")).longValue());
            body.put("presetBeds", doc.get("presetBeds"));
            body.put("marks", doc.get("marks"));
            return noStore(ResponseEntity.ok(body));
        } catch (IllegalArgumentException ex) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", ex.getMessage())));
        }
    }

    public static class SaveRequest {
        public Long revision;
        public List<String> presetBeds;
        public List<Map<String, String>> marks;
        public String operator;
        /** marks=只保存标记（保留常用床）；preset=只保存常用床（保留标记）；空=全量 */
        public String scope;
    }

    @PutMapping("/{dept}")
    public ResponseEntity<?> save(@PathVariable String dept, @RequestBody(required = false) SaveRequest req) {
        if (req == null || req.revision == null) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", "保存内容不完整，未清空原有标记")));
        }
        String scope = req.scope == null ? "" : req.scope.trim();
        if (scope.isEmpty() && (req.presetBeds == null || req.marks == null)) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", "保存内容不完整，未清空原有标记")));
        }
        if ("marks".equals(scope) && req.marks == null) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", "标记数据缺失，未保存")));
        }
        if ("preset".equals(scope) && req.presetBeds == null) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", "常用床数据缺失，未保存")));
        }
        try {
            long revision = service.saveScoped(dept, req.revision, req.presetBeds, req.marks,
                    req.operator, scope.isEmpty() ? null : scope);
            return noStore(ResponseEntity.ok(Map.of("saved", true, "revision", revision)));
        } catch (ConcurrentModificationException ex) {
            return noStore(ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage())));
        } catch (IllegalArgumentException ex) {
            return noStore(ResponseEntity.badRequest().body(Map.of("error", ex.getMessage())));
        }
    }

    private static ResponseEntity<?> noStore(ResponseEntity<?> response) {
        return ResponseEntity.status(response.getStatusCode())
                .cacheControl(CacheControl.noStore())
                .headers(response.getHeaders())
                .body(response.getBody());
    }
}
