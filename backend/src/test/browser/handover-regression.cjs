// Run from repository root with Playwright installed and Microsoft Edge available.
// PLAYWRIGHT_MODULE may point to an existing Playwright package. All requests are synthetic.
const {chromium}=require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const fs=require('fs'),assert=require('assert');
(async()=>{fs.mkdirSync('work',{recursive:true});const browser=await chromium.launch({channel:'msedge',headless:true});const page=await browser.newPage({viewport:{width:1440,height:1100}});
let allowReplace=true;page.on('dialog',dialog=>allowReplace?dialog.accept():dialog.dismiss());
const base='backend/src/main/resources/static/',index=fs.readFileSync(base+'index.html','utf8'),dialog=index.slice(index.indexOf('<dialog id="aiHandoverDialog"'),index.indexOf('</dialog>')+9);
const sources=[{id:'N1',kind:'病程',title:'合成病程',time:'2026-11-21T09:00',text:'合成病程原文，仅用于界面测试',window:false},{id:'V1',kind:'生命体征',title:'合成心率',time:'2026-11-21T09:00',text:'88 次/分',window:false}];
const data={from:'2026-11-20T08:00',to:'2026-11-21T08:00',asOf:'2026-11-21T10:00',identity:{姓名:'合成患者',床位:'测试床'},draft:'合成变化',sections:{S现况:'合成病情变化 [N1]',B背景:'合成背景 [N1]',A呼吸:'合成观察，须床旁核对 [N1]',R已有计划:'明确记录的合成计划 [N1]',R待确认:'待核对',特殊交班:'合成特殊交班 [N1]',物品交接:'待核对'},sources,availableSources:[...sources,{id:'O81',kind:'医嘱',title:'未送入 AI 的合成医嘱',time:'2026-11-21T07:00',text:'原始状态：合成状态，不代表已执行'+'合成'.repeat(300)+'原文末尾标识',window:true}],warnings:[],fromCache:false,savedToDb:true,cacheMissedSave:false,reviewed:false};
let delay=false,failNext=false,hitCache=false,forceRefresh=false,failSave=false;
await page.route('**/*',async route=>{
  const url=new URL(route.request().url());
  if(url.pathname==='/')return route.fulfill({contentType:'text/html',body:'<meta charset="utf-8"><link rel="stylesheet" href="/handover.css"><button id="btnAiHandover">打开</button>'+dialog+'<script>window.patientCardHandoverContext=()=>({deptCode:"test",patients:[{id:"synthetic",name:"合成患者"},{id:"second",name:"第二合成患者"}]})</script><script src="/handover.js"></script>'});
  if(['/handover.js','/handover.css'].includes(url.pathname))return route.fulfill({path:base+url.pathname.slice(1)});
  if(url.pathname.startsWith('/api/handover/')){
    if(url.pathname.endsWith('/reviewed')){
      if(failSave)return route.fulfill({status:500,json:{error:'核对稿保存失败'}});
      return route.fulfill({json:{saved:true,reviewedAt:'2026-11-21T12:00:00Z'}});
    }
    if(failNext){failNext=false;return route.fulfill({status:500,json:{error:'合成模型故障'}});}
    if(delay)await new Promise(r=>setTimeout(r,400));
    if(url.pathname.endsWith('/snapshot'))return route.fulfill({json:{...data,sources:data.availableSources,fromCache:false,savedToDb:false}});
    if(hitCache)return route.fulfill({json:{...data,fromCache:true,savedAt:'2026-11-21T10:05:00',savedToDb:true}});
    if(forceRefresh){forceRefresh=false;return route.fulfill({json:{...data,fromCache:false,savedToDb:true,savedAt:'2026-11-21T10:20:00'}});}
    return route.fulfill({json:{...data,fromCache:false,savedToDb:true,savedAt:'2026-11-21T10:10:00'}});
  }
  throw Error('Unexpected request '+url.pathname);
});
await page.goto('http://synthetic.test/');
// instructional tip texts must be gone from static HTML
assert.equal(await page.locator('.ai-notice').count(),0,'disclaimer notice removed');
assert.equal(await page.locator('text=下划线句为依据').count(),0,'underline instruction removed');
assert.equal(await page.locator('text=请逐条核对').count(),0,'header instruction removed');
assert.equal(await page.locator('#aiEvidenceHint').count(),0,'evidence hint removed');
assert.equal(await page.locator('#aiTimelineTip').count(),0,'timeline tip removed');
await page.click('#btnAiHandover');
await page.click('#aiLoad');
await page.waitForFunction(()=>document.querySelectorAll('.raw-group').length===5);
assert((await page.textContent('#aiIdentity')).includes('合成患者'));
assert.equal(await page.locator('.raw-group[open]').count(),0,'raw groups default collapsed');
assert.equal(await page.locator('.raw-section .ai-tip').count(),0,'raw instructional tip removed');
await page.click('#aiGenerate');
await page.waitForFunction(()=>document.querySelectorAll('#aiSections textarea').length===7);
assert(await page.locator('#aiBrief').isVisible());
assert(!(await page.locator('#aiSections').isVisible()));
assert((await page.textContent('#aiBrief')).includes('合成特殊交班'));
assert((await page.textContent('#aiStatus')).includes('已入库'));
assert((await page.textContent('#aiStatus')).includes('资料截至'));
const briefText=await page.textContent('#aiBrief');
assert(!/\[N1\]|\[V1\]/.test(briefText),'brief must not show citation ids');
assert.equal(await page.locator('#aiRawRecords a').count(),0);
assert.equal(await page.locator('#aiSections a').count(),0);
assert.equal(await page.locator('#aiSources .ai-timeline-kind').filter({hasText:/\[[A-Z]\d+\]/}).count(),0);
assert.equal(await page.locator('#aiSources .ai-timeline-title').filter({hasText:/\[[A-Z]\d+\]/}).count(),0);
await page.locator('#aiBrief .evidence-hover').first().focus();
await page.waitForSelector('#aiEvidencePop:not([hidden])');
const popText=await page.textContent('#aiEvidencePop');
assert(popText.includes('依据来源')||popText.includes('依据 ·'));
assert(popText.includes('合成病程')||popText.includes('病程'));
assert((await page.locator('#aiBrief .evidence-hover').count())>0);
assert(await page.locator('.ev-pop-jump').first().isVisible());
assert.equal(await page.locator('#aiEvidencePop').getAttribute('hidden'),null);
await page.click('#aiRefresh');
await page.waitForFunction(()=>{
  const t=document.querySelector('#aiStatus').textContent;
  return t.includes('已强制')||t.includes('已生成')||t.includes('已入库');
});
assert((await page.textContent('#aiStatus')).includes('强制')||(await page.textContent('#aiStatus')).includes('已生成')||(await page.textContent('#aiStatus')).includes('已入库'));
await page.click('#aiSaveReviewed');
await page.waitForFunction(()=>document.querySelector('#aiStatus').textContent.includes('核对稿'));
assert((await page.textContent('#aiConfirmed')).includes('核对稿已保存'));
await page.click('#aiViewFull');
await page.getByLabel('S现况草稿').fill('人工修改后的变化');
assert.equal((await page.getByLabel('S现况草稿').inputValue()).includes('[N1]'),false);
await page.click('#aiViewBrief');
assert((await page.textContent('#aiBrief')).includes('人工修改后的变化'));
assert((await page.textContent('#aiBrief')).includes('[N1]')===false);
await page.click('#aiViewFull');
await page.getByLabel('S现况草稿').fill('人工修改 [X99]');
await page.click('#aiViewBrief');
assert((await page.textContent('#aiBrief')).includes('X99')||(await page.textContent('#aiBrief')).includes('不存在'));
hitCache=true;allowReplace=true;
await page.click('#aiGenerate');
await page.waitForFunction(()=>document.querySelector('#aiStatus').textContent.includes('已从数据库缓存读取'));
assert((await page.textContent('#aiStatus')).includes('资料截至'));
hitCache=false;
allowReplace=false;
await page.click('#aiLoad');
await page.waitForFunction(()=>document.querySelector('#aiStatus').textContent.includes('读取完成'));
assert.equal(await page.textContent('#aiBrief'),'');
allowReplace=true;
await page.click('#aiGenerate');
await page.waitForFunction(()=>document.querySelectorAll('#aiSections textarea').length===7);
await page.click('#aiViewFull');
await page.getByLabel('S现况草稿').fill('人工修改后的变化');
await page.click('#aiViewBrief');
failNext=true;
await page.click('#aiGenerate');
await page.waitForFunction(()=>document.querySelector('#aiStatus').textContent==='合成模型故障');
assert((await page.textContent('#aiBrief')).includes('人工修改后的变化'),'failed generation must preserve manual edits');
failSave=true;
await page.click('#aiSaveReviewed');
await page.waitForFunction(()=>document.querySelector('#aiStatus').textContent.includes('核对稿保存失败'));
failSave=false;
await page.setViewportSize({width:390,height:844});
assert(await page.locator('#aiBrief').isVisible());
assert(await page.evaluate(()=>document.querySelector('#aiHandoverDialog').scrollWidth<=document.querySelector('#aiHandoverDialog').clientWidth));
await page.selectOption('#aiPatient','second');
assert.equal(await page.textContent('#aiBrief'),'');
delay=true;await page.click('#aiGenerate');await page.click('#aiClose');await page.waitForTimeout(600);await page.click('#btnAiHandover');
assert.equal(await page.locator('#aiSections textarea').count(),0);
delay=false;
await page.click('#aiGenerate');
await page.waitForFunction(()=>document.querySelectorAll('#aiSections textarea').length===7);
await page.evaluate(()=>{window.patientCardHandoverContext=()=>({deptCode:'changed',patients:[]});window.dispatchEvent(new Event('patient-card-context-changed'));});
assert.equal(await page.textContent('#aiIdentity'),'');
assert(await page.locator('#aiConfirm').isDisabled());
console.log('PASS: instructional tips removed; no citation ids; popover; force regenerate; save reviewed; cache notices; collapsed raw; failed save; mobile; context change');
await browser.close();})().catch(e=>{console.error(e);process.exit(1)});
