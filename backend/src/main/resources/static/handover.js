(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const dlg=$('aiHandoverDialog'), select=$('aiPatient'), draft=$('aiDraft'), status=$('aiStatus'), warnings=$('aiWarnings'), sources=$('aiSources');
  let sectionEditors=[],brief=true,draftDirty=false;
  let generation=0, currentDept='',currentPatientKey='', controller=null, chartController=null;
  function resizeDraft(){draft.style.height='auto';draft.style.height=(draft.scrollHeight+2)+'px';}
  function clear(){ draftDirty=false;brief=true;sectionEditors=[];$('aiBrief').replaceChildren();$('aiRawRecords').replaceChildren();$('aiSourcePanel').open=false;updateBrief();$('aiSections').replaceChildren();$('aiIdentity').replaceChildren();$('aiWindow').textContent=''; draft.value='';draft.style.height='';warnings.replaceChildren();sources.replaceChildren();$('aiConfirm').disabled=true;$('aiConfirmed').textContent='';status.textContent=''; $('aiChart').replaceChildren();$('aiChartStatus').textContent='';$('aiChartGenerate').disabled=false; }
  function cancel(){generation++;if(controller)controller.abort();controller=null;if(chartController)chartController.abort();chartController=null;}
  function state(){return window.patientCardHandoverContext ? window.patientCardHandoverContext() : {deptCode:'',patients:[]};}
  function valid(dept,id,serial){const ctx=state();return dlg.open&&serial===generation&&dept===ctx.deptCode&&id===select.value&&ctx.patients.some(p=>String(p.id)===id&&patientKey(p)===currentPatientKey);}
  const patientKey=p=>JSON.stringify([p.id,p.name,p.bed,p.encounter]);
  function rememberPatient(){const p=state().patients.find(p=>String(p.id)===select.value);currentPatientKey=p?patientKey(p):'';}
  function invalidateContext(){cancel();clear();select.disabled=true;$('aiLoad').disabled=true;$('aiGenerate').disabled=true;$('aiChartGenerate').disabled=true;status.textContent='科室、患者或住院信息已变化，旧资料已清除，请关闭后重新打开。';}
  function ensureContext(){if(!valid(currentDept,select.value,generation)){invalidateContext();return false;}return true;}
  window.addEventListener('patient-card-context-changed',()=>{if(dlg.open)ensureContext();});
  const contextError=message=>['患者住院或入科信息已改变，请重新打开','当前科室中找不到有效的在科患者或住院号','缺少住院时间，无法安全限定本次住院范围'].includes(message);
  function renderWarnings(items){warnings.replaceChildren();if(!items||!items.length)return;const box=document.createElement('details'),summary=document.createElement('summary');summary.textContent='数据提醒（'+items.length+'）';box.append(summary);items.forEach(t=>{const p=document.createElement('p');p.textContent='• '+t;box.append(p);});warnings.append(box);}
  const formatTime = value => value ? String(value).replace('T',' ').slice(0,16) : '时间未知';
  function renderSources(items, generated, window){
    const selected=new Map((window.sources||[]).map(s=>[s.id,s]));
    sources.replaceChildren();
    $('aiTimelineTip').textContent=generated
      ? '全部本次已读取资料，含未送入 AI 的记录；不代表完整病历。编号用于核对，截断内容可展开。'
      : '以下为本次读取的资料，按时间倒序排列；尚未经模型筛选。';
    if(!items||!items.length){sources.textContent='暂无可用资料。';return;}
    const sorted=items.map((item,index)=>({item,index})).sort((a,b)=>{
      const at=a.item.time||'',bt=b.item.time||'';
      if(!at||!bt)return at===bt?a.index-b.index:at?-1:1;
      return bt.localeCompare(at)||a.index-b.index;
    });
    const groups=new Map();
    sorted.forEach(({item})=>{const key=formatTime(item.time);if(!groups.has(key))groups.set(key,[]);groups.get(key).push(item);});
    groups.forEach((entries,time)=>{
      const group=document.createElement('section'),stamp=document.createElement('div'),list=document.createElement('div');
      group.className='ai-timeline-group';stamp.className='ai-timeline-time';stamp.textContent=time;list.className='ai-timeline-list';
      entries.forEach(raw=>{const sent=selected.get(raw.id),s={...raw,...(sent||{})};
        const entry=document.createElement('article'),header=document.createElement('div'),kind=document.createElement('span'),title=document.createElement('span'),value=document.createElement('div');
        entry.id='ai-source-'+s.id;entry.className='ai-timeline-entry';header.className='ai-timeline-entry-head';kind.className='ai-timeline-kind';kind.textContent=(s.id?'['+s.id+'] ':'')+(s.kind||'资料');title.className='ai-timeline-title';title.textContent=s.title||'';header.append(kind,title);
        if(!s.window&&s.time&&window&&window.to){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent=s.time>=window.to?'窗口后补充':'窗口前背景';header.append(flag);}
        if(s.window){const flag=document.createElement('span');flag.className='ai-timeline-flag';flag.textContent='交班时段';header.append(flag);}
        if(s.stale){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='超过4小时';header.append(flag);}
        if(s.excerpted){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='模型仅使用前 '+s.sentChars+' 字';header.append(flag);}
        if(generated&&!sent){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='未送入 AI';header.append(flag);}
        entry.append(header);const text=String(s.text||'').trim();value.className='ai-timeline-value';
        if(text.length>240){value.textContent=text.slice(0,240)+'…';entry.append(value);const details=document.createElement('details'),summary=document.createElement('summary'),full=document.createElement('pre');summary.textContent='查看完整原文';full.textContent=text;details.append(summary,full);entry.append(details);}
        else{value.textContent=text||'无内容';entry.append(value);}
        list.append(entry);
      });group.append(stamp,list);sources.append(group);
    });
  }
  function revealSource(id){const target=$('ai-source-'+id);if(target){$('aiSourcePanel').open=true;target.scrollIntoView({block:'nearest'});}}
  function sourceLink(id,label){const a=document.createElement('a');a.href='#ai-source-'+id;a.textContent=label;a.addEventListener('click',e=>{e.preventDefault();revealSource(id);});return a;}
  function renderRaw(data){
    const root=$('aiRawRecords');root.replaceChildren();
    const all=data.availableSources||data.sources||[];
    ['生命体征','医嘱','管路','风险评分','出入量'].forEach(kind=>{
      const items=all.filter(s=>s.kind===kind).sort((a,b)=>String(b.time||'').localeCompare(String(a.time||'')));
      const box=document.createElement('details'),summary=document.createElement('summary');box.className='raw-group';box.open=kind==='生命体征';summary.textContent=kind+' · '+items.length+' 条'+(!items.length?'（未读取到）':'');box.append(summary);
      items.forEach(s=>{const row=document.createElement('div');row.className='raw-row';const name=document.createElement('strong'),value=document.createElement('span'),time=document.createElement('small');name.textContent=s.title||kind;value.textContent=s.text||'未提供';time.textContent=formatTime(s.time)+(s.stale?' · 超过4小时':'')+' · '+(s.window?'交班时段':s.time&&s.time>=data.to?'窗口后补充':'窗口前背景');row.append(name,value,time,sourceLink(s.id,'['+s.id+'] 原文'));box.append(row);});root.append(box);
    });
  }
  function renderBrief(){
    const root=$('aiBrief');root.replaceChildren();if(!sectionEditors.length)return;
    const missing=[];
    const groups=[['病情变化',e=>e.title.startsWith('S')],['当前支持与分系统评估',e=>e.title.startsWith('A')],['已记录计划与待确认',e=>e.title.startsWith('R')],['特殊交班与物品',e=>['特殊交班','物品交接'].includes(e.title)],['未分区原稿 · 需人工归类',e=>e.title==='未分区原稿']];
    groups.forEach(([label,match])=>{const entries=sectionEditors.filter(match);if(!entries.length)return;const box=document.createElement('article'),heading=document.createElement('h4');box.className='morning-card';heading.textContent=label;box.append(heading);
      entries.forEach(e=>{const text=e.input.value.trim();if(!text||text==='待核对'){missing.push(e.title);return;}const row=document.createElement('div'),title=document.createElement('strong'),body=document.createElement('p');row.className='morning-row';title.textContent=e.title;body.textContent=text;row.append(title,body);const refs=document.createElement("div");refs.className="morning-refs";[...new Set(text.match(/\b[A-Z]\d+\b/g)||[])].forEach(id=>{if($("ai-source-"+id))refs.append(sourceLink(id,"["+id+"] 查看依据"));else{const note=document.createElement("span");note.textContent="["+id+"] 来源不存在，待核对";refs.append(note);}});if(!refs.childElementCount)refs.textContent="未标注有效来源，待核对";body.append(refs);box.append(row);});
      if(box.children.length===1){const p=document.createElement('p');p.textContent='资料待核对，不表示无异常或已完成。';box.append(p);}root.append(box);
    });
    if(missing.length){const p=document.createElement('p');p.className='morning-missing';p.textContent='待核对栏目：'+missing.join('、')+'。';root.append(p);}
    const edit=document.createElement('button');edit.type='button';edit.textContent='展开 ISBAR 核对、修改';edit.addEventListener('click',()=>{brief=false;updateBrief();});root.append(edit);
  }
  function updateBrief(){
    $('aiLayout').classList.toggle('morning-layout',brief);$('aiSections').hidden=brief;$('aiBrief').hidden=!brief;$('aiViewBrief').setAttribute('aria-pressed',String(brief));$('aiViewFull').setAttribute('aria-pressed',String(!brief));$('aiDraftTitle').textContent=brief?'晨会重点 · AI 草稿':'完整 ISBAR · AI 草稿';if(brief)renderBrief();
  }
  $('aiViewFull').addEventListener('click',()=>{brief=false;updateBrief();});
  $('aiViewBrief').addEventListener('click',()=>{brief=true;updateBrief();});
  function renderContext(data){
    $('aiIdentity').textContent='I 身份 · '+Object.entries(data.identity||{}).map(([k,v])=>k+'：'+v).join(' · ');
    $('aiWindow').textContent='草稿窗口（北京时间）：'+formatTime(data.from)+' 至 '+formatTime(data.to)+'（不含） · 数据截至 '+formatTime(data.asOf)+'；趋势另为滚动近24小时。';
  }
  function renderSections(data){
    sectionEditors=[];
    Object.entries(data.sections||{'未分区原稿':data.draft||''}).forEach(([title,text])=>{
      const box=document.createElement('details'),heading=document.createElement('summary'),input=document.createElement('textarea'),refs=document.createElement('div');
      box.className='isbar-section';box.open=text!=='待核对';heading.textContent=title+(text==='待核对'?' · 待核对':'');input.value=text;input.rows=2;input.setAttribute('aria-label',title+'草稿');
      const paintRefs=()=>{refs.replaceChildren();const ids=[...new Set((input.value.match(/\b[A-Z]\d+\b/g)||[]))];if(!ids.length)refs.textContent='未标注来源，需人工核对';ids.forEach(id=>{const source=(data.availableSources||data.sources||[]).find(s=>s.id===id);if(!source){const note=document.createElement('span');note.textContent='['+id+'] 来源不存在，待核对';refs.append(note);return;}refs.append(sourceLink(id,'['+id+'] '+(source.title||source.kind)));});};
      input.addEventListener('input',()=>{draftDirty=true;heading.textContent=title+(!input.value.trim()||input.value.trim()==='待核对'?' · 待核对':'');$('aiConfirmed').textContent='';$('aiConfirm').disabled=!sectionEditors.some(e=>e.input.value.trim());paintRefs();});paintRefs();
      box.append(heading,input,refs);$('aiSections').append(box);sectionEditors.push({title,box,input});
    });updateBrief();
  }
  async function run(generate){
    if(!ensureContext())return;
    if(draftDirty&&!window.confirm('当前草稿有人工修改，重新读取或生成成功后将替换这些修改。是否继续？'))return;
    const ctx=state(), dept=ctx.deptCode,id=select.value;cancel();const serial=generation;
    if(!dept||!id||dept!==currentDept||!ctx.patients.some(p=>String(p.id)===id)){status.textContent='科室或患者已变化，请关闭后重新打开。';return;}
    controller=new AbortController();$('aiLoad').disabled=true;$('aiGenerate').disabled=true;$('aiChartGenerate').disabled=true;status.textContent=generate?'正在读取资料并生成草稿，请稍候…':'正在读取病程和体征…';
    try {const q=new URLSearchParams({dept,patient:id}),resp=await fetch('/api/handover/'+(generate?'generate':'snapshot')+'?'+q,{method:generate?'POST':'GET',cache:'no-store',signal:controller.signal,headers:generate?{'Content-Type':'application/json'}:{}});const data=await resp.json();if(!valid(dept,id,serial))return;if(!resp.ok){if(contextError(data.error))invalidateContext();throw new Error(data.error||'请求失败');}clear();renderWarnings(data.warnings);renderSources(data.availableSources||data.sources,generate,data);renderRaw(data);renderContext(data);if(generate){renderSections(data);draft.value=data.draft||'';resizeDraft();$('aiConfirm').disabled=!draft.value;status.textContent='晨会重点已生成，请结合关键原始记录与来源核对。';}else status.textContent=`读取完成，交班时段 ${data.from} 至 ${data.to}（不含结束）。`;
    }catch(e){if(valid(dept,id,serial)&&e.name!=='AbortError')status.textContent=e.message||'读取失败，请重试。';}
    finally{if(serial===generation){$('aiLoad').disabled=false;$('aiGenerate').disabled=false;$('aiChartGenerate').disabled=false;controller=null;}}
  }
  const chartDate = n => new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false}).format(new Date(n));
  const shortDate = n => chartDate(n).replace(/^\d{4}\//,'');
  const el = (tag,cls,text) => {const e=document.createElement(tag);if(cls)e.className=cls;if(text!=null)e.textContent=text;return e;};
  function renderChart(data){
    const root=$('aiChart');root.replaceChildren();
    const selected=new Set(data.selected||[]),selectedDrugs=new Set(data.selectedDrugs||[]),metrics=data.tracks||[],drugs=data.medications||[];
    const intro=el('div','trend-intro'),period=el('div','trend-period'),badge=el('span',data.aiSelected?'trend-badge':'trend-badge fallback',data.aiSelected?'AI 推荐':'默认展示');period.append(el('strong',null,'趋势时间'),el('span',null,chartDate(data.from)+' — '+chartDate(data.to)),el('span','trend-zone','北京时间'));intro.append(period,badge);root.append(intro);
    if(!data.aiSelected)root.append(el('p','trend-sub','AI 推荐未完成，请手动选择并核对。'));
    const choices=el('details','trend-options'),summary=el('summary',null,'调整显示的指标和药物'),options=el('div','trend-options-content');choices.append(summary,options);root.append(choices);
    function optionSection(label,items,set,aiIds){const group=el('div','trend-option-group');group.append(el('h5',null,label));const list=el('div','trend-option-list');if(!items.length)list.append(el('p','trend-empty','当前没有可选记录。'));items.forEach(item=>{const labelEl=el('label','trend-option'),checkbox=document.createElement('input');checkbox.type='checkbox';checkbox.checked=set.has(item.id);const text=el('span',null,(item.label||item.name)+(item.unit?'（'+item.unit+'）':'')+(data.aiSelected&&aiIds.includes(item.id)?' · AI 推荐':''));labelEl.append(checkbox,text);list.append(labelEl);checkbox.addEventListener('change',()=>{if(checkbox.checked)set.add(item.id);else set.delete(item.id);draw();});});group.append(list);options.append(group);}
    optionSection('指标',metrics,selected,data.selected||[]);optionSection('用药',drugs,selectedDrugs,data.selectedDrugs||[]);
    const plot=el('div','trend-surface');root.append(plot);
    function pct(t){return Math.max(0,Math.min(100,(t-data.from)/(data.to-data.from)*100));}
    function axis(){const row=el('div','trend-axis'),label=el('div','trend-axis-label','时间'),ticks=el('div','trend-ticks');for(let i=0;i<=4;i++){const tick=el('span','trend-tick tick-'+i,shortDate(data.from+(data.to-data.from)*i/4));tick.style.left=(i*25)+'%';ticks.append(tick);}row.append(label,ticks);return row;}
    function reason(text){return text?'AI 推荐理由：'+text:null;}
    function details(title,lines){const box=el('details','trend-details'),summ=el('summary',null,title),list=el('ul');lines.forEach(t=>list.append(el('li',null,t)));box.append(summ,list);return box;}
    function pointPlot(track,pts){
      const cell=el('div','trend-plot-cell'),svg=document.createElementNS('http://www.w3.org/2000/svg','svg');svg.setAttribute('viewBox','0 0 1000 64');svg.setAttribute('preserveAspectRatio','none');svg.setAttribute('aria-hidden','true');const vals=pts.map(p=>p.value),min=Math.min(...vals),max=Math.max(...vals),y=v=>max===min?32:53-(v-min)/(max-min)*42;
      if(track.kind==='体征')for(let i=1;i<pts.length;i++){if(pts[i].time-pts[i-1].time>7200000)continue;const l=document.createElementNS('http://www.w3.org/2000/svg','line');l.setAttribute('x1',pct(pts[i-1].time)*10);l.setAttribute('x2',pct(pts[i].time)*10);l.setAttribute('y1',y(pts[i-1].value));l.setAttribute('y2',y(pts[i].value));l.setAttribute('stroke','currentColor');l.setAttribute('stroke-width','2');l.setAttribute('vector-effect','non-scaling-stroke');svg.append(l);}
      cell.append(svg);pts.forEach(p=>{const point=el('span',track.kind==='检验'?'trend-point lab':'trend-point');point.style.left=pct(p.time)+'%';point.style.top=(y(p.value)/64*100)+'%';point.title=chartDate(p.time)+'：'+p.value+' '+track.unit+(p.rawStatus?'；原始状态：'+p.rawStatus:'');cell.append(point);});return cell;
    }
    function draw(){
      plot.replaceChildren();const picked=metrics.filter(t=>selected.has(t.id)),pickedDrugs=drugs.filter(d=>selectedDrugs.has(d.id));
      const metricHeader=el('div','trend-group-label');metricHeader.append(el('span',null,'体征、检验与出入量'));plot.append(metricHeader,axis());
      if(!picked.length)plot.append(el('p','trend-empty','尚未选择指标，可在上方调整。'));
      picked.forEach(t=>{const pts=(t.points||[]).filter(p=>Number.isFinite(p.time)&&Number.isFinite(p.value)&&p.time>=data.from&&p.time<=data.to).sort((a,b)=>a.time-b.time);if(!pts.length)return;const wrap=el('section','trend-track'),row=el('div','trend-track-row'),info=el('div','trend-track-label'),last=pts[pts.length-1];const vals=pts.map(p=>p.value),lo=Math.min(...vals),hi=Math.max(...vals);const latest=el('span','trend-latest');latest.append(el('span','latest-value',String(last.value)),el('span','latest-unit',t.unit));info.append(el('strong',null,t.label),latest,el('span','trend-meta','范围 '+(lo===hi?lo:lo+'–'+hi)+' · '+t.kind)); const graph=pointPlot(t,pts);graph.setAttribute('role','img');graph.setAttribute('aria-label',t.label+'，'+pts.length+' 个记录，最近 '+last.value+' '+t.unit+'；具体记录可展开查看');row.append(info,graph);const why=reason((data.metricReasons||{})[t.id]),lines=pts.slice().reverse().map(p=>chartDate(p.time)+'  '+p.value+' '+t.unit+(p.rawStatus?' · 原始状态：'+p.rawStatus:''));if(why)lines.unshift(why);row.append(details('详情 · '+pts.length+' 条',lines));wrap.append(row);plot.append(wrap);});
      const header=el('div','trend-group-label drug-label');header.append(el('span',null,'关键用药'));
      const legend=el('details','drug-legend'),legendTitle=el('summary',null,'图例说明'),legendBody=el('div','drug-legend-body');legend.append(legendTitle,legendBody);
      [['start','开始'],['stop','结束'],['up','上调'],['down','下调'],['pause','暂停'],['resume','恢复'],['bolus','快推'],['remaining','剩余时间'],['frequent','频繁变动']].forEach(([kind,label])=>{const item=el('div','drug-legend-item');item.append(el('span','drug-symbol '+kind),el('span',null,label));legendBody.append(item);});
      legendBody.append(el('p',null,'剩余时间和频繁变动暂未对接；相近操作以数字合并，详情显示具体时间；同一时间操作顺序未知。虚线为待确认，不表示剩余时间。'));header.append(legend);plot.append(header);if(pickedDrugs.length)plot.append(axis());
      if(!pickedDrugs.length)plot.append(el('p','trend-empty','未选择用药，可在上方调整。'));
      const actionKind=a=>({'开始':'start','停止':'stop','暂停':'pause','恢复':'resume','上调':'up','下调':'down','快推':'bolus'})[a]||'unknown';
      pickedDrugs.forEach(d=>{
        const wrap=el('section','trend-track drug-track');wrap.append(el('h4','drug-name',d.name));
        (d.records||[]).forEach((rec,i)=>{
          const row=el('div','trend-track-row drug-record-row'),info=el('div','trend-track-label');info.append(el('span','trend-meta','执行 '+(i+1)+' / '+d.records.length));
          if(rec.hisStatus)info.append(el('span','trend-raw-status','HIS：'+rec.hisStatus+' · 待核对'));
          const cell=el('div','trend-plot-cell drug-plot');cell.setAttribute('role','img');cell.setAttribute('aria-label',d.name+'，执行记录 '+(i+1)+'，操作时间及状态见详情');
          (rec.segments||[]).forEach(seg=>{const bar=el('span','trend-segment '+(seg.state==='运行'?'run':seg.state==='暂停'?'pause':'unknown'));bar.style.left=pct(seg.from)+'%';bar.style.width=Math.max(0,pct(seg.to)-pct(seg.from))+'%';bar.title=seg.state+'：'+chartDate(seg.from)+' — '+chartDate(seg.to)+'；依操作记录推导，须核对';cell.append(bar);});
          row.append(info,cell);wrap.append(row);
          function paintActions(){
            cell.querySelectorAll('.trend-action').forEach(x=>x.remove());const groups=[];const ordered=(rec.actions||[]).filter(a=>Number.isFinite(a.time)).slice().sort((a,b)=>a.time-b.time),width=cell.clientWidth;
            ordered.forEach(a=>{let g=groups[groups.length-1];if(!g||(pct(a.time)-pct(g[0].time))*width/100>=20)groups.push([a]);else g.push(a);});
            groups.forEach(events=>{const a=events[0],last=events[events.length-1],multiple=events.length>1,kind=multiple?'multi':actionKind(a.action),mark=el('span','trend-action drug-symbol '+kind);mark.style.left=pct(multiple?(a.time+last.time)/2:a.time)+'%';mark.title=multiple?(a.time===last.time?chartDate(a.time)+' · '+events.length+' 项操作，顺序未知':chartDate(a.time)+' — '+chartDate(last.time)+' · '+events.length+' 项操作，查看详情'):chartDate(a.time)+' '+a.action+(a.speed?' · 速度 '+a.speed:'');if(multiple)mark.textContent=String(events.length);else if(kind==='unknown')mark.textContent='?';cell.append(mark);});
          }
          if(window.ResizeObserver){const observer=new ResizeObserver(()=>{if(!cell.isConnected){observer.disconnect();return;}paintActions();});observer.observe(cell);}else requestAnimationFrame(paintActions);
          let lines=(rec.actions||[]).map(a=>chartDate(a.time)+' · '+a.action+(a.rawAction?'（原始：'+a.rawAction+'）':'')+(a.speed?' · 记录速度 '+a.speed:'')+(a.quickAddAmount?' · 快推量原始值 '+a.quickAddAmount+'（单位未记录）':''));if(rec.status)lines.unshift('原始状态：'+rec.status);lines=lines.concat((rec.issues||[]).map(x=>'注意：'+x));if(!lines.length)lines=['该时段无可显示的操作记录。'];const why=reason((data.drugReasons||{})[d.id]);if(why)lines.unshift(why);row.append(details('详情 · 执行 '+(i+1),lines));
        });plot.append(wrap);
      });
    }
    draw();const foot=el('div','trend-notes');const more=el('details','trend-notes-details'),sum=el('summary',null,'数据范围与提醒'+((data.warnings||[]).length?'（'+data.warnings.length+'）':''));more.append(sum,el('p',null,'体征连线仅连接间隔不超过两小时的记录；检验与当日累计出入量仅显示原始点。用药区间由操作记录推导，不证明实际给药或疗效；虚线为待核对。'));(data.warnings||[]).forEach(w=>more.append(el('p',null,w)));foot.append(more);root.append(foot);
  }
  async function loadChart(){
    const ctx=state(),dept=ctx.deptCode,id=select.value,serial=generation;if(!dept||!id||dept!==currentDept||!valid(dept,id,serial)){$('aiChartStatus').textContent='科室或患者已变化，请关闭后重新打开。';return;}
    if(chartController)chartController.abort();const active=new AbortController();chartController=active;$('aiChartGenerate').disabled=true;$('aiChart').replaceChildren();$('aiChartStatus').textContent='正在读取近24小时资料并推荐指标，请稍候…';
    try{const q=new URLSearchParams({dept,patient:id}),res=await fetch('/api/handover/trends?'+q,{method:'POST',cache:'no-store',signal:active.signal});const data=await res.json();if(!valid(dept,id,serial)||chartController!==active)return;if(!res.ok){if(contextError(data.error))invalidateContext();throw new Error(data.error||'图表读取失败');}if(!data.tracks.length&&!data.medications.length){$('aiChartStatus').textContent='未读取到可展示的记录，不代表没有记录。';}else $('aiChartStatus').textContent='';renderChart(data);
    }catch(e){if(valid(dept,id,serial)&&e.name!=='AbortError')$('aiChartStatus').textContent=e.message||'图表读取失败';}finally{if(chartController===active){chartController=null;$('aiChartGenerate').disabled=false;}}
  }
  $('aiChartGenerate').addEventListener('click',loadChart);
  $('btnAiHandover').addEventListener('click',()=>{cancel();clear();const ctx=state();currentDept=ctx.deptCode;select.disabled=false;select.replaceChildren();const bedCollator=new Intl.Collator('zh-CN',{numeric:true,sensitivity:'base'});const patients=ctx.patients.map((p,i)=>({p,i})).sort((a,b)=>{const x=String(a.p.bed||'').trim(),y=String(b.p.bed||'').trim();if(!x||!y)return x===y?a.i-b.i:x?-1:1;return bedCollator.compare(x,y)||a.i-b.i;}).map(x=>x.p);patients.forEach(p=>{if(!p.id)return;const opt=document.createElement('option');opt.value=String(p.id);opt.textContent=(p.bed?String(p.bed)+'床 · ':'')+(p.name||'未命名患者');select.append(opt);});if(!ctx.deptCode||!select.options.length)status.textContent='当前科室没有可选患者。';rememberPatient();dlg.showModal();});
  $('aiClose').addEventListener('click',()=>dlg.close());dlg.addEventListener('close',()=>{cancel();clear();select.replaceChildren();currentDept='';$('aiLoad').disabled=false;$('aiGenerate').disabled=false;});
  let lastWidth=0;if(window.ResizeObserver)new ResizeObserver(entries=>{const width=entries[0].contentRect.width;if(width!==lastWidth){lastWidth=width;if(dlg.open)resizeDraft();}}).observe(draft);
  select.addEventListener('change',()=>{cancel();clear();rememberPatient();$('aiLoad').disabled=false;$('aiGenerate').disabled=false;});$('aiLoad').addEventListener('click',()=>run(false));$('aiGenerate').addEventListener('click',()=>run(true));
  draft.addEventListener('input',()=>{draftDirty=true;resizeDraft();$('aiConfirmed').textContent='';$('aiConfirm').disabled=!draft.value.trim();});$('aiConfirm').addEventListener('click',()=>{if(!ensureContext())return;$('aiConfirmed').textContent='已核对（仅本页；未保存、未签署）';});
})();
