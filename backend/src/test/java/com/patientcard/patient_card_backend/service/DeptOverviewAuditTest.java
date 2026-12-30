package com.patientcard.patient_card_backend.service;

import com.mongodb.client.result.UpdateResult;
import com.patientcard.patient_card_backend.controller.OpoMarkController;
import com.patientcard.patient_card_backend.controller.OverviewController;
import com.patientcard.patient_card_backend.model.ConfigBed;
import com.patientcard.patient_card_backend.model.overview.MetricValue;
import com.patientcard.patient_card_backend.model.overview.OverviewSnapshot;
import com.patientcard.patient_card_backend.model.patient.RiskAssessment;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeptOverviewAuditTest {

    private PatientRiskService riskService() {
        PatientRiskService service = new PatientRiskService(null, null);
        ReflectionTestUtils.setField(service, "pressureExtremeMax", 9);
        ReflectionTestUtils.setField(service, "pressureHighMax", 12);
        ReflectionTestUtils.setField(service, "pressureMediumMax", 14);
        ReflectionTestUtils.setField(service, "pressureScoreTypesRaw", "bradenScore,pressureDamageScore");
        ReflectionTestUtils.setField(service, "fallScoreType", "fallRisk");
        ReflectionTestUtils.setField(service, "fallMediumMin", 25);
        ReflectionTestUtils.setField(service, "fallHighMin", 45);
        ReflectionTestUtils.setField(service, "nutritionMediumMin", 3);
        ReflectionTestUtils.setField(service, "nutritionHighMin", 5);
        ReflectionTestUtils.setField(service, "pipeScoreType", "pipeRisk");
        return service;
    }

    @Test
    void negatedHighIsNotHighAndVocabularyUnified() {
        assertEquals("unknown", PatientRiskService.levelFromConclusion("无高风险"));
        assertEquals("unknown", PatientRiskService.levelFromConclusion("未达高危"));
        assertEquals("unknown", PatientRiskService.levelFromConclusion("非高风险"));
        assertEquals("unknown", PatientRiskService.levelFromConclusion("不高危"));
        assertEquals("high", PatientRiskService.levelFromConclusion("高风险"));
        assertEquals("high", PatientRiskService.levelFromConclusion("高危"));
        assertEquals("high", VteAssessmentService.normalizeVteLevel("VTE高风险"));
        assertEquals("unknown", VteAssessmentService.normalizeVteLevel("无高危"));
        assertEquals("medium", VteAssessmentService.normalizeVteLevel("中风险"));
    }

    @Test
    void decimalNotTruncatedAndOutOfRangeUnknown() {
        PatientRiskService service = riskService();
        Date now = new Date();
        assertEquals("medium", service.assessmentForValue("bradenScore", 12.5, now, null).getLevel());
        assertEquals("12.5", service.assessmentForValue("bradenScore", 12.5, now, null).getScore());
        assertEquals("unknown", service.assessmentForValue("bradenScore", 24.0, now, null).getLevel());
        assertEquals("unknown", service.assessmentForValue("bradenScore", 5.0, now, "高危").getLevel());
        assertEquals("medium", service.assessmentForValue("fallRisk", 44.9, now, null).getLevel());
        assertEquals("high", service.assessmentForValue("pipeRisk", 5.5, now, null).getLevel());
    }

    @Test
    void pressurePicksLatestAcrossTypesAndStaleFlag() {
        PatientRiskService service = riskService();
        Date old = Date.from(Instant.parse("2026-12-20T00:00:00Z"));
        Date recent = Date.from(Instant.parse("2026-12-29T00:00:00Z"));
        RiskAssessment picked = service.pickPressure(Map.of(
                "bradenScore", new RiskAssessment("high", "高危", "10", old, "bradenScore"),
                "pressureDamageScore", new RiskAssessment("low", "低危", "18", recent, "pressureDamageScore")));
        assertEquals("low", picked.getLevel());
        assertTrue(PatientRiskService.isStale(old, recent));
        assertFalse(PatientRiskService.isStale(recent, recent));
        assertFalse(PatientRiskService.isAssessTimeValid(
                Date.from(Instant.parse("2026-12-30T00:00:00Z")), old, recent));
        assertFalse(PatientRiskService.isAssessTimeValid(old, recent, recent));
    }

    @Test
    void bedKeyDoesNotCollideAndBedsDeduped() {
        assertEquals("1", DeptOverviewService.bedKey("01"));
        assertEquals("1A", DeptOverviewService.bedKey("01A"));
        assertNotEquals(DeptOverviewService.bedKey("1A"), DeptOverviewService.bedKey("1B"));
        assertNotEquals(DeptOverviewService.bedKey("A01"), DeptOverviewService.bedKey("B01"));
        ConfigBed a = bed("01", "01");
        ConfigBed dup = bed("1", "1");
        ConfigBed b = bed("1A", "1A");
        List<String> notes = new ArrayList<>();
        assertEquals(2, DeptOverviewService.dedupeBeds(List.of(a, dup, b), notes).size());
        assertEquals(1, notes.size());
    }

    private ConfigBed bed(String his, String show) {
        ConfigBed bed = new ConfigBed();
        bed.setHisName(his);
        bed.setShowName(show);
        return bed;
    }

    @Test
    void duplicateAdmittedByHisPidDedupedKeepingLatest() {
        Document older = new Document("_id", "a").append("hisPid", "h1")
                .append("icuAdmissionTime", Date.from(Instant.parse("2026-12-28T00:00:00Z")));
        Document newer = new Document("_id", "b").append("hisPid", "h1")
                .append("icuAdmissionTime", Date.from(Instant.parse("2026-12-29T00:00:00Z")));
        Document noHis = new Document("_id", "c");
        List<String> notes = new ArrayList<>();
        List<Document> result = DeptOverviewService.dedupeAdmitted(List.of(older, newer, noHis), notes);
        assertEquals(2, result.size());
        assertEquals("b", result.get(0).getString("_id"));
        assertEquals(1, notes.size());
    }

    @Test
    void reservedGroupNames() {
        assertThrows(IllegalArgumentException.class, () -> DepartmentGroupMappingService.validate(
                List.of(Map.of("source", "一组", "display", "其他"))));
        assertEquals("其他（医疗组）",
                DepartmentGroupMappingService.displayName("其他", Map.of()));
        assertEquals("二组", DepartmentGroupMappingService.displayName("其他", Map.of("其他", "二组")));
    }

    @Test
    void criticalStateClassificationAndScoreRanges() {
        assertEquals("handled", CardDetailService.criticalState(new Document("status", true)));
        assertEquals("pending", CardDetailService.criticalState(new Document("status", "未处理")));
        assertEquals("unknown", CardDetailService.criticalState(new Document("status", "待确认")));
        assertEquals("unknown", CardDetailService.criticalState(new Document()));
        assertTrue(CardDetailService.scoreInRange("RASS", -5));
        assertFalse(CardDetailService.scoreInRange("RASS", 5));
        assertFalse(CardDetailService.scoreInRange("GCS", 15.5));
        assertFalse(CardDetailService.scoreInRange("SOFA", 25));
        assertTrue(CardDetailService.scoreInRange("APACHE II", 71));
    }

    @Test
    void opoMarkBindsEpisode() {
        Date admission = Date.from(Instant.parse("2026-12-28T00:00:00Z"));
        Document mark = new Document("patientId", "p1").append("hisPid", "h1")
                .append("admissionTime", admission);
        assertTrue(OpoMarkService.markAppliesTo(mark, "h1", admission));
        assertFalse(OpoMarkService.markAppliesTo(mark, "h1",
                Date.from(Instant.parse("2026-12-29T00:00:00Z"))));
        assertFalse(OpoMarkService.markAppliesTo(mark, "h2", admission));
        assertTrue(OpoMarkService.markAppliesTo(new Document("patientId", "p1"), "h1", admission));
    }

    @Test
    void opoSaveScopedPreservesOtherPartAndValidatesPatient() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        OpoMarkService service = new OpoMarkService(mongo);
        ReflectionTestUtils.setField(service, "validatePatients", true);
        Document existing = new Document("revision", 3L)
                .append("presetBeds", List.of("28"))
                .append("marks", List.of(new Document("patientId", "old")));
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("patientCardOpoMarks")))
                .thenReturn(existing);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq("patientCardOpoMarks")))
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));
        Date admission = Date.from(Instant.parse("2026-12-28T00:00:00Z"));
        when(mongo.find(any(Query.class), eq(Document.class), eq("patient")))
                .thenReturn(List.of(new Document("_id", "p1").append("hisPid", "h1")
                        .append("hisBed", "28").append("icuAdmissionTime", admission)));

        long revision = service.saveScoped("112", 3, null,
                List.of(Map.of("patientId", "p1", "hisPid", "h1",
                        "markedAt", "2020-01-01T00:00:00Z")), "伪造操作人", "marks");
        assertEquals(4L, revision);
        ArgumentCaptor<Update> captor = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), captor.capture(), eq("patientCardOpoMarks"));
        Document set = (Document) captor.getValue().getUpdateObject().get("$set");
        assertEquals(List.of("28"), set.get("presetBeds")); // 预设不被标记保存清掉
        @SuppressWarnings("unchecked")
        List<Document> marks = (List<Document>) set.get("marks");
        assertEquals(admission, marks.get(0).getDate("admissionTime"));
        assertTrue(marks.get(0).getDate("markedAt").after(
                Date.from(Instant.parse("2026-01-01T00:00:00Z")))); // 服务端时间，不采信客户端
        assertNull(marks.get(0).getString("markedBy")); // 账号不作可信操作人

        // 本科在科校验：查不到患者拒绝保存
        when(mongo.find(any(Query.class), eq(Document.class), eq("patient")))
                .thenReturn(List.of());
        assertThrows(IllegalArgumentException.class, () -> service.saveScoped("112", 3, null,
                List.of(Map.of("patientId", "ghost")), "", "marks"));
        // null 字段不清空
        assertThrows(IllegalArgumentException.class,
                () -> service.saveScoped("112", 3, null, null, "", null));
    }

    @Test
    void opoControllerNullFieldsAndIllegalDeptAre400() {
        OpoMarkController controller = new OpoMarkController(mock(OpoMarkService.class));
        OpoMarkController.SaveRequest req = new OpoMarkController.SaveRequest();
        req.revision = 1L;
        assertEquals(HttpStatus.BAD_REQUEST, controller.save("112", req).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, controller.get(" ").getStatusCode());
        assertEquals("no-store", controller.get(" ").getHeaders().getCacheControl());
    }

    @Test
    void overviewUnknownMetricKeyIs400() {
        DeptOverviewService overview = mock(DeptOverviewService.class);
        OverviewSnapshot snapshot = new OverviewSnapshot();
        MetricValue metric = new MetricValue();
        metric.setMetricKey("inDept");
        snapshot.setMetrics(List.of(metric));
        snapshot.setPatients(List.of());
        snapshot.setDepartures(List.of());
        snapshot.setMetricPatientIds(Map.of());
        snapshot.setMetricDepartureIds(Map.of());
        when(overview.getSnapshot("s1")).thenReturn(snapshot);
        OverviewController controller = new OverviewController(overview, mock(OverviewThemeService.class));
        ResponseEntity<?> response = controller.metricItems("s1", "nope");
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("no-store", response.getHeaders().getCacheControl());
    }
}
