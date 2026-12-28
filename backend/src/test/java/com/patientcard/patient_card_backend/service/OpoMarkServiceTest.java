package com.patientcard.patient_card_backend.service;

import com.mongodb.client.result.UpdateResult;
import com.patientcard.patient_card_backend.model.overview.GroupSummary;
import com.patientcard.patient_card_backend.model.overview.OverviewPatient;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpoMarkServiceTest {

    @Test
    void presetBedsAreTrimmedAndDeduped() {
        assertEquals(List.of("28", "29"), OpoMarkService.validatePresetBeds(List.of(" 28 ", "29", "28")));
        assertEquals(List.of(), OpoMarkService.validatePresetBeds(null));
        assertThrows(IllegalArgumentException.class, () -> OpoMarkService.validatePresetBeds(List.of(" ")));
        assertThrows(IllegalArgumentException.class,
                () -> OpoMarkService.validatePresetBeds(Collections.nCopies(101, "01")));
    }

    @Test
    void marksAreDedupedByPatientAndKeepOriginalMarkedAt() {
        List<Document> rows = OpoMarkService.validateMarks(List.of(
                Map.of("patientId", "p1", "hisPid", "h1", "bed", "28",
                        "markedAt", "2026-12-28T01:00:00Z", "markedBy", "张护士"),
                Map.of("patientId", "p1", "bed", "28"),
                Map.of("patientId", "p2", "bed", "29")), "李医生");
        assertEquals(2, rows.size());
        assertEquals("张护士", rows.get(0).getString("markedBy"));
        assertEquals(Date.from(java.time.Instant.parse("2026-12-28T01:00:00Z")), rows.get(0).getDate("markedAt"));
        // 新标记补操作人与当前时间
        assertEquals("李医生", rows.get(1).getString("markedBy"));
        assertNotNull(rows.get(1).getDate("markedAt"));
        assertThrows(IllegalArgumentException.class,
                () -> OpoMarkService.validateMarks(List.of(Map.of("patientId", " ")), ""));
    }

    @Test
    void saveInsertsFirstDocumentAndReturnsRevision() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        OpoMarkService service = new OpoMarkService(mongo);
        long revision = service.save("112", 0, List.of("28", "29"),
                List.of(Map.of("patientId", "p1", "bed", "28")), "张护士");
        assertEquals(1L, revision);
        ArgumentCaptor<Document> captor = ArgumentCaptor.forClass(Document.class);
        verify(mongo).insert(captor.capture(), eq("patientCardOpoMarks"));
        assertEquals("dept:112", captor.getValue().getString("_id"));
        assertEquals(List.of("28", "29"), captor.getValue().get("presetBeds"));
    }

    @Test
    void optimisticLockConflictIsReported() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        OpoMarkService service = new OpoMarkService(mongo);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq("patientCardOpoMarks")))
                .thenReturn(UpdateResult.acknowledged(0, 0L, null));
        assertThrows(ConcurrentModificationException.class,
                () -> service.save("112", 3, List.of(), List.of(), ""));
        ArgumentCaptor<Query> captor = ArgumentCaptor.forClass(Query.class);
        verify(mongo).updateFirst(captor.capture(), any(Update.class), eq("patientCardOpoMarks"));
        assertEquals("dept:112", captor.getValue().getQueryObject().getString("_id"));
        assertEquals(3L, captor.getValue().getQueryObject().get("revision"));
    }

    @Test
    void markedPatientIdsReadsStoredMarks() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        OpoMarkService service = new OpoMarkService(mongo);
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("patientCardOpoMarks")))
                .thenReturn(new Document("revision", 2L)
                        .append("presetBeds", List.of("28"))
                        .append("marks", List.of(
                                new Document("patientId", "p1"),
                                new Document("patientId", " p2 "),
                                new Document("bed", "29"))));
        assertEquals(Set.of("p1", "p2"), service.markedPatientIds("112"));
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("patientCardOpoMarks"))).thenReturn(null);
        assertTrue(service.markedPatientIds("112").isEmpty());
        assertEquals(0L, ((Number) service.read("112").get("revision")).longValue());
    }

    @Test
    void inDeptSplitAndOpoGroupExcludeOpoFromMedicalGroups() {
        OverviewPatient a = patient("a", "一组", false);
        OverviewPatient b = patient("b", "一组", true);
        OverviewPatient c = patient("c", null, false);
        List<OverviewPatient> patients = List.of(a, b, c);
        assertArrayEquals(new int[]{2, 1}, DeptOverviewService.splitInDeptAndOpo(patients));
        List<GroupSummary> groups = DeptOverviewService.buildGroups(patients);
        assertEquals(3, groups.size());
        assertEquals("一组", groups.get(0).getGroupName());
        assertEquals(1, groups.get(0).getCount());
        assertEquals("未分组", groups.get(1).getGroupName());
        assertEquals("OPO", groups.get(2).getGroupName());
        assertEquals(List.of("b"), groups.get(2).getPatientIds());
    }

    private OverviewPatient patient(String id, String group, boolean opo) {
        OverviewPatient p = new OverviewPatient();
        p.setId(id);
        p.setMedicalGroup(group);
        p.setOpo(opo);
        return p;
    }
}
