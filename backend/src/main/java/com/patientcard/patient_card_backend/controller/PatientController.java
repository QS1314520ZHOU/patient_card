package com.patientcard.patient_card_backend.controller;

import com.patientcard.patient_card_backend.model.ConfigBed;
import com.patientcard.patient_card_backend.model.OrderAlertKeywordConfig;
import com.patientcard.patient_card_backend.model.patient.Patient;
import com.patientcard.patient_card_backend.repository.ConfigBedRepository;
import com.patientcard.patient_card_backend.service.OrderAlertConfigService;
import com.patientcard.patient_card_backend.service.PatientRiskService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;

/**
 * 患者卡片接口。legacy 全量端点（GET /api/patients、/{id}、/by-status、
 * /by-dept、/by-dept-status、/departments/list）已删除：static/frontend/docs
 * 均无调用（前端只用 dashboard 与 config-beds），全量患者列表不应无条件暴露。
 * 本体鉴权为宿主 SSO 联调项，此处不自建登录体系；响应一律 no-store。
 */
@RestController
@RequestMapping("/api/patients")
public class PatientController {

    @Autowired
    private ConfigBedRepository configBedRepository;

    @Autowired
    private OrderAlertConfigService orderAlertConfigService;

    @Autowired
    private PatientRiskService patientRiskService;

    @Autowired
    private com.patientcard.patient_card_backend.service.CardSupportService cardSupportService;

    @Autowired
    private com.patientcard.patient_card_backend.service.CardFluidService cardFluidService;

    @Autowired
    private com.patientcard.patient_card_backend.service.DepartmentGroupMappingService groupMappingService;

    @Autowired
    private MongoTemplate mongoTemplate;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection;

    private static void noStore(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
    }

    @GetMapping("/config-beds/{deptCode}")
    public List<ConfigBed> getConfigBedsByDeptCode(@PathVariable String deptCode,
                                                   HttpServletResponse response) {
        noStore(response);
        return configBedRepository.findByDeptCode(deptCode.trim());
    }

    /**
     * 患者卡片专用接口：科室只匹配 deptCode，患者状态固定 admitted。
     */
    @GetMapping("/dashboard/{deptCode}")
    public List<Patient> getDashboardPatients(@PathVariable String deptCode, HttpServletResponse response) {
        List<Patient> patients = mongoTemplate.find(
                new Query(Criteria.where("deptCode").is(deptCode.trim()).and("status").is("admitted")),
                Patient.class,
                patientCollection
        );
        java.util.Map<String, String> aliases = groupMappingService.mapping(deptCode);
        patients.forEach(p -> p.setMedicalGroup(com.patientcard.patient_card_backend.service.DepartmentGroupMappingService.displayName(p.getMedicalGroup(), aliases)));
        patientRiskService.enrich(patients);
        cardSupportService.enrich(patients);
        cardFluidService.enrich(patients, deptCode.trim());
        response.setHeader("X-Server-Time", java.time.Instant.now().toString());
        noStore(response);
        return patients;
    }

    @GetMapping("/order-alert-config/{deptCode}")
    public ResponseEntity<?> getOrderAlertConfig(@PathVariable String deptCode,
                                                 HttpServletResponse response) {
        noStore(response);
        try {
            return ResponseEntity.ok(orderAlertConfigService.getByDeptCode(deptCode));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", ex.getMessage()));
        }
    }

    @PutMapping("/order-alert-config/{deptCode}")
    public ResponseEntity<?> saveOrderAlertConfig(
            @PathVariable String deptCode,
            @RequestBody List<OrderAlertKeywordConfig> configs,
            HttpServletResponse response
    ) {
        noStore(response);
        try {
            return ResponseEntity.ok(orderAlertConfigService.saveByDeptCode(deptCode, configs));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", ex.getMessage()));
        }
    }
}
