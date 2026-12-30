(() => {
  'use strict';

  const stateEl = document.getElementById('state');
  const grid = document.getElementById('cardGrid');
  const drawer = document.getElementById('drawer');
  const drawerBody = document.getElementById('drawerBody');
  const asOf = document.getElementById('asOf');
  const toastEl = document.createElement('div');
  toastEl.className = 'toast';
  document.body.appendChild(toastEl);

  let deptCode = '';
  let beds = [];
  let patients = [];
  let filter = 'all';
  let groupFilter = '';
  let activeId = null;
  let drawerOpen = false;
  let handoverMode = false;
  let sequence = 0;
  // 其他占床标记：绑患者不绑床；presetBeds 为常用床预设（打开标记模式时预勾）
  let opoData = { revision: 0, presetBeds: [], marks: [] };
  let opoMode = null; // null | 'mark' | 'preset'
  let opoChecked = new Set();
  let opoPresetChecked = new Set();
  let hostAccount = ''; // 仅作显示，不作可信操作人落库
  let opoLoadFailed = false;
  let bedsLoadFailed = false;
  let opoSaving = false;
  let lastUpdatedText = '';
  let refreshTimer = null;
  let handshakeTimer = null;
  let handshakeTried = 0;
  const openGroups = new Set();

  const HANDSHAKE_INTERVAL_MS = 2000;
  const HANDSHAKE_MAX_RETRY = 5;
  const REFRESH_MS = 30000;

  // 以服务器时间为基准，用单调时钟推进，避免客户端时间或时区影响判断。
  let serverEpoch = null;
  let serverTick = 0;
  function hospitalDate(value) {
    if (value == null || value === '') return null;
    let text = value;
    if (typeof text === 'string') {
      text = text.trim().replace(' ', 'T');
      if (/^\d{4}-\d{2}-\d{2}T/.test(text) && !/(?:Z|[+-]\d{2}:?\d{2})$/i.test(text)) text += '+08:00';
    }
    const date = new Date(text);
    return Number.isNaN(date.getTime()) ? null : date;
  }
  function syncServerClock(value) {
    const date = hospitalDate(value);
    serverEpoch = date ? date.getTime() : null;
    serverTick = performance.now();
  }
  function serverNow() {
    return serverEpoch == null ? null : serverEpoch + Math.max(0, performance.now() - serverTick);
  }

  function esc(value) {
    if (value === null || value === undefined) return '';
    return String(value)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function toast(msg) {
    toastEl.textContent = msg;
    toastEl.classList.add('show');
    clearTimeout(toastEl._t);
    toastEl._t = setTimeout(() => toastEl.classList.remove('show'), 1600);
  }

  function extractDeptCode(raw) {
    let data = raw;
    if (typeof data === 'string') {
      const text = data.trim();
      if (!text) return '';
      try { data = JSON.parse(text); } catch (_) { return text; }
    }
    if (!data || typeof data !== 'object') return '';
    if (data.type === 'SmartCare') {
      const patient = data.patient || {};
      return String(patient.deptCode || patient.deptCode2 || '').trim();
    }
    if (data.type === 'HOSPITAL_CONTEXT' || data.type === 'HOSPITAL_CONTEXT_CHANGED') {
      const payload = data.payload || {};
      return String(payload.deptCode || payload.departmentCode || '').trim();
    }
    const value = data.deptCode ?? data.departmentCode ?? data.dept_code
      ?? data.data?.deptCode ?? data.data?.departmentCode ?? data.params?.deptCode
      ?? data.patient?.deptCode ?? data.patient?.deptCode2
      ?? data.payload?.deptCode ?? data.payload?.departmentCode;
    return value == null ? '' : String(value).trim();
  }

  /** 外发目标 Origin：document.referrer 的 Origin；没有则返回空（不发敏感标识）。 */
  function referrerOrigin() {
    try {
      if (document.referrer) {
        const origin = new URL(document.referrer).origin;
        if (origin && origin !== 'null') return origin;
      }
    } catch (_) { /* invalid referrer */ }
    return '';
  }

  function sendReady() {
    if (window.parent === window) return;
    const target = referrerOrigin() || '*'; // 握手不含患者标识
    window.parent.postMessage({ type: 'SmartCareReady' }, target);
    window.parent.postMessage({ type: 'patient-card-ready' }, target);
  }

  function stopHandshake() {
    if (handshakeTimer) {
      clearInterval(handshakeTimer);
      handshakeTimer = null;
    }
  }

  function startHandshake() {
    if (deptCode || handshakeTimer || window.parent === window) return;
    handshakeTried = 0;
    const tryOnce = () => {
      if (deptCode) { stopHandshake(); return; }
      handshakeTried += 1;
      sendReady();
      if (handshakeTried >= HANDSHAKE_MAX_RETRY) stopHandshake();
    };
    tryOnce();
    handshakeTimer = setInterval(tryOnce, HANDSHAKE_INTERVAL_MS);
  }

  function showState(title, copy, isError) {
    stateEl.hidden = false;
    grid.hidden = true;
    stateEl.classList.toggle('error', !!isError);
    stateEl.innerHTML = `<h1>${esc(title)}</h1><p>${esc(copy)}</p>`;
  }

  function hideState() {
    stateEl.hidden = true;
    grid.hidden = false;
  }

  function genderText(gender) {
    if (gender === 'Male' || gender === '男' || gender === '1' || gender === 'M') return '男';
    if (gender === 'Female' || gender === '女' || gender === '2' || gender === 'F') return '女';
    return '—';
  }

  function avatarSrc(age, gender) {
    const g = genderText(gender) === '男' ? 'man' : 'woman';
    if (age == null) return `assets/adult-${g}.png`;
    if (age === 0) return `assets/baby-${g}.png`;
    if (age <= 6) return `assets/toddler-${g}.png`;
    if (age <= 14) return `assets/child-${g}.png`;
    if (age <= 16) return `assets/teen-${g}.png`;
    if (age <= 24) return `assets/young-${g}.png`;
    if (age < 60) return `assets/adult-${g}.png`;
    return `assets/elderly-${g}.png`;
  }

  function ageOf(birthday) {
    if (!birthday) return null;
    const birth = hospitalDate(birthday);
    if (!birth) return null;
    const nowMs = serverNow() == null ? Date.now() : serverNow();
    if (birth.getTime() > nowMs) return null;
    const now = new Date(nowMs);
    let age = now.getFullYear() - birth.getFullYear();
    const m = now.getMonth() - birth.getMonth();
    if (m < 0 || (m === 0 && now.getDate() < birth.getDate())) age--;
    return age < 0 ? null : age;
  }

  /** 入科天数：自然日含当天，当天入科 = 1 天 */
  function icuDays(p) {
    const t = p.icuAdmissionTime || p.admissionTime;
    if (!t) return null;
    const d = hospitalDate(t);
    if (!d) return null;
    const nowMs = serverNow() == null ? Date.now() : serverNow();
    if (d.getTime() > nowMs) return null;
    const startOfDay = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate());
    const diff = Math.floor((startOfDay(new Date(nowMs)) - startOfDay(d)) / 86400000);
    return Math.max(1, diff + 1);
  }

  function fmtShort(value) {
    if (!value) return '—';
    const parsed = hospitalDate(value);
    if (!parsed) return '—';
    const d = new Date(parsed.getTime() + 8 * 3600 * 1000);
    const pad = (n) => String(n).padStart(2, '0');
    return `${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())} ${pad(d.getUTCHours())}:${pad(d.getUTCMinutes())}`;
  }

  function bedSort(value) {
    const parsed = parseInt(String(value || '').replace(/[^0-9]/g, ''), 10);
    return Number.isNaN(parsed) ? Number.MAX_SAFE_INTEGER : parsed;
  }

  /** 床号归一键：保留完整床号只去前导零，1A 与 1B、A01 与 B01 不碰撞；01 与 1 同床 */
  function bedKey(value) {
    const text = String(value == null ? '' : value).trim().toUpperCase().replace(/[\s\-_]/g, '');
    if (!text) return '';
    const numeric = text.match(/^0*(\d+)(.*)$/);
    if (numeric) return numeric[1] + numeric[2];
    const alpha = text.match(/^([A-Z]+)0*(\d+)$/);
    if (alpha) return alpha[1] + alpha[2];
    return text;
  }

  /** 只认后端等级，不用结论原文正则覆盖（否定词等已在后端判定） */
  function isHigh(risk) {
    return !!risk && risk.level === 'high';
  }

  function riskStale(risk) {
    if (!risk || !risk.assessTime) return false;
    const t = hospitalDate(risk.assessTime);
    const now = serverNow() == null ? Date.now() : serverNow();
    return !!t && now - t.getTime() > 48 * 3600 * 1000;
  }

  function fmtMl(v) {
    if (v === null || v === undefined || v === '') return '—<small>ml</small>';
    return `${esc(String(v))}<small>ml</small>`;
  }

  function fmtBal(v) {
    if (v === null || v === undefined || v === '') return '—<small>ml</small>';
    const n = Number(v);
    const sign = n > 0 ? '+' : '';
    return `${sign}${esc(String(v))}<small>ml</small>`;
  }

  function balClass(v) {
    if (v === null || v === undefined || v === '') return '';
    if (Number(v) > 0) return 'bal-pos';
    if (Number(v) < 0) return 'bal-neg';
    return '';
  }

  function bloodLabel(p) {
    // 血型不在卡片展示（现场要求取消）
    void p;
    return '';
  }

  // 后端已从最新饮食医嘱提取标识并去掉「饮食」。
  function dietLabel(diet) {
    return String(diet || '').trim();
  }

  function isolationTag(raw) {
    const s = String(raw == null ? '' : raw).trim();
    if (!s) return null;
    const labels = s.split(',').map((label) => label.trim()).filter(Boolean);
    const c = /空气/.test(s) ? 'iso-air' : /飞沫/.test(s) ? 'iso-droplet'
      : /保护/.test(s) ? 'iso-protect' : /接触/.test(s) ? 'iso-contact' : 'iso-other';
    if (/隔离/.test(s)) return { t: labels.join('、'), c, title: '隔离医嘱：' + s };
    return null;
  }

  function buildTags(p) {
    const alert = [];
    const soft = [];
    // 危急值标识原文：实心红底置首位，空值不显示
    const vtemc = String(p.vteCritical == null ? '' : p.vteCritical);
    if (vtemc.trim()) {
      // 同时包含高/中时优先高；无法识别时用中性色，不推断等级。
      const high = /VTE\s*[:：-]?\s*高/i.test(vtemc);
      const medium = /VTE\s*[:：-]?\s*中/i.test(vtemc);
      const level = high ? 'vtemc-high' : medium ? 'vtemc-medium' : '';
      alert.push({ t: vtemc, c: `alert-vtemc ${level}`, title: vtemc });
    }
    if (p.ventilator) alert.push({ t: '呼吸机', c: 'alert-vent' });
    if (p.crrt) alert.push({ t: 'CRRT', c: 'alert-crit' });
    if (p.difficultAirway) alert.push({ t: '困难气道', c: 'alert-crit' });
    const iso = isolationTag(p.isolation);
    if (iso) soft.push(iso);
    const staleTag = (risk) => (riskStale(risk) ? '（已过期）' : '');
    if (isHigh(p.pressureDamageRisk)) alert.push({ t: '压疮' + (p.pressureDamageRisk.result || '高危') + staleTag(p.pressureDamageRisk), c: 'alert-high' });
    if (isHigh(p.fallRisk)) alert.push({ t: '跌倒高危' + staleTag(p.fallRisk), c: 'alert-fall' });
    if (isHigh(p.pipeRisk)) soft.push({ t: '导管高危' + staleTag(p.pipeRisk), c: 'soft' });
    if (isHigh(p.nutritionRisk)) soft.push({ t: '营养' + staleTag(p.nutritionRisk), c: 'soft' });
    if (!p.hisPid) soft.push({ t: 'VTE未评估', c: 'soft', title: '无住院标识，VTE 无法核对' });
    else if (isHigh(p.vteRisk)) soft.push({ t: 'VTE' + staleTag(p.vteRisk), c: 'soft' });
    const diet = dietLabel(p.diet);
    if (diet) soft.push({ t: diet, c: 'soft', title: `饮食：${diet}` });
    if (p.hospitalAdmission) soft.push({ t: '入', c: 'mute', title: '入院 / 外院' });
    if (p.surgeryAdmission) soft.push({ t: '术', c: 'mute' });
    if (p.transferIn) soft.push({ t: '转', c: 'mute' });
    return { alert, soft };
  }

  function groupKey(p) {
    const name = (p.medicalGroup || '').trim() || '未分组';
    // 源医疗组叫「其他」时与占床标记组区分
    return name === '其他' ? '其他（医疗组）' : name;
  }

  function isOpo(p) {
    return (opoData.marks || []).some((m) => {
      if (String(m.patientId) !== String(p.id)) return false;
      if (m.hisPid && String(m.hisPid) !== String(p.hisPid || '')) return false;
      if (m.admissionTime && p.icuAdmissionTime) {
        const markTime = hospitalDate(m.admissionTime);
        const admitTime = hospitalDate(p.icuAdmissionTime);
        if (markTime && admitTime && Math.abs(markTime.getTime() - admitTime.getTime()) > 1000) return false;
      }
      return true;
    });
  }
  function opoPatients() { return patients.filter(isOpo); }
  function patientBedKey(p) { return bedKey(p.bedNumber || p.hisBed || ''); }
  function presetBedKeys() { return new Set((opoData.presetBeds || []).map(bedKey)); }

  function filteredPatients() {
    let list = patients.slice();
    if (groupFilter === '其他') {
      list = list.filter(isOpo);
    } else if (groupFilter) {
      list = list.filter((p) => !isOpo(p) && groupKey(p) === groupFilter);
    }
    if (filter === 'opo') list = list.filter(isOpo);
    // 临床筛选与 KPI 同口径：排除「其他」标记患者
    if (filter === 'new') list = list.filter((p) => !!p.newAdmission && !isOpo(p));
    if (filter === 'long') list = list.filter((p) => icuDays(p) != null && icuDays(p) >= 14);
    if (filter === 'vent') list = list.filter((p) => p.ventilator && !isOpo(p));
    if (filter === 'fall') list = list.filter((p) => isHigh(p.fallRisk) && !isOpo(p));
    if (filter === 'pressure') list = list.filter((p) => isHigh(p.pressureDamageRisk) && !isOpo(p));
    return list;
  }

  function cardHtml(p) {
    const { alert, soft } = buildTags(p);
    const alertHtml = alert.map((t) => `<span class="tag ${t.c}" title="${esc(t.title || t.t)}">${esc(t.t)}</span>`).join('');
    const softHtml = soft.map((t) => `<span class="tag ${t.c}" title="${esc(t.title || t.t)}">${esc(t.t)}</span>`).join('');
    const age = ageOf(p.birthday);
    const gender = genderText(p.gender);
    const gCls = gender === '男' ? 'male' : gender === '女' ? 'female' : '';
    const days = icuDays(p);
    const longStay = days != null && days >= 14;
    const diag = (p.clinicalDiagnosis || p.admissionDiagnosis || '').trim();
    const mrn = p.mrn || '';
    const admit = fmtShort(p.icuAdmissionTime || p.admissionTime);
    const doctor = (p.bedDoctor || '').trim() || '未分配';
    const grp = groupKey(p);
    const bed = p.bedNumber || p.hisBed || '—';
    const validMeasure = (raw, min, max) => {
      if (raw == null || String(raw).trim() === '') return null;
      const n = Number(String(raw).trim().replace(/\s*(cm|厘米|kg|公斤)$/i, ''));
      return Number.isFinite(n) && n >= min && n <= max ? n : null;
    };
    const height = validMeasure(p.height, 30, 250);
    const weight = validMeasure(p.weight, 1, 500);
    const bodyStats = [
      height == null ? '' : `身高 <b>${height}</b> cm`,
      weight == null ? '' : `体重 <b>${weight}</b> kg`,
      height == null || weight == null ? '' : `BMI <b>${(weight / ((height / 100) ** 2)).toFixed(1)}</b>`
    ].filter(Boolean).join('<span class="body-stat-sep">·</span>');
    // 卡头配色标识：北京时间 昨日08:00 ~ 今日08:00 入科（与 KPI「新收」实时口径无关）
    const admittedAt = hospitalDate(p.icuAdmissionTime || p.admissionTime)?.getTime();
    const now = serverNow();
    const admissionAge = now == null ? null : now - admittedAt;
    const isNew = !!p.newAdmission24h && Number.isFinite(admittedAt)
      && (now == null || (admissionAge >= 0 && admissionAge <= 24 * 3600 * 1000));
    const opo = isOpo(p);
    const markChecked = opoMode === 'mark' && opoChecked.has(String(p.id));
    const presetOn = opoMode === 'preset' && opoPresetChecked.has(patientBedKey(p));
    const checkHtml = opoMode
      ? `<span class="opo-check${(markChecked || presetOn) ? ' on' : ''}" aria-hidden="true"></span>` : '';
    return `<article class="card${p.newAdmission ? ' is-new-day' : ''}${isNew ? ' is-new24' : ''}${opo ? ' is-opo' : ''}${(markChecked || presetOn) ? ' opo-selected' : ''} ${activeId === p.id ? 'active' : ''}" data-id="${esc(p.id)}" data-bed="${esc(bed)}">
      <header class="card-head">
        ${checkHtml}<div class="bed">${esc(bed)}床</div>
        <div class="name">${esc(p.name || '—')}</div>
        <div class="head-right">
          ${opo ? '<span class="pill-opo">其他</span>' : ''}
          ${isNew
            ? `<span class="pill-new" title="昨日08:00~今日08:00 入科且未超过24小时 · ${esc(admit)}">24h新收 ${esc(admit.length > 6 ? admit.slice(6) : admit)}</span>`
            : days == null
              ? '<span class="pill-days" title="入科时间未记录">入科—天</span>'
              : `<span class="pill-days" title="入科 ${days} 天">入科${days}天</span>`}
          ${longStay ? `<span class="pill-days long" title="ICU 住院已达 ${days} 天，晨会重点评估">长程</span>` : ''}
        </div>
      </header>
      <div class="card-body">
        <div class="profile">
          <img class="avatar" src="${esc(avatarSrc(age, p.gender))}" alt="" width="52" height="52" />
          <div class="gender ${gCls}">${gender}</div>
          <div class="age">${age == null ? '—岁' : age + '岁'}</div>
        </div>
        <div class="details">
          <div class="meta-line"><span>住院号 <b>${esc(mrn)}</b></span><span title="${esc(admit)}">入科 <b>${esc(admit)}</b></span></div>
          ${bodyStats ? `<div class="body-stats">${bodyStats}</div>` : ''}
          <div class="patient-diag" title="${esc(diag)}">${esc(diag || '暂无诊断')}</div>
          <div class="who-line"><b>${esc(doctor)}</b> · ${esc(opo ? '其他' : grp)}</div>
        </div>
      </div>
      <footer class="card-foot">${alertHtml}${softHtml}</footer>
    </article>`;
  }

  function emptyHtml(n) {
    const presetOn = opoMode === 'preset' && opoPresetChecked.has(bedKey(n));
    return `<div class="empty-card${presetOn ? ' opo-selected' : ''}" data-bed="${esc(n)}">
      ${opoMode === 'preset' ? `<span class="opo-check empty-check${presetOn ? ' on' : ''}" aria-hidden="true"></span>` : ''}
      <svg class="ghost-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true">
        <rect x="3" y="8" width="18" height="10" rx="2"/>
        <path d="M3 12h18M7 8V6a2 2 0 0 1 2-2h6a2 2 0 0 1 2 2v2"/>
      </svg>
      <div class="ghost-bed">${esc(n)}床</div>
      <div class="ghost-text">备用空床</div>
    </div>`;
  }

  /** 医疗组按 一组→二组→三组… 排序，未分组垫底（localeCompare 会按拼音把二/三排在前） */
  function compareGroup(a, b) {
    const rank = (k) => (k === '其他' ? 2 : k === '未分组' ? 1 : 0);
    if (rank(a) !== rank(b)) return rank(a) - rank(b);
    const num = (s) => {
      const m = String(s).match(/([一二三四五六七八九十]+)/);
      if (!m) return 99;
      const map = { 一: 1, 二: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9, 十: 10 };
      return map[m[1]] || 99;
    };
    const d = num(a) - num(b);
    if (d !== 0) return d;
    return String(a).localeCompare(String(b), 'zh');
  }

  function renderGroupFilter() {
    const box = document.getElementById('groupFilter');
    if (!box) return;
    const counts = new Map();
    patients.forEach((p) => {
      const k = isOpo(p) ? '其他' : groupKey(p);
      counts.set(k, (counts.get(k) || 0) + 1);
    });
    const keys = [...counts.keys()].sort(compareGroup);
    if (groupFilter && !counts.has(groupFilter)) groupFilter = '';
    box.innerHTML = [
      `<button class="chip-btn ${groupFilter ? '' : 'active'}" type="button" data-g="">全部</button>`,
      ...keys.map((k) =>
        `<button class="chip-btn ${groupFilter === k ? 'active' : ''}" type="button" data-g="${esc(k)}" title="${esc(k)} ${counts.get(k)}人">${esc(k)}<em>${counts.get(k)}</em></button>`
      ),
    ].join('');
    box.querySelectorAll('.chip-btn').forEach((btn) => {
      btn.addEventListener('click', () => {
        groupFilter = btn.dataset.g || '';
        renderGroupFilter();
        renderGrid();
        renderDrawer();
      });
    });
  }

  function renderGrid() {
    if (opoMode) {
      const rows = [
        ...patients.map((p) => ({ key: p.bedNumber || p.hisBed || '', html: cardHtml(p) })),
        ...emptyBedNames().map((n) => ({ key: n, html: emptyHtml(n) })),
      ].sort((a, b) => bedSort(a.key) - bedSort(b.key));
      grid.innerHTML = rows.length ? rows.map((r) => r.html).join('')
        : '<div style="padding:40px;text-align:center;color:#7D7A75">当前科室无床位数据</div>';
      bindCards();
      return;
    }
    // 仅无医疗组/条件筛选的「全部」才铺空床
    if (filter === 'empty' && !groupFilter) {
      const emptyAll = emptyBedNames();
      grid.innerHTML = emptyAll.length
        ? emptyAll.map((n) => emptyHtml(n)).join('')
        : `<div style="padding:40px;text-align:center;color:#7D7A75">${bedsLoadFailed || !beds.length ? '床位数据不可用，空床暂无法核对' : '当前无空床'}</div>`;
      return;
    }

    const list = filteredPatients();
    const showEmpty = filter === 'all' && !groupFilter;
    if (!list.length && !showEmpty) {
      grid.innerHTML = '<div style="padding:40px;text-align:center;color:#7D7A75">当前筛选条件下无患者</div>';
      return;
    }

    const occupied = new Set(list.map((p) => bedKey(p.hisBed)).filter(Boolean));
    const emptyNames = showEmpty ? emptyBedNames() : [];
    const rows = [
      ...list.map((p) => ({ key: p.bedNumber || p.hisBed || '', html: cardHtml(p) })),
      ...emptyNames.map((n) => ({ key: n, html: emptyHtml(n) })),
    ].sort((a, b) => bedSort(a.key) - bedSort(b.key));
    if (!rows.length) {
      grid.innerHTML = '<div style="padding:40px;text-align:center;color:#7D7A75">当前科室无在科患者</div>';
      return;
    }
    grid.innerHTML = rows.map((r) => r.html).join('');
    bindCards();
  }

  function dedupedBeds() {
    const seen = new Set();
    return beds.filter((b) => {
      const key = bedKey(b.hisName) || bedKey(b.showName);
      if (!key || seen.has(key)) return false;
      seen.add(key);
      return true;
    });
  }

  function emptyBedNames(occupiedSet) {
    if (bedsLoadFailed || !beds.length) return [];
    const occupied = occupiedSet || new Set(patients
      .flatMap((p) => [bedKey(p.hisBed), bedKey(p.bedNumber)]).filter(Boolean));
    return dedupedBeds()
      .filter((b) => !occupied.has(bedKey(b.hisName)) && !occupied.has(bedKey(b.showName)))
      .map((b) => b.showName || b.hisName)
      .filter(Boolean);
  }

  /** 宿主「医生-诊断分析-病情概览」路由（相对 hash，不写死主机地址） */
  const PATIENT_REVIEW_HASH = '#/main/doctor/diagnosis-analysis/patient-review';
  const ONLINE_PATIENT_HASH = '#/main/patient/patient-list/online-patient';

  /**
   * 动态解析宿主站点 Origin（iframe 内无法假定固定 IP/端口）。
   * 优先：顶层窗口（若同源可读）→ document.referrer → 当前页 origin。
   */
  function resolveHostOrigin() {
    try {
      if (window.top && window.top !== window) {
        const origin = window.top.location && window.top.location.origin;
        if (origin && origin !== 'null') return origin;
      }
    } catch (_) { /* cross-origin */ }
    try {
      if (document.referrer) {
        const origin = new URL(document.referrer).origin;
        if (origin && origin !== 'null') return origin;
      }
    } catch (_) { /* invalid referrer */ }
    try {
      const origin = window.location.origin;
      if (origin && origin !== 'null' && origin !== 'http://localhost:18088') return origin;
    } catch (_) { /* ignore */ }
    return '';
  }

  function hostUrl(hash) {
    const origin = resolveHostOrigin();
    return origin ? origin + '/' + hash : hash;
  }

  function navigateTop(hashOrUrl) {
    const url = hashOrUrl.charAt(0) === '#'
      ? hostUrl(hashOrUrl)
      : hashOrUrl;
    try {
      if (window.top && window.top !== window) {
        window.top.location.href = url;
      } else {
        window.location.href = url;
      }
    } catch (_) {
      try {
        if (window.top) window.top.location.hash = hashOrUrl.charAt(0) === '#' ? hashOrUrl : PATIENT_REVIEW_HASH;
        else window.location.hash = hashOrUrl.charAt(0) === '#' ? hashOrUrl : PATIENT_REVIEW_HASH;
      } catch (__) { /* ignore */ }
    }
  }

  function patientKeys(patient) {
    return {
      id: String(patient.id || ''),
      mrn: String(patient.mrn || ''),
      name: String(patient.name || ''),
      bed: String(patient.bedNumber || patient.hisBed || patient.showBed || ''),
    };
  }

  function rowMatchesPatient(row, keys) {
    const t = row.textContent || '';
    if (keys.mrn && t.indexOf(keys.mrn) >= 0) return true;
    if (keys.name && t.indexOf(keys.name) >= 0) return true;
    if (keys.id && t.indexOf(keys.id) >= 0) return true;
    // 床号需整格匹配，避免 01 误匹配 010/101
    if (keys.bed) {
      const bedNum = keys.bed.replace(/^0+/, '') || '0';
      const re = new RegExp('(^|\\D)' + bedNum + '(\\D|$)');
      if (re.test(t)) return true;
    }
    return false;
  }

  function trySelectInTop(patient) {
    try {
      if (!window.top || window.top === window) return false;
      const doc = window.top.document;
      if (!doc) return false;
      const keys = patientKeys(patient);
      const rows = Array.prototype.slice.call(doc.querySelectorAll('tbody tr'));
      if (!rows.length) return false;
      const row = rows.find((r) => rowMatchesPatient(r, keys));
      if (!row) return false;
      row.dispatchEvent(new MouseEvent('dblclick', { bubbles: true, cancelable: true, view: window.top }));
      row.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window.top }));
      return true;
    } catch (_) {
      return false;
    }
  }

  function waitForTopPatientSelected(patient, timeoutMs) {
    return new Promise((resolve) => {
      const started = Date.now();
      const tick = () => {
        let ok = false;
        try {
          if (window.top && window.top !== window) {
            const hash = String((window.top.location && window.top.location.hash) || '');
            // 双击选人后宿主通常切到 execute-drug 等患者页
            if (hash.indexOf('execute-drug') >= 0 || hash.indexOf('patient-review') >= 0) ok = true;
          }
        } catch (_) { /* cross-origin mid-way */ }
        if (ok || Date.now() - started >= timeoutMs) {
          resolve(ok);
          return;
        }
        setTimeout(tick, 150);
      };
      tick();
    });
  }

  /** 同源：通过宿主「医生→病情概览」菜单打开新页签 */
  function openReviewTabViaMenuInTop() {
    try {
      if (!window.top || window.top === window) return false;
      const doc = window.top.document;
      if (!doc) return false;
      const mouseClick = (el) => {
        const r = el.getBoundingClientRect();
        const opts = {
          bubbles: true, cancelable: true, view: window.top,
          clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0,
        };
        ['pointerover', 'mouseover', 'mouseenter', 'mousemove', 'mousedown', 'mouseup', 'click']
          .forEach((t) => el.dispatchEvent(new MouseEvent(t, opts)));
      };
      const findTopMenuAnchor = (name) => {
        const anchors = doc.querySelectorAll('a');
        for (let i = 0; i < anchors.length; i++) {
          const a = anchors[i];
          if ((a.textContent || '').trim() !== name) continue;
          const r = a.getBoundingClientRect();
          if (r.width > 0 && r.height > 0 && r.top < 50 && r.top >= 0) return a;
        }
        return null;
      };
      const findVisibleLink = (text) => {
        const links = doc.querySelectorAll('a.ellipsis, a');
        for (let i = 0; i < links.length; i++) {
          if ((links[i].textContent || '').trim() === text) {
            const r = links[i].getBoundingClientRect();
            if (r.width > 0 && r.height > 0) return links[i];
          }
        }
        return null;
      };
      const doctor = findTopMenuAnchor('医生');
      if (doctor) mouseClick(doctor);
      setTimeout(() => {
        const link = findVisibleLink('病情概览');
        if (link) { mouseClick(link); return; }
        const doctor2 = findTopMenuAnchor('医生');
        if (doctor2) mouseClick(doctor2);
        setTimeout(() => {
          const link2 = findVisibleLink('病情概览');
          if (link2) mouseClick(link2);
        }, 800);
      }, 800);
      return true;
    } catch (_) {
      return false;
    }
  }

  /**
   * 点击患者卡：
   * 1) select-patient：宿主选中患者（打开默认患者页签）
   * 2) SmartCareNavigate + moduleId：打开「病情概览」新页签
   */
  async function openPatientReview(patient) {
    if (!patient) return;
    const keys = patientKeys(patient);
    const inIframe = window.top && window.top !== window;

    if (inIframe) {
      // 有宿主 Origin（referrer）才定向发送患者标识；没有时只发床号不发标识
      const target = referrerOrigin();
      const payload = target
        ? { type: 'select-patient', patientId: keys.id, bed: keys.bed, moduleId: 'doctor-diagnosis-patient-review' }
        : { type: 'select-patient', bed: keys.bed, moduleId: 'doctor-diagnosis-patient-review' };
      const nav = target
        ? { type: 'SmartCareNavigate', action: 'openPatientReview', patientId: keys.id, bed: keys.bed, moduleId: 'doctor-diagnosis-patient-review' }
        : { type: 'SmartCareNavigate', action: 'openPatientReview', bed: keys.bed, moduleId: 'doctor-diagnosis-patient-review' };
      try {
        window.top.postMessage(payload, target || '*');
        window.parent.postMessage(payload, target || '*');
        window.top.postMessage(nav, target || '*');
        window.parent.postMessage(nav, target || '*');
      } catch (_) { /* ignore */ }
      await new Promise((r) => setTimeout(r, 1800));
      try {
        window.top.location.hash = PATIENT_REVIEW_HASH;
      } catch (_) {
        try { window.top.location.href = hostUrl(PATIENT_REVIEW_HASH); } catch (__) { /* ignore */ }
      }
      await new Promise((r) => setTimeout(r, 600));
      return;
    }

    if (trySelectInTop(patient)) {
      await waitForTopPatientSelected(patient, 2500);
      if (openReviewTabViaMenuInTop()) {
        await new Promise((r) => setTimeout(r, 1200));
        return;
      }
    }

    navigateTop(PATIENT_REVIEW_HASH);
  }

  function bindCards() {
    grid.querySelectorAll('.card').forEach((el) => {
      el.addEventListener('click', () => {
        const id = el.dataset.id;
        const p = patients.find((x) => x.id === id);
        if (opoMode === 'mark') {
          if (opoChecked.has(String(id))) opoChecked.delete(String(id));
          else opoChecked.add(String(id));
          el.classList.toggle('opo-selected', opoChecked.has(String(id)));
          const check = el.querySelector('.opo-check');
          if (check) check.classList.toggle('on', opoChecked.has(String(id)));
          renderOpoBar();
          return;
        }
        if (opoMode === 'preset') {
          if (p) togglePresetBed(patientBedKey(p), el);
          return;
        }
        pick(id);
        openPatientReview(p);
      });
    });
    if (opoMode === 'preset') {
      grid.querySelectorAll('.empty-card').forEach((el) => {
        el.addEventListener('click', () => togglePresetBed(bedKey(el.dataset.bed), el));
      });
    }
  }

  function togglePresetBed(key, el) {
    if (!key) return;
    if (opoPresetChecked.has(key)) opoPresetChecked.delete(key);
    else opoPresetChecked.add(key);
    el.classList.toggle('opo-selected', opoPresetChecked.has(key));
    const check = el.querySelector('.opo-check');
    if (check) check.classList.toggle('on', opoPresetChecked.has(key));
    renderOpoBar();
  }

  function renderKpi() {
    const opoCount = opoPatients().length;
    const inDept = patients.length - opoCount;
    const openBeds = dedupedBeds().length;
    const bedsUnavailable = bedsLoadFailed || openBeds === 0;
    const emptyCount = emptyBedNames().length;
    // 临床 KPI 与大屏同口径：呼吸机/跌倒/压疮/今日新收均排除「其他」标记患者
    const clinical = patients.filter((p) => !isOpo(p));
    const vent = clinical.filter((p) => p.ventilator).length;
    const fall = clinical.filter((p) => isHigh(p.fallRisk)).length;
    const press = clinical.filter((p) => isHigh(p.pressureDamageRisk)).length;
    const neu = clinical.filter((p) => !!p.newAdmission).length;
    document.getElementById('kpiInDept').innerHTML = `${inDept}<em>人</em>`;
    document.getElementById('kpiInDept').parentElement.title = opoLoadFailed
      ? '其他标记读取失败，在科与临床指标可能包含其他占床患者'
      : bedsUnavailable
        ? '当前在科人数（不含其他）；床位数据不可用'
        : `共 ${openBeds} 床：在科 ${inDept} 人 · 其他 ${opoCount} 人 · 空床 ${emptyCount} 张`;
    document.getElementById('kpiOpo').innerHTML = opoLoadFailed ? '—' : `${opoCount}<em>人</em>`;
    document.getElementById('kpiOpo').parentElement.title = opoLoadFailed
      ? '其他标记读取失败，暂不可用' : '其他占床（手动标记）';
    const countBadge = document.getElementById('opoCount');
    countBadge.hidden = opoLoadFailed || opoCount === 0;
    countBadge.textContent = opoCount ? String(opoCount) : '';
    document.getElementById('kpiEmpty').innerHTML = bedsUnavailable ? '—' : `${emptyCount}<em>张</em>`;
    document.getElementById('kpiEmpty').parentElement.title = bedsUnavailable
      ? '床位数据不可用，空床暂无法核对' : `空床 ${emptyCount} 张`;
    document.getElementById('kpiVent').innerHTML = `${vent}<em>人</em>`;
    document.getElementById('kpiVent').parentElement.title = '呼吸机在用（不含其他标记患者）';
    document.getElementById('kpiFall').innerHTML = `${fall}<em>人</em>`;
    document.getElementById('kpiFall').parentElement.title = '跌倒高风险（不含其他标记患者）';
    document.getElementById('kpiPressure').innerHTML = `${press}<em>人</em>`;
    document.getElementById('kpiPressure').parentElement.title = '压疮高风险（不含其他标记患者）';
    const kpiNewEl = document.getElementById('kpiNew');
    kpiNewEl.innerHTML = `${neu}<em>人</em>`;
    const newLabel = kpiNewEl.parentElement.querySelector('.lab');
    if (newLabel) newLabel.textContent = '今日新收';
    kpiNewEl.parentElement.title = '今日 00:00 后入科（不含其他标记患者）；与大屏本班新收口径不同';
    asOf.textContent = `数据更新 ${lastUpdatedText || fmtShort(serverNow())}`
      + (opoLoadFailed ? ' · 其他标记读取失败' : '')
      + (bedsLoadFailed ? ' · 床位读取失败' : '')
      + (hostAccount ? ` · ${hostAccount}` : '');
  }

  function pick(id, opts) {
    activeId = id;
    // 从抽屉跳转时，若当前筛选看不到该患者则回到全部
    if (!opts || opts.ensureVisible) {
      const p = patients.find((x) => x.id === id);
      if (p && !filteredPatients().some((x) => x.id === id)) {
        filter = 'all';
        groupFilter = '';
        document.querySelectorAll('.chip-btn[data-f]').forEach((b) => b.classList.toggle('active', b.dataset.f === 'all'));
        renderGroupFilter();
        renderGrid();
      }
    }
    grid.querySelectorAll('.card').forEach((el) => el.classList.toggle('active', el.dataset.id === id));
    openDrawer();
    renderDrawer();
  }

  function openDrawer() {
    drawerOpen = true;
    drawer.classList.add('open');
    document.getElementById('btnStats').classList.add('on');
  }

  function closeDrawer() {
    drawerOpen = false;
    drawer.classList.remove('open');
    document.getElementById('btnStats').classList.remove('on');
  }

  function renderDrawer() {
    const p = patients.find((x) => x.id === activeId);
    const pickHtml = p ? `
      <div class="pick-card">
        <div class="t">${esc(p.bedNumber || p.hisBed || '—')}床 ${esc(p.name || '')}</div>
        <div class="s">${ageOf(p.birthday) == null ? '—岁' : ageOf(p.birthday) + '岁'} · 入科${icuDays(p) == null ? '—' : icuDays(p)}天 · ${esc(p.bedDoctor || '')}</div>
        <div class="d">${esc(p.clinicalDiagnosis || p.admissionDiagnosis || '暂无诊断')}</div>
        <div class="mini-io">
          <div class="cell"><div class="l">总入量</div><div class="v">${fmtMl(p.ioInMl)}</div></div>
          <div class="cell"><div class="l">总出量</div><div class="v">${fmtMl(p.ioOutMl)}</div></div>
          <div class="cell"><div class="l">尿量</div><div class="v">${fmtMl(p.urineMl)}</div></div>
          <div class="cell ${balClass(p.ioBalanceMl)}"><div class="l">净平衡</div><div class="v">${fmtBal(p.ioBalanceMl)}</div></div>
        </div>
        <div style="margin-top:8px;color:#94A3B8;font-size:11px">${esc(p.ioWindowStart || '—')} ~ ${esc(p.ioWindowEnd || '—')}</div>
      </div>` : `<div style="color:#7D7A75;font-size:12.5px;margin-bottom:12px">点击左侧患者卡，此处显示速览</div>`;

    const groups = {};
    patients.forEach((pt) => {
      const k = isOpo(pt) ? '其他' : groupKey(pt);
      (groups[k] = groups[k] || []).push(pt);
    });
    const groupHtml = Object.keys(groups).sort(compareGroup).map((k) => {
      const members = groups[k].slice().sort((a, b) => bedSort(a.hisBed || a.bedNumber) - bedSort(b.hisBed || b.bedNumber));
      const doctors = [...new Set(members.map((m) => m.bedDoctor).filter(Boolean))].join('、') || '未分配';
      const ventN = members.filter((m) => m.ventilator || m.crrt).length;
      const pressN = members.filter((m) => isHigh(m.pressureDamageRisk)).length;
      const open = openGroups.has(k);
      const items = members.map((m) => {
        const flags = [];
        if (isOpo(m)) flags.push('<span class="tag tag-opo">其他</span>');
        if (m.ventilator) flags.push('<span class="tag alert-vent">机</span>');
        if (m.crrt) flags.push('<span class="tag alert-crit">CRRT</span>');
        if (m.difficultAirway) flags.push('<span class="tag alert-crit">气道</span>');
        if (isHigh(m.pressureDamageRisk) || isHigh(m.fallRisk) || isHigh(m.pipeRisk)) flags.push('<span class="tag alert-high">危</span>');
        return `<div class="grp-item ${activeId === m.id ? 'active' : ''}" data-id="${esc(m.id)}">
          <span class="b">${esc(m.bedNumber || m.hisBed || '—')}床</span>
          <span class="n">${esc(m.name || '')}</span>
          <span class="m" style="color:#7D7A75;font-size:11px">${esc(m.bedDoctor || '')}</span>
          <span>${flags.join('')}</span>
        </div>`;
      }).join('');
      return `<div class="grp ${open ? 'open' : ''}" data-g="${esc(k)}">
        <div class="grp-head">
          <span class="grp-chev"></span>
          <div style="flex:1;min-width:0">
            <div class="grp-title">${esc(k)}</div>
            <div class="grp-doc">负责医生：${esc(doctors)}</div>
          </div>
          <div class="grp-num"><b>${members.length}人</b><span class="sub">呼吸机${ventN} · 压疮${pressN}</span></div>
        </div>
        <div class="grp-list">${items}</div>
      </div>`;
    }).join('');

    drawerBody.innerHTML = pickHtml + `<div class="stat-block"><h3>医疗组一览（点组名展开）</h3>${groupHtml}</div>`;
    drawerBody.querySelectorAll('.grp-head').forEach((el) => {
      el.addEventListener('click', () => {
        const key = el.parentElement.dataset.g;
        if (openGroups.has(key)) openGroups.delete(key);
        else openGroups.add(key);
        renderDrawer();
      });
    });
    drawerBody.querySelectorAll('.grp-item[data-id]').forEach((el) => {
      el.addEventListener('click', () => {
        pick(el.dataset.id, { ensureVisible: true });
        const card = grid.querySelector(`[data-id="${CSS.escape(el.dataset.id)}"]`);
        if (card) card.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
      });
    });
  }

  // ================= 其他占床标记 =================
  function renderOpoBar() {
    const bar = document.getElementById('opoBar');
    bar.hidden = !opoMode;
    document.getElementById('btnOpo').classList.toggle('on', !!opoMode);
    if (!opoMode) return;
    const text = document.getElementById('opoBarText');
    const presetBtn = document.getElementById('btnOpoPreset');
    const saveBtn = document.getElementById('btnOpoSave');
    saveBtn.disabled = opoSaving;
    presetBtn.disabled = opoSaving;
    if (opoMode === 'mark') {
      text.textContent = `其他标记：已选 ${opoChecked.size} 人，核对床号姓名后保存`;
      presetBtn.textContent = '常用床设置';
      saveBtn.textContent = '保存标记';
    } else {
      text.textContent = `常用床设置：已选 ${opoPresetChecked.size} 张床，下次标记时自动预勾`;
      presetBtn.textContent = '返回标记';
      saveBtn.textContent = '保存常用床';
    }
  }

  function enterOpoMode() {
    if (!deptCode) { toast('尚未获取科室数据'); return; }
    if (opoLoadFailed) { toast('其他标记读取失败，暂不能进入标记保存，请刷新重试'); return; }
    if (opoMode) { exitOpoMode(); return; }
    opoMode = 'mark';
    // 预勾 = 当前生效标记 ∪ 常用床上的当前患者，一键确认即可
    const presetKeys = presetBedKeys();
    opoChecked = new Set(patients
      .filter((p) => isOpo(p) || presetKeys.has(patientBedKey(p)))
      .map((p) => String(p.id)));
    renderOpoBar();
    renderGrid();
  }

  function exitOpoMode() {
    opoMode = null;
    opoChecked = new Set();
    opoPresetChecked = new Set();
    renderOpoBar();
    renderKpi();
    renderGroupFilter();
    renderGrid();
  }

  function enterPresetMode() {
    opoMode = 'preset';
    opoPresetChecked = presetBedKeys();
    renderOpoBar();
    renderGrid();
  }

  function backToMarkMode() {
    opoMode = 'mark';
    renderOpoBar();
    renderGrid();
  }

  function currentMarksPayload(selected) {
    const existing = new Map((opoData.marks || []).map((m) => [String(m.patientId), m]));
    return selected.map((p) => {
      const old = existing.get(String(p.id)) || {};
      void old;
      return {
        patientId: String(p.id),
        hisPid: p.hisPid || '',
        bed: String(p.hisBed || ''),
        admissionTime: p.icuAdmissionTime || '',
      };
    });
  }

  async function putOpoMarks(scope, presetBeds, marks) {
    if (opoLoadFailed) throw new Error('其他标记读取失败，暂不能保存，请刷新重试');
    if (opoSaving) throw new Error('正在保存，请勿重复点击');
    opoSaving = true;
    renderOpoBar();
    try {
      const payload = { revision: opoData.revision, scope };
      if (scope === 'preset') payload.presetBeds = presetBeds;
      if (scope === 'marks') payload.marks = marks;
      const response = await fetch(`/api/opo-marks/${encodeURIComponent(deptCode)}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        const error = new Error(body.error || '保存失败，请重试');
        error.status = response.status;
        throw error;
      }
      opoData = {
        revision: body.revision,
        presetBeds: scope === 'preset' ? presetBeds : (opoData.presetBeds || []),
        marks: scope === 'marks' ? marks : (opoData.marks || []),
      };
      try {
        const fresh = await fetch(`/api/opo-marks/${encodeURIComponent(deptCode)}`, { cache: 'no-store' });
        if (fresh.ok) { opoData = await fresh.json(); opoLoadFailed = false; }
      } catch (_) { /* 保存已成功，回读失败不影响 */ }
    } finally {
      opoSaving = false;
      renderOpoBar();
    }
  }

  /** 409 冲突：保留当前勾选与模式，只刷新版本号后可再次保存，不清空选择。 */
  async function handleOpoSaveError(error) {
    if (error && error.status === 409) {
      try {
        const fresh = await fetch(`/api/opo-marks/${encodeURIComponent(deptCode)}`, { cache: 'no-store' });
        if (fresh.ok) {
          const data = await fresh.json();
          opoData = data;
          opoLoadFailed = false;
        }
      } catch (_) { /* 保留勾选提示即可 */ }
      renderOpoBar();
      renderGrid();
      toast('其他标记已被其他人修改，勾选已保留，请核对后再次保存');
      return;
    }
    toast((error && error.message) || '保存失败，请重试');
  }

  function saveOpoSelection() {
    if (opoMode === 'preset') { savePresetBeds(); return; }
    const selected = patients
      .filter((p) => opoChecked.has(String(p.id)))
      .sort((a, b) => bedSort(a.hisBed) - bedSort(b.hisBed));
    const dialog = document.getElementById('opoConfirm');
    document.getElementById('opoConfirmTip').textContent = selected.length
      ? `以下 ${selected.length} 人将标记为 其他占床，不计入在科人数与医疗组，交班仍保留：`
      : '当前未勾选任何患者，保存后将清除全部 其他标记。';
    document.getElementById('opoConfirmList').innerHTML = selected
      .map((p) => `<li><b>${esc(p.bedNumber || p.hisBed || '—')}床</b> ${esc(p.name || '')}</li>`).join('');
    dialog.showModal();
  }

  async function confirmSaveMarks() {
    const dialog = document.getElementById('opoConfirm');
    dialog.close();
    const selected = patients.filter((p) => opoChecked.has(String(p.id)));
    if (opoSaving) return;
    try {
      await putOpoMarks('marks', null, currentMarksPayload(selected));
      exitOpoMode();
      toast(selected.length ? `已保存 其他标记 ${selected.length} 人` : '已清除 其他标记');
    } catch (error) {
      await handleOpoSaveError(error);
    }
  }

  async function savePresetBeds() {
    if (opoSaving) return;
    const presetBeds = dedupedBeds()
      .filter((b) => opoPresetChecked.has(bedKey(b.showName || b.hisName)))
      .map((b) => b.showName || b.hisName);
    try {
      // 只保存常用床，不触碰标记（服务端按 scope 保留标记）
      await putOpoMarks('preset', presetBeds, null);
      const presetKeys = presetBedKeys();
      patients.forEach((p) => {
        if (presetKeys.has(patientBedKey(p))) opoChecked.add(String(p.id));
      });
      backToMarkMode();
      toast('常用床已保存');
    } catch (error) {
      await handleOpoSaveError(error);
    }
  }


  async function load() {
    if (!deptCode) return;
    const current = ++sequence;
    const requestDept = deptCode;
    const firstLoad = grid.hidden;
    if (firstLoad) showState('正在加载患者', '正在获取在科患者…', false);
    const stale = () => current !== sequence || requestDept !== deptCode;
    try {
      const [bedResponse, patientResponse, opoResponse] = await Promise.all([
        fetch(`/api/patients/config-beds/${encodeURIComponent(requestDept)}`, { cache: 'no-store' })
          .catch(() => null),
        fetch(`/api/patients/dashboard/${encodeURIComponent(requestDept)}`, { cache: 'no-store' }),
        fetch(`/api/opo-marks/${encodeURIComponent(requestDept)}`, { cache: 'no-store' })
          .catch(() => null),
      ]);
      if (stale()) return;
      if (!patientResponse.ok) throw new Error('patient request failed');
      const bedData = bedResponse && bedResponse.ok
        ? await bedResponse.json().catch(() => null) : null;
      if (stale()) return;
      bedsLoadFailed = !Array.isArray(bedData);
      beds = Array.isArray(bedData) ? bedData : [];
      const opoJson = opoResponse && opoResponse.ok
        ? await opoResponse.json().catch(() => null) : null;
      if (stale()) return;
      if (opoJson && Array.isArray(opoJson.marks) && Array.isArray(opoJson.presetBeds)) {
        if (!opoMode) opoData = opoJson;
        opoLoadFailed = false;
      } else {
        // 读取失败禁止用空数据进入标记保存，KPI 明示不可用
        opoLoadFailed = true;
        if (opoMode) {
          opoMode = null;
          opoChecked = new Set();
          opoPresetChecked = new Set();
          renderOpoBar();
        }
      }
      const data = await patientResponse.json();
      if (stale()) return;
      syncServerClock(patientResponse.headers.get("X-Server-Time") || patientResponse.headers.get("Date"));
      lastUpdatedText = fmtShort(serverNow());
      patients = Array.isArray(data) ? data : [];
      window.dispatchEvent(new Event('patient-card-context-changed'));
      if (activeId && !patients.some((p) => p.id === activeId)) {
        activeId = null;
      }
      renderKpi();
      renderGroupFilter();
      renderGrid();
      hideState();
      if (activeId) renderDrawer();
      if (opoLoadFailed) toast('其他标记读取失败，相关指标暂不可用');
      else if (bedsLoadFailed) toast('床位数据读取失败，空床暂不可用');
    } catch (_) {
      if (stale()) return;
      if (grid.hidden || !patients.length) {
        showState('患者数据加载失败', '请刷新页面重试', true);
      } else {
        toast(`刷新失败，当前显示 ${lastUpdatedText || '上次'} 的数据`);
        renderKpi();
      }
    }
  }

  window.addEventListener('message', (event) => {
    // 只接受父窗口消息；独立打开时不接受外部消息改科室/账号
    if (window.parent === window || event.source !== window.parent) return;
    const expectedOrigin = referrerOrigin();
    if (expectedOrigin && event.origin !== expectedOrigin && event.origin !== window.location.origin) return;
    if (event.data && event.data.type === 'HOSPITAL_LOGOUT') {
      sequence++;
      deptCode = '';
      patients = [];
      opoData = { revision: 0, presetBeds: [], marks: [] };
      opoLoadFailed = false;
      bedsLoadFailed = false;
      lastUpdatedText = '';
      window.dispatchEvent(new Event('patient-card-context-changed'));
      beds = [];
      stopHandshake();
      showState('等待科室数据', '正在获取当前科室的在科患者…', false);
      startHandshake();
      return;
    }
    const account = event.data && (event.data.account || event.data.payload?.account);
    if (account) {
      // 账号仅作页面显示，不作可信操作人
      hostAccount = typeof account === 'string' ? account
        : String(account.name || account.userName || account.account || '');
    }
    const received = extractDeptCode(event.data);
    if (received && received !== deptCode) {
      sequence++;deptCode = received;patients = [];beds = [];activeId = null;
      opoData = { revision: 0, presetBeds: [], marks: [] }; opoMode = null;
      opoLoadFailed = false; bedsLoadFailed = false; lastUpdatedText = '';
      renderOpoBar();
      window.dispatchEvent(new Event('patient-card-context-changed'));
      stopHandshake();
      load();
    }
  });

  window.patientCardHandoverContext = () => ({deptCode, patients: patients.map(p => ({id: p.id, name: p.name, bed: p.hisBed, other: isOpo(p), encounter: JSON.stringify([p.mrn,p.hisPid,p.admissionTime,p.icuAdmissionTime])}))});
  window.patientCardGroupContext = () => deptCode;
  window.patientCardReload = () => { groupFilter = ''; return load(); };

  document.getElementById('btnStats').addEventListener('click', () => {
    if (drawerOpen) { closeDrawer(); toast('已收起统计栏'); }
    else { openDrawer(); renderDrawer(); toast('已打开统计栏'); }
  });
  document.getElementById('btnClose').addEventListener('click', () => { closeDrawer(); toast('已收起统计栏'); });
  document.getElementById('btnRefresh').addEventListener('click', () => { load(); toast('已刷新'); });
  document.getElementById('btnOpo').addEventListener('click', enterOpoMode);
  document.getElementById('btnOpoSave').addEventListener('click', saveOpoSelection);
  document.getElementById('btnOpoCancel').addEventListener('click', () => {
    if (opoMode === 'preset') backToMarkMode();
    else exitOpoMode();
  });
  document.getElementById('btnOpoPreset').addEventListener('click', () => {
    if (opoMode === 'preset') backToMarkMode();
    else enterPresetMode();
  });
  document.getElementById('btnOpoConfirmOk').addEventListener('click', confirmSaveMarks);
  document.getElementById('btnOpoConfirmCancel').addEventListener('click', () => {
    document.getElementById('opoConfirm').close();
  });
  document.getElementById('btnHandover').addEventListener('click', (e) => {
    handoverMode = !handoverMode;
    e.currentTarget.classList.toggle('on', handoverMode);
    toast(handoverMode ? '已进入交班模式（暂停自动刷新）' : '已退出交班模式（恢复自动刷新）');
  });

  document.querySelectorAll('.kpi-item').forEach((el) => {
    el.addEventListener('click', () => {
      const f = el.dataset.filter;
      if (f) {
        filter = f;
        groupFilter = '';
        renderGroupFilter();
        document.querySelectorAll('.chip-btn[data-f]').forEach((b) => b.classList.toggle('active', b.dataset.f === f));
        renderGrid();
      } else if (el.dataset.open) {
        filter = 'all';
        groupFilter = '';
        document.querySelectorAll('.chip-btn[data-f]').forEach((b) => b.classList.toggle('active', b.dataset.f === 'all'));
        renderGroupFilter();
        renderGrid();
      }
      openDrawer();
      renderDrawer();
    });
  });
  document.querySelectorAll('.chip-btn[data-f]').forEach((btn) => {
    btn.addEventListener('click', () => {
      filter = btn.dataset.f;
      document.querySelectorAll('.chip-btn[data-f]').forEach((b) => b.classList.toggle('active', b === btn));
      renderGrid();
    });
  });

  const queryDept = new URLSearchParams(location.search).get('deptCode');
  if (queryDept) {
    deptCode = queryDept.trim();
    load();
  } else {
    startHandshake();
  }
  // 交班模式暂停自动刷新，避免讲解时数据跳动
  refreshTimer = setInterval(() => {
    if (deptCode && !handoverMode && !opoMode) load();
  }, REFRESH_MS);
  window.addEventListener('beforeunload', () => {
    clearInterval(refreshTimer);
    stopHandshake();
  });
})();
