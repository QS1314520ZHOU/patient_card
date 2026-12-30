package com.patientcard.patient_card_backend.handover;

import com.patientcard.patient_card_backend.model.patient.Patient;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Read-only, bounded context for a shared-time-axis chart. Not a monitoring or decision system. */
@Service
public class HandoverTrendService {
 private final MongoTemplate mongo; private final ObjectProvider<MongoTemplate> center;
 private final HandoverData handover; private final HandoverAi ai;
 @Value("${mongo.collections.bedside:bedside}") private String bedside="bedside";
 private static final Map<String,String[]> OBS=Map.ofEntries(
  Map.entry("param_HR",new String[]{"心率","次/分","体征"}),Map.entry("param_resp",new String[]{"呼吸","次/分","体征"}),
  Map.entry("param_spo2",new String[]{"血氧饱和度","%","体征"}),Map.entry("param_T",new String[]{"体温","℃","体征"}),
  Map.entry("param_nibp_s",new String[]{"无创收缩压","mmHg","体征"}),Map.entry("param_nibp_m",new String[]{"无创平均压","mmHg","体征"}),Map.entry("param_nibp_d",new String[]{"无创舒张压","mmHg","体征"}),
  Map.entry("param_ibp_s",new String[]{"有创收缩压","mmHg","体征"}),Map.entry("param_ibp_m",new String[]{"有创平均压","mmHg","体征"}),Map.entry("param_ibp_d",new String[]{"有创舒张压","mmHg","体征"}),
  Map.entry("param_in_day",new String[]{"当日累计入量","mL","出入量"}),Map.entry("param_out_day",new String[]{"当日累计出量","mL","出入量"}));
 private static final Map<String,String> LAB=Map.ofEntries(Map.entry("PLT","血小板"),Map.entry("platelet","血小板"),Map.entry("TBIL","总胆红素"),Map.entry("sCr","肌酐"),Map.entry("CREA","肌酐"),Map.entry("Cr","肌酐"),Map.entry("LAC","乳酸"),Map.entry("LAC1","乳酸"));
 public static class Point { public long time;public double value; public String rawStatus; public boolean artifact; }
 public static class Track { public String id,label,unit,kind; public List<Point> points=new ArrayList<>(); }
 public static class Event { public long time;public String action,rawAction,speed,quickAddAmount; }
 public static class Segment { public long from,to;public String state; }
 public static class DrugRecord { public String status,hisStatus;public List<Event> actions=new ArrayList<>();public List<Segment> segments=new ArrayList<>();public List<String> issues=new ArrayList<>(); }
 public static class DrugTrack { public String id,name;public List<DrugRecord> records=new ArrayList<>(); }
 public static class Chart {public long from,to;public List<Track> tracks=new ArrayList<>();public List<DrugTrack> medications=new ArrayList<>();public List<String> selected=new ArrayList<>(),selectedDrugs=new ArrayList<>(),warnings=new ArrayList<>();public Map<String,String> metricReasons=new LinkedHashMap<>(),drugReasons=new LinkedHashMap<>();public boolean aiSelected;}
 public HandoverTrendService(MongoTemplate mongo,@Qualifier("centerMongoTemplate") ObjectProvider<MongoTemplate> center,HandoverData handover,HandoverAi ai){this.mongo=mongo;this.center=center;this.handover=handover;this.ai=ai;}
 // Preferred code first when several codes map to the same analyte.
 private static final Map<String,Integer> LAB_PRIORITY=Map.ofEntries(
  Map.entry("PLT",0),Map.entry("platelet",1),Map.entry("TBIL",0),
  Map.entry("sCr",0),Map.entry("CREA",1),Map.entry("Cr",2),
  Map.entry("LAC",0),Map.entry("LAC1",1));
 private static final Set<String> LAB_STATUS_OK=Set.of("审核","已审核","审核通过","已发布","发布","正式","已完成","完成","approved","final","valid");
 static boolean labStatusAllowed(String status){
  if(status==null)return false;
  String v=status.trim();
  if(v.isEmpty()||v.contains("未审核")||v.contains("待审核")||v.contains("取消")||v.contains("作废")||v.contains("删除"))return false;
  return LAB_STATUS_OK.contains(v)||LAB_STATUS_OK.contains(v.toLowerCase(Locale.ROOT))||v.contains("已审核")||v.contains("审核通过");
 }
 /** Broad physiologic plausibility; outside values are flagged as artifacts, not plotted. */
 static boolean artifact(String code,String label,String unit,double value){
  if(!Double.isFinite(value))return true;
  double[] range=null;
  if(code!=null){
   range=switch(code){
    case "param_HR"->new double[]{20,250};
    case "param_resp"->new double[]{4,80};
    case "param_spo2"->new double[]{50,100};
    case "param_T"->new double[]{30,45};
    case "param_nibp_s","param_ibp_s"->new double[]{40,300};
    case "param_nibp_m","param_ibp_m"->new double[]{20,200};
    case "param_nibp_d","param_ibp_d"->new double[]{10,200};
    case "param_in_day","param_out_day"->new double[]{0,30000};
    default->null;
   };
  }
  if(range==null&&label!=null){
   boolean mgDl=unit!=null&&unit.toLowerCase(Locale.ROOT).contains("mg/dl");
   range=switch(label){
    case "血小板"->new double[]{0,2000};
    case "总胆红素"->mgDl?new double[]{0,60}:new double[]{0,1000};
    case "肌酐"->mgDl?new double[]{0.1,30}:new double[]{10,3000};
    case "乳酸"->mgDl?new double[]{1,300}:new double[]{0.1,30};
    default->null;
   };
  }
  return range!=null&&(value<range[0]||value>range[1]);
 }
 public Chart load(String dept,String id){
  HandoverData.Snapshot snap=handover.load(dept,id);Patient p=handover.patient(dept,id);handover.verify(dept,snap);
  if(!Objects.equals(snap.mrn,p.getMrn())||!Objects.equals(snap.hisPid,p.getHisPid())||!Objects.equals(snap.admission,p.getAdmissionTime())||!Objects.equals(snap.icuAdmission,p.getIcuAdmissionTime()))throw new IllegalStateException("患者住院或入科信息已改变，请重新打开");
  if(p.getIcuAdmissionTime()==null)throw new IllegalStateException("缺少入科时间，无法安全读取趋势资料");
  Instant to=Instant.now(),from=to.minus(Duration.ofHours(24)),admitted=p.getIcuAdmissionTime().toInstant();if(admitted.isAfter(from))from=admitted;
  if(!from.isBefore(to))throw new IllegalStateException("入科时间无效，无法读取趋势资料");
  Chart c=new Chart();c.from=from.toEpochMilli();c.to=to.toEpochMilli();
  c.warnings.add("回顾近24小时（不早于本次入科），与交班草稿固定时段不同；仅显示有记录的时点和操作记录区间，不推断因果或实际给药。体征单位按项目既有映射，须院内核对。");
  readBedside(c,id,from,to);readLabs(c,p.getHisPid(),from,to);readDrugs(c,id,admitted,from,to);
  handover.verify(dept,snap);ai.chooseTrends(c,snap,p.getClinicalDiagnosis(),p.getAdmissionDiagnosis());handover.verify(dept,snap);return c;
 }
 void readBedside(Chart c,String pid,Instant from,Instant to){
  try{
   Map<String,Track> grouped=new LinkedHashMap<>();int skipped=0,artifacts=0;
   // Per-code quota: a high-frequency code cannot squeeze out the others.
   for(Map.Entry<String,String[]> entry:OBS.entrySet()){
    String code=entry.getKey();String[] meta=entry.getValue();
    Query q=Query.query(Criteria.where("pid").is(pid).and("code").is(code).and("valid").is(true).and("time").gte(Date.from(from)).lte(Date.from(to)));
    q.with(Sort.by(Sort.Direction.DESC,"time")).limit(1001);q.fields().include("time").include("code").include("strVal");
    List<Document> rows=mongo.find(q,Document.class,bedside);
    List<Document> mine=new ArrayList<>();
    for(Document d:rows)if(code.equals(d.getString("code")))mine.add(d);
    if(mine.size()>1000)c.warnings.add("「"+meta[0]+"」记录超过1000条，仅显示最近1000条，图表不完整。");
    for(Document d:mine.subList(0,Math.min(mine.size(),1000))){
     Double val=number(d.get("strVal"));Object t=d.get("time");
     if(!(t instanceof Date)||val==null){skipped++;continue;}
     String key="bed:"+code;Track track=grouped.computeIfAbsent(key,k->track(k,meta[0],meta[1],meta[2]));
     boolean bad=artifact(code,meta[0],meta[1],val);if(bad)artifacts++;
     point(track,((Date)t).getTime(),val,"",bad);
    }
   }
   c.tracks.addAll(grouped.values());
   if(skipped>0)c.warnings.add("有 "+skipped+" 条体征或出入量记录不是精确数值或缺少时间，未绘图。");
   if(artifacts>0)c.warnings.add("有 "+artifacts+" 条体征或出入量数值超出合理范围，已标记为可疑值且不绘图，请核对原记录。");
   c.warnings.add("当日入量与出量为当日累计原始值，跨日可能重置；不计算交班时段总量，也不与其他分项相加。");
  }catch(Exception e){c.tracks.removeIf(t->!"检验".equals(t.kind));c.warnings.add("体征或出入量读取失败，不能视为该时段无记录。");}
 }
 void readLabs(Chart c,String hisPid,Instant from,Instant to){
  MongoTemplate db=center.getIfAvailable();if(db==null||hisPid==null||hisPid.isBlank()){c.warnings.add("检验来源或住院关联缺失，不能视为无检验。");return;}
  try{
   // key: analyte|unit|time -> chosen row, de-duplicated by code priority
   Map<String,Object[]> chosen=new LinkedHashMap<>();
   int skipped=0,statusFiltered=0,duplicates=0;
   for(String code:LAB.keySet()){
    Query q=Query.query(Criteria.where("hisPid").is(hisPid).and("itemCode").is(code).and("authTime").gte(Date.from(from)).lte(Date.from(to)));
    q.with(Sort.by(Sort.Direction.DESC,"authTime")).limit(501);
    q.fields().include("itemCode").include("result").include("unit").include("authTime").include("resultStatus");
    List<Document> rows=db.find(q,Document.class,"VI_ICU_EXAM_ITEM");
    List<Document> mine=new ArrayList<>();
    for(Document d:rows)if(code.equals(d.getString("itemCode")))mine.add(d);
    if(mine.size()>500)c.warnings.add("检验编码 "+code+" 记录超过500条，仅显示最近500条，图表不完整。");
    for(Document d:mine.subList(0,Math.min(mine.size(),500))){
     String name=LAB.get(code);Double val=number(d.get("result"));Object time=d.get("authTime");
     if(name==null||val==null||!(time instanceof Date)){skipped++;continue;}
     String status=Objects.toString(d.get("resultStatus"),"").trim();
     if(!labStatusAllowed(status)){statusFiltered++;continue;}
     String unit=Objects.toString(d.get("unit"),"").trim();if(unit.isEmpty())unit="单位未记录";if(unit.length()>50)unit="单位待核对";
     String key=name+"|"+unit+"|"+((Date)time).getTime();
     int priority=LAB_PRIORITY.getOrDefault(code,99);
     Object[] previous=chosen.get(key);
     if(previous!=null){
      duplicates++;
      if(priority>=(Integer)previous[0])continue;
     }
     chosen.put(key,new Object[]{priority,name,unit,((Date)time).getTime(),val,status.length()>80?status.substring(0,80):status});
    }
   }
   Map<String,Track> grouped=new LinkedHashMap<>();int artifacts=0;
   for(Object[] row:chosen.values()){
    String name=(String)row[1],unit=(String)row[2];
    String group=name+"|"+unit;Track t=grouped.get(group);
    if(t==null){t=track("lab:"+(grouped.size()+1),name,unit,"检验");grouped.put(group,t);}
    boolean bad=artifact(null,name,unit,(Double)row[4]);if(bad)artifacts++;
    point(t,(Long)row[3],(Double)row[4],(String)row[5],bad);
   }
   c.tracks.addAll(grouped.values());
   if(skipped>0)c.warnings.add("有 "+skipped+" 条检验不是精确数值或缺少时间，未绘图；需查看原报告。");
   if(statusFiltered>0)c.warnings.add("有 "+statusFiltered+" 条检验结果状态不在已审核/已发布白名单内（含状态缺失），已过滤未绘图；需查看原报告。");
   if(duplicates>0)c.warnings.add("有 "+duplicates+" 条同项目同时刻检验来自不同编码，已按编码优先级去重。");
   if(artifacts>0)c.warnings.add("有 "+artifacts+" 条检验数值超出合理范围，已标记为可疑值且不绘图，请核对原报告。");
   c.warnings.add("检验仅覆盖已映射的血小板、总胆红素、肌酐和乳酸；时间为报告审核时间，非采样时间，结果状态须核对原报告。");
  }catch(Exception e){c.tracks.removeIf(t->"检验".equals(t.kind));c.warnings.add("检验读取失败，不能视为该时段无记录。");}
 }
 void readDrugs(Chart c,String pid,Instant admitted,Instant from,Instant to){
  try{
   List<Object> ids=new ArrayList<>();ids.add(pid);if(ObjectId.isValid(pid))ids.add(new ObjectId(pid));Instant earliest=from.minus(Duration.ofDays(30));if(admitted.isAfter(earliest))earliest=admitted;
   Query q=Query.query(Criteria.where("pid").in(ids).and("startTime").gte(Date.from(earliest)).lte(Date.from(to)));q.with(Sort.by(Sort.Direction.DESC,"startTime")).limit(2001);q.fields().include("startTime").include("endTime").include("status").include("hisStartTime.statusFlag").include("drugList").include("drugActionList");
   List<Document> rows=mongo.find(q,Document.class,"drugExe");if(rows.size()>2000)c.warnings.add("用药执行记录超过2000条，仅查看最近2000条，可能遗漏。");
   Map<String,DrugTrack> groups=new LinkedHashMap<>();
   Map<String,Long> latestByDrug=new LinkedHashMap<>();
   for(Document d:rows.subList(0,Math.min(2000,rows.size()))){
    String name=drugName(d.get("drugList"));DrugRecord record=drugRecord(d,from,to);
    if(record.actions.isEmpty()&&record.segments.isEmpty())continue;
    DrugTrack drug=groups.get(name);if(drug==null){drug=new DrugTrack();drug.name=name;groups.put(name,drug);}
    drug.records.add(record);
    long latest=record.actions.stream().mapToLong(a->a.time).max().orElse(0);
    latestByDrug.merge(name,latest,Math::max);
   }
   // Sort by most recent activity first, then truncate, and say what was cut.
   List<DrugTrack> sorted=new ArrayList<>(groups.values());
   sorted.sort(Comparator.comparingLong((DrugTrack d)->latestByDrug.getOrDefault(d.name,0L)).reversed());
   int omittedDrugs=Math.max(0,sorted.size()-120);
   int omittedRecords=0;
   for(DrugTrack drug:sorted.subList(0,Math.min(120,sorted.size()))){
    drug.id="drug:"+(c.medications.size()+1);
    if(drug.records.size()>50){omittedRecords+=drug.records.size()-50;drug.records=new ArrayList<>(drug.records.subList(0,50));}
    c.medications.add(drug);
   }
   if(omittedDrugs>0)c.warnings.add("用药种类共 "+sorted.size()+" 组，按最近操作排序后仅纳入 120 组，省略 "+omittedDrugs+" 组，可能遗漏。");
   if(omittedRecords>0)c.warnings.add("部分药物执行记录超过50条，已截断共 "+omittedRecords+" 条较早记录。");
   c.warnings.add("用药记录检索从图表起点向前最多30天且不早于本次入科；更早启动的用药可能遗漏。时间段由操作记录推导，不证明实际给药。");
  }catch(Exception e){c.medications.clear();c.warnings.add("用药执行读取失败，不能视为该时段未用药。");}
 }
 static DrugRecord drugRecord(Document d,Instant from,Instant to){
  DrugRecord r=new DrugRecord();r.status=shortText(d.get("status"),80);Object his=d.get("hisStartTime");r.hisStatus=his instanceof Document?shortText(((Document)his).get("statusFlag"),80):"";
  Object raw=d.get("drugActionList");List<Event> all=new ArrayList<>();boolean incomplete=false;
  if(raw instanceof List){List<?> actions=(List<?>)raw;if(actions.size()>500){incomplete=true;r.issues.add("操作记录超过500条，未推算区间。");}
   for(Object v:actions.subList(0,Math.min(actions.size(),500)))if(v instanceof Document){Document a=(Document)v;Object at=a.get("time");if(!(at instanceof Date)){r.issues.add("存在无时间的操作，区间待核对。");incomplete=true;continue;}long t=((Date)at).getTime();if(t>to.toEpochMilli())continue;if(d.get("startTime") instanceof Date && t<((Date)d.get("startTime")).getTime()){incomplete=true;r.issues.add("操作时间早于起始时间，未推算区间。");}String rawAction=shortText(a.get("action")!=null?a.get("action"):a.get("type"),60);Event e=new Event();e.time=t;e.rawAction=rawAction;e.action=actionName(rawAction);String speed=shortText(a.get("speed"),40),unit=shortText(a.get("speedUnit"),40);e.speed=speed.isBlank()?"":speed+(unit.isBlank()?"（单位未记录）":" "+unit);e.quickAddAmount=shortText(a.get("quickAddAmount"),40);all.add(e);}
  }
  all.sort(Comparator.comparingLong(e->e.time));
  for(Event e:all)if(e.time>=from.toEpochMilli()&&e.time<=to.toEpochMilli())r.actions.add(e);
  if(!incomplete && !all.isEmpty()){
   long previousTime=0;String state=null;boolean first=true;boolean lastGroupAmbiguous=false;
   for(int i=0;i<all.size();){
    int j=i+1;long at=all.get(i).time;while(j<all.size()&&all.get(j).time==at)j++;
    boolean known=true;for(int k=i;k<j;k++)if("操作类型待核对".equals(all.get(k).action)||"取消".equals(all.get(k).action))known=false;
    if(!first && at>previousTime){String next=all.get(i).action;boolean compatible=(j-i>1&&known)||("运行".equals(state)&&Set.of("上调","下调","快推","暂停","停止").contains(next))||("暂停".equals(state)&&Set.of("恢复","停止").contains(next));String shown=(state!=null&&known&&compatible)?state:"过程未知";addSegment(r,previousTime,at,shown,from,to);if("过程未知".equals(shown))r.issues.add("操作顺序或状态不明确，区间待确认。");}
    if(j-i>1){state=null;r.issues.add("同一时间有多条操作，先后顺序未知，后续状态待确认。");}
    else {String a=all.get(i).action;
     if("开始".equals(a)||"恢复".equals(a))state="运行";
     else if("暂停".equals(a))state="暂停";
     else if("停止".equals(a))state=null;
     else if(Set.of("上调","下调","快推").contains(a)){if(!"运行".equals(state)){state=null;r.issues.add("调速或快推前状态不明确，后续区间待确认。");}}
     else state=null;
    }
    previousTime=at;first=false;lastGroupAmbiguous=j-i>1;i=j;
   }
   Event last=all.get(all.size()-1);if((lastGroupAmbiguous||!"停止".equals(last.action))&&previousTime<to.toEpochMilli()){
    long end=to.toEpochMilli();if(d.get("endTime") instanceof Date){long recorded=((Date)d.get("endTime")).getTime();if(recorded>previousTime){end=Math.min(end,recorded);r.issues.add("结束时间没有对应的停止操作，后续区间待确认。");}else{end=previousTime;r.issues.add("结束时间不晚于最后操作，未推算后续区间。");}}
    addSegment(r,previousTime,end,(state==null||d.get("endTime") instanceof Date)?"过程未知":"未见结束",from,to);
   }
  }else if(!incomplete && all.isEmpty() && d.get("startTime") instanceof Date && d.get("endTime") instanceof Date){
   long a=((Date)d.get("startTime")).getTime(),b=((Date)d.get("endTime")).getTime();if(b>a){addSegment(r,a,b,"过程未知",from,to);r.issues.add("仅有起止时间，期间是否暂停未知。");}else r.issues.add("起止时间异常，未推算区间。");
  }
  if(all.isEmpty()){
   addFieldEvent(r,d.get("startTime"),"起始时间字段（待核对）",from,to);addFieldEvent(r,d.get("endTime"),"结束时间字段（待核对）",from,to);
  }
  if(!r.hisStatus.isEmpty())r.issues.add("HIS 原始状态："+r.hisStatus+"；与操作记录可能不一致，请核对。");
  if(!r.status.isEmpty())r.issues.add("执行记录原始状态："+r.status+"。");
  return r;
 }
 static void addFieldEvent(DrugRecord r,Object value,String action,Instant from,Instant to){if(!(value instanceof Date))return;long time=((Date)value).getTime();if(time<from.toEpochMilli()||time>to.toEpochMilli())return;Event e=new Event();e.time=time;e.action=action;e.rawAction="";e.speed="";r.actions.add(e);}
 static void addSegment(DrugRecord r,long a,long b,String state,Instant from,Instant to){long left=Math.max(a,from.toEpochMilli()),right=Math.min(b,to.toEpochMilli());if(right<=left)return;Segment s=new Segment();s.from=left;s.to=right;s.state=state;r.segments.add(s);}
 static String stateAfter(String raw){String a=raw.toLowerCase(Locale.ROOT);if(Set.of("start","recovery","resume","开始","恢复","继续").contains(a))return "运行";if(Set.of("pause","暂停").contains(a))return "暂停";return null;}
 static String shortText(Object value,int max){String s=Objects.toString(value,"").trim().replaceAll("[\\r\\n\\t]"," ");return s.length()>max?s.substring(0,max):s;}
 static Track track(String id,String label,String unit,String kind){Track t=new Track();t.id=id;t.label=label;t.unit=unit;t.kind=kind;return t;}
 static void point(Track t,long time,double value,String status){point(t,time,value,status,false);}
 static void point(Track t,long time,double value,String status,boolean artifact){Point p=new Point();p.time=time;p.value=value;p.rawStatus=status;p.artifact=artifact;t.points.add(p);}
 static Double number(Object v){if(v==null)return null;try{String s=String.valueOf(v).trim();if(!s.matches("[-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)")||s.length()>40)return null;double d=Double.parseDouble(s);return Double.isFinite(d)?d:null;}catch(Exception e){return null;}}
 static String drugName(Object raw){if(!(raw instanceof List))return "未命名用药记录";List<String> names=new ArrayList<>();boolean truncated=false;for(Object o:(List<?>)raw)if(o instanceof Document){String n=Objects.toString(((Document)o).get("name"),"").trim();if(!n.isEmpty()&&!names.contains(n)){if(names.size()>=20){truncated=true;break;}if(n.length()>200){n=n.substring(0,200)+"…";truncated=true;}names.add(n);}}return names.isEmpty()?"未命名用药记录":String.join("＋",names)+(truncated?"（名称已截断）":"");}
 static String actionName(Object raw){String a=Objects.toString(raw,"").trim().toLowerCase(Locale.ROOT);if(Set.of("start","开始").contains(a))return "开始";if(Set.of("stop","停止","停用").contains(a))return "停止";if(Set.of("pause","暂停").contains(a))return "暂停";if(Set.of("recovery","resume","恢复","继续").contains(a))return "恢复";if("add".equals(a))return "上调";if("minus".equals(a))return "下调";if("quickadd".equals(a))return "快推";if(Set.of("cancel","取消").contains(a))return "取消";return "操作类型待核对";}
}
