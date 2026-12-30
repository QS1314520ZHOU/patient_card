package com.patientcard.patient_card_backend.handover;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Persist generated ISBAR drafts and reviewed drafts for cache display.
 *
 * Retention trade-off: only sources actually cited by the draft are stored
 * with their original text (needed for evidence popovers after a cache
 * hit). Uncited sources are not persisted at all, so a cache hit cannot
 * show the full source timeline; the snapshot endpoint re-reads those.
 * This avoids duplicating whole progress notes in the cache collection.
 */
@Service
public class HandoverStore {
 @Value("${mongo.collections.handoverDraft:handoverDraft}") private String collection="handoverDraft";
 @Value("${handover.cache-ttl-minutes:720}") private long ttlMinutes=720;
 private final MongoTemplate mongo; private final ObjectMapper json;
 private final HandoverConfig config;
 private volatile boolean ttlIndexAttempted;
 private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
 /** While the handover window is still open, cached drafts age out quickly. */
 static final long OPEN_WINDOW_CACHE_MINUTES=15;
 static final int MAX_SECTION_CHARS=4000;
 static final int MAX_REVIEWED_CHARS=20000;
 /** Single Spring constructor: use primary SmartCare MongoTemplate for handoverDraft. */
 public HandoverStore(MongoTemplate mongo,ObjectMapper json,HandoverConfig config){
  this.mongo=mongo;this.json=json;this.config=config;
 }

 /** Build a patient+window key; returns null when identity is incomplete. */
 public static String cacheKey(String dept,String patient,String from,String to,String mrn,String hisPid){
  if(isBlank(dept)||isBlank(patient)||isBlank(from)||isBlank(to)||isBlank(mrn))return null;
  return dept+"|"+patient+"|"+from+"|"+to+"|"+mrn+"|"+Objects.toString(hisPid,"");
 }
 private static boolean isBlank(String s){return s==null||s.isBlank();}

 /** TTL index on expiresAt so expired drafts are removed by MongoDB itself. Best effort, once per JVM. */
 void ensureTtlIndex(){
  if(ttlIndexAttempted||mongo==null)return;
  synchronized(this){
   if(ttlIndexAttempted)return;
   ttlIndexAttempted=true;
   try{mongo.indexOps(collection).ensureIndex(new Index().on("expiresAt",Sort.Direction.ASC).expire(0));}
   catch(Exception ignored){/* load-time expiry check still applies */}
  }
 }

 public HandoverAi.Result load(String key){
  return load(key,null,null,null,null,null,null);
 }

 /** Cross-checks the stored document against the requesting dept/patient/encounter. */
 public HandoverAi.Result load(String key,String dept,String patientId,String mrn,String hisPid,String from,String to){
  if(mongo==null||isBlank(key))return null;
  ensureTtlIndex();
  try{
   Document doc=mongo.findOne(Query.query(Criteria.where("_id").is(key)),Document.class,collection);
   if(doc==null||isExpired(doc))return null;
   if(dept!=null&&!dept.equals(str(doc.get("deptCode"))))return null;
   if(patientId!=null&&!patientId.equals(str(doc.get("patientId"))))return null;
   if(mrn!=null&&!mrn.equals(str(doc.get("mrn"))))return null;
   if(hisPid!=null&&!Objects.toString(hisPid,"").equals(Objects.toString(str(doc.get("hisPid")),"")))return null;
   if(from!=null&&!from.equals(str(doc.get("from"))))return null;
   if(to!=null&&!to.equals(str(doc.get("to"))))return null;
   Object payload=doc.get("payload");
   if(payload==null)return null;
   Map<?,?> map=payload instanceof Map?(Map<?,?>)payload:json.readValue(json.writeValueAsBytes(payload),Map.class);
   if(map==null)return null;
   @SuppressWarnings("unchecked") Map<String,Object> raw=(Map<String,Object>)map;
   // A draft cached while its window was still open must not be served stale.
   if(windowStillOpen(str(raw.get("to")))&&savedAgeMinutes(raw.get("savedAt"))>OPEN_WINDOW_CACHE_MINUTES)return null;
   HandoverAi.Result out=new HandoverAi.Result();
   out.draft=str(raw.get("draft"));out.from=str(raw.get("from"));out.to=str(raw.get("to"));out.asOf=str(raw.get("asOf"));
   out.identity=strMap(raw.get("identity"));out.sections=strMap(raw.get("sections"));
   out.sources=sources(raw.get("sources"));out.availableSources=sources(raw.get("availableSources"));
   if(out.availableSources.isEmpty())out.availableSources=new ArrayList<>(out.sources);
   out.warnings=strList(raw.get("warnings"));out.fromCache=true;out.savedAt=str(raw.get("savedAt"));
   out.reviewedAt=str(raw.get("reviewedAt"));out.reviewed=raw.get("reviewedAt")!=null;
   out.reviewedSections=strMap(raw.get("reviewedSections"));
   out.reviewedDraft=out.reviewedSections.isEmpty()?str(raw.get("reviewedDraft")):deriveDraft(out.reviewedSections);
   out.cacheMissedSave=Boolean.TRUE.equals(raw.get("cacheMissedSave"));
   return out;
  }catch(Exception e){return null;}
 }

 private static boolean isExpired(Document doc){
  Object expires=doc.get("expiresAt");
  return expires instanceof Date&&((Date)expires).before(new Date());
 }
 private static boolean windowStillOpen(String to){
  try{return to!=null&&LocalDateTime.parse(to).isAfter(LocalDateTime.now(ZONE));}
  catch(RuntimeException e){return false;}
 }
 private static long savedAgeMinutes(Object savedAt){
  try{return Math.max(0,(Instant.now().toEpochMilli()-Instant.parse(String.valueOf(savedAt)).toEpochMilli())/60000);}
  catch(Exception e){return Long.MAX_VALUE;}
 }
 private long ttlMinutes(){
  return config!=null&&config.getCacheTtlMinutes()>0?config.getCacheTtlMinutes():ttlMinutes;
 }
 private Instant expiryFor(String to){
  long minutes=Math.max(1,ttlMinutes());
  if(windowStillOpen(to))minutes=Math.min(minutes,OPEN_WINDOW_CACHE_MINUTES);
  return Instant.now().plusSeconds(minutes*60);
 }

 /** @return true when the draft was written to the database */
 @SuppressWarnings("unchecked")
 public boolean save(String key,HandoverAi.Result result,String mrn,String hisPid,String patientId,String dept){
  if(mongo==null||isBlank(key)||result==null)return false;
  ensureTtlIndex();
  try{
   // Refresh must not wipe a reviewed draft for the same window/encounter.
   Document existing=mongo.findOne(Query.query(Criteria.where("_id").is(key)),Document.class,collection);
   if(existing!=null&&!isExpired(existing)&&identityMatches(existing,dept,patientId,mrn,hisPid)
       &&existing.get("payload") instanceof Map){
    Map<String,Object> old=(Map<String,Object>)existing.get("payload");
    if(old.get("reviewedAt")!=null&&result.reviewedAt==null){
     result.reviewedAt=str(old.get("reviewedAt"));
     result.reviewed=true;
     result.reviewedSections=strMap(old.get("reviewedSections"));
     result.reviewedDraft=result.reviewedSections.isEmpty()?str(old.get("reviewedDraft")):deriveDraft(result.reviewedSections);
    }
   }
   Set<String> cited=new LinkedHashSet<>();
   if(result.sections!=null)for(String body:result.sections.values())cited.addAll(HandoverGuard.citedIds(body));
   cited.addAll(HandoverGuard.citedIds(result.draft));
   List<HandoverData.Source> citedSources=new ArrayList<>();
   if(result.sources!=null)for(HandoverData.Source s:result.sources)if(cited.contains(s.id))citedSources.add(s);
   Map<String,Object> payload=new LinkedHashMap<>();
   payload.put("draft",result.draft);payload.put("from",result.from);payload.put("to",result.to);payload.put("asOf",result.asOf);
   payload.put("identity",result.identity);payload.put("sections",result.sections);
   // Only cited sources keep their original text in the cache (see class doc).
   payload.put("sources",sourceMaps(citedSources));
   payload.put("availableSources",sourceMaps(citedSources));
   List<String> warnings=new ArrayList<>(result.warnings==null?List.of():result.warnings);
   warnings.add("缓存仅保留草稿引用来源的原文；未引用资料未入库，核对时请重新读取快照。");
   payload.put("warnings",warnings);
   String savedAt=Instant.now().toString();payload.put("savedAt",savedAt);
   if(result.reviewedAt!=null)payload.put("reviewedAt",result.reviewedAt);
   if(result.reviewedSections!=null&&!result.reviewedSections.isEmpty()){
    payload.put("reviewedSections",result.reviewedSections);
    payload.put("reviewedDraft",deriveDraft(result.reviewedSections));
   }
   Document doc=new Document("_id",key)
     .append("deptCode",dept).append("patientId",patientId)
     .append("mrn",mrn).append("hisPid",hisPid)
     .append("from",result.from).append("to",result.to).append("asOf",result.asOf)
     .append("savedAt",Date.from(Instant.now()))
     .append("expiresAt",Date.from(expiryFor(result.to)))
     .append("payload",payload);
   mongo.save(doc,collection);
   result.fromCache=false;result.savedAt=savedAt;result.savedToDb=true;result.cacheMissedSave=false;
   return true;
  }catch(Exception e){
   result.savedToDb=false;result.cacheMissedSave=true;
   return false;
  }
 }

 private static boolean identityMatches(Document doc,String dept,String patientId,String mrn,String hisPid){
  return Objects.equals(dept,str(doc.get("deptCode")))
      &&Objects.equals(patientId,str(doc.get("patientId")))
      &&Objects.equals(mrn,str(doc.get("mrn")))
      &&Objects.toString(hisPid,"").equals(Objects.toString(str(doc.get("hisPid")),""));
 }

 /** Canonical reviewed draft text derived from sections, in section order. */
 static String deriveDraft(Map<String,String> sections){
  if(sections==null||sections.isEmpty())return "";
  StringBuilder out=new StringBuilder();
  List<String> order=new ArrayList<>(HandoverAi.SECTION_TITLES);
  order.add("未分区原稿");
  for(String title:order){
   String body=sections.get(title);
   if(body==null||body.isBlank())continue;
   if(out.length()>0)out.append("\n\n");
   out.append(title).append("\n").append(body.trim());
  }
  for(Map.Entry<String,String> e:sections.entrySet()){
   if(order.contains(e.getKey())||e.getValue()==null||e.getValue().isBlank())continue;
   if(out.length()>0)out.append("\n\n");
   out.append(e.getKey()).append("\n").append(e.getValue().trim());
  }
  return out.toString();
 }

 /** Validate reviewed sections: known titles only, bounded length, some content. */
 static Map<String,String> validateReviewedSections(Map<String,String> sections){
  if(sections==null||sections.isEmpty())throw new IllegalStateException("核对稿内容为空");
  Set<String> allowed=new LinkedHashSet<>(HandoverAi.SECTION_TITLES);
  allowed.add("未分区原稿");
  Map<String,String> clean=new LinkedHashMap<>();
  int total=0;
  for(Map.Entry<String,String> e:sections.entrySet()){
   if(!allowed.contains(e.getKey()))throw new IllegalStateException("核对稿分区无效");
   String body=e.getValue()==null?"":e.getValue();
   if(body.length()>MAX_SECTION_CHARS)throw new IllegalStateException("核对稿单节内容过长");
   total+=body.length();
   clean.put(e.getKey(),body);
  }
  if(total>MAX_REVIEWED_CHARS)throw new IllegalStateException("核对稿内容过长");
  if(clean.values().stream().allMatch(v->v==null||v.isBlank()))throw new IllegalStateException("核对稿内容为空");
  return clean;
 }

 /**
  * Persist nurse-reviewed ISBAR sections without overwriting model-original
  * sections. The reviewed draft text is derived from the sections (the
  * client-supplied draft is ignored). An expired or missing cache document
  * is never resurrected: the draft must be regenerated first.
  */
 @SuppressWarnings("unchecked")
 public boolean saveReviewed(String key,Map<String,String> sections,String draft,String mrn,String hisPid,String patientId,String dept,String from,String to,String asOf){
  if(mongo==null||isBlank(key))return false;
  Map<String,String> clean=validateReviewedSections(sections);
  ensureTtlIndex();
  Document existing=mongo.findOne(Query.query(Criteria.where("_id").is(key)),Document.class,collection);
  if(existing==null||isExpired(existing)||!(existing.get("payload") instanceof Map)
      ||!identityMatches(existing,dept,patientId,mrn,hisPid)
      ||!Objects.equals(from,str(existing.get("from")))||!Objects.equals(to,str(existing.get("to")))){
   throw new IllegalStateException("核对稿已过期或尚未生成，请重新生成后再保存");
  }
  try{
   Map<String,Object> payload=new LinkedHashMap<>((Map<String,Object>)existing.get("payload"));
   String reviewedAt=Instant.now().toString();
   payload.put("reviewedSections",clean);
   payload.put("reviewedDraft",deriveDraft(clean));
   payload.put("reviewedAt",reviewedAt);
   Document doc=new Document("_id",key)
     .append("deptCode",dept).append("patientId",patientId)
     .append("mrn",mrn).append("hisPid",hisPid)
     .append("from",from).append("to",to).append("asOf",asOf)
     .append("savedAt",existing.get("savedAt")!=null?existing.get("savedAt"):Date.from(Instant.now()))
     .append("reviewedAt",Date.from(Instant.now()))
     .append("expiresAt",Date.from(expiryFor(to)))
     .append("payload",payload);
   mongo.save(doc,collection);
   return true;
  }catch(IllegalStateException e){throw e;}
  catch(Exception e){return false;}
 }

 private static String str(Object v){return v==null?null:String.valueOf(v);}
 private static Map<String,String> strMap(Object v){
  Map<String,String> out=new LinkedHashMap<>();
  if(v instanceof Map)for(Map.Entry<?,?> e:((Map<?,?>)v).entrySet())out.put(String.valueOf(e.getKey()),e.getValue()==null?null:String.valueOf(e.getValue()));
  return out;
 }
 private static List<String> strList(Object v){
  List<String> out=new ArrayList<>();
  if(v instanceof List)for(Object o:(List<?>)v)if(o!=null)out.add(String.valueOf(o));
  return out;
 }
 @SuppressWarnings("unchecked")
 private static List<HandoverData.Source> sources(Object v){
  List<HandoverData.Source> out=new ArrayList<>();
  if(!(v instanceof List))return out;
  for(Object o:(List<?>)v){
   if(!(o instanceof Map))continue;
   Map<String,Object> m=(Map<String,Object>)o;
   HandoverData.Source s=new HandoverData.Source();
   // Spring Data may map id -> _id when saving nested Documents.
   Object id=m.get("id")!=null?m.get("id"):m.get("_id");
   s.id=id==null?null:String.valueOf(id);
   s.kind=str(m.get("kind"));s.title=str(m.get("title"));s.time=str(m.get("time"));s.text=str(m.get("text"));
   s.window=Boolean.TRUE.equals(m.get("window"));s.stale=Boolean.TRUE.equals(m.get("stale"));s.excerpted=Boolean.TRUE.equals(m.get("excerpted"));
   Object sc=m.get("sentChars");if(sc instanceof Number)s.sentChars=((Number)sc).intValue();
   out.add(s);
  }
  return out;
 }
 /** Source maps with id stored as id (not _id) before writing payload. */
 private static List<Map<String,Object>> sourceMaps(List<HandoverData.Source> sources){
  List<Map<String,Object>> out=new ArrayList<>();
  if(sources==null)return out;
  for(HandoverData.Source s:sources){
   Map<String,Object> m=new LinkedHashMap<>();
   m.put("id",s.id);m.put("kind",s.kind);m.put("title",s.title);m.put("time",s.time);m.put("text",s.text);
   m.put("window",s.window);m.put("stale",s.stale);m.put("excerpted",s.excerpted);m.put("sentChars",s.sentChars);
   out.add(m);
  }
  return out;
 }
}
