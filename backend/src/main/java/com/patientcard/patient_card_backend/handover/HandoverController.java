package com.patientcard.patient_card_backend.handover;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Access depends on hospital network controls, not on patient/department parameters. */
@RestController
@RequestMapping("/api/handover")
public class HandoverController {
 private final HandoverData data;private final HandoverAi ai;private final HandoverTrendService trends;private final HandoverStore store;
 // Separate pools: slow AI generation must not starve snapshot/trend reads or reviewed saves.
 private final Semaphore generateSlots=new Semaphore(2);
 private final Semaphore readSlots=new Semaphore(4);
 private final Semaphore reviewedSlots=new Semaphore(2);
 // Striped per-patient locks merge concurrent generation for the same patient.
 private static final ReentrantLock[] GENERATE_LOCKS=new ReentrantLock[64];
 static{for(int i=0;i<GENERATE_LOCKS.length;i++)GENERATE_LOCKS[i]=new ReentrantLock();}
 private static ReentrantLock generateLock(String dept,String patient){
  return GENERATE_LOCKS[Math.floorMod(Objects.hash(dept,patient),GENERATE_LOCKS.length)];
 }
 public HandoverController(HandoverData data,HandoverAi ai,HandoverTrendService trends,HandoverStore store){this.data=data;this.ai=ai;this.trends=trends;this.store=store;}
 @GetMapping("/snapshot") public ResponseEntity<?> snapshot(@RequestParam String dept,@RequestParam String patient,HttpServletRequest req){
  if(!sameOrigin(req))return response(403,Map.of("error","不允许跨站访问"));
  if(!readSlots.tryAcquire())return response(429,Map.of("error","交班请求较多，请稍后再试"));
  try {return response(200,data.load(dept,patient));}catch(IllegalArgumentException|IllegalStateException e){return response(400,Map.of("error",safeMessage(e)));}catch(Exception e){return response(500,Map.of("error","读取失败，请核对院内服务"));}finally{readSlots.release();}
 }
 @PostMapping("/generate") public ResponseEntity<?> generate(@RequestParam String dept,@RequestParam String patient,@RequestParam(value="refresh",required=false)Boolean refresh,HttpServletRequest req){
  if(!sameOrigin(req))return response(403,Map.of("error","不允许跨站访问"));
  ReentrantLock lock=generateLock(dept,patient);
  boolean locked=false;
  try{locked=lock.tryLock(120,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
  if(!locked)return response(429,Map.of("error","该患者交班正在生成，请稍后再试"));
  try {
   if(!generateSlots.tryAcquire())return response(429,Map.of("error","交班请求较多，请稍后再试"));
   try {
    HandoverData.Snapshot s=data.load(dept,patient);
    String key=HandoverStore.cacheKey(dept,patient,s.from,s.to,s.mrn,s.hisPid);
    if(!Boolean.TRUE.equals(refresh)&&key!=null){
     HandoverAi.Result cached=store.load(key,dept,patient,s.mrn,s.hisPid,s.from,s.to);
     if(cached!=null){data.verify(dept,s);return response(200,cached);}
    }
    HandoverAi.Result r=ai.generate(s);data.verify(dept,s);
    if(key!=null)store.save(key,r,s.mrn,s.hisPid,s.patientId,dept);
    return response(200,r);
   }finally{generateSlots.release();}
  }
  catch(IllegalArgumentException|IllegalStateException e){return response(400,Map.of("error",safeMessage(e)));}catch(Exception e){return response(500,Map.of("error","生成失败，请核对院内服务"));}finally{lock.unlock();}
 }
 @PostMapping("/reviewed") public ResponseEntity<?> saveReviewed(@RequestParam String dept,@RequestParam String patient,@RequestBody ReviewedBody body,HttpServletRequest req){
  if(!sameOrigin(req))return response(403,Map.of("error","不允许跨站访问"));
  if(body==null||body.sections==null||body.sections.isEmpty())return response(400,Map.of("error","核对稿内容为空"));
  if(!reviewedSlots.tryAcquire())return response(429,Map.of("error","交班请求较多，请稍后再试"));
  try {
   HandoverData.Snapshot s=data.ownership(dept,patient);
   String key=HandoverStore.cacheKey(dept,patient,s.from,s.to,s.mrn,s.hisPid);
   if(key==null)return response(400,Map.of("error","缺少住院号，无法保存核对稿"));
   boolean ok=store.saveReviewed(key,body.sections,body.draft,s.mrn,s.hisPid,s.patientId,dept,s.from,s.to,s.asOf);
   if(!ok)return response(500,Map.of("error","核对稿保存失败，请稍后重试"));
   return response(200,Map.of("saved",true,"reviewedAt",Instant.now().toString()));
  }
  catch(IllegalArgumentException|IllegalStateException e){return response(400,Map.of("error",safeMessage(e)));}catch(Exception e){return response(500,Map.of("error","核对稿保存失败，请稍后重试"));}finally{reviewedSlots.release();}
 }
 public static class ReviewedBody {public Map<String,String> sections;public String draft;}
 @PostMapping("/trends") public ResponseEntity<?> trends(@RequestParam String dept,@RequestParam String patient,HttpServletRequest req){
  if(!sameOrigin(req))return response(403,Map.of("error","不允许跨站访问"));
  if(!readSlots.tryAcquire())return response(429,Map.of("error","交班请求较多，请稍后再试"));
  try{return response(200,trends.load(dept,patient));}catch(IllegalArgumentException|IllegalStateException e){return response(400,Map.of("error",safeMessage(e)));}catch(Exception e){return response(500,Map.of("error","趋势资料读取失败，请核对院内服务"));}finally{readSlots.release();}
 }
 private static String safeMessage(Exception e){
  String m=e.getMessage();
  if(m!=null && java.util.Set.of("智能交班尚未启用","患者或科室参数无效","当前科室中找不到有效的在科患者或住院号","缺少住院时间，无法安全限定本次住院范围","病程接口尚未配置完整","病程接口读取失败，请检查院内接口配置和网络","病程响应格式、范围或患者归属校验失败","患者住院或入科信息已改变，请重新打开","院内模型或向量接口未配置完整","院内 AI 接口调用失败，请检查模型服务和配置","向量接口响应无效，未生成交班草稿","向量接口响应无效","向量维度不一致","向量值无效","向量接口响应不完整","模型未返回可用草稿，请重试或核对模型配置","模型输出达到长度上限，未显示不完整草稿；请检查模型输出额度或缩短资料","模型服务过滤了本次输出，未显示草稿；请联系院内模型服务管理员核查","交班模型参数无效，请检查 thinking 和 max-tokens 配置","模型引用了不存在的来源，未显示草稿，请重试","模型未返回来源编号，未显示草稿，请重试","院内模型接口未配置完整","模型草稿未通过来源与内容校验，未显示，请重试","核对稿已过期或尚未生成，请重新生成后再保存","核对稿内容为空","核对稿分区无效","核对稿单节内容过长","核对稿内容过长","缺少入科时间，无法安全读取趋势资料","入科时间无效，无法读取趋势资料").contains(m))return m;
  return "读取或生成失败，请核对院内服务配置";
 }
 private ResponseEntity<?> response(int status,Object value){return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Pragma","no-cache").body(value);}
 static boolean sameOrigin(HttpServletRequest r){
  String site=r.getHeader("Sec-Fetch-Site");if("cross-site".equalsIgnoreCase(site))return false;
  String origin=r.getHeader("Origin");if(origin==null||origin.isBlank())return true;
  try{URI a=URI.create(origin),b=URI.create(r.getRequestURL().toString());int ap=a.getPort()<0?("https".equals(a.getScheme())?443:80):a.getPort();int bp=b.getPort()<0?("https".equals(b.getScheme())?443:80):b.getPort();return a.getUserInfo()==null&&a.getHost()!=null&&a.getHost().equalsIgnoreCase(b.getHost())&&a.getScheme().equalsIgnoreCase(b.getScheme())&&ap==bp;}catch(Exception ignored){return false;}
 }
}
