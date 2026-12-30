package com.patientcard.patient_card_backend.handover;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HandoverStoreTest {
 @Test void cacheKeyRequiresCoreIdentity(){
  assertNull(HandoverStore.cacheKey(null,"p","f","t","mrn","h"));
  assertNull(HandoverStore.cacheKey("d","p",null,"t","mrn","h"));
  assertNull(HandoverStore.cacheKey("d","p","f","t",null,"h"));
  assertEquals("d|p|f|t|mrn|h",HandoverStore.cacheKey("d","p","f","t","mrn","h"));
  assertEquals("d|p|f|t|mrn|",HandoverStore.cacheKey("d","p","f","t","mrn",null));
 }
 @Test void loadReturnsCachedIsbarAndAiConclusion(){
  MongoTemplate mongo=mock(MongoTemplate.class);
  HandoverStore store=new HandoverStore(mongo,new ObjectMapper(),new HandoverConfig());
  Map<String,Object> payload=new HashMap<>();
  payload.put("draft","合成变化");
  payload.put("from","2026-11-20T08:00");payload.put("to","2026-11-21T08:00");payload.put("asOf","2026-11-21T10:00");
  payload.put("identity",Map.of("姓名","合成患者"));
  payload.put("sections",Map.of("S现况","合成病情 [N1]"));
  Map<String,Object> src=new HashMap<>();src.put("id","N1");src.put("kind","病程");src.put("title","合成病程");src.put("time","2026-11-20T10:00");src.put("text","原文");src.put("window",true);
  payload.put("sources",List.of(src));
  payload.put("availableSources",List.of(src));
  payload.put("warnings",List.of("提醒"));
  payload.put("savedAt","2026-11-21T10:05:00Z");
  payload.put("reviewedAt","2026-11-21T11:00:00Z");
  payload.put("reviewedSections",Map.of("S现况","核对后的病情"));
  payload.put("reviewedDraft","核对后草稿");
  Document doc=new Document("_id","k").append("expiresAt",new java.util.Date(System.currentTimeMillis()+60000)).append("payload",payload);
  when(mongo.findOne(any(Query.class),eq(Document.class),eq("handoverDraft"))).thenReturn(doc);
  HandoverAi.Result out=store.load("k");
  assertNotNull(out);assertTrue(out.fromCache);assertEquals("合成变化",out.draft);
  assertEquals("S现况",out.sections.keySet().iterator().next());
  assertEquals("N1",out.sources.get(0).id);assertEquals("2026-11-21T10:05:00Z",out.savedAt);
  assertEquals(List.of("提醒"),out.warnings);
  assertTrue(out.reviewed);assertEquals("2026-11-21T11:00:00Z",out.reviewedAt);
  assertEquals("核对后的病情",out.reviewedSections.get("S现况"));
  assertEquals("S现况\n核对后的病情",out.reviewedDraft);
 }
 @Test void expiredCacheIsIgnored(){
  MongoTemplate mongo=mock(MongoTemplate.class);
  HandoverStore store=new HandoverStore(mongo,new ObjectMapper(),new HandoverConfig());
  Document doc=new Document("_id","k").append("expiresAt",new java.util.Date(System.currentTimeMillis()-1000)).append("payload",Map.of("draft","旧"));
  when(mongo.findOne(any(Query.class),eq(Document.class),eq("handoverDraft"))).thenReturn(doc);
  assertNull(store.load("k"));
 }
 @Test void savePersistsPayloadAndReportsDbStatus(){
  MongoTemplate mongo=mock(MongoTemplate.class);
  HandoverStore store=new HandoverStore(mongo,new ObjectMapper(),new HandoverConfig());
  HandoverAi.Result r=new HandoverAi.Result();r.draft="合成";r.from="f";r.to="t";r.asOf="a";
  r.identity=Map.of("姓名","合成患者");r.sections=Map.of("S现况","变化 [N1]");
  r.sources=List.of();r.availableSources=List.of();r.warnings=List.of();
  assertTrue(store.save("d|p|f|t|mrn|h",r,"mrn","his","p1","d"));
  ArgumentCaptor<Document> cap=ArgumentCaptor.forClass(Document.class);
  verify(mongo).save(cap.capture(),eq("handoverDraft"));
  assertEquals("d|p|f|t|mrn|h",cap.getValue().getString("_id"));
  assertNotNull(cap.getValue().get("payload"));
  assertNotNull(cap.getValue().get("expiresAt"));
  assertFalse(r.fromCache);assertTrue(r.savedToDb);assertFalse(r.cacheMissedSave);
  doThrow(new RuntimeException("db down")).when(mongo).save(any(Document.class),eq("handoverDraft"));
  assertFalse(store.save("other",r,"mrn","his","p1","d"));
  assertTrue(r.cacheMissedSave);assertFalse(r.savedToDb);
 }
 @SuppressWarnings("unchecked")
 @Test void saveReviewedKeepsModelSectionsAndWritesReviewedFields(){
  MongoTemplate mongo=mock(MongoTemplate.class);
  HandoverStore store=new HandoverStore(mongo,new ObjectMapper(),new HandoverConfig());
  Document existing=new Document("_id","k").append("deptCode","d").append("patientId","p1").append("mrn","mrn").append("hisPid","his").append("from","f").append("to","t").append("expiresAt",new java.util.Date(System.currentTimeMillis()+60000)).append("payload",Map.of("draft","模型稿","sections",Map.of("S现况","模型 [N1]")));
  when(mongo.findOne(any(Query.class),eq(Document.class),eq("handoverDraft"))).thenReturn(existing);
  assertTrue(store.saveReviewed("k",Map.of("S现况","人工核对"),"人工核对草稿","mrn","his","p1","d","f","t","a"));
  ArgumentCaptor<Document> cap=ArgumentCaptor.forClass(Document.class);
  verify(mongo).save(cap.capture(),eq("handoverDraft"));
  Map<String,Object> payload=(Map<String,Object>)cap.getValue().get("payload");
  assertEquals("模型稿",payload.get("draft"));
  assertEquals("模型 [N1]",((Map<?,?>)payload.get("sections")).get("S现况"));
  assertEquals("人工核对",((Map<?,?>)payload.get("reviewedSections")).get("S现况"));
  assertNotNull(payload.get("reviewedAt"));assertEquals("S现况\n人工核对",payload.get("reviewedDraft"));
 }
}
