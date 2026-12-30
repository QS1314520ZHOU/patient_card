package com.patientcard.patient_card_backend.handover;

import com.patientcard.patient_card_backend.model.patient.Patient;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import com.patientcard.patient_card_backend.service.PatientRiskService;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Read only. Patient and encounter are checked both before and after remote reads. */
@Service
public class HandoverData {
 private final MongoTemplate mongo; private final BlbcjlClient client; private final HandoverConfig config; private final ObjectProvider<MongoTemplate> center; private final PatientRiskService risks;
 @Value("${mongo.collections.score:score}") private String scoreCollection;
 @Value("${mongo.collections.patient:patient}") private String patients;
 @Value("${mongo.collections.bedside:bedside}") private String bedside;
 @Value("${CLINICAL_NOTES_BLBCJL_BQDM:}") private String defaultBqdm;
 private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
 private static final Map<String,String> CODES=Map.ofEntries(
  Map.entry("param_HR","心率"),Map.entry("param_T","体温"),Map.entry("param_resp","呼吸"),Map.entry("param_spo2","血氧饱和度"),
  Map.entry("param_nibp_s","无创收缩压"),Map.entry("param_nibp_m","无创平均压"),Map.entry("param_nibp_d","无创舒张压"),
  Map.entry("param_ibp_s","有创收缩压"),Map.entry("param_ibp_m","有创平均压"),Map.entry("param_ibp_d","有创舒张压"));
 private static final Map<String,String> UNITS=Map.ofEntries(
  Map.entry("param_HR","次/分"),Map.entry("param_T","℃"),Map.entry("param_resp","次/分"),Map.entry("param_spo2","%"),
  Map.entry("param_nibp_s","mmHg"),Map.entry("param_nibp_m","mmHg"),Map.entry("param_nibp_d","mmHg"),
  Map.entry("param_ibp_s","mmHg"),Map.entry("param_ibp_m","mmHg"),Map.entry("param_ibp_d","mmHg"));
 public HandoverData(MongoTemplate mongo,BlbcjlClient client,HandoverConfig config,@Qualifier("centerMongoTemplate") ObjectProvider<MongoTemplate> center,PatientRiskService risks){this.mongo=mongo;this.client=client;this.config=config;this.center=center;this.risks=risks;}
 public static class Source {public String id, kind, title, time, text; public boolean window,stale,excerpted; public int sentChars;}
 public static class Snapshot {@com.fasterxml.jackson.annotation.JsonIgnore public String mrn,hisPid; @com.fasterxml.jackson.annotation.JsonIgnore public Date admission,icuAdmission; public Map<String,String> identity=new LinkedHashMap<>(); public String from,to,asOf,patientId;public List<Source> sources=new ArrayList<>();public List<String> warnings=new ArrayList<>();}
 public void verify(String dept, Snapshot snapshot){Patient p=patient(dept,snapshot.patientId);if(!Objects.equals(snapshot.mrn,p.getMrn())||!Objects.equals(snapshot.hisPid,p.getHisPid())||!Objects.equals(snapshot.admission,p.getAdmissionTime())||!Objects.equals(snapshot.icuAdmission,p.getIcuAdmissionTime()))throw new IllegalStateException("患者住院或入科信息已改变，请重新打开");}
 Patient patient(String dept,String id){
  if(dept==null||dept.isBlank()||id==null||id.isBlank()||dept.length()>100||id.length()>100)throw new IllegalArgumentException("患者或科室参数无效");
  Patient p=mongo.findOne(Query.query(Criteria.where("_id").is(id).and("deptCode").is(dept).and("status").is("admitted")),Patient.class,patients);
  if(p==null||p.getMrn()==null||p.getMrn().isBlank())throw new IllegalStateException("当前科室中找不到有效的在科患者或住院号");
  return p;
 }
 /** Ownership + window only; does not fetch notes. Used when saving a reviewed draft. */
 public Snapshot ownership(String dept,String id){
  if(!config.isEnabled())throw new IllegalStateException("智能交班尚未启用");
  Patient p=patient(dept,id);
  if(p.getAdmissionTime()==null)throw new IllegalStateException("缺少住院时间，无法安全限定本次住院范围");
  Window win=new Window(Instant.now(),config.getShiftStart(),config.getShiftEnd());
  Snapshot out=new Snapshot();
  out.patientId=id;out.mrn=p.getMrn();out.hisPid=p.getHisPid();
  out.admission=p.getAdmissionTime();out.icuAdmission=p.getIcuAdmissionTime();
  out.from=win.from.toString();out.to=win.to.toString();out.asOf=win.asOf.toString();
  return out;
 }
 public Snapshot load(String dept,String id){
  if(!config.isEnabled())throw new IllegalStateException("智能交班尚未启用");
  Patient first=patient(dept,id); Date admission=first.getAdmissionTime();
  if(admission==null)throw new IllegalStateException("缺少住院时间，无法安全限定本次住院范围");
  String mrn=first.getMrn(); String ward=config.getBqdmByDept().getOrDefault(dept,defaultBqdm);
  // 院内 BLBCJL 可按住院号查询全部病区；空 BQDM 不是缺少配置。
  ward = ward == null ? "" : ward.trim();
  Instant now=Instant.now(); Window win=new Window(now,config.getShiftStart(),config.getShiftEnd()); Snapshot out=new Snapshot();
  out.identity.put("姓名",Objects.toString(first.getName(),"未提供"));out.identity.put("床位",Objects.toString(first.getHisBed(),"未提供"));out.identity.put("住院时间",LocalDateTime.ofInstant(admission.toInstant(),ZONE).toString());out.identity.put("入科时间",first.getIcuAdmissionTime()==null?"未提供":LocalDateTime.ofInstant(first.getIcuAdmissionTime().toInstant(),ZONE).toString());out.patientId=id;out.mrn=mrn;out.hisPid=first.getHisPid();out.admission=admission;out.icuAdmission=first.getIcuAdmissionTime();out.from=win.from.toString();out.to=win.to.toString();out.asOf=win.asOf.toString();
  NoteParser.Report report=NoteParser.parseWithReport(client.fetch(mrn,ward),mrn,ward,1000,100000);
  List<NoteParser.Note> notes=report.notes;
  if(report.skipped>0)out.warnings.add("有 "+report.skipped+" 份病程格式异常，已跳过，未用于生成。");
  if(report.duplicates>0)out.warnings.add("有 "+report.duplicates+" 份重复病程，已去重。");
  LocalDateTime admitted=LocalDateTime.ofInstant(admission.toInstant(),ZONE);
  int unknown=0,outside=0,index=1;
  notes.sort(Comparator.comparing((NoteParser.Note n)->n.time,Comparator.nullsLast(Comparator.reverseOrder())));
  for(NoteParser.Note n:notes){
   if(n.time==null){unknown++;continue;}
   if(n.time.isBefore(admitted)||n.time.isAfter(win.asOf)){outside++;continue;}
   Source s=new Source();s.id="N"+index++;s.kind="病程";s.title=n.type;s.time=n.time.toString();s.text=n.body;s.window=win.contains(n.time);out.sources.add(s);
  }
  out.warnings.add("病程时间取正文开头，不等同签署时间；交班时段为配置窗口（含开始、不含结束），时间均为北京时间。");
  if(unknown>0)out.warnings.add("有 "+unknown+" 份病程无法识别开头时间，未用于生成。");
  if(outside>0)out.warnings.add("有 "+outside+" 份病程不在本次住院时间范围或为未来时间，已排除。");
  Date start=first.getIcuAdmissionTime();
  if(start==null){out.warnings.add("缺少入科时间，未读取床旁体征。");}
  else {
   try {
    for(Map.Entry<String,String> e:CODES.entrySet()){
     Query q=Query.query(Criteria.where("pid").is(id).and("code").is(e.getKey()).and("valid").is(true).and("time").gte(start).lte(Date.from(now)).and("strVal").nin(null,""));
     q.with(Sort.by(Sort.Direction.DESC,"time")).limit(1);
     Document d=mongo.findOne(q,Document.class,bedside); if(d==null||!(d.get("time") instanceof Date))continue;
     String value=Objects.toString(d.get("strVal"),"").trim();if(value.isEmpty()||value.length()>100)continue;
     Date t=(Date)d.get("time");Source s=new Source();s.id="V"+index++;s.kind="生命体征";s.title=e.getValue();s.time=LocalDateTime.ofInstant(t.toInstant(),ZONE).toString();s.window=win.contains(LocalDateTime.ofInstant(t.toInstant(),ZONE));s.text=value+" "+UNITS.getOrDefault(e.getKey(),"");s.stale=t.toInstant().isBefore(now.minus(Duration.ofHours(4)));out.sources.add(s);
    }
   } catch(Exception e){out.sources.removeIf(s->"生命体征".equals(s.kind));out.warnings.add("生命体征读取失败。");}
  }
  out.warnings.add("缺失体征不是正常；超过4小时的体征标记为过期，具体时效以院内要求为准。");
  if(start!=null) addStructured(out,first,start,now,win,index,admission);
  else out.warnings.add("缺少入科时间，医嘱、管路、风险和出入量未读取。");
  Patient last=patient(dept,id);
  if(!mrn.equals(last.getMrn()) || !Objects.equals(first.getHisPid(),last.getHisPid()) || !Objects.equals(admission,last.getAdmissionTime()) || !Objects.equals(first.getIcuAdmissionTime(),last.getIcuAdmissionTime()))throw new IllegalStateException("患者住院或入科信息已改变，请重新打开");
  return out;
 }
 private void addStructured(Snapshot out,Patient p,Date start,Instant now,Window win,int initial,Date admission){
  int[] next={initial}; Date until=Date.from(now); Date from=Date.from(win.from.atZone(ZONE).toInstant()); Date end=Date.from(win.to.atZone(ZONE).toInstant());
  Date effectiveFrom=from.after(start)?from:start; Date effectiveEnd=end.before(until)?end:until;
  try{
   for(String type:risks.cardScoreTypes()){
    Query q=Query.query(Criteria.where("pid").is(p.getId()).and("scoreType").is(type).and("valid").is(true).and("time").gte(start).lte(until));q.with(Sort.by(Sort.Direction.DESC,"time")).limit(1);
    Document d=mongo.findOne(q,Document.class,scoreCollection);if(d==null||!(d.get("time") instanceof Date))continue;
    String total=Objects.toString(d.get("total"),"未记录"), conclusion=Objects.toString(d.get("conclusion"),"未记录");
    String label=type.equals(risks.getFallScoreType())?"跌倒风险":risks.getPressureTypes().contains(type)?"压力性损伤风险":type.equals(risks.getPipeScoreType())?"管路风险":type.equals(PatientRiskService.NUTRITION)?"营养风险":type;
    String scoreName=type.equals("bradenScore")?"Braden 评分":label+"评分";
    boolean stale=((Date)d.get("time")).toInstant().isBefore(now.minus(Duration.ofHours(24)));
    add(out,"R",next,"风险评分",label,(Date)d.get("time"),"评分名称："+scoreName+"；原始评分："+total+"分；原始结论："+conclusion+(stale?"（评分已超过24小时，可能过期）":""),win,stale);
   }
  }catch(Exception e){out.sources.removeIf(s->"风险评分".equals(s.kind));out.warnings.add("风险评分读取失败。");}
  try{
   Criteria notEnded=new Criteria().orOperator(Criteria.where("endTime").is(null),Criteria.where("endTime").exists(false),Criteria.where("endTime").gt(until));
   Query q=Query.query(Criteria.where("pid").is(p.getId()).andOperator(notEnded).and("startTime").gte(admission).lte(until));q.with(Sort.by(Sort.Direction.DESC,"startTime")).limit(51);
   List<Document> docs=mongo.find(q,Document.class,"tubeExe");if(docs.size()>50)out.warnings.add("管路记录超过50条，仅显示最近50条。");
   for(Document d:docs.subList(0,Math.min(50,docs.size()))){
    String type=Objects.toString(d.get("type"),"").trim();
    if(type.isEmpty()||!(d.get("startTime") instanceof Date))continue;
    Date tubeStart=(Date)d.get("startTime");
    StringBuilder text=new StringBuilder();
    if(tubeStart.before(start))text.append("入科前已置管；");
    text.append("置管时间见来源时间；");
    text.append(d.get("endTime") instanceof Date?"记录结束时间在未来，请核对实时状态":"结束时间为空，请核对实时状态");
    add(out,"T",next,"管路",type,tubeStart,text.toString(),win,false);
   }
  }catch(Exception e){out.sources.removeIf(s->"管路".equals(s.kind));out.warnings.add("管路读取失败。");}
  try{
   if(effectiveFrom.before(effectiveEnd)){
    for(Map.Entry<String,String> e:Map.of("param_in_day","日入量原始值","param_out_day","日出量原始值","param_niaoLiang","尿量原始值").entrySet()){
     Query q=Query.query(Criteria.where("pid").is(p.getId()).and("code").is(e.getKey()).and("valid").is(true).and("time").gte(effectiveFrom).lt(effectiveEnd).and("strVal").nin(null,""));q.with(Sort.by(Sort.Direction.DESC,"time")).limit(1);
     Document d=mongo.findOne(q,Document.class,bedside);if(d!=null&&d.get("time") instanceof Date)add(out,"F",next,"出入量",e.getValue(),(Date)d.get("time"),Objects.toString(d.get("strVal"),""),win,false);
    }
   }
   out.warnings.add("出入量仅展示时段内最新原始采集值，未计算时段总量；日累计和单次值不可混加。");
  }catch(Exception e){out.sources.removeIf(s->"出入量".equals(s.kind));out.warnings.add("出入量读取失败。");}
  MongoTemplate dc=center.getIfAvailable();
  if(dc==null||p.getHisPid()==null||p.getHisPid().isBlank())out.warnings.add("医嘱数据源或患者关联缺失。");
  else try{
   if(effectiveFrom.before(effectiveEnd)){
    Query q=Query.query(Criteria.where("pid").is(p.getHisPid()).and("orderTime").gte(effectiveFrom).lt(effectiveEnd));q.with(Sort.by(Sort.Direction.DESC,"orderTime")).limit(51);
    List<Document> orders=dc.find(q,Document.class,"VI_ICU_ZYYZ");if(orders.size()>50)out.warnings.add("时段内医嘱超过50条，仅显示最近50条。");
    List<Document> shown=new ArrayList<>(orders.subList(0,Math.min(50,orders.size())));
    shown.sort(Comparator.comparingInt(d->orderClassRank(Objects.toString(d.get("status"),""))));
    int active=0,cancelled=0,unknownStatus=0;
    for(Document d:shown){
     String name=Objects.toString(d.get("orderName"),"").trim();
     if(name.isEmpty()||!(d.get("orderTime") instanceof Date))continue;
     String status=Objects.toString(d.get("status"),"未提供");
     String classification=orderClassification(status);
     if(classification.startsWith("在执行"))active++;else if(classification.startsWith("已取消"))cancelled++;else unknownStatus++;
     add(out,"O",next,"医嘱",name,(Date)d.get("orderTime"),"状态分类："+classification+"；原始状态："+status,win,false);
    }
    if(!shown.isEmpty())out.warnings.add("医嘱状态分类：在执行/有效 "+active+" 条，已取消/已停止 "+cancelled+" 条，状态待核对 "+unknownStatus+" 条；分类按原始状态文字判定，须核对原系统。");
   }
   out.warnings.add("医嘱按病人标识及入科后开立时间关联；开立不等于执行，执行及本次住院归属尚未确认。");
  }catch(Exception e){out.sources.removeIf(s->"医嘱".equals(s.kind));out.warnings.add("医嘱读取失败。");}
  out.warnings.add("结构化资料仅展示可读取的记录，不代表完整医嘱、完整管路或完整评分；缺项须核对。");
 }
 static String orderClassification(String status){
  String s=status==null?"":status.trim();
  if(s.contains("取消")||s.contains("作废")||s.contains("已停")||s.contains("停止")||s.equalsIgnoreCase("cancelled")||s.equalsIgnoreCase("canceled")||s.equalsIgnoreCase("void"))return "已取消/已停止";
  if(s.contains("执行")||s.contains("在用")||s.contains("有效")||s.contains("新开")||s.contains("已确认")||s.contains("已审核")||s.equalsIgnoreCase("active")||s.equalsIgnoreCase("working"))return "在执行/有效";
  return "状态待核对";
 }
 private static int orderClassRank(String status){
  String c=orderClassification(status);
  return c.startsWith("在执行")?0:c.startsWith("状态")?1:2;
 }
 private static void add(Snapshot out,String prefix,int[] next,String kind,String title,Date time,String text,Window win,boolean stale){
  Source s=new Source();s.id=prefix+next[0]++;s.kind=kind;s.title=title;s.time=LocalDateTime.ofInstant(time.toInstant(),ZONE).toString();s.text=text;s.window=win.contains(LocalDateTime.ofInstant(time.toInstant(),ZONE));s.stale=stale;out.sources.add(s);
 }

}
