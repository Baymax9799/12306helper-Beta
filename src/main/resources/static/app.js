'use strict';

const $ = (id) => document.getElementById(id);
const state = {
  seats: [],
  passengers: [],
  origin: null,
  dest: null,
  dates: [],
  trains: [],
  filtered: [],
  picked: new Set(),
  lastEventId: 0,
  qr: null,
  qrTimer: null,
  filter: { depart: [0, 24], arrive: [0, 24], types: null, onlyTicket: false, onlySeat: false },
  // 站点筛选：从本次查询结果里反推，只保留真正出现过的站
  station: { from: new Set(), to: new Set() },
  // 自定义起止：用分钟表示，null 表示没设
  custom: { depart: [null, null], arrive: [null, null] },
};

async function api(path, options = {}) {
  const res = await fetch(path, {
    credentials: 'same-origin',
    headers: options.body ? { 'Content-Type': 'application/json' } : {},
    ...options,
  });
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = text; }
  if (!res.ok) {
    throw new Error(data && data.error ? data.error : `HTTP ${res.status}`);
  }
  return data;
}

function toast(msg, isErr = false) {
  const el = $('toast');
  el.textContent = msg;
  el.className = 'toast' + (isErr ? ' err' : '');
  el.hidden = false;
  clearTimeout(el._t);
  el._t = setTimeout(() => { el.hidden = true; }, 4500);
}

function fmt(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  return isNaN(d) ? iso : d.toLocaleString('zh-CN', { hour12: false });
}

function todayStr(offsetDays = 0) {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

function escapeHtml(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

/* ---------------- 登录 ---------------- */


async function enterApp() {
  $('app-view').hidden = false;

  $('date-input').min = todayStr(0);
  $('date-input').max = todayStr(14);
  $('date-input').value = todayStr(1);
  addDate();

  await Promise.all([loadMeta(), refreshStatus(), loadPassengers(), loadTasks(), loadOrders(), loadSettings()]);
  restartLogs();
  startLogs();
  setInterval(refreshStatus, 5000);
  setInterval(loadTasks, 5000);
}

/* ---------------- 状态 ---------------- */

async function refreshStatus() {
  try {
    const [me, gate, booking] = await Promise.all([
      api('/api/auth/me'), api('/api/gate'), api('/api/booking'),
    ]);
    const needRelogin = !!me.needsRelogin;
    const el = $('login-state');
    if (needRelogin) {
      el.textContent = '12306 需重新登录';
      el.className = 'pill bad';
    } else if (me.loggedIn12306) {
      el.textContent = '已登录 12306';
      el.className = 'pill on';
    } else {
      el.textContent = '未登录 12306';
      el.className = 'pill off';
    }
    // 登录卡片：未登录、或被 12306 拒了，都展开，别让人找不到重新登录的入口
    $('login-card').hidden = me.loggedIn12306 && !needRelogin;
    if (needRelogin) {
      $('login-hint').textContent = me.needReloginReason || '12306 拒绝了这个请求，请重新扫码登录';
    } else if (me.loggedIn12306) {
      $('login-hint').textContent = '已登录。点「重新登录 12306」可以重新扫码。';
    }

    const gateEl = $('gate-state');
    gateEl.textContent = gate.state === 'HOLD' ? '已暂停，待处理订单' : `今日 ${gate.created} 单`;
    gateEl.className = 'pill ' + (gate.state === 'HOLD' ? 'bad' : 'ok');
    gateEl.title = gate.reason || '';

    $('auto-booking').checked = !!booking.enabled;
  } catch (e) { /* 会话失效忽略 */ }
}

$('relogin').onclick = async () => {
  $('login-card').hidden = false;
  $('sms-box').hidden = true;
  await startQr();
};

$('logout-12306').onclick = async () => {
  if (!confirm('退出 12306 会清掉当前会话，需要重新扫码才能查票。继续？')) return;
  try {
    await api('/api/auth/12306/logout', { method: 'POST' });
    $('login-card').hidden = false;
    $('qr-box').hidden = true;
    $('login-hint').textContent = '已退出 12306，扫码重新登录';
    toast('已退出 12306');
    refreshStatus();
  } catch (e) { toast(e.message, true); }
};

$('auto-booking').onchange = async (e) => {
  const enabled = e.target.checked;
  if (enabled && !confirm('开启后，命中余票会自动提交订单（只到待支付，不会付款）。确定？')) {
    e.target.checked = false;
    return;
  }
  try {
    await api('/api/booking', { method: 'POST', body: JSON.stringify({ enabled }) });
    toast(enabled ? '已开启自动下单' : '已切换为监控模式');
    refreshStatus();
  } catch (err) {
    e.target.checked = !enabled;
    toast(err.message, true);
  }
};

/* ---------------- 扫码 / 短信 ---------------- */

$('qr-start').onclick = () => {
  // 二维码已经显示着，再点一下收起
  if (!$('qr-box').hidden) {
    closeQr();
    return;
  }
  startQr();
};

/** 收起二维码并停掉轮询。 */
function closeQr() {
  clearInterval(state.qrTimer);
  state.qr = null;
  $('qr-box').hidden = true;
  $('qr-msg').textContent = '';
  $('login-hint').textContent = '用 12306 App 扫码';
  state.browserDeadline = null;
  clearInterval(state.browserTimer);
}

$('qr-browser').onclick = async () => {
  // 已经在显示二维码，再点一下收起
  if (!$('qr-box').hidden) {
    closeQr();
    return;
  }
  clearInterval(state.qrTimer);
  $('qr-box').hidden = true;
  $('login-hint').textContent = '正在启动浏览器，首次大约 10-20 秒…';
  state.browserDeadline = null;
  try {
    await api('/api/auth/qr/browser', { method: 'POST' });
  } catch (e) {
    $('login-hint').textContent = e.message;
    return;
  }
  // 轮询状态：STARTING → READY（出二维码）→ LOGGED_IN / FAILED
  state.browserTimer = setInterval(async () => {
    try {
      const p = await api('/api/auth/qr/browser/state');
      if (p.phase === 'READY' && p.imageBase64) {
        $('qr-box').hidden = false;
        $('qr-img').src = 'data:image/png;base64,' + p.imageBase64;
        if (!state.browserDeadline) {
          state.browserDeadline = Date.now() + 100_000;
        }
        const left = Math.max(0, Math.round((state.browserDeadline - Date.now()) / 1000));
        $('qr-msg').textContent = left > 0
          ? `请用 12306 App 扫码，浏览器会话剩余 ${left} 秒`
          : '浏览器会话已超时，请重新点击';
        $('login-hint').textContent = '浏览器已就绪，请扫码';
      } else if (p.phase === 'LOGGED_IN') {
        clearInterval(state.browserTimer);
        $('qr-box').hidden = true;
        toast('12306 登录成功（浏览器会话）' + (p.username ? '：' + p.username : ''));
        onLoggedIn();
      } else if (p.phase === 'FAILED') {
        clearInterval(state.browserTimer);
        $('login-hint').textContent = p.message || '浏览器登录失败';
        toast(p.message || '浏览器登录失败', true);
      } else {
        $('login-hint').textContent = p.message || '正在启动浏览器…';
      }
    } catch (e) {
      clearInterval(state.browserTimer);
      $('login-hint').textContent = e.message;
    }
  }, 1500);
};

async function startQr() {
  clearInterval(state.qrTimer);
  try {
    const qr = await api('/api/auth/qr', { method: 'POST' });
    state.qr = { uuid: qr.uuid, deadline: Date.now() + 45_000 };
    $('qr-box').hidden = false;
    $('qr-img').src = 'data:image/png;base64,' + qr.imageBase64;
    $('sms-box').hidden = true;
    tickQr();
    state.qrTimer = setInterval(async () => {
      await pollQr();
      tickQr();
    }, 2000);
  } catch (e) {
    toast(e.message, true);
  }
}

/**
 * 倒计时只更新文字，不再主动换码。
 *
 * <p>之前倒计时一到就丢掉当前 uuid 新建二维码，用户刚扫完的那张码结果就查不到了，
 * 表现为「第一次扫没反应，要扫第二次」。
 * 现在只有 12306 明确返回过期（EXPIRED）才换新码。
 */
function tickQr() {
  if (!state.qr) return;
  const left = Math.max(0, Math.round((state.qr.deadline - Date.now()) / 1000));
  if (state.qr.scanned) {
    // 已扫码：不再显示倒计时，避免看起来像要过期
    if (!$('qr-msg').textContent.includes('正在完成登录')) {
      $('qr-msg').textContent = '已扫描，请在手机上确认登录…';
    }
    return;
  }
  $('qr-msg').textContent = left > 0
    ? `请用 12306 App 扫码，${left} 秒后自动刷新`
    : '二维码即将过期，正在换新…';
}

/** 换一张新二维码（只有明确过期时才调用）。 */
async function renewQr() {
  if (!state.qr) return;
  try {
    const qr = await api('/api/auth/qr', { method: 'POST' });
    state.qr = { uuid: qr.uuid, deadline: Date.now() + 45_000 };
    $('qr-img').src = 'data:image/png;base64,' + qr.imageBase64;
    tickQr();
  } catch (e) {
    $('qr-msg').textContent = '生成二维码失败：' + e.message;
  }
}

async function pollQr() {
  if (!state.qr) return;
  try {
    const r = await api('/api/auth/qr/' + encodeURIComponent(state.qr.uuid));
    if (r.state === 'LOGGED_IN') {
      clearInterval(state.qrTimer);
      state.qr = null;
      $('qr-box').hidden = true;
      toast('12306 登录成功' + (r.username ? '：' + r.username : ''));
      onLoggedIn();
    } else if (r.state === 'SCANNED') {
      // 已扫码待确认：记住状态，别再换码
      state.qr.scanned = true;
      $('qr-msg').textContent = '已扫描，请在手机上确认登录…';
      $('login-hint').textContent = '等待手机确认';
    } else if (r.state === 'CONFIRMING') {
      // 手机已确认，后端正在换票，轮询继续但提示进度
      state.qr.scanned = true;
      $('qr-msg').textContent = '手机已确认，正在完成登录…';
      $('login-hint').textContent = '正在获取登录凭证';
    } else if (r.state === 'EXPIRED' || r.state === 'FAILED') {
      // 只有真正过期才换新码
      state.qr.scanned = false;
      await renewQr();
    }
  } catch (e) {
    clearInterval(state.qrTimer);
    closeQr();
  }
}

/** 登录成功后统一处理：刷新状态、拉乘客、清空并重启日志。 */
function onLoggedIn() {
  refreshStatus();
  loadPassengers();
  restartLogs();
}

/** 清空日志区，从最新的位置重新开始拉。 */
function restartLogs() {
  $('logs').innerHTML = '';
  state.lastEventId = 0;
  // 直接把游标推到当前末尾，避免把历史日志再刷一遍
  api('/api/events?after=0&limit=1').then((r) => {
    state.lastEventId = r.lastId || 0;
  }).catch(() => {});
}

$('probe').onclick = async () => {
  $('login-hint').textContent = '正在测试会话…';
  try {
    const r = await api('/api/auth/probe', { method: 'POST' });
    renderProbe(r, $('probe-result'));
  } catch (e) {
    $('login-hint').textContent = e.message;
  }
};

$('cookie-import').onclick = async () => {
  try {
    const r = await api('/api/auth/cookie', {
      method: 'POST', body: JSON.stringify({ cookieHeader: $('cookie-input').value }),
    });
    toast(`已导入 ${r.imported} 个 Cookie，正在测试…`);
    refreshStatus();
    $('probe').click();
  } catch (e) { toast(e.message, true); }
};

$('sms-toggle').onclick = () => { $('sms-box').hidden = !$('sms-box').hidden; };

$('sms-send').onclick = async () => {
  $('sms-msg').textContent = '';
  try {
    const r = await api('/api/auth/sms/send', {
      method: 'POST', body: JSON.stringify({ username: $('sms-user').value.trim() }),
    });
    $('sms-msg').textContent = r.message || '验证码已发送';
  } catch (e) { $('sms-msg').textContent = e.message; }
};

$('sms-login').onclick = async () => {
  $('sms-msg').textContent = '';
  try {
    const r = await api('/api/auth/sms/login', {
      method: 'POST',
      body: JSON.stringify({
        username: $('sms-user').value.trim(),
        password: $('sms-pass').value,
        smsCode: $('sms-code').value.trim(),
      }),
    });
    $('sms-pass').value = '';
    $('sms-code').value = '';
    toast('登录成功' + (r.username ? '：' + r.username : ''));
    refreshStatus();
    loadPassengers();
  } catch (e) { $('sms-msg').textContent = e.message; }
};

/* ---------------- 车站选择 ---------------- */

function wireStation(input, list, key) {
  let timer = null;
  input.addEventListener('input', () => {
    state[key] = null;
    clearTimeout(timer);
    const q = input.value.trim();
    if (!q) { list.hidden = true; return; }
    timer = setTimeout(async () => {
      try {
        const rows = await api('/api/stations/search?q=' + encodeURIComponent(q) + '&limit=12');
        if (!rows.length) {
          list.innerHTML = '<div class="dropdown-item muted">没有匹配的车站</div>';
        } else {
          list.innerHTML = rows.map((s) =>
            `<div class="dropdown-item" data-code="${escapeHtml(s.code)}" data-name="${escapeHtml(s.name)}">${escapeHtml(s.name)}<span class="muted"> ${escapeHtml(s.code)}</span></div>`
          ).join('');
        }
        list.hidden = false;
      } catch (e) { list.hidden = true; }
    }, 220);
  });
  list.addEventListener('mousedown', (e) => {
    const item = e.target.closest('.dropdown-item');
    if (!item || !item.dataset.code) return;
    state[key] = { code: item.dataset.code, name: item.dataset.name };
    input.value = item.dataset.name;
    list.hidden = true;
    // 选好站之后，把同城的其它车站也列出来让他勾
  });
  input.addEventListener('blur', () => setTimeout(() => { list.hidden = true; }, 150));
}

wireStation($('from-input'), $('from-list'), 'origin');
wireStation($('to-input'), $('to-list'), 'dest');

/* ---------------- 同城车站多选 ---------------- */

/**
 * 站点筛选按钮从「本次查询结果」里反推，不用全量站点库。
 * 这样按钮上出现的站一定查得到车，不会混进本次没有车次的车站。
 */
function renderStationFilters(trains) {
  const collect = (key) => {
    const seen = new Map();
    for (const t of trains) {
      const code = key === 'from' ? t.from : t.to;
      const name = key === 'from' ? t.fromName : t.toName;
      if (code && !seen.has(code)) seen.set(code, name);
    }
    // 按站名排序，天然按同城聚在一起
    return [...seen.entries()].sort((a, b) => a[1].localeCompare(b[1], 'zh'));
  };

  for (const key of ['from', 'to']) {
    const list = collect(key);
    const box = $('seg-' + key + '-station');
    const wrap = $('filter-' + key);
    if (list.length <= 1) {
      // 只有一个站的话筛选没意义，直接不显示
      wrap.hidden = true;
      state.station[key] = new Set(list.map(([code]) => code));
      continue;
    }
    wrap.hidden = false;
    state.station[key] = new Set(list.map(([code]) => code));
    box.innerHTML = list.map(([code, name]) =>
      `<button type="button" data-code="${escapeHtml(code)}" class="on">${escapeHtml(name)}</button>`
    ).join('');
  }
}

function wireStationFilter(key) {
  $(`seg-${key}-station`).addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-code]');
    if (!btn) return;
    const code = btn.dataset.code;
    const set = state.station[key];
    if (set.has(code)) {
      // 至少留一个站，否则什么都筛不出来
      if (set.size === 1) {
        toast('至少保留一个车站', true);
        return;
      }
      set.delete(code);
      btn.classList.remove('on');
    } else {
      set.add(code);
      btn.classList.add('on');
    }
    applyFilters();
  });
}
wireStationFilter('from');
wireStationFilter('to');

/** 站码增减后同步说明文字。 */

// 有些浏览器点了日期框只聚焦、不弹日历，这里主动唤出
$('date-input').addEventListener('click', () => {
  const el = $('date-input');
  if (el.showPicker) {
    try { el.showPicker(); } catch (e) { /* 不支持就交给原生行为 */ }
  }
});

/* ---------------- 日期 ---------------- */

function addDate() {
  const value = $('date-input').value;
  if (!value) { toast('先选个日期', true); return; }
  if (value < todayStr(0)) { toast('不能选过去的日期', true); return; }
  if (value > todayStr(14)) { toast('12306 只放 15 天内的票', true); return; }
  if (state.dates.includes(value)) { toast('这个日期已经加过了', true); return; }
  if (state.dates.length >= 5) { toast('最多 5 个日期', true); return; }
  state.dates.push(value);
  renderDates();
}

function renderDates() {
  $('date-chips').innerHTML = state.dates.map((d) =>
    `<span class="chip">${escapeHtml(d)}<button type="button" data-date="${escapeHtml(d)}" class="chip-x">×</button></span>`
  ).join('');
}

$('btn-add-date').onclick = addDate;
$('date-chips').addEventListener('click', (e) => {
  const btn = e.target.closest('.chip-x');
  if (!btn) return;
  state.dates = state.dates.filter((d) => d !== btn.dataset.date);
  renderDates();
});

/* ---------------- 查余票 ---------------- */

$('btn-query').onclick = async () => {
  if (!state.origin || !state.dest) { toast('先从下拉里选出发站和到达站', true); return; }
  if (!state.dates.length) { toast('至少加一个乘车日期', true); return; }
  $('query-msg').textContent = '查询中…';
  $('train-table').innerHTML = '';
  try {
    const r = await api('/api/query', {
      method: 'POST',
      body: JSON.stringify({
        date: state.dates[0],
        from: state.origin.code,
        to: state.dest.code,
      }),
    });
    state.trains = r.trains;
    state.picked.clear();
    renderStationFilters(r.trains);
    applyFilters();
    $('query-msg').textContent = `${state.dates[0]} 共 ${r.total} 趟`;
  } catch (e) {
    $('query-msg').textContent = e.message;
    // 被 12306 拒了就把登录卡片展开，别让用户找不到重新登录的地方
    refreshStatus();
  }
};

/** 时段按钮：0 表示「全部」，点它就是重置。 */
function wireSeg(id, key) {
  const box = $(id);
  box.addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-from]') || e.target.closest('button[data-prefix]');
    if (!btn) return;
    [...box.querySelectorAll('button')].forEach((b) => b.classList.toggle('on', b === btn));
    if (btn.dataset.prefix !== undefined) {
      state.filter.types = btn.dataset.prefix ? btn.dataset.prefix.split(',') : null;
    } else if (btn.dataset.to === undefined) {
      state.filter[key] = [0, 24];
    } else {
      state.filter[key] = [Number(btn.dataset.from), Number(btn.dataset.to)];
    }
    applyFilters();
  });
}
wireSeg('seg-depart', 'depart');
wireSeg('seg-arrive', 'arrive');
wireSeg('seg-type', 'types');

$('f-only-ticket').onchange = (e) => { state.filter.onlyTicket = e.target.checked; applyFilters(); };
$('f-only-seat').onchange = (e) => { state.filter.onlySeat = e.target.checked; applyFilters(); };

/** 时刻字符串 "08:05" → 分钟数；解析不了返回 -1。 */
function toMinutes(hhmm) {
  const m = /^(\d{1,2}):(\d{2})$/.exec(hhmm || '');
  return m ? Number(m[1]) * 60 + Number(m[2]) : -1;
}

/** 自定义区间优先于时段按钮。空值表示不限制那一侧。 */
function customRange(key) {
  const [from, to] = state.custom[key];
  if (from === null && to === null) {
    return null;
  }
  return [from === null ? 0 : from, to === null ? 24 * 60 : to];
}

function inWindow(minutes, range) {
  if (minutes < 0) {
    return range === null || (range[0] === 0 && range[1] === 24 * 60);
  }
  if (range === null) {
    return true;
  }
  return minutes >= range[0] && minutes <= range[1];
}

/** 时段筛选：自定义区间 > 分段按钮 > 全部。 */
function windowFor(key) {
  const custom = customRange(key);
  if (custom) {
    return custom;
  }
  const [from, to] = state.filter[key];
  return [from * 60, to * 60];
}

/** 当前勾选的席别名。 */
function pickedSeatNames() {
  const box = $('seat-box');
  if (!box) return [];
  return [...box.querySelectorAll('input:checked')].map((i) => i.value);
}

function seatHasTicket(train, names) {
  return names.some((n) => {
    const s = train.seats[n];
    return s && s.available;
  });
}

function applyFilters() {
  const f = state.filter;
  const departWindow = windowFor('depart');
  const arriveWindow = windowFor('arrive');
  state.filtered = state.trains.filter((t) => {
    // 站点筛选：按钮没显示（只有一个站）时集合包含全部，相当于不过滤
    if (state.station.from.size && !state.station.from.has(t.from)) return false;
    if (state.station.to.size && !state.station.to.has(t.to)) return false;
    if (!inWindow(toMinutes(t.startTime), departWindow)) return false;
    if (!inWindow(toMinutes(t.arriveTime), arriveWindow)) return false;
    if (f.types && !f.types.some((p) => (t.trainNo || '').toUpperCase().startsWith(p))) return false;
    if (f.onlyTicket && !Object.values(t.seats).some((s) => s.available)) return false;
    if (f.onlySeat) {
      const names = pickedSeatNames();
      if (names.length && !seatHasTicket(t, names)) return false;
    }
    return true;
  });
  renderTrains();
}

/** 自定义时间输入：填了就覆盖时段按钮，清空就退回按钮。 */
function wireCustomTime(id, key) {
  $(id + '-from').addEventListener('input', (e) => { setCustom(key, 0, e.target.value); });
  $(id + '-to').addEventListener('input', (e) => { setCustom(key, 1, e.target.value); });
}

function setCustom(key, index, value) {
  const minutes = value ? toMinutes(value) : null;
  state.custom[key][index] = minutes;
  const otherSide = state.custom[key][index === 0 ? 1 : 0];
  const buttons = $('seg-' + key).querySelectorAll('button');
  if (minutes !== null || otherSide !== null) {
    // 用了自定义时间，时段按钮全部取消选中
    buttons.forEach((b) => b.classList.remove('on'));
  } else {
    // 两侧都清空，退回「全部」
    buttons[0].classList.add('on');
    state.filter[key] = [0, 24];
  }
  applyFilters();
}

wireCustomTime('depart', 'depart');
wireCustomTime('arrive', 'arrive');

function renderTrains() {
  if (!state.trains.length) {
    $('train-table').innerHTML = '<p class="muted">没有查到车次</p>';
    $('train-count').textContent = '';
    return;
  }
  if (!state.filtered.length) {
    $('train-table').innerHTML = `<p class="muted">筛选后没有符合条件的车次（共 ${state.trains.length} 趟）</p>`;
    $('train-count').textContent = `筛选后 0 / ${state.trains.length}`;
    return;
  }
  const rows = state.filtered.map((t) => {
    const on = state.picked.has(t.trainNo);
    const seats = Object.entries(t.seats).map(([name, s]) => {
      const price = s.price ? `¥${s.price}` : '';
      const count = s.count > 0 ? `${s.count}张` : (s.raw || '无');
      return `<span class="seat ${s.available ? 'ok' : 'off'}">${escapeHtml(name)} ${escapeHtml(count)}${price ? ' · ' + price : ''}</span>`;
    }).join('');
    return `<tr class="${on ? 'picked' : ''}">
      <td><input type="checkbox" class="train-pick" data-no="${escapeHtml(t.trainNo)}" ${on ? 'checked' : ''}></td>
      <td class="mono">${escapeHtml(t.trainNo)}</td>
      <td>${escapeHtml(t.startTime)}<div class="muted">${escapeHtml(t.fromName)}</div></td>
      <td>${escapeHtml(t.arriveTime)}<div class="muted">${escapeHtml(t.toName)}</div></td>
      <td class="muted">${escapeHtml(t.duration)}</td>
      <td><div class="seats">${seats || '<span class="muted">无</span>'}</div></td>
    </tr>`;
  }).join('');
  $('train-table').innerHTML = `<table class="trains">
    <thead><tr><th></th><th>车次</th><th>出发</th><th>到达</th><th>历时</th><th>席别 / 余票 / 票价</th></tr></thead>
    <tbody>${rows}</tbody></table>`;
  $('train-count').textContent = state.filtered.length === state.trains.length
    ? `已选 ${state.picked.size} 趟 · 共 ${state.trains.length}`
    : `已选 ${state.picked.size} 趟 · 筛选后 ${state.filtered.length} / ${state.trains.length}`;
}

$('train-table').addEventListener('change', (e) => {
  const box = e.target.closest('.train-pick');
  if (!box) return;
  if (box.checked) state.picked.add(box.dataset.no); else state.picked.delete(box.dataset.no);
  box.closest('tr').classList.toggle('picked', box.checked);
  $('train-count').textContent = state.filtered.length === state.trains.length
    ? `已选 ${state.picked.size} 趟 · 共 ${state.trains.length}`
    : `已选 ${state.picked.size} 趟 · 筛选后 ${state.filtered.length} / ${state.trains.length}`;
});

/* ---------------- 乘客 / 席别 ---------------- */

$('pax-sync').onclick = async () => {
  try {
    const r = await api('/api/passengers/sync', { method: 'POST' });
    toast(`已同步 ${r.synced} 位乘车人`);
    await loadPassengers();
  } catch (e) { toast(e.message, true); }
};

async function loadPassengers() {
  state.passengers = await api('/api/passengers');
  $('pax-box').innerHTML = state.passengers.length
    ? state.passengers.map((p) =>
      `<label class="chip"><input type="checkbox" value="${p.id}"> ${escapeHtml(p.nameMasked)} ${escapeHtml(p.idNoMasked)}</label>`
    ).join('')
    : '<span class="muted">还没有乘客，先点「同步乘车人」</span>';
}

async function loadMeta() {
  const meta = await api('/api/meta');
  state.seats = meta.seats || [];
  $('seat-box').innerHTML = state.seats.map((s) =>
    `<label class="chip"><input type="checkbox" value="${escapeHtml(s)}" ${s === '二等座' ? 'checked' : ''}> ${escapeHtml(s)}</label>`
  ).join('');
  // 勾选席别会影响「选中席别有票」筛选，跟着重算
  $('seat-box').addEventListener('change', () => {
    if (state.filter.onlySeat && state.trains.length) applyFilters();
  });
}

/* ---------------- 开始抢票 ---------------- */

/**
 * 把「时:分」＋乘车日期拼成开抢时刻。
 *
 * 日期取最早的乘车日期：用户勾了 12-20、12-21，开抢时刻就是 12-20 那天的钟点。
 * 返回空字符串表示不定时，立刻开始。
 */
function buildStartAt() {
  if ($('start-now').checked) return '';
  const hour = Number($('start-hour').value);
  const minute = Number($('start-minute').value);
  if (!Number.isInteger(hour) || !Number.isInteger(minute)
      || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
    throw new Error('开抢时刻请填 0-23 时、0-59 分');
  }
  if (!state.dates.length) return '';
  const day = [...state.dates].sort()[0];
  // 12306 按北京时间开售，用 +08:00 构造，避免服务器时区影响
  const at = new Date(`${day}T${String(hour).padStart(2, '0')}:${String(minute).padStart(2, '0')}:00+08:00`);
  if (isNaN(at.getTime())) return '';
  return at.toISOString();
}

$('btn-start').onclick = async () => {
  if (!state.origin || !state.dest) { toast('先选出发站和到达站', true); return; }
  if (!state.dates.length) { toast('至少加一个日期', true); return; }
  if (!state.picked.size) { toast('先在车次表里勾几趟车', true); return; }
  const seats = [...$('seat-box').querySelectorAll('input:checked')].map((i) => i.value);
  if (!seats.length) { toast('至少选一个席别', true); return; }
  const pax = [...$('pax-box').querySelectorAll('input:checked')].map((i) => Number(i.value));
  if (!pax.length) { toast('至少选一位乘客', true); return; }

    let startAt = "";
    try { startAt = buildStartAt(); } catch (err) { toast(err.message, true); return; }
  const body = {
    mode: 'GRAB',
    from: state.origin.code,
    to: state.dest.code,
    dates: state.dates,
    trains: [...state.picked],
    seatTypes: seats,
    passengerIds: pax,
    intervalMs: 1000,
    startAt,
  };
  $('start-msg').textContent = '创建任务…';
  try {
    const task = await api('/api/tasks', { method: 'POST', body: JSON.stringify(body) });
    // 提前秒数是全局设置，先存下来再启动
    const lead = Number($('start-lead').value);
    if (Number.isInteger(lead) && lead >= 0) {
      try {
        const s = await api('/api/settings');
        if (s.burstLeadSeconds !== lead) {
          s.burstLeadSeconds = lead;
          await api('/api/settings', { method: 'PUT', body: JSON.stringify(s) });
        }
      } catch (e) { /* 存设置失败不影响抢票 */ }
    }
    await api('/api/tasks/' + task.id + '/start', { method: 'POST' });
    $('start-msg').textContent = startAt
      ? '已定时：' + new Date(startAt).toLocaleString('zh-CN', { hour12: false }) + ' 开抢，提前 ' + lead + ' 秒提速'
      : '已开始，看下面的日志';
    toast('抢票任务已启动');
    loadTasks();
  } catch (e) {
    $('start-msg').textContent = '';
    toast(e.message, true);
  }
};

$('btn-stop').onclick = async () => {
  try {
    const tasks = await api('/api/tasks');
    await Promise.all(tasks.filter((t) => t.running).map((t) =>
      api('/api/tasks/' + t.id + '/stop', { method: 'POST' })));
    toast('已停止');
    loadTasks();
  } catch (e) { toast(e.message, true); }
};

/* ---------------- 任务列表 ---------------- */

async function loadTasks() {
  const tasks = await api('/api/tasks');
  if (!tasks.length) {
    $('tasks').innerHTML = '<span class="muted">还没有任务</span>';
    return;
  }
  $('tasks').innerHTML = tasks.map((t) => `
    <div class="task">
      <div>
        <strong>${escapeHtml(t.name)}</strong>
        <span class="pill ${statusClass(t.status)}">${t.status}</span>
        <div class="meta">
          ${escapeHtml(t.fromName)} → ${escapeHtml(t.toName)} ·
          ${t.dates.map(escapeHtml).join('、')} ·
          ${t.seatTypes.map(escapeHtml).join('/')} ·
          ${t.trains.length ? t.trains.map(escapeHtml).join(',') : '车次不限'}
          ${t.startAt ? ' · 开抢 ' + fmt(t.startAt) : ''}
        </div>
      </div>
      <div class="row">
        <button class="small" data-act="start" data-id="${t.id}">启动</button>
        <button class="small ghost" data-act="stop" data-id="${t.id}">停止</button>
        <button class="small ghost" data-act="del" data-id="${t.id}">删除</button>
      </div>
    </div>`).join('');
}

function statusClass(s) {
  if (s === 'RUNNING') return 'on';
  if (s === 'HELD' || s === 'NEED_VERIFY') return 'bad';
  if (s === 'DONE') return 'warn';
  return '';
}

$('tasks').onclick = async (e) => {
  const btn = e.target.closest('button[data-act]');
  if (!btn) return;
  const id = btn.dataset.id;
  try {
    if (btn.dataset.act === 'start') await api(`/api/tasks/${id}/start`, { method: 'POST' });
    else if (btn.dataset.act === 'stop') await api(`/api/tasks/${id}/stop`, { method: 'POST' });
    else {
      if (!confirm('删除任务？')) return;
      await api(`/api/tasks/${id}`, { method: 'DELETE' });
    }
    loadTasks();
  } catch (err) { toast(err.message, true); }
};

/* ---------------- 日志 / 订单 ---------------- */

function startLogs() {
  setInterval(async () => {
    try {
      const r = await api(`/api/events?after=${state.lastEventId}&limit=100`);
      if (!r.events.length) return;
      state.lastEventId = r.events[r.events.length - 1].id;
      const box = $('logs');
      for (const ev of r.events) {
        const line = document.createElement('div');
        line.className = 'log-line ' + ev.level;
        line.textContent = `${fmt(ev.createdAt)} [${ev.level}] ${ev.message}`;
        box.appendChild(line);
      }
      while (box.childElementCount > 300) box.removeChild(box.firstChild);
      box.scrollTop = box.scrollHeight;
    } catch (e) { /* 忽略 */ }
  }, 2000);
}

async function loadOrders() {
  const orders = await api('/api/orders');
  $('orders').innerHTML = orders.length
    ? orders.map((o) => `<div class="task"><div><strong>${escapeHtml(o.orderNo)}</strong>
        <span class="pill ${o.status === 'PENDING_PAY' ? 'warn' : 'on'}">${o.status}</span>
        <div class="meta">${escapeHtml(o.trainNo || '')} ${escapeHtml(o.seatType || '')} · ${fmt(o.createdAt)}</div>
      </div></div>`).join('')
    : '<span class="muted">还没有订单</span>';
}

/* ---------------- 设置 ---------------- */

async function loadSettings() {
  const s = await api('/api/settings');
  $('set-interval').value = s.intervalMs;
  $('set-burst-lead').value = s.burstLeadSeconds ?? 3;
  $('set-smtp-host').value = s.smtp.host;
  $('set-smtp-port').value = s.smtp.port;
  $('set-smtp-user').value = s.smtp.username;
  $('set-smtp-to').value = s.smtp.to;
  $('set-smtp-pass').value = '';
  $('set-smtp-pass').placeholder = s.smtp.password === '******' ? '已设置，留空不修改' : '';
  $('set-wx-provider').value = s.wechat.provider;
  $('set-wx-key').value = '';
  $('set-wx-key').placeholder = s.wechat.key === '******' ? '已设置，留空不修改' : '';
}

$('save-settings').onclick = async () => {
  try {
    const s = await api('/api/settings');
    s.intervalMs = Number($('set-interval').value);
    s.burstLeadSeconds = Number($('set-burst-lead').value);
    s.smtp.host = $('set-smtp-host').value;
    s.smtp.port = Number($('set-smtp-port').value);
    s.smtp.username = $('set-smtp-user').value;
    s.smtp.to = $('set-smtp-to').value;
    if ($('set-smtp-pass').value) s.smtp.password = $('set-smtp-pass').value;
    s.wechat.provider = $('set-wx-provider').value;
    if ($('set-wx-key').value) s.wechat.key = $('set-wx-key').value;
    await api('/api/settings', { method: 'PUT', body: JSON.stringify(s) });
    toast('设置已保存');
    loadSettings();
  } catch (e) { toast(e.message, true); }
};

$('test-notify').onclick = async () => {
  try {
    const r = await api('/api/settings/test-notify', { method: 'POST' });
    toast(r.message || '已发送');
  } catch (e) { toast(e.message, true); }
};

// 没有口令登录，进页面直接可用
enterApp();