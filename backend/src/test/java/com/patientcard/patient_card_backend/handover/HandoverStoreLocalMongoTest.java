package com.patientcard.patient_card_backend.handover;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 连接本地 MongoDB（127.0.0.1:27017）对 handoverDraft 缓存做真实读写测试。
 * 只使用独立测试键，不修改患者业务数据。
 * opt-in：仅 PATIENT_CARD_LOCAL_MONGO_TEST=true 时运行，默认跳过。
 */
@EnabledIfEnvironmentVariable(named = "PATIENT_CARD_LOCAL_MONGO_TEST", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HandoverStoreLocalMongoTest {
    private static final String URI = "mongodb://127.0.0.1:27017/?serverSelectionTimeoutMS=4000";
    private static final String DB = "patient_card_test";
    private static final String COLLECTION = "handoverDraft";
    private static final String KEY = "localtest|patient-handover-store|2026-11-20T08:00|2026-11-21T08:00|TEST-MRN-LOCAL|TEST-HIS-LOCAL";

    private MongoClient client;
    private MongoTemplate mongo;
    private HandoverStore store;

    @BeforeAll
    void setUp() {
        Assumptions.assumeTrue("true".equals(System.getenv("PATIENT_CARD_LOCAL_MONGO_TEST")),
                "未设置 PATIENT_CARD_LOCAL_MONGO_TEST=true，跳过本地 Mongo 集成测试");
        client = MongoClients.create(URI);
        mongo = new MongoTemplate(client, DB);
        store = new HandoverStore(mongo, new ObjectMapper(), new HandoverConfig());
        cleanup();
    }

    @AfterAll
    void tearDown() {
        cleanup();
        if (client != null) client.close();
    }

    private void cleanup() {
        try {
            mongo.getCollection(COLLECTION).deleteOne(new Document("_id", KEY));
        } catch (Exception ignored) {
            // 库不可用时在用例内断言失败
        }
    }

    @Test
    void saveLoadAndReviewedRoundTripAgainstLocalMongo() {
        assertFalse(mongo.collectionExists(COLLECTION) && mongo.getCollection(COLLECTION)
                        .find(new Document("_id", KEY)).first() != null,
                "测试键应初始不存在");

        HandoverAi.Result draft = new HandoverAi.Result();
        draft.draft = "本地库测试草稿";
        draft.from = "2026-11-20T08:00";
        draft.to = "2026-11-21T08:00";
        draft.asOf = "2026-11-21T10:00";
        draft.identity = Map.of("姓名", "本地测试患者", "床位", "L99");
        draft.sections = new HashMap<>();
        draft.sections.put("S现况", "测试病情变化 [N1]");
        draft.sections.put("B背景", "测试背景 [N1]");
        draft.sections.put("R待确认", "待核对");
        HandoverData.Source src = new HandoverData.Source();
        src.id = "N1";
        src.kind = "病程";
        src.title = "本地测试病程";
        src.time = "2026-11-20T10:00";
        src.text = "本地 MongoDB 集成测试原文";
        src.window = true;
        draft.sources = List.of(src);
        draft.availableSources = List.of(src);
        draft.warnings = List.of("本地测试提醒");

        assertTrue(store.save(KEY, draft, "TEST-MRN-LOCAL", "TEST-HIS-LOCAL", "local-p1", "local-dept"),
                "本地 MongoDB 写入应成功");
        assertTrue(draft.savedToDb);
        assertFalse(draft.cacheMissedSave);
        assertNotNull(draft.savedAt);

        Document raw = mongo.getCollection(COLLECTION).find(new Document("_id", KEY)).first();
        assertNotNull(raw, "集合中应能读到测试文档");
        assertEquals("local-dept", raw.getString("deptCode"));
        assertEquals("TEST-MRN-LOCAL", raw.getString("mrn"));
        assertTrue(raw.getDate("expiresAt").after(new Date()));
        assertTrue(raw.get("payload") instanceof Map);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) raw.get("payload");
        assertEquals("本地库测试草稿", payload.get("draft"));
        assertEquals("测试病情变化 [N1]", ((Map<?, ?>) payload.get("sections")).get("S现况"));

        HandoverAi.Result loaded = store.load(KEY);
        assertNotNull(loaded, "缓存读取应成功");
        assertTrue(loaded.fromCache);
        assertEquals("本地库测试草稿", loaded.draft);
        assertEquals("2026-11-20T08:00", loaded.from);
        assertEquals("本地测试患者", loaded.identity.get("姓名"));
        assertEquals("测试病情变化 [N1]", loaded.sections.get("S现况"));
        assertEquals(1, loaded.sources.size());
        assertEquals("N1", loaded.sources.get(0).id);
        assertEquals("本地 MongoDB 集成测试原文", loaded.sources.get(0).text);
        assertTrue(loaded.warnings.contains("本地测试提醒"));
        assertFalse(loaded.reviewed);

        Map<String,String> reviewed = new HashMap<>();
        reviewed.put("S现况", "人工核对后的病情（无编号）");
        reviewed.put("B背景", "人工核对后的背景");
        assertTrue(store.saveReviewed(KEY, reviewed, "人工核对草稿",
                "TEST-MRN-LOCAL", "TEST-HIS-LOCAL", "local-p1", "local-dept",
                draft.from, draft.to, draft.asOf), "核对稿写入应成功");

        HandoverAi.Result afterReview = store.load(KEY);
        assertNotNull(afterReview);
        assertTrue(afterReview.reviewed);
        assertNotNull(afterReview.reviewedAt);
        assertEquals("人工核对后的病情（无编号）", afterReview.reviewedSections.get("S现况"));
        assertEquals("S现况\n人工核对后的病情（无编号）\n\nB背景\n人工核对后的背景", afterReview.reviewedDraft);
        assertEquals("本地库测试草稿", afterReview.draft, "模型原稿不应被核对稿覆盖");
        assertEquals("测试病情变化 [N1]", afterReview.sections.get("S现况"), "模型 sections 不应被覆盖");

        Document reviewedDoc = mongo.getCollection(COLLECTION).find(new Document("_id", KEY)).first();
        assertNotNull(reviewedDoc);
        assertNotNull(reviewedDoc.getDate("reviewedAt"));

        // 过期后 load 返回 null
        mongo.getCollection(COLLECTION).updateOne(
                new Document("_id", KEY),
                new Document("$set", new Document("expiresAt", new Date(System.currentTimeMillis() - 1000))));
        assertNull(store.load(KEY), "过期缓存应返回 null");

        cleanup();
        assertNull(mongo.getCollection(COLLECTION).find(new Document("_id", KEY)).first(), "测试数据应已清理");
    }

    @Test
    void cacheKeyFormatMatchesControllerContract() {
        assertEquals(KEY, HandoverStore.cacheKey(
                "localtest", "patient-handover-store",
                "2026-11-20T08:00", "2026-11-21T08:00",
                "TEST-MRN-LOCAL", "TEST-HIS-LOCAL"));
    }
}
