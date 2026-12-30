(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const dlg=$('aiHandoverDialog'), select=$('aiPatient'), draft=$('aiDraft'), status=$('aiStatus'), warnings=$('aiWarnings'), sources=$('aiSources');
  let sectionEditors=[],brief=true,draftDirty=false,evidenceSources=[],generatedAsOf='',progressTimer=null;
  let generation=0, currentDept='',currentPatientKey='', controller=null, chartController=null;
  let reviewedConfirmed=false,currentOther=false;
  function resizeDraft(){draft.style.height='auto';draft.style.height=(draft.scrollHeight+2)+'px';}
  function clear(){
    draftDirty=false;brief=true;sectionEditors=[];generatedAsOf='';reviewedConfirmed=false;
    $('aiBrief').replaceChildren();$('aiRawRecords').replaceChildren();$('aiSourcePanel').open=false;
    updateBrief();$('aiSections').replaceChildren();$('aiIdentity').replaceChildren();$('aiWindow').textContent='';
    draft.value='';draft.style.height='';warnings.replaceChildren();sources.replaceChildren();
    $('aiConfirm').disabled=true;$('aiConfirmed').textContent='';status.textContent='';
    $('aiChart').replaceChildren();$('aiChartStatus').textContent='';$('aiChartGenerate').disabled=false;
    $('aiRefresh').disabled=true;$('aiSaveReviewed').disabled=true;
    stopProgress();
  }
  function cancel(){generation++;if(controller)controller.abort();controller=null;if(chartController)chartController.abort();chartController=null;stopProgress();}
  function state(){return window.patientCardHandoverContext ? window.patientCardHandoverContext() : {deptCode:'',patients:[]};}
  function valid(dept,id,serial){const ctx=state();return dlg.open&&serial===generation&&dept===ctx.deptCode&&id===select.value&&ctx.patients.some(p=>String(p.id)===id&&patientKey(p)===currentPatientKey);}
  const isOtherPatient=p=>!!(p&&(p.other||p.opo||p.isOpo||p.group==='其他'||p.medicalGroup==='其他'));
  const patientKey=p=>JSON.stringify([p.id,p.name,p.bed,p.encounter,isOtherPatient(p)]);
  function rememberPatient(){const p=state().patients.find(p=>String(p.id)===select.value);currentPatientKey=p?patientKey(p):'';currentOther=isOtherPatient(p);}
  function invalidateContext(){cancel();clear();select.disabled=true;$('aiLoad').disabled=true;$('aiGenerate').disabled=true;$('aiChartGenerate').disabled=true;$('aiSaveReviewed').disabled=true;status.textContent='科室、患者或住院信息已变化，旧资料已清除，请关闭后重新打开。';}
  function ensureContext(){if(!valid(currentDept,select.value,generation)){invalidateContext();return false;}return true;}
  window.addEventListener('patient-card-context-changed',()=>{if(dlg.open)ensureContext();});
  const contextError=message=>['患者住院或入科信息已改变，请重新打开','当前科室中找不到有效的在科患者或住院号','缺少住院时间，无法安全限定本次住院范围'].includes(message);
  function renderWarnings(items){warnings.replaceChildren();if(!items||!items.length)return;const box=document.createElement('details'),summary=document.createElement('summary');summary.textContent='数据提醒（'+items.length+'）';box.append(summary);items.forEach(t=>{const p=document.createElement('p');p.textContent='• '+t;box.append(p);});warnings.append(box);}
  const shanghaiFmt=new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false});
  const formatTime = value => {
    if(!value)return '时间未知';
    const text=String(value).trim();
    if(/(Z|[+-]\d{2}:?\d{2})$/.test(text)){
      const date=new Date(text);
      if(!Number.isNaN(date.getTime()))return shanghaiFmt.format(date).replace(/\//g,'-');
    }
    return text.replace('T',' ').slice(0,16);
  };
  const formatIdentityValue = value => /^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}/.test(String(value||'')) ? formatTime(value) : value;
  const stripCitations = text => String(text||'').replace(/\[[A-Z]\d+(?:\s*[-–—~～至]\s*[A-Z]?\d+)?\]/g,'').replace(/[（(][\s]*[）)]/g,'').replace(/[ \t]{2,}/g,' ').replace(/[ \t]+\n/g,'\n').trim();
  const CITATION_RE=/\[([A-Z]\d+)\]/g;

  function stopProgress(){if(progressTimer){clearInterval(progressTimer);progressTimer=null;}}
  function startProgress(){
    stopProgress();
    const steps=['读取中…','整理中…','检索中…','生成中…','写入中…'];
    let i=0;status.textContent=steps[0];
    progressTimer=setInterval(()=>{if(i<steps.length-1){i++;status.textContent=steps[i];}},1800);
  }

  function renderSources(items, generated, window){
    evidenceSources=items||[];
    const selected=new Map((window.sources||[]).map(s=>[s.id,s]));
    sources.replaceChildren();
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
        entry.id='ai-source-'+s.id;entry.className='ai-timeline-entry';header.className='ai-timeline-entry-head';kind.className='ai-timeline-kind';kind.textContent=s.kind||'资料';title.className='ai-timeline-title';title.textContent=s.title||'';header.append(kind,title);
        if(!s.window&&s.time&&window&&window.to){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent=s.time>=window.to?'窗口后补充':'窗口前背景';header.append(flag);}
        if(s.window){const flag=document.createElement('span');flag.className='ai-timeline-flag';flag.textContent='交班时段';header.append(flag);}
        if(s.stale){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='已过期';header.append(flag);}
        if(s.excerpted){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='模型仅使用前 '+s.sentChars+' 字';header.append(flag);}
        if(generated&&!sent){const flag=document.createElement('span');flag.className='ai-timeline-flag stale';flag.textContent='未送入 AI';header.append(flag);}
        entry.append(header);const text=String(s.text||'').trim();value.className='ai-timeline-value';
        if(text.length>240){value.textContent=text.slice(0,240)+'…';entry.append(value);const details=document.createElement('details'),summary=document.createElement('summary'),full=document.createElement('pre');summary.textContent='查看完整原文';full.textContent=text;details.append(summary,full);entry.append(details);}
        else{value.textContent=text||'无内容';entry.append(value);}
        list.append(entry);
      });group.append(stamp,list);sources.append(group);
    });
  }

  const popover=$('aiEvidencePop');
  let hideTimer=null;
  let popAnchor=null;
  function cancelHide(){if(hideTimer){clearTimeout(hideTimer);hideTimer=null;}}
  function hideEvidencePop(){cancelHide();if(!popover)return;popover.hidden=true;popover.dataset.sourceIds='';popAnchor=null;}
  function scheduleHide(){
    cancelHide();
    hideTimer=setTimeout(()=>{
      if(!popover||popover.hidden){hideTimer=null;return;}
      if(popover.matches(':hover')){hideTimer=null;return;}
      if(popAnchor&&document.activeElement===popAnchor){hideTimer=null;return;}
      hideEvidencePop();
    },240);
  }
  function evidenceLine(source){
    const lines=[source.kind||'资料'];
    if(source.title)lines.push(source.title);
    if(source.time)lines.push(formatTime(source.time));
    if(source.window!==undefined)lines.push(source.window?'交班时段':'窗口外背景/补充');
    const text=String(source.text||'').trim();
    if(text)lines.push(text.length>220?text.slice(0,220)+'…':text);
    return lines.join('\n');
  }
  function showEvidencePop(anchor,sourceIds){
    if(!popover||!anchor)return;
    const list=(sourceIds||[]).map(id=>evidenceSources.find(s=>s.id===id)).filter(Boolean);
    if(!list.length){hideEvidencePop();return;}
    popover.replaceChildren();
    const head=document.createElement('div');head.className='ev-pop-head';head.textContent=list.length>1?('依据 · '+list.length+' 条来源'):'依据来源';
    popover.append(head);
    list.forEach((source,i)=>{
      const item=document.createElement('div');item.className='ev-pop-item';
      const meta=document.createElement('div');meta.className='ev-pop-meta';
      meta.textContent=(i+1)+'. '+(source.kind||'资料')+(source.title?' · '+source.title:'')+(source.time?' · '+formatTime(source.time):'')+(source.window?' · 交班时段':'');
      const body=document.createElement('div');body.className='ev-pop-body';
      const raw=String(source.text||'').trim();body.textContent=raw||'无原文';
      item.append(meta,body);
      const jump=document.createElement('button');jump.type='button';jump.className='ev-pop-jump';jump.textContent='在来源列表中定位';
      jump.addEventListener('click',()=>{const target=$('ai-source-'+source.id);if(target){$('aiSourcePanel').open=true;target.scrollIntoView({block:'center'});target.classList.add('ev-flash');setTimeout(()=>target.classList.remove('ev-flash'),1200);}});
      item.append(jump);
      popover.append(item);
      if(i<list.length-1)popover.append(document.createElement('hr'));
    });
    popover.hidden=false;
    popAnchor=anchor;
    const rect=anchor.getBoundingClientRect();
    const popW=Math.min(360,window.innerWidth-16);
    popover.style.width=popW+'px';
    let left=rect.left+window.scrollX;
    const maxLeft=window.scrollX+window.innerWidth-popW-8;
    if(left>maxLeft)left=Math.max(window.scrollX+8,maxLeft);
    popover.style.left=left+'px';
    const ph=popover.offsetHeight||160;
    const above=rect.top>ph+24;
    if(above)popover.style.top=(rect.top+window.scrollY-ph-8)+'px';
    else{
      let top=rect.bottom+window.scrollY+8;
      if(rect.bottom+ph+16>window.innerHeight)top=Math.max(window.scrollY+8,rect.top+window.scrollY-ph-8);
      popover.style.top=top+'px';
    }
    popover.dataset.sourceIds=(sourceIds||[]).join(',');
  }
  popover&&popover.addEventListener('mouseenter',cancelHide);
  popover&&popover.addEventListener('mouseleave',scheduleHide);
  document.addEventListener('scroll',hideEvidencePop,true);
  window.addEventListener('resize',hideEvidencePop);
  document.addEventListener('keydown',e=>{if(e.key==='Escape')hideEvidencePop();});

  function bindEvidenceSpan(span,sourceIds){
    const ids=sourceIds.filter(Boolean);
    span.dataset.sourceIds=ids.join(',');
    span.tabIndex=0;
    span.setAttribute('role','button');
    const label=ids.map(id=>{const s=evidenceSources.find(x=>x.id===id);return s?((s.kind||'资料')+(s.title?' '+s.title:'')):id;}).join('；');
    span.setAttribute('aria-label','依据来源：'+(label||'待核对'));
    span.setAttribute('aria-describedby','aiEvidencePop');
    const first=evidenceSources.find(s=>s.id===ids[0]);
    if(first)span.title=evidenceLine(first)+(ids.length>1?('\n共 '+ids.length+' 条来源，点击查看'):'');
    const show=()=>{cancelHide();showEvidencePop(span,ids);};
    span.addEventListener('mouseenter',show);
    span.addEventListener('focus',show);
    span.addEventListener('mouseleave',()=>{if(popover&&!popover.matches(':hover'))scheduleHide();});
    span.addEventListener('blur',scheduleHide);
    span.addEventListener('click',e=>{e.preventDefault();show();});
    span.addEventListener('keydown',e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();show();}});
  }

  function paintEvidence(root,text,sourceList){
    root.replaceChildren();
    const re=/\[([A-Z]\d+)\]/g;
    let last=0,m;
    const events=[];
    while((m=re.exec(text))){
      events.push({type:'text',value:text.slice(last,m.index)});
      events.push({type:'cite',id:m[1]});
      last=re.lastIndex;
    }
    if(last<text.length)events.push({type:'text',value:text.slice(last)});
    let openText='';let openIds=[];
    const readableOf=t=>t.replace(/\[[A-Z]\d+(?:\s*[-–—~～至]\s*[A-Z]?\d+)?\]/g,'').replace(/[ \t]{2,}/g,' ').replace(/\s+\n/g,'\n').trim();
    const emit=()=>{
      const readable=readableOf(openText);
      if(!readable&&!openIds.length){openText='';openIds=[];return;}
      if(!openIds.length){
        if(openText)root.append(document.createTextNode(openText));
      }else{
        const unique=[...new Set(openIds)];
        const valid=unique.filter(id=>(sourceList||[]).some(s=>s.id===id));
        const missing=unique.filter(id=>!(sourceList||[]).some(s=>s.id===id));
        if(valid.length&&readable){
          const span=document.createElement('span');
          span.className='evidence-hover';
          span.textContent=readable;
          bindEvidenceSpan(span,valid);
          root.append(span);
        }else if(readable){
          const miss=document.createElement('span');
          miss.className='evidence-missing';
          miss.textContent=readable;
          miss.title='来源待核对';
          miss.tabIndex=0;
          root.append(miss);
        }
        if(missing.length){
          const miss=document.createElement('span');
          miss.className='evidence-missing';
          miss.textContent='［来源 '+missing.join('、')+' 不存在，待核对］';
          miss.title='引用了不存在的来源：'+missing.join('、');
          miss.tabIndex=0;
          root.append(miss);
        }
      }
      openText='';openIds=[];
    };
    for(const ev of events){
      if(ev.type==='text')openText+=ev.value;
      else openIds.push(ev.id);
    }
    emit();
  }

  function renderRaw(data){
    const root=$('aiRawRecords');root.replaceChildren();
    const all=data.availableSources||data.sources||[];
    const usedIds=new Set(evidenceSources.map(s=>s.id));
    ['生命体征','医嘱','管路','风险评分','出入量'].forEach(kind=>{
      let items=all.filter(s=>s.kind===kind).sort((a,b)=>String(b.time||'').localeCompare(String(a.time||'')));
      const related=items.filter(s=>usedIds.has(s.id));
      const preview=related.length?related:items;
      const shown=preview.slice(0,3);
      const box=document.createElement('details'),summary=document.createElement('summary');
      box.className='raw-group';box.open=false;
      summary.textContent=kind+' · '+items.length+' 条'+(!items.length?'（未读取到）':'');
      box.append(summary);
      shown.forEach(s=>{const row=document.createElement('div');row.className='raw-row';const name=document.createElement('strong'),value=document.createElement('span'),time=document.createElement('small');name.textContent=s.title||kind;value.textContent=s.text||'未提供';time.textContent=formatTime(s.time)+(s.stale?' · 已过期':'')+' · '+(s.window?'交班时段':s.time&&s.time>=data.to?'窗口后补充':'窗口前背景');row.append(name,value,time);box.append(row);});
      if(items.length>shown.length){const more=document.createElement('div');more.className='raw-more';more.textContent='其余 '+(items.length-shown.length)+' 条';box.append(more);}
      root.append(box);
    });
  }

  function renderBrief(){
    const root=$('aiBrief');root.replaceChildren();if(!sectionEditors.length)return;
    const groups=[['病情变化',e=>e.title.startsWith('S')],['当前支持与分系统评估',e=>e.title.startsWith('A')],['已记录计划与待确认',e=>e.title.startsWith('R')],['特殊交班与物品',e=>['特殊交班','物品交接'].includes(e.title)],['未分区原稿 · 需人工归类',e=>e.title==='未分区原稿']];
    groups.forEach(([label,match])=>{const entries=sectionEditors.filter(match);if(!entries.length)return;const box=document.createElement('article'),heading=document.createElement('h4');box.className='morning-card';heading.textContent=label;box.append(heading);
      entries.forEach(e=>{const text=stripCitations(e.input.value);if(!text||text==='待核对')return;const row=document.createElement('div'),title=document.createElement('strong'),body=document.createElement('p');row.className='morning-row';title.textContent=e.title;const raw=e.input.dataset.raw!=null?e.input.dataset.raw:e.input.value;try{paintEvidence(body,raw,evidenceSources);}catch(err){body.textContent=text;console.error('paintEvidence',err);}if(!body.childNodes.length)body.textContent=text;row.append(title,body);box.append(row);});
      if(box.children.length===1){const p=document.createElement('p');p.textContent='待核对';box.append(p);}root.append(box);
    });
    const edit=document.createElement('button');edit.type='button';edit.textContent='展开 ISBAR 核对、修改';edit.addEventListener('click',()=>{brief=false;updateBrief();});root.append(edit);
  }

  function updateBrief(){
    $('aiLayout').classList.toggle('morning-layout',brief);$('aiSections').hidden=brief;$('aiBrief').hidden=!brief;
    $('aiViewBrief').setAttribute('aria-pressed',String(brief));$('aiViewFull').setAttribute('aria-pressed',String(!brief));
    $('aiDraftTitle').textContent=brief?'晨会重点':'完整 ISBAR';
    if(brief)renderBrief();
  }
  $('aiViewFull').addEventListener('click',()=>{brief=false;updateBrief();});
  $('aiViewBrief').addEventListener('click',()=>{brief=true;updateBrief();});

  function renderContext(data){
    $('aiIdentity').textContent='I 身份 · '+Object.entries(data.identity||{}).map(([k,v])=>k+'：'+formatIdentityValue(v)).join(' · ')+(currentOther?' · 其他':'');
    generatedAsOf=data.asOf||'';
    $('aiWindow').textContent=formatTime(data.from)+' — '+formatTime(data.to)+' · 截至 '+formatTime(data.asOf);
  }

  function collectSections(){
    const map={};
    sectionEditors.forEach(e=>{map[e.title]=e.input.dataset.raw!=null?e.input.dataset.raw:e.input.value;});
    return map;
  }

  function renderSections(data){
    sectionEditors=[];
    const sourceSections=data.sections||{'未分区原稿':data.draft||''};
    const reviewed=data.reviewedSections&&Object.keys(data.reviewedSections).length?data.reviewedSections:null;
    const useReviewed=!!reviewed;
    const baseSections=useReviewed?reviewed:sourceSections;
    Object.entries(baseSections).forEach(([title,text])=>{
      const raw=String(text==null?'':text);
      const box=document.createElement('details'),heading=document.createElement('summary'),input=document.createElement('textarea');
      const pending=stripCitations(raw)==='待核对'||raw==='待核对';
      box.className='isbar-section';box.open=!pending;
      heading.textContent=title+(pending?' · 待核对':'')+(useReviewed?' · 核对稿':'');
      input.dataset.raw=raw;
      input.value=stripCitations(raw)||raw;
      input.rows=2;
      input.setAttribute('aria-label',title+'草稿');
      const syncHeading=()=>{
        const val=stripCitations(input.dataset.raw||input.value);
        heading.textContent=title+(!val||val==='待核对'?' · 待核对':'')+(useReviewed?' · 核对稿':'');
      };
      input.addEventListener('input',()=>{
        // Users edit plain text; re-attach known citation tokens by matching readable fragments is unreliable.
        // Keep display text as raw going forward; existing citations are preserved if user edits around them.
        // Strategy: if the stripped value equals previous stripped value structure, try to keep raw citations on unchanged paragraphs.
        const prevRaw=input.dataset.raw||'';
        const prevDisplay=input.value;
        // Default: store display text as new raw (citations no longer required in editor).
        // Restore citations for unchanged lines from previous raw.
        input.dataset.raw=mergeRawOnEdit(prevRaw,prevDisplay);
        draftDirty=true;reviewedConfirmed=false;syncHeading();$('aiConfirmed').textContent='';
        $('aiConfirm').disabled=!sectionEditors.some(e=>stripCitations(e.input.dataset.raw||e.input.value).trim());
        $('aiSaveReviewed').disabled=true;
      });
      box.append(heading,input);$('aiSections').append(box);
      sectionEditors.push({title,box,input});
    });
    if(useReviewed){
      const note=document.createElement('p');note.className='ai-tip';note.textContent='已加载核对稿';
      $('aiSections').prepend(note);
    }
    updateBrief();
  }

  function mergeRawOnEdit(prevRaw,display){
    if(!prevRaw)return display;
    const prevLines=String(prevRaw).split(/\n/);
    const dispLines=String(display).split(/\n/);
    // If line counts match, map citations from prev lines that still contain the same readable text.
    if(prevLines.length===dispLines.length){
      return dispLines.map((line,i)=>{
        const prev=prevLines[i];
        const prevStrip=stripCitations(prev);
        if(prevStrip===line)return prev;
        // Keep trailing citations if readable prefix still matches.
        const cites=[...String(prev).matchAll(/\[[A-Z]\d+\]/g)].map(m=>m[0]);
        if(cites.length&&line.startsWith(prevStrip.slice(0,Math.min(8,prevStrip.length))))return line+' '+cites.join(' ');
        return line;
      }).join('\n');
    }
    // Fallback: append known citations that disappeared but whose claim text remains.
    let raw=display;
    const prevClaims=String(prevRaw).split(CITATION_RE);
    // Simpler fallback: leave display text as-is (no visible ids needed).
    return raw;
  }

  async function run(generate,forceRefresh){
    if(!ensureContext())return;
    if(draftDirty&&!window.confirm('当前草稿有人工修改，重新读取或生成成功后将替换这些修改。是否继续？'))return;
    const ctx=state(), dept=ctx.deptCode,id=select.value;cancel();const serial=generation;
    if(!dept||!id||dept!==currentDept||!ctx.patients.some(p=>String(p.id)===id)){status.textContent='科室或患者已变化，请关闭后重新打开。';return;}
    controller=new AbortController();
    $('aiLoad').disabled=true;$('aiGenerate').disabled=true;$('aiChartGenerate').disabled=true;$('aiRefresh').disabled=true;
    if(generate)startProgress();
    else status.textContent='正在读取…';
    try {
      const q=new URLSearchParams({dept,patient:id});
      if(generate&&forceRefresh)q.set('refresh','true');
      const resp=await fetch('/api/handover/'+(generate?'generate':'snapshot')+'?'+q,{
        method:generate?'POST':'GET',cache:'no-store',signal:controller.signal,
        headers:generate?{'Content-Type':'application/json'}:{}
      });
      const data=await resp.json();
      if(!valid(dept,id,serial))return;
      if(!resp.ok){if(contextError(data.error))invalidateContext();throw new Error(data.error||'请求失败');}
      clear();
      renderWarnings(data.warnings);
      renderSources(data.availableSources||data.sources,generate,data);
      renderRaw(data);renderContext(data);
      if(generate){
        renderSections(data);
        draft.value=data.draft||'';resizeDraft();
        $('aiConfirm').disabled=!sectionEditors.length;
        reviewedConfirmed=!!data.reviewedAt;
        $('aiSaveReviewed').disabled=!reviewedConfirmed;
        if(reviewedConfirmed)$('aiConfirmed').textContent='已加载核对稿';
        $('aiRefresh').disabled=false;
        const parts=[];
        if(data.fromCache)parts.push('已从数据库缓存读取');
        else parts.push(forceRefresh?'已强制重新生成':'已生成');
        if(data.savedAt)parts.push(formatTime(data.savedAt));
        if(generatedAsOf)parts.push('资料截至 '+formatTime(generatedAsOf));
        if(data.reviewedAt)parts.push('核对稿 '+formatTime(data.reviewedAt));
        if(data.cacheMissedSave)parts.push('⚠ 入库失败');
        else if(!data.fromCache&&data.savedToDb!==false)parts.push('已入库');
        status.textContent=parts.join(' · ');
      }else{
        status.textContent='读取完成 · '+formatTime(data.from)+' 至 '+formatTime(data.to);
        $('aiRefresh').disabled=true;
      }
    }catch(e){if(valid(dept,id,serial)&&e.name!=='AbortError')status.textContent=e.message||'读取失败，请重试。';}
    finally{stopProgress();if(serial===generation){$('aiLoad').disabled=false;$('aiGenerate').disabled=false;$('aiChartGenerate').disabled=false;$('aiRefresh').disabled=!sectionEditors.length;controller=null;}}
  }

  async function saveReviewed(){
    if(!ensureContext())return;
    if(!reviewedConfirmed){status.textContent='请先逐节核对并点「标记已核对」，再保存核对稿。';return;}
    const sections=collectSections();
    if(!Object.keys(sections).length){status.textContent='没有可保存的 ISBAR 内容。';return;}
    const ctx=state(),dept=ctx.deptCode,id=select.value;
    $('aiSaveReviewed').disabled=true;
    try{
      const q=new URLSearchParams({dept,patient:id});
      const resp=await fetch('/api/handover/reviewed?'+q,{method:'POST',cache:'no-store',headers:{'Content-Type':'application/json'},body:JSON.stringify({sections,draft:draft.value})});
      const data=await resp.json();
      if(!resp.ok)throw new Error(data.error||'核对稿保存失败');
      $('aiConfirmed').textContent='核对稿已保存';
      status.textContent='核对稿已保存 · '+formatTime(data.reviewedAt||new Date().toISOString());
    }catch(e){status.textContent=e.message||'核对稿保存失败';}
    finally{$('aiSaveReviewed').disabled=!reviewedConfirmed;}
  }

  const chartDate = n => new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false}).format(new Date(n));
  const shortDate = n => chartDate(n).replace(/^\d{4}\//,'');
  const el = (tag,cls,text) => {const e=document.createElement(tag);if(cls)e.className=cls;if(text!=null)e.textContent=text;return e;};
  function renderChart(data){
    const root=$('aiChart');root.replaceChildren();
    const selected=new Set(data.selected||[]),selectedDrugs=new Set(data.selectedDrugs||[]),metrics=data.tracks||[],drugs=data.medications||[];
    const intro=el('div','trend-intro'),period=el('div','trend-period'),badge=el('span','trend-badge',data.aiSelected?'AI':'默认');period.append(el('span',null,chartDate(data.from)+' — '+chartDate(data.to)));intro.append(period,badge);root.append(intro);
    const choices=el('details','trend-options'),summary=el('summary',null,'指标与用药'),options=el('div','trend-options-content');choices.append(summary,options);root.append(choices);
    function optionSection(label,items,set,aiIds){const group=el('div','trend-option-group');group.append(el('h5',null,label));const list=el('div','trend-option-list');items.forEach(item=>{const labelEl=el('label','trend-option'),checkbox=document.createElement('input');checkbox.type='checkbox';checkbox.checked=set.has(item.id);const text=el('span',null,(item.label||item.name)+(item.unit?'（'+item.unit+'）':''));labelEl.append(checkbox,text);list.append(labelEl);checkbox.addEventListener('change',()=>{if(checkbox.checked)set.add(item.id);else set.delete(item.id);draw();});});group.append(list);options.append(group);}
    optionSection('指标',metrics,selected,data.selected||[]);optionSection('用药',drugs,selectedDrugs,data.selectedDrugs||[]);
    const plot=el('div','trend-surface');root.append(plot);
    function pct(t){return Math.max(0,Math.min(100,(t-data.from)/(data.to-data.from)*100));}
    function axis(){const row=el('div','trend-axis'),label=el('div','trend-axis-label','时间'),ticks=el('div','trend-ticks');for(let i=0;i<=4;i++){const tick=el('span','trend-tick tick-'+i,shortDate(data.from+(data.to-data.from)*i/4));tick.style.left=(i*25)+'%';ticks.append(tick);}row.append(label,ticks);return row;}
    function details(title,lines){const box=el('details','trend-details'),summ=el('summary',null,title),list=el('ul');lines.forEach(t=>list.append(el('li',null,t)));box.append(summ,list);return box;}
    function pointPlot(track,pts){
      const cell=el('div','trend-plot-cell'),svg=document.createElementNS('http://www.w3.org/2000/svg','svg');svg.setAttribute('viewBox','0 0 1000 64');svg.setAttribute('preserveAspectRatio','none');svg.setAttribute('aria-hidden','true');const vals=pts.map(p=>p.value),min=Math.min(...vals),max=Math.max(...vals),y=v=>max===min?32:53-(v-min)/(max-min)*42;
      if(track.kind==='体征')for(let i=1;i<pts.length;i++){if(pts[i].time-pts[i-1].time>7200000)continue;const l=document.createElementNS('http://www.w3.org/2000/svg','line');l.setAttribute('x1',pct(pts[i-1].time)*10);l.setAttribute('x2',pct(pts[i].time)*10);l.setAttribute('y1',y(pts[i-1].value));l.setAttribute('y2',y(pts[i].value));l.setAttribute('stroke','currentColor');l.setAttribute('stroke-width','2');l.setAttribute('vector-effect','non-scaling-stroke');svg.append(l);}
      cell.append(svg);pts.forEach(p=>{const point=el('span',track.kind==='检验'?'trend-point lab':'trend-point');point.style.left=pct(p.time)+'%';point.style.top=(y(p.value)/64*100)+'%';point.title=chartDate(p.time)+'：'+p.value+' '+track.unit+(p.rawStatus?'；'+p.rawStatus:'');cell.append(point);});return cell;
    }
    function draw(){
      plot.replaceChildren();const picked=metrics.filter(t=>selected.has(t.id)),pickedDrugs=drugs.filter(d=>selectedDrugs.has(d.id));
      const metricHeader=el('div','trend-group-label');metricHeader.append(el('span',null,'体征、检验与出入量'));plot.append(metricHeader,axis());
      picked.forEach(t=>{const allPts=(t.points||[]).filter(p=>Number.isFinite(p.time)&&Number.isFinite(p.value)&&p.time>=data.from&&p.time<=data.to).sort((a,b)=>a.time-b.time);const pts=allPts.filter(p=>!p.artifact);if(!pts.length&&!allPts.length)return;const wrap=el('section','trend-track'),row=el('div','trend-track-row'),info=el('div','trend-track-label'),last=pts[pts.length-1];const vals=pts.map(p=>p.value),lo=vals.length?Math.min(...vals):null,hi=vals.length?Math.max(...vals):null;const latest=el('span','trend-latest');if(last)latest.append(el('span','latest-value',String(last.value)),el('span','latest-unit',t.unit));else latest.append(el('span','latest-value','无可用值'));info.append(el('strong',null,t.label),latest,el('span','trend-meta',(lo===null?'仅可疑值':lo===hi?lo:lo+'–'+hi)+' · '+t.kind)); const graph=pts.length?pointPlot(t,pts):el('div','trend-plot-cell');graph.setAttribute('role','img');graph.setAttribute('aria-label',t.label);row.append(info,graph);const lines=allPts.slice().reverse().map(p=>chartDate(p.time)+'  '+p.value+' '+t.unit+(p.artifact?' · 可疑值，未绘图':'')+(p.rawStatus?' · '+p.rawStatus:''));row.append(details(allPts.length+' 条',lines));wrap.append(row);plot.append(wrap);});
      const header=el('div','trend-group-label drug-label');header.append(el('span',null,'关键用药'));
      const legend=el('details','drug-legend'),legendTitle=el('summary',null,'图例'),legendBody=el('div','drug-legend-body');legend.append(legendTitle,legendBody);
      [['start','开始'],['stop','结束'],['up','上调'],['down','下调'],['pause','暂停'],['resume','恢复'],['bolus','快推'],['remaining','剩余'],['frequent','频繁']].forEach(([kind,label])=>{const item=el('div','drug-legend-item');item.append(el('span','drug-symbol '+kind),el('span',null,label));legendBody.append(item);});
      header.append(legend);plot.append(header);if(pickedDrugs.length)plot.append(axis());
      const actionKind=a=>({'开始':'start','停止':'stop','暂停':'pause','恢复':'resume','上调':'up','下调':'down','快推':'bolus'})[a]||'unknown';
      pickedDrugs.forEach(d=>{
        const wrap=el('section','trend-track drug-track');wrap.append(el('h4','drug-name',d.name));
        (d.records||[]).forEach((rec,i)=>{
          const row=el('div','trend-track-row drug-record-row'),info=el('div','trend-track-label');info.append(el('span','trend-meta',(i+1)+' / '+d.records.length));
          if(rec.hisStatus)info.append(el('span','trend-raw-status','HIS：'+rec.hisStatus));
          const cell=el('div','trend-plot-cell drug-plot');cell.setAttribute('role','img');cell.setAttribute('aria-label',d.name);
          (rec.segments||[]).forEach(seg=>{const bar=el('span','trend-segment '+(seg.state==='运行'?'run':seg.state==='暂停'?'pause':'unknown'));bar.style.left=pct(seg.from)+'%';bar.style.width=Math.max(0,pct(seg.to)-pct(seg.from))+'%';bar.title=seg.state+'：'+chartDate(seg.from)+' — '+chartDate(seg.to);cell.append(bar);});
          row.append(info,cell);wrap.append(row);
          function paintActions(){
            cell.querySelectorAll('.trend-action').forEach(x=>x.remove());const groups=[];const ordered=(rec.actions||[]).filter(a=>Number.isFinite(a.time)).slice().sort((a,b)=>a.time-b.time),width=cell.clientWidth;
            ordered.forEach(a=>{let g=groups[groups.length-1];if(!g||(pct(a.time)-pct(g[0].time))*width/100>=20)groups.push([a]);else g.push(a);});
            groups.forEach(events=>{const a=events[0],last=events[events.length-1],multiple=events.length>1,kind=multiple?'multi':actionKind(a.action),mark=el('span','trend-action drug-symbol '+kind);mark.style.left=pct(multiple?(a.time+last.time)/2:a.time)+'%';mark.title=multiple?(a.time===last.time?chartDate(a.time)+' · '+events.length:chartDate(a.time)+' — '+chartDate(last.time)+' · '+events.length):chartDate(a.time)+' '+a.action+(a.speed?' · '+a.speed:'');if(multiple)mark.textContent=String(events.length);else if(kind==='unknown')mark.textContent='?';cell.append(mark);});
          }
          if(window.ResizeObserver){const observer=new ResizeObserver(()=>{if(!cell.isConnected){observer.disconnect();return;}paintActions();});observer.observe(cell);}else requestAnimationFrame(paintActions);
          let lines=(rec.actions||[]).map(a=>chartDate(a.time)+' · '+a.action+(a.rawAction?'（'+a.rawAction+'）':'')+(a.speed?' · '+a.speed:'')+(a.quickAddAmount?' · '+a.quickAddAmount:''));if(rec.status)lines.unshift(rec.status);lines=lines.concat(rec.issues||[]);if(!lines.length)lines=['—'];row.append(details((i+1),lines));
        });plot.append(wrap);
      });
    }
    draw();
    if((data.warnings||[]).length){
      const foot=el('div','trend-notes');const more=el('details','trend-notes-details'),sum=el('summary',null,'提醒（'+data.warnings.length+'）');more.append(sum);data.warnings.forEach(w=>more.append(el('p',null,w)));foot.append(more);root.append(foot);
    }
  }
  async function loadChart(){
    const ctx=state(),dept=ctx.deptCode,id=select.value,serial=generation;if(!dept||!id||dept!==currentDept||!valid(dept,id,serial)){$('aiChartStatus').textContent='科室或患者已变化，请关闭后重新打开。';return;}
    if(chartController)chartController.abort();const active=new AbortController();chartController=active;$('aiChartGenerate').disabled=true;$('aiChart').replaceChildren();$('aiChartStatus').textContent='读取中…';
    try{const q=new URLSearchParams({dept,patient:id}),res=await fetch('/api/handover/trends?'+q,{method:'POST',cache:'no-store',signal:active.signal});const data=await res.json();if(!valid(dept,id,serial)||chartController!==active)return;if(!res.ok){if(contextError(data.error))invalidateContext();throw new Error(data.error||'图表读取失败');}if(!data.tracks.length&&!data.medications.length){$('aiChartStatus').textContent='暂无记录';}else $('aiChartStatus').textContent='';renderChart(data);
    }catch(e){if(valid(dept,id,serial)&&e.name!=='AbortError')$('aiChartStatus').textContent=e.message||'图表读取失败';}finally{if(chartController===active){chartController=null;$('aiChartGenerate').disabled=false;}}
  }
  $('aiChartGenerate').addEventListener('click',loadChart);
  $('btnAiHandover').addEventListener('click',()=>{cancel();clear();const ctx=state();currentDept=ctx.deptCode;select.disabled=false;select.replaceChildren();const bedCollator=new Intl.Collator('zh-CN',{numeric:true,sensitivity:'base'});const patients=ctx.patients.map((p,i)=>({p,i})).sort((a,b)=>{const x=String(a.p.bed||'').trim(),y=String(b.p.bed||'').trim();if(!x||!y)return x===y?a.i-b.i:x?-1:1;return bedCollator.compare(x,y)||a.i-b.i;}).map(x=>x.p);patients.forEach(p=>{if(!p.id)return;const opt=document.createElement('option');opt.value=String(p.id);opt.textContent=(p.bed?String(p.bed)+'床 · ':'')+(p.name||'未命名患者')+(isOtherPatient(p)?' · 其他':'');select.append(opt);});if(!ctx.deptCode||!select.options.length)status.textContent='当前科室没有可选患者。';rememberPatient();dlg.showModal();});
  $('aiClose').addEventListener('click',()=>dlg.close());dlg.addEventListener('close',()=>{cancel();clear();select.replaceChildren();currentDept='';$('aiLoad').disabled=false;$('aiGenerate').disabled=false;});
  let lastWidth=0;if(window.ResizeObserver)new ResizeObserver(entries=>{const width=entries[0].contentRect.width;if(width!==lastWidth){lastWidth=width;if(dlg.open)resizeDraft();}}).observe(draft);
  select.addEventListener('change',()=>{cancel();clear();rememberPatient();$('aiLoad').disabled=false;$('aiGenerate').disabled=false;});
  $('aiLoad').addEventListener('click',()=>run(false));
  $('aiGenerate').addEventListener('click',()=>run(true,false));
  $('aiRefresh').addEventListener('click',()=>run(true,true));
  $('aiSaveReviewed').addEventListener('click',saveReviewed);
  draft.addEventListener('input',()=>{draftDirty=true;reviewedConfirmed=false;resizeDraft();$('aiConfirmed').textContent='';$('aiSaveReviewed').disabled=true;$('aiConfirm').disabled=!sectionEditors.length&&!draft.value.trim();});
  $('aiConfirm').addEventListener('click',()=>{if(!ensureContext())return;if(!sectionEditors.some(e=>stripCitations(e.input.dataset.raw||e.input.value).trim())){status.textContent='没有可核对的 ISBAR 内容。';return;}reviewedConfirmed=true;$('aiSaveReviewed').disabled=false;$('aiConfirmed').textContent='已核对（仅本页标记；保存后才入库，未签署）';});
})();
