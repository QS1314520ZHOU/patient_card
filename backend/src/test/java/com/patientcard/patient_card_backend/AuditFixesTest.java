package com.patientcard.patient_card_backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.patientcard.patient_card_backend.config.SmartCareMongoConfig;
import com.patientcard.patient_card_backend.config.WebCorsConfig;
import com.patientcard.patient_card_backend.controller.PatientController;
import com.patientcard.patient_card_backend.model.OrderAlertKeywordConfig;
import com.patientcard.patient_card_backend.model.patient.Patient;
import com.patientcard.patient_card_backend.service.OrderAlertConfigService;
import com.patientcard.patient_card_backend.service.OverviewThemeService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 2026-12-30 审计修复回归：敏感字段、CORS、口令 fail-closed、配置校验、集合防重名。 */
class AuditFixesTest {

    @Test
    void patientSensitiveFieldsNotSerialized() throws Exception {
        Patient p = new Patient();
        p.setName("演示患者");
        p.setHisBed("01");
        p.setClinicalDiagnosis("演示诊断");
        p.setIdCard("SECRET-ID");
        p.setTel("SECRET-TEL");
        p.setAddress("SECRET-ADDR");
        p.setInsuranceNumber("SECRET-INS");
        p.setHomePhone("SECRET-HOME");
        p.setContactsName("SECRET-CONTACT");
        p.setContactPhone("SECRET-CPHONE");
        p.setContactAddress("SECRET-CADDR");
        p.setBedDoctorPhone("SECRET-DPHONE");
        p.setBedPhysicianPhone("SECRET-PPHONE");
        String json = new ObjectMapper().writeValueAsString(p);
        assertTrue(json.contains("演示患者"));
        assertTrue(json.contains("演示诊断"));
        for (String secret : Arrays.asList("SECRET-ID", "SECRET-TEL", "SECRET-ADDR", "SECRET-INS",
                "SECRET-HOME", "SECRET-CONTACT", "SECRET-CPHONE", "SECRET-CADDR",
                "SECRET-DPHONE", "SECRET-PPHONE")) {
            assertFalse(json.contains(secret), secret);
        }
        for (String field : Arrays.asList("idCard", "tel", "address", "insuranceNumber",
                "homePhone", "contactsName", "contactPhone", "contactAddress",
                "bedDoctorPhone", "bedPhysicianPhone")) {
            assertFalse(json.contains("\"" + field + "\""), field);
        }
    }

    @Test
    void legacyPatientEndpointsRemovedAndNoBareCrossOrigin() {
        assertNull(PatientController.class.getAnnotation(CrossOrigin.class));
        List<String> paths = new ArrayList<>();
        for (Method m : PatientController.class.getDeclaredMethods()) {
            GetMapping g = m.getAnnotation(GetMapping.class);
            if (g != null) paths.addAll(Arrays.asList(g.value()));
        }
        assertTrue(paths.contains("/dashboard/{deptCode}"));
        assertTrue(paths.contains("/config-beds/{deptCode}"));
        assertTrue(paths.contains("/order-alert-config/{deptCode}"));
        for (String legacy : Arrays.asList("", "/{id}", "/by-status/{status}", "/by-dept/{deptCode}",
                "/by-dept-status/{deptCode}/{status}", "/departments/list")) {
            assertFalse(paths.contains(legacy), legacy);
        }
    }

    @Test
    void corsDefaultsToLocalhostAndRejectsWildcard() throws Exception {
        Method m = WebCorsConfig.class.getDeclaredMethod("resolveAllowedOrigins", String.class);
        m.setAccessible(true);
        String[] defaults = (String[]) m.invoke(null, "");
        assertEquals(4, defaults.length);
        for (String o : defaults) assertTrue(o.contains("localhost") || o.contains("127.0.0.1"));
        String[] configured = (String[]) m.invoke(null, "https://host.example, *");
        assertArrayEquals(new String[]{"https://host.example"}, configured);
    }

    @Test
    void themeEditKeyEmptyFailsClosed() {
        OverviewThemeService svc = new OverviewThemeService(new MockEnvironment(), "", "");
        assertFalse(svc.editingEnabled());
        assertFalse(svc.checkKey(null));
        assertFalse(svc.checkKey("anything"));
        assertThrows(IllegalStateException.class, () -> svc.save(Map.of("newHead", "#112233")));
        OverviewThemeService withKey = new OverviewThemeService(new MockEnvironment(), "", "k1");
        assertTrue(withKey.checkKey("k1"));
        assertFalse(withKey.checkKey("wrong"));
    }

    @Test
    void themeBackupContainsOnlyThemeColors(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("application.yml");
        Files.write(config, ("mongo:\n  password: TOP-SECRET-VALUE\n"
                + "overview:\n  theme:\n    new-head: \"#10B9A0\"\n").getBytes(StandardCharsets.UTF_8));
        OverviewThemeService svc = new OverviewThemeService(
                new MockEnvironment(), config.toString(), "k1");
        svc.save(Map.of("newHead", "#112233"));
        assertFalse(Files.exists(dir.resolve("application.yml.bak")), "不应再生成整文件 .bak");
        Path bak = dir.resolve("application.yml.theme.bak");
        assertTrue(Files.exists(bak));
        String bakText = new String(Files.readAllBytes(bak), StandardCharsets.UTF_8);
        assertFalse(bakText.contains("TOP-SECRET-VALUE"));
        assertTrue(bakText.contains("#112233"));
        String saved = new String(Files.readAllBytes(config), StandardCharsets.UTF_8);
        assertTrue(saved.contains("#112233"));
        assertTrue(saved.contains("TOP-SECRET-VALUE"), "原配置其它段原样保留");
    }

    @Test
    void orderAlertValidationAndUpsertWithoutDrop() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        OrderAlertConfigService svc = new OrderAlertConfigService(mongo);
        assertThrows(IllegalArgumentException.class, () -> svc.saveByDeptCode("../evil", List.of()));
        assertThrows(IllegalArgumentException.class, () -> svc.getByDeptCode(""));
        List<OrderAlertKeywordConfig> many = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            OrderAlertKeywordConfig c = new OrderAlertKeywordConfig();
            c.setKeyword("k" + i);
            many.add(c);
        }
        assertThrows(IllegalArgumentException.class, () -> svc.saveByDeptCode("3439", many));
        OrderAlertKeywordConfig longOne = new OrderAlertKeywordConfig();
        longOne.setKeyword("x".repeat(101));
        assertThrows(IllegalArgumentException.class,
                () -> svc.saveByDeptCode("3439", List.of(longOne)));

        OrderAlertKeywordConfig ok = new OrderAlertKeywordConfig();
        ok.setKeyword("抢救");
        List<OrderAlertKeywordConfig> saved = svc.saveByDeptCode("3439", List.of(ok));
        assertEquals(1, saved.size());
        ArgumentCaptor<String> collection = ArgumentCaptor.forClass(String.class);
        verify(mongo).upsert(any(Query.class), any(Update.class), collection.capture());
        assertEquals("order_alert_config_3439", collection.getValue());
        verify(mongo, never()).dropCollection(anyString());
    }

    @Test
    void ownCollectionMustNotCollideWithSource() throws Exception {
        Method m = SmartCareMongoConfig.class.getDeclaredMethod(
                "validateCollectionNames", String.class, java.util.Collection.class);
        m.setAccessible(true);
        // 正常配置不抛
        m.invoke(null, "handoverDraft", Arrays.asList("patient", "score", "deviceBind", "bedside"));
        // 自有集合改成源集合名 -> 拒绝
        Exception ex = assertThrows(Exception.class,
                () -> m.invoke(null, "patient", Arrays.asList("patient", "score")));
        assertTrue(ex.getCause() instanceof IllegalStateException);
        // 源集合改成自有集合名 -> 拒绝
        Exception ex2 = assertThrows(Exception.class,
                () -> m.invoke(null, "handoverDraft", Arrays.asList("patientCardOpoMarks")));
        assertTrue(ex2.getCause() instanceof IllegalStateException);
        // 空 -> 拒绝
        Exception ex3 = assertThrows(Exception.class,
                () -> m.invoke(null, " ", Arrays.asList("patient")));
        assertTrue(ex3.getCause() instanceof IllegalStateException);
    }
}
