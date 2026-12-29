package com.patientcard.patient_card_backend.handover;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Persist generated ISBAR drafts, AI conclusions and reviewed drafts for cache display. */
@Service
public class HandoverStore {
 @Value("${mongo.collections.handoverDraft:handoverDraft}") private String collection="handoverDraft";
 @Value("${handover.cache-ttl-minutes:720}") private long ttlMinutes=720;
 private final MongoTemplate mongo; private final ObjectMapper json;
 private final HandoverConfig config;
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

 public HandoverAi.Result load(String key){
  if(mongo==null||isBlank(key))return null;
  try{
   Document doc=mongo.findOne(Query.query(Criteria.where("_id").is(key)),Document.class,collection);
   if(doc==null)return null;
   Object expires=doc.get("expiresAt");
   if(expires instanceof Date&&((Date)expires).before(new Date()))return null;
   Object payload=doc.get("payload");
   if(payload==null)return null;
   Map<?,?> map=payload instanceof Map?(Map<?,?>)payload:json.readValue(json.writeValueAsBytes(payload),Map.class);
   if(!(map instanceof Map))return null;
   @SuppressWarnings("unchecked") Map<String,Object> raw=(Map<String,Object>)map;
   HandoverAi.Result out=new HandoverAi.Result();
   out.draft=str(raw.get("draft"));out.from=str(raw.get("from"));out.to=str(raw.get("to"));out.asOf=str(raw.get("asOf"));
   out.identity=strMap(raw.get("identity"));out.sections=strMap(raw.get("sections"));
   out.sources=sources(raw.get("sources"));out.availableSources=sources(raw.get("availableSources"));
   out.warnings=strList(raw.get("warnings"));out.fromCache=true;out.savedAt=str(raw.get("savedAt"));
   out.reviewedAt=str(raw.get("reviewedAt"));out.reviewed=raw.get("reviewedAt")!=null;
   out.reviewedSections=strMap(raw.get("reviewedSections"));
   out.reviewedDraft=str(raw.get("reviewedDraft"));
   out.cacheMissedSave=Boolean.TRUE.equals(raw.get("cacheMissedSave"));
   return out;
  }catch(Exception e){return null;}
 }

 /** @return true when the draft was written to the database */
 public boolean save(String key,HandoverAi.Result result,String mrn,String hisPid,String patientId,String dept){
  if(mongo==null||isBlank(key)||result==null)return false;
  try{
   Map<String,Object> payload=new LinkedHashMap<>();
   payload.put("draft",result.draft);payload.put("from",result.from);payload.put("to",result.to);payload.put("asOf",result.asOf);
   payload.put("identity",result.identity);payload.put("sections",result.sections);
   payload.put("sources",normalizeSources(result.sources));
   payload.put("availableSources",normalizeSources(result.availableSources));
   payload.put("warnings",result.warnings==null?new ArrayList<String>():result.warnings);
   String savedAt=Instant.now().toString();payload.put("savedAt",savedAt);
   if(result.reviewedAt!=null)payload.put("reviewedAt",result.reviewedAt);
   if(result.reviewedSections!=null)payload.put("reviewedSections",result.reviewedSections);
   if(result.reviewedDraft!=null)payload.put("reviewedDraft",result.reviewedDraft);
   long minutes=config!=null&&config.getCacheTtlMinutes()>0?config.getCacheTtlMinutes():ttlMinutes;
   Document doc=new Document("_id",key)
     .append("deptCode",dept).append("patientId",patientId)
     .append("mrn",mrn).append("hisPid",hisPid)
     .append("from",result.from).append("to",result.to).append("asOf",result.asOf)
     .append("savedAt",Date.from(Instant.now()))
     .append("expiresAt",Date.from(Instant.now().plusSeconds(Math.max(1,minutes)*60)))
     .append("payload",payload);
   mongo.save(doc,collection);
   result.fromCache=false;result.savedAt=savedAt;result.savedToDb=true;result.cacheMissedSave=false;
   return true;
  }catch(Exception e){
   result.savedToDb=false;result.cacheMissedSave=true;
   return false;
  }
 }

 /** Persist nurse-reviewed ISBAR sections without overwriting model-original sections. */
 @SuppressWarnings("unchecked")
 public boolean saveReviewed(String key,Map<String,String> sections,String draft,String mrn,String hisPid,String patientId,String dept,String from,String to,String asOf){
  if(mongo==null||isBlank(key)||sections==null||sections.isEmpty())return false;
  try{
   Document existing=mongo.findOne(Query.query(Criteria.where("_id").is(key)),Document.class,collection);
   Map<String,Object> payload=existing!=null&&existing.get("payload") instanceof Map
     ? new LinkedHashMap<>((Map<String,Object>)existing.get("payload"))
     : new LinkedHashMap<>();
   String reviewedAt=Instant.now().toString();
   payload.put("reviewedSections",sections);
   payload.put("reviewedDraft",draft==null?"":draft);
   payload.put("reviewedAt",reviewedAt);
   long minutes=config!=null&&config.getCacheTtlMinutes()>0?config.getCacheTtlMinutes():ttlMinutes;
   Document doc=new Document("_id",key)
     .append("deptCode",dept).append("patientId",patientId)
     .append("mrn",mrn).append("hisPid",hisPid)
     .append("from",from).append("to",to).append("asOf",asOf)
     .append("savedAt",existing!=null?existing.get("savedAt"):Date.from(Instant.now()))
     .append("reviewedAt",Date.from(Instant.now()))
     .append("expiresAt",Date.from(Instant.now().plusSeconds(Math.max(1,minutes)*60)))
     .append("payload",payload);
   mongo.save(doc,collection);
   return true;
  }catch(Exception e){return false;}
 }

 private static String str(Object v){return v==null?null:String.valueOf(v);}
 @SuppressWarnings("unchecked")
 private static Map<String,String> strMap(Object v){
  Map<String,String> out=new LinkedHashMap<>();
  if(v instanceof Map)for(Map.Entry<?,?> e:((Map<?,?>)v).entrySet())out.put(String.valueOf(e.getKey()),e.getValue()==null?null:String.valueOf(e.getValue()));
  return out;
 }
 @SuppressWarnings("unchecked")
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
 /** Normalize Source maps so id is stored as id, not _id, before writing payload. */
 private static Object normalizeSources(Object value){
  if(!(value instanceof List))return value;
  List<Object> out=new ArrayList<>();
  for(Object o:(List<?>)value){
   if(!(o instanceof Map)){out.add(o);continue;}
   Map<String,Object> src=new LinkedHashMap<>((Map<String,Object>)o);
   if(src.get("id")==null&&src.get("_id")!=null)src.put("id",src.remove("_id"));
   out.add(src);
  }
  return out;
 }
}
