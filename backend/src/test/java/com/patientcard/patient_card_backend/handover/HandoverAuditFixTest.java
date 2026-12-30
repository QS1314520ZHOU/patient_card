package com.patientcard.patient_card_backend.handover;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic-only, offline tests for scrubbing, output validation and cache rules. */
class HandoverAuditFixTest {

    private static HandoverData.Source source(String id, String kind, String title, String text) {
        HandoverData.Source s = new HandoverData.Source();
        s.id = id; s.kind = kind; s.title = title; s.text = text;
        s.time = "2026-11-20T10:00"; s.window = true;
        return s;
    }

    @Test void scrubRemovesKnownIdentifiersAndContactPatterns() {
        var ids = HandoverGuard.identifiers("合成患者甲", "MRN-SYN-1", "HIS-SYN-2", "pid-syn-3");
        String out = HandoverGuard.scrub(
                "合成患者甲 住院号MRN-SYN-1 hisPid=HIS-SYN-2 pid-syn-3 身份证110101199001011234 手机13800138000 座机010-12345678",
                ids);
        for (String secret : List.of("合成患者甲", "MRN-SYN-1", "HIS-SYN-2", "pid-syn-3",
                "110101199001011234", "13800138000", "010-12345678")) {
            assertFalse(out.contains(secret), secret);
        }
    }

    @Test void promptAndEmbeddingInputsContainNoIdentifiers() {
        ObjectMapper mapper = new ObjectMapper();
        List<String> prompts = new ArrayList<>(), embedded = new ArrayList<>();
        HandoverAi ai = new HandoverAi(mapper) {
            @Override List<double[]> embed(List<String> inputs) {
                embedded.addAll(inputs);
                return java.util.Collections.nCopies(inputs.size(), new double[]{1, 0});
            }
            @Override JsonNode post(String path, Object req) {
                prompts.add(mapper.valueToTree(req).path("messages").path(1).path("content").asText());
                return mapper.valueToTree(Map.of("choices", List.of(Map.of(
                        "finish_reason", "stop",
                        "message", Map.of("content", "S现况\n本班记录 [N1]。\nB背景\n历史记录 [N2]。")))));
            }
        };
        ReflectionTestUtils.setField(ai, "base", "https://10.0.0.8");
        ReflectionTestUtils.setField(ai, "model", "synthetic");
        ReflectionTestUtils.setField(ai, "embeddingModel", "synthetic");
        HandoverData.Snapshot snap = new HandoverData.Snapshot();
        snap.from = "2026-11-20T08:00"; snap.to = "2026-11-21T08:00"; snap.asOf = "2026-11-21T10:00";
        snap.mrn = "MRN-SYN-1"; snap.hisPid = "HIS-SYN-2"; snap.patientId = "pid-syn-3";
        snap.identity.put("姓名", "合成患者甲");
        var recent = source("N1", "病程", "合成患者甲病程",
                "2026-11-20 合成患者甲 MRN-SYN-1 手机13800138000 身份证110101199001011234");
        var history = source("N2", "病程", "历史", "合成患者甲 HIS-SYN-2 座机010-12345678");
        history.window = false; history.time = "2026-11-19T10:00";
        snap.sources.addAll(List.of(recent, history));
        ai.generate(snap);
        String all = String.join("\n", prompts) + String.join("\n", embedded);
        for (String secret : List.of("合成患者甲", "MRN-SYN-1", "HIS-SYN-2", "pid-syn-3",
                "13800138000", "110101199001011234", "010-12345678")) {
            assertFalse(all.contains(secret), secret);
        }
        assertFalse(embedded.isEmpty());
    }

    @Test void outputValidationRejectsUncitedInventedAndForbiddenText() {
        var vital = source("V1", "生命体征", "心率", "120 次/分");
        var note = source("N1", "病程", "病程", "合成记录，体温38.5℃，Braden评分12分");
        Map<String, HandoverData.Source> byId = Map.of("V1", vital, "N1", note);
        // Valid: cited, numbers present in cited sources, whitelisted abbreviations.
        HandoverGuard.validateDraft("S现况\n心率120次/分 [V1]。\nA体温\n体温38.5℃ [N1]。\nA专科护理\nBraden 12分 [N1]。", byId);
        // Uncited sentence in a section.
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateDraft("S现况\n心率120次/分 [V1]。病情稳定。", byId));
        // Invented number+unit not in the cited source.
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateDraft("S现况\n心率180次/分 [V1]。", byId));
        // Definitive diagnosis / new treatment suggestion.
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateDraft("S现况\n确诊为合成病 [N1]。", byId));
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateDraft("R待确认\n建议加用合成药 [N1]。", byId));
        // English field name.
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateDraft("S现况\norderName 已记录 [N1]。", byId));
        // Trend reason validation.
        HandoverGuard.validateReason("结合心率120次/分记录", List.of("心率 120 次/分"));
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateReason("心率180次/分", List.of("心率 120 次/分")));
        assertThrows(IllegalStateException.class,
                () -> HandoverGuard.validateReason("建议停用合成药", List.of("合成药")));
    }

    @Test void endpointPolicyDefaultsToPrivateHttps() {
        // Private https allowed; private http needs its switch.
        HandoverGuard.checkEndpoint(URI.create("https://10.0.0.8:8443"), false, false);
        HandoverGuard.checkEndpoint(URI.create("https://127.0.0.1"), false, false);
        HandoverGuard.checkEndpoint(URI.create("https://model-server"), false, false);
        assertThrows(IllegalArgumentException.class,
                () -> HandoverGuard.checkEndpoint(URI.create("http://10.0.0.8"), false, false));
        HandoverGuard.checkEndpoint(URI.create("http://10.0.0.8"), false, true);
        // Public needs its switch even over https, and http stays blocked.
        assertThrows(IllegalArgumentException.class,
                () -> HandoverGuard.checkEndpoint(URI.create("https://8.8.8.8"), false, false));
        HandoverGuard.checkEndpoint(URI.create("https://8.8.8.8"), true, false);
        assertThrows(IllegalArgumentException.class,
                () -> HandoverGuard.checkEndpoint(URI.create("http://8.8.8.8"), true, true));
        assertThrows(IllegalArgumentException.class,
                () -> HandoverGuard.checkEndpoint(URI.create("https://user@10.0.0.8"), false, false));
    }

    @Test void reviewedSectionsWhitelistLengthAndDerivedDraft() {
        assertThrows(IllegalStateException.class,
                () -> HandoverStore.validateReviewedSections(Map.of("未知分区", "x")));
        assertThrows(IllegalStateException.class,
                () -> HandoverStore.validateReviewedSections(Map.of("S现况", "x".repeat(4001))));
        assertThrows(IllegalStateException.class,
                () -> HandoverStore.validateReviewedSections(Map.of("S现况", "  ")));
        String derived = HandoverStore.deriveDraft(Map.of("B背景", "背景文", "S现况", "现况文"));
        assertTrue(derived.indexOf("S现况") < derived.indexOf("B背景"));
        assertTrue(derived.contains("现况文") && derived.contains("背景文"));
    }

    @Test void refreshSaveKeepsReviewedAndStoresOnlyCitedSources() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        HandoverStore store = new HandoverStore(mongo, new ObjectMapper(), new HandoverConfig());
        Document existing = new Document("_id", "k")
                .append("deptCode", "d").append("patientId", "p1").append("mrn", "mrn").append("hisPid", "his")
                .append("expiresAt", Date.from(Instant.now().plusSeconds(3600)))
                .append("payload", Map.of(
                        "reviewedAt", "2026-11-21T11:00:00Z",
                        "reviewedSections", Map.of("S现况", "核对文")));
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("handoverDraft"))).thenReturn(existing);
        HandoverAi.Result r = new HandoverAi.Result();
        r.draft = "新草稿"; r.from = "2026-11-20T08:00"; r.to = "2026-11-21T08:00"; r.asOf = "2026-11-21T10:00";
        r.identity = Map.of("姓名", "合成患者");
        r.sections = Map.of("S现况", "引用 [N1]");
        r.sources = List.of(source("N1", "病程", "引用", "原文一"), source("N2", "病程", "未引用", "原文二"));
        r.availableSources = r.sources;
        r.warnings = List.of();
        assertTrue(store.save("k", r, "mrn", "his", "p1", "d"));
        assertEquals("核对文", r.reviewedSections.get("S现况"));
        ArgumentCaptor<Document> cap = ArgumentCaptor.forClass(Document.class);
        verify(mongo).save(cap.capture(), eq("handoverDraft"));
        @SuppressWarnings("unchecked") Map<String, Object> payload = (Map<String, Object>) cap.getValue().get("payload");
        @SuppressWarnings("unchecked") List<Map<String, Object>> stored = (List<Map<String, Object>>) payload.get("availableSources");
        assertEquals(1, stored.size());
        assertEquals("N1", stored.get(0).get("id"));
        assertNotNull(payload.get("reviewedAt"));
    }

    @Test void expiredReviewedDocumentIsNotResurrected() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        HandoverStore store = new HandoverStore(mongo, new ObjectMapper(), new HandoverConfig());
        Document expired = new Document("_id", "k")
                .append("deptCode", "d").append("patientId", "p1").append("mrn", "mrn").append("hisPid", "his")
                .append("from", "f").append("to", "t")
                .append("expiresAt", Date.from(Instant.now().minusSeconds(60)))
                .append("payload", Map.of("draft", "旧"));
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("handoverDraft"))).thenReturn(expired);
        assertThrows(IllegalStateException.class,
                () -> store.saveReviewed("k", Map.of("S现况", "核对"), "任意草稿", "mrn", "his", "p1", "d", "f", "t", "a"));
        verify(mongo, never()).save(any(Document.class), eq("handoverDraft"));
    }

    @Test void noteParserSkipsBadRowsAndDeduplicates() {
        String json = "{\"code\":0,\"data\":["
                + "{\"BLH\":\"m1\",\"BQDM\":\"W\",\"MBKMC\":\"病程\",\"WBNR\":\"2026-11-20 10:00 合成一\"},"
                + "{\"BLH\":\"m1\",\"BQDM\":\"W\",\"MBKMC\":\"病程\",\"WBNR\":\"2026-11-20 10:00 合成一\"},"
                + "{\"BLH\":\"m1\",\"BQDM\":\"W\",\"MBKMC\":\"病程\"},"
                + "{\"BLH\":\"m1\",\"BQDM\":\"W\",\"MBKMC\":\"病程\",\"WBNR\":\"  \"}]}";
        var report = NoteParser.parseWithReport(json.getBytes(StandardCharsets.UTF_8), "m1", "W", 10, 1000);
        assertEquals(1, report.notes.size());
        assertEquals(2, report.skipped);
        assertEquals(1, report.duplicates);
    }

    @Test void trendStatusWhitelistAndArtifacts() {
        assertTrue(HandoverTrendService.labStatusAllowed("已审核"));
        assertTrue(HandoverTrendService.labStatusAllowed("审核"));
        assertFalse(HandoverTrendService.labStatusAllowed("未审核"));
        assertFalse(HandoverTrendService.labStatusAllowed("已取消"));
        assertFalse(HandoverTrendService.labStatusAllowed(""));
        assertFalse(HandoverTrendService.labStatusAllowed(null));
        assertTrue(HandoverTrendService.artifact("param_spo2", "血氧饱和度", "%", 999));
        assertTrue(HandoverTrendService.artifact("param_HR", "心率", "次/分", 0));
        assertFalse(HandoverTrendService.artifact("param_HR", "心率", "次/分", 80));
        assertFalse(HandoverTrendService.artifact(null, "乳酸", "mmol/L", 2.3));
        assertTrue(HandoverTrendService.artifact(null, "乳酸", "mmol/L", 999));
    }

    @Test void orderClassificationSeparatesCancelled() {
        assertTrue(HandoverData.orderClassification("执行中").startsWith("在执行"));
        assertTrue(HandoverData.orderClassification("已取消").startsWith("已取消"));
        assertTrue(HandoverData.orderClassification("已停止").startsWith("已取消"));
        assertEquals("状态待核对", HandoverData.orderClassification("未知状态"));
    }
}
