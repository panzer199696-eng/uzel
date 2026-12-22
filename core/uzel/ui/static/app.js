// УЗЕЛ — локальная логика панели, без внешних зависимостей.
"use strict";

// Строки интерфейса подставляет сервер в window.UZEL_I18N (каталог ui.* языка
// интерфейса). Нет словаря — видны ключи: так недоперевод заметен сразу.
const I18N = globalThis.UZEL_I18N || { lang: "en", strings: {} };

function fill(template, params) {
  return String(template).replace(/\{\{|\}\}|\{(\w+)\}/g, (match, name) => {
    if (match === "{{") return "{";
    if (match === "}}") return "}";
    return Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : match;
  });
}

function t(key, params = {}) {
  const value = I18N.strings[key];
  return typeof value === "string" ? fill(value, params) : key;
}

function pluralCategory(n) {
  try {
    return new Intl.PluralRules(I18N.lang).select(n);
  } catch (error) {
    return n === 1 ? "one" : "other";
  }
}

// Формы множественного числа: { one, few, many, other } — по правилам языка.
function tn(key, n, params = {}) {
  const value = I18N.strings[key];
  if (typeof value === "string") return fill(value, { n, ...params });
  if (!value || typeof value !== "object") return key;
  const form = value[pluralCategory(n)] ?? value.other ?? Object.values(value)[0];
  return fill(form, { n, ...params });
}

const STATUS_INTERVAL_MS = 3000;
const state = {
  day: todayIso(),
  expanded: {},
  transcripts: {},
  lastStatus: null,
  dayRequest: 0,
  qualityRequest: 0,
  searchRequest: 0,
  statusRequest: 0,
  privacyRevision: 0,
  busy: false,
  batchBusy: false,
  batchWasRunning: false,
  tab: "day",
  doctorLoaded: false,
  doctorRequest: 0,
  pulseRequest: 0,
  briefRequest: 0,
  tailsRequest: 0,
  tailsLoaded: false,
  tailsItems: [],
  tailsSection: "new",
  tailsSource: "call",
  tailBusy: {},
  callTimers: {},
  focus: null,
};
const TABS = ["day", "tails", "search", "system"];
const SIDE_TASKS = ["personal", "review", "filtered"];
const TAIL_SECTIONS = ["new", "mine", "theirs", ...SIDE_TASKS, "done"];
const OPEN_BUTTONS = { "open-notes": "notes", "open-settings": "settings", "open-logs": "logs", "open-data": "data" };
const els = {
  version: document.getElementById("version"),
  recording: document.getElementById("recording"),
  permission: document.getElementById("permission"),
  queue: document.getElementById("queue"),
  device: document.getElementById("device"),
  db: document.getElementById("db"),
  windows: document.getElementById("windows"),
  worker: document.getElementById("worker"),
  btnMute: document.getElementById("btn-mute"),
  btnPause: document.getElementById("btn-pause"),
  btnResume: document.getElementById("btn-resume"),
  actionMessage: document.getElementById("action-message"),
  dayDate: document.getElementById("day-date"),
  dayPrev: document.getElementById("day-prev"),
  dayNext: document.getElementById("day-next"),
  dayToday: document.getElementById("day-today"),
  daySummary: document.getElementById("day-summary"),
  dayFeed: document.getElementById("day-feed"),
  dayTasks: document.getElementById("day-tasks"),
  tasksCount: document.getElementById("tasks-count"),
  searchForm: document.getElementById("search-form"),
  searchQ: document.getElementById("search-q"),
  searchNote: document.getElementById("search-note"),
  searchResults: document.getElementById("search-results"),
  qualityBody: document.getElementById("quality-body"),
  langSelect: document.getElementById("lang-select"),
  btnBatch: document.getElementById("btn-batch"),
  btnBatchStop: document.getElementById("btn-batch-stop"),
  batchState: document.getElementById("batch-state"),
  batchProgress: document.getElementById("batch-progress"),
  batchLast: document.getElementById("batch-last"),
  batchMessage: document.getElementById("batch-message"),
  services: document.getElementById("services"),
  doctorRun: document.getElementById("doctor-run"),
  doctorBody: document.getElementById("doctor-body"),
  systemDot: document.getElementById("system-dot"),
  systemMessage: document.getElementById("system-message"),
  pulseLine: document.getElementById("pulse-line"),
  pulseBody: document.getElementById("pulse-body"),
  pulseRefresh: document.getElementById("pulse-refresh"),
  dayBrief: document.getElementById("day-brief"),
  dayCalls: document.getElementById("day-calls"),
  alertsForm: document.getElementById("alerts-form"),
  alertsDays: document.getElementById("alerts-days"),
  alertsFrom: document.getElementById("alerts-from"),
  alertsTo: document.getElementById("alerts-to"),
  alertsThreshold: document.getElementById("alerts-threshold"),
  alertsSaturday: document.getElementById("alerts-saturday"),
  alertsPhone: document.getElementById("alerts-phone"),
  alertsTelegram: document.getElementById("alerts-telegram"),
  alertsTelegramNote: document.getElementById("alerts-telegram-note"),
  alertsMessage: document.getElementById("alerts-message"),
  tailsDot: document.getElementById("tails-dot"),
  tailsSource: document.getElementById("tails-source"),
  tailsRefresh: document.getElementById("tails-refresh"),
  tailsSections: document.getElementById("tails-sections"),
  tailsMessage: document.getElementById("tails-message"),
  tailsBody: document.getElementById("tails-body"),
};

// ---------- утилиты ----------

function todayIso() {
  return dateIso(new Date());
}

function dateIso(date) {
  return [date.getFullYear(), String(date.getMonth() + 1).padStart(2, "0"), String(date.getDate()).padStart(2, "0")].join("-");
}

function shiftIso(iso, days) {
  const [year, month, day] = iso.split("-").map(Number);
  return dateIso(new Date(year, month - 1, day + days));
}

function number(value) {
  const parsed = Number(value);
  return Number.isFinite(parsed) ? Math.max(0, parsed) : 0;
}

function list(value) {
  return Array.isArray(value) ? value : [];
}

function escapeHtml(value) {
  if (value === null || value === undefined) return "";
  return String(value).replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;").replaceAll('"', "&quot;").replaceAll("'", "&#39;");
}

function errorText(value) {
  if (typeof value === "string") return value;
  if (value && typeof value.message === "string") return value.message;
  return "";
}

async function fetchJson(url, options) {
  try {
    const response = await fetch(url, options);
    let data;
    try {
      data = await response.json();
    } catch (error) {
      return { ok: false, status: response.status, detail: t("ui.err.bad_response"), data: null };
    }
    if (!response.ok || !data || typeof data !== "object" || Array.isArray(data) || data.error) {
      return { ok: false, status: response.status, detail: errorText(data?.detail || data?.error) || t("ui.err.no_data"), data: null };
    }
    return { ok: true, status: response.status, detail: "", data };
  } catch (error) {
    return { ok: false, status: 0, detail: t("ui.err.no_answer"), data: null };
  }
}

function untilLabel(iso) {
  if (!iso) return "";
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return "";
  const time = date.toLocaleTimeString(I18N.lang, { hour: "2-digit", minute: "2-digit" });
  return dateIso(date) === todayIso() ? time : t("ui.until.other_day", { date: date.toLocaleDateString(I18N.lang), time });
}

function whenLabel(seconds) {
  if (typeof seconds !== "number" || !Number.isFinite(seconds)) return "";
  return untilLabel(new Date(seconds * 1000).toISOString());
}

function create(tag, className, text) {
  const element = document.createElement(tag);
  element.className = className || "";
  if (text !== undefined) element.textContent = text;
  return element;
}

function emptyState(target, title, note = "", error = false) {
  target.textContent = "";
  const block = create("div", "empty-state" + (error ? " is-error" : ""));
  block.appendChild(create("strong", "", title));
  if (note) block.appendChild(create("span", "", note));
  target.appendChild(block);
}

function setHtml(target, html) {
  if (target.innerHTML !== html) target.innerHTML = html;
}

// ---------- связь и разрешение записи ----------

function updatePrivacyButtons() {
  const code = state.lastStatus?.privacy?.код;
  const unavailable = !state.lastStatus?.privacy || state.busy;
  els.btnMute.disabled = unavailable || code === "paused";
  els.btnPause.disabled = unavailable || code === "paused";
  els.btnResume.disabled = unavailable || code === "allowed";
}

function renderTailsBadge(tailsSignal) {
  const fresh = number(tailsSignal?.new);
  els.tailsDot.hidden = fresh <= 0;
  els.tailsDot.textContent = fresh > 99 ? "99+" : String(fresh);
}

function renderStatus(status) {
  state.lastStatus = status && status.privacy ? status : null;
  if (!state.lastStatus) {
    els.recording.className = "plate plate-offline";
    setHtml(els.recording, `${escapeHtml(t("ui.status.offline.title"))}<small>${escapeHtml(t("ui.status.offline.note"))}</small>`);
    els.permission.textContent = t("ui.perm.unknown");
    els.queue.textContent = t("ui.queue.unavailable");
    els.device.textContent = t("ui.device.unknown");
    els.version.textContent = t("ui.version.unavailable");
    els.db.textContent = t("ui.no_data");
    els.windows.textContent = t("ui.no_data");
    els.worker.textContent = t("ui.no_data");
    els.services.textContent = t("ui.no_data");
    renderTailsBadge(null);
    updatePrivacyButtons();
    renderBatch(null);
    return;
  }

  els.pulseLine.textContent = status.pulse && typeof status.pulse.line === "string" ? status.pulse.line : "";
  els.pulseLine.className = "pulse-line" + (status.pulse && status.pulse.state === "no_reports" ? " is-error" : "");
  renderTailsBadge(status.tails);
  const privacy = status.privacy;
  const code = privacy.код;
  const device = status.device || {};
  const fresh = device.known === true && device.connected === true && device.stale === false;
  const hasAudio = fresh && number(device.packets) > 0;
  const until = untilLabel(privacy.до);
  let title, note, tone;
  if (code === "allowed") {
    if (hasAudio) {
      title = t("ui.rec.streaming.title");
      note = t("ui.rec.streaming.note");
      tone = "recording";
    } else if (fresh) {
      title = t("ui.rec.connected.title");
      note = t("ui.rec.connected.note");
      tone = "waiting";
    } else {
      title = t("ui.rec.offline.title");
      note = t("ui.rec.offline.note");
      tone = "unknown";
    }
    els.permission.textContent = t("ui.perm.allowed");
  } else if (code === "manual" || code === "muted") {
    title = t("ui.rec.muted.title");
    note = until ? t("ui.rec.muted.note_until", { until }) : t("ui.rec.muted.note");
    tone = "muted";
    els.permission.textContent = until ? t("ui.perm.muted_until", { until }) : t("ui.perm.muted");
  } else if (code === "paused") {
    title = t("ui.rec.paused.title");
    note = t("ui.rec.paused.note");
    if (until) note += t("ui.rec.paused.note_time", { until });
    tone = "muted";
    els.permission.textContent = t("ui.perm.paused");
  } else if (code === "schedule") {
    title = t("ui.rec.paused.title");
    note = until ? t("ui.rec.schedule.note_until", { until }) : t("ui.rec.schedule.note");
    tone = "muted";
    els.permission.textContent = t("ui.perm.schedule");
  } else {
    title = t("ui.rec.unavailable.title");
    note = privacy.причина || t("ui.rec.unavailable.note");
    tone = "unknown";
    els.permission.textContent = t("ui.perm.unconfirmed");
  }
  els.recording.className = `plate plate-${tone}`;
  setHtml(els.recording, `${escapeHtml(title)}<small>${escapeHtml(note)}</small>`);

  let battery = `<small>${escapeHtml(t("ui.battery.unknown"))}</small>`;
  const percent = device.battery_percent;
  if (fresh && typeof percent === "number" && Number.isFinite(percent) && percent >= 0 && percent <= 100) {
    battery = `<div class="battery"><progress max="100" value="${percent}" aria-label="${escapeHtml(t("ui.battery.label"))}"></progress><span>${escapeHtml(t("ui.battery.value", { percent }))}</span></div>`;
  }
  setHtml(els.device, `<strong>${escapeHtml(fresh ? t("ui.device.online") : t("ui.device.stale"))}</strong>${battery}`);
  const queue = status.queue || {};
  const pending = number(queue.pending);
  const processing = number(queue.processing);
  setHtml(els.queue, `<strong>${escapeHtml(pending === 0 && processing === 0 ? t("ui.queue.empty") : tn("ui.queue.waiting", pending))}</strong><small>${escapeHtml(processing ? t("ui.queue.processing", { n: processing }) : t("ui.queue.none_processing"))}</small>`);

  els.version.textContent = status.version ? t("ui.version.value", { version: status.version }) : t("ui.version.unknown");
  const db = status.db || {};
  els.db.textContent = db.error ? t("ui.db.unavailable") : `${tn("ui.n.conversations", number(db.conversations))}, ${tn("ui.n.facts", number(db.facts))}, ${tn("ui.n.tasks", number(db.tasks))}`;
  const windows = list(status.quiet_windows);
  els.windows.textContent = windows.length ? windows.map(item => typeof item === "string" ? item : item.title || item.name || t("ui.windows.default")).join("; ") : t("ui.windows.none");
  const worker = status.worker || {};
  els.worker.textContent = worker.stop_file === true ? t("ui.worker.paused") : worker.stop_file === false ? t("ui.worker.allowed") : t("ui.worker.unknown");
  renderServices(status.services, status.batch);
  updatePrivacyButtons();
  renderBatch(status.batch);
}

// ---------- расшифровка: одна на всё приложение (окно, трей, телефон) ----------

function stageLabel(stage) {
  const key = `ui.batch.stage.${stage || "starting"}`;
  return Object.prototype.hasOwnProperty.call(I18N.strings, key) ? t(key) : t("ui.batch.stage.starting");
}

function elapsedLabel(seconds) {
  const value = number(seconds);
  return value < 60 ? t("ui.batch.elapsed_just") : t("ui.batch.elapsed", { min: Math.floor(value / 60) });
}

function renderBatch(batch) {
  const known = batch && typeof batch === "object" && typeof batch.running === "boolean";
  if (!known) {
    state.batchWasRunning = false;
    els.batchState.className = "batch-state";
    setHtml(els.batchState, `${escapeHtml(t("ui.batch.unavailable.title"))}<small>${escapeHtml(t("ui.batch.unavailable.note"))}</small>`);
    els.batchProgress.hidden = true;
    els.btnBatch.disabled = true;
    els.btnBatchStop.hidden = true;
    els.batchLast.textContent = "";
    return;
  }
  const last = batch.last && typeof batch.last === "object" ? batch.last : null;
  if (batch.running) {
    const counted = typeof batch.done === "number" && typeof batch.total === "number" && batch.total > 0;
    const title = counted ? t("ui.batch.progress", { stage: stageLabel(batch.stage), done: batch.done, total: batch.total }) : stageLabel(batch.stage);
    const origin = ({ manual: "manual", nightly: "nightly", cli: "cli", call: "call" })[batch.origin] || "cli";
    els.batchState.className = "batch-state is-running";
    setHtml(els.batchState, `${escapeHtml(title)}<small>${escapeHtml(t(`ui.batch.origin.${origin}`))} · ${escapeHtml(elapsedLabel(batch.elapsed_s))}</small>`);
    els.batchProgress.hidden = false;
    if (counted) {
      els.batchProgress.max = batch.total;
      els.batchProgress.value = Math.min(batch.done, batch.total);
    } else if (typeof els.batchProgress.removeAttribute === "function") {
      // Stage without item count: indeterminate bar.
      els.batchProgress.removeAttribute("value");
    }
  } else {
    els.batchState.className = "batch-state";
    const blocked = batch.blocked === "stop_file";
    const title = blocked ? t("ui.batch.blocked.title") : t("ui.batch.idle.title");
    const note = blocked ? t("ui.batch.blocked.note") : batch.nightly_at ? t("ui.batch.idle.note_nightly", { time: batch.nightly_at }) : t("ui.batch.idle.note_manual");
    setHtml(els.batchState, `${escapeHtml(title)}<small>${escapeHtml(note)}</small>`);
    els.batchProgress.hidden = true;
  }
  els.btnBatch.disabled = state.batchBusy || batch.can_start !== true;
  els.btnBatchStop.hidden = !(batch.running && batch.can_stop === true);
  els.btnBatchStop.disabled = state.batchBusy;
  els.batchLast.className = "control-note" + (last && last.ok === false && last.stopped_by !== "cancelled" ? " is-error" : "");
  els.batchLast.textContent = last ? t("ui.batch.last", { when: whenLabel(last.finished_at), summary: last.summary || "" }) : t("ui.batch.never");
  // Batch just finished: refresh day, quality and loaded tails.
  if (state.batchWasRunning && !batch.running) {
    els.batchMessage.className = "action-message" + (last && last.ok === false && last.stopped_by !== "cancelled" ? " is-error" : "");
    els.batchMessage.textContent = last?.summary || "";
    loadDay();
    loadQuality();
    if (state.tailsLoaded) loadTails();
  }
  state.batchWasRunning = batch.running;
}

async function batchAction(kind) {
  if (state.batchBusy) return;
  state.batchBusy = true;
  els.btnBatch.disabled = true;
  els.btnBatchStop.disabled = true;
  els.batchMessage.className = "action-message";
  els.batchMessage.textContent = t(kind === "start" ? "ui.batch.starting" : "ui.batch.stopping");
  const result = await fetchJson(`/ui/api/batch/${kind}`, { method: "POST" });
  state.batchBusy = false;
  if (!result.ok) {
    els.batchMessage.className = "action-message is-error";
    els.batchMessage.textContent = t("ui.batch.failed", { detail: result.detail || t("ui.err.bad_response") });
    renderBatch(state.lastStatus?.batch || null);
    return;
  }
  const data = result.data;
  if (kind === "start") {
    if (data.started === true) {
      els.batchMessage.textContent = t("ui.batch.started");
    } else {
      const key = `ui.batch.refused.${data.reason || "spawn_failed"}`;
      els.batchMessage.className = "action-message is-error";
      els.batchMessage.textContent = Object.prototype.hasOwnProperty.call(I18N.strings, key) ? t(key) : t("ui.batch.refused.spawn_failed");
    }
  } else {
    els.batchMessage.textContent = data.stopped === true ? t("ui.batch.stopped") : t("ui.batch.nothing_to_stop");
  }
  if (state.lastStatus) state.lastStatus = { ...state.lastStatus, batch: data.batch };
  if (kind === "stop") state.batchWasRunning = false;
  renderBatch(data.batch);
}

function renderServices(services, batch) {
  if (!services || typeof services !== "object") {
    els.services.textContent = t("ui.no_data");
    return;
  }
  const ingest = services.ingest?.running === true ? t("ui.services.ingest_on") : t("ui.services.ingest_off");
  const nightly = batch?.nightly_at ? t("ui.services.nightly_on", { time: batch.nightly_at }) : t("ui.services.nightly_off");
  els.services.textContent = `${ingest}. ${nightly}.`;
}

async function refreshStatus() {
  if (state.busy) return;
  const request = ++state.statusRequest;
  const revision = state.privacyRevision;
  const result = await fetchJson("/ui/api/status");
  if (request !== state.statusRequest || revision !== state.privacyRevision || state.busy) return;
  renderStatus(result.ok ? result.data : null);
}

async function privacyAction(path) {
  if (state.busy || !state.lastStatus?.privacy) return;
  state.busy = true;
  state.privacyRevision++;
  updatePrivacyButtons();
  els.actionMessage.className = "action-message";
  els.actionMessage.textContent = t("ui.action.changing");
  const result = await fetchJson(path, { method: "POST" });
  state.busy = false;
  if (result.ok && typeof result.data.код === "string") {
    renderStatus({ ...state.lastStatus, privacy: result.data });
    const code = result.data.код;
    els.actionMessage.textContent = code === "allowed" ? t("ui.action.allowed") : code === "paused" ? t("ui.action.paused") : code === "manual" || code === "muted" ? t("ui.action.muted") : t("ui.action.other");
  } else {
    els.actionMessage.className = "action-message is-error";
    els.actionMessage.textContent = t("ui.action.failed", { detail: result.detail || t("ui.err.bad_response") });
    updatePrivacyButtons();
  }
}

// ---------- выбранный день ----------

function setDay(date) {
  state.day = date || todayIso();
  state.expanded = {};
  state.transcripts = {};
  els.dayDate.value = state.day;
  loadDay();
  loadQuality();
}

async function loadDay() {
  const date = state.day;
  const request = ++state.dayRequest;
  els.daySummary.textContent = t("ui.day.loading_summary");
  emptyState(els.dayFeed, t("ui.day.loading_conversations"));
  emptyState(els.dayTasks, t("ui.day.loading_tasks"));
  els.tasksCount.textContent = "—";
  els.dayFeed.setAttribute("aria-busy", "true");
  els.dayTasks.setAttribute("aria-busy", "true");
  const result = await fetchJson(`/ui/api/day?date=${encodeURIComponent(date)}`);
  if (request !== state.dayRequest || date !== state.day) return;
  els.dayFeed.setAttribute("aria-busy", "false");
  els.dayTasks.setAttribute("aria-busy", "false");
  if (!result.ok) {
    els.daySummary.textContent = t("ui.day.summary_unavailable");
    emptyState(els.dayFeed, t("ui.day.conversations_failed"), result.detail, true);
    emptyState(els.dayTasks, t("ui.day.tasks_failed"), t("ui.day.retry_date"), true);
    return;
  }
  const data = result.data;
  const conversations = list(data.conversations);
  const tasks = list(data.tasks).filter(item => !SIDE_TASKS.includes(item.status));
  const totals = data.totals || {};
  const summary = [
    [number(totals.conversations ?? conversations.length), "ui.word.conversations"],
    [number(totals.facts ?? list(data.facts).length), "ui.word.facts"],
    [number(totals.tasks ?? tasks.length), "ui.word.tasks"],
  ];
  els.daySummary.innerHTML = summary.map(([count, key]) => `<span class="stat-pill"><strong>${count}</strong> ${escapeHtml(tn(key, count))}</span>`).join("");
  if (totals.speech) els.daySummary.appendChild(create("span", "stat-pill", t("ui.day.speech", { speech: totals.speech })));
  renderPendingCalls(list(data.calls_pending));
  if (date === todayIso()) loadBrief(); else els.dayBrief.hidden = true;
  els.dayFeed.textContent = "";
  if (conversations.length) {
    for (const conversation of conversations) els.dayFeed.appendChild(renderConversation(conversation));
    focusConversation();
  } else {
    emptyState(els.dayFeed, t("ui.day.no_conversations"), date === todayIso() ? t("ui.day.no_conversations_today") : t("ui.day.no_conversations_day"));
  }
  els.dayTasks.textContent = "";
  els.tasksCount.textContent = String(tasks.length);
  if (tasks.length) {
    for (const task of tasks) els.dayTasks.appendChild(renderTask(task));
  } else {
    emptyState(els.dayTasks, t("ui.day.no_tasks"), t("ui.day.no_tasks_note"));
  }
}

function conversationStatus(code) {
  const key = ({ closed: "closed", open: "open", processing: "processing", pending: "pending", queued: "queued", transcribing: "transcribing", completed: "closed", done: "closed", error: "error", failed: "error", archived: "archived" })[code] || "unknown";
  return t(`ui.conv.status.${key}`);
}

function taskStatus(code) {
  const key = ({ done: "done", completed: "done", open: "open", todo: "open", pending: "open", new: "open", in_progress: "in_progress", processing: "in_progress", cancelled: "cancelled", canceled: "cancelled" })[code] || "unknown";
  return t(`ui.task.status.${key}`);
}

function renderTask(task) {
  const row = create("div", "task-row");
  const done = task.status === "done" || task.status === "completed";
  const head = create("div", "task-head");
  const mark = create("span", "task-mark", done ? "✓" : "•");
  mark.setAttribute("aria-hidden", "true");
  head.appendChild(mark);
  head.appendChild(create("span", "task-text", task.text || t("ui.task.no_text")));
  row.appendChild(head);
  const meta = [];
  if (task.assignee) meta.push(t("ui.task.assignee", { name: task.assignee }));
  if (task.due) meta.push(t("ui.task.due", { due: task.due }));
  if (task.exported) meta.push(t("ui.task.exported"));
  if (meta.length) row.appendChild(create("div", "task-meta", meta.join(" · ")));
  row.appendChild(create("span", "task-status", taskStatus(task.status)));
  return row;
}

function renderConversation(conversation) {
  const block = create("article", "conversation");
  block.dataset.id = String(conversation.id);
  const head = create("div", "conversation-head");
  head.innerHTML = `<span class="conversation-time">${escapeHtml(conversation.started || t("ui.conv.time_unknown"))}${conversation.ended ? `–${escapeHtml(conversation.ended)}` : ""}</span><span class="conversation-status">${escapeHtml(conversationStatus(conversation.status))}</span>${conversation.duration ? `<span class="conversation-duration">${escapeHtml(conversation.duration)}</span>` : ""}`;
  block.appendChild(head);
  if (conversation.summary) block.appendChild(create("p", "conversation-summary", conversation.summary));
  else block.appendChild(create("p", "conversation-summary muted", t("ui.conv.no_summary")));
  const chips = create("div", "chips");
  for (const tag of [...list(conversation.tags), ...list(conversation.participants)]) chips.appendChild(create("span", "chip", tag));
  if (chips.children.length) block.appendChild(chips);
  const counts = [number(conversation.utterances), Array.isArray(conversation.facts) ? conversation.facts.length : number(conversation.facts), Array.isArray(conversation.tasks) ? conversation.tasks.length : number(conversation.tasks)];
  block.appendChild(create("div", "conversation-counters", `${tn("ui.n.utterances", counts[0])} · ${tn("ui.n.facts", counts[1])} · ${tn("ui.n.tasks", counts[2])}`));
  const button = create("button", "conversation-toggle", t("ui.conv.open"));
  button.type = "button";
  button.setAttribute("aria-expanded", "false");
  const details = create("div", "conversation-details");
  details.id = `conversation-details-${conversation.id}`;
  details.hidden = true;
  button.setAttribute("aria-controls", details.id);
  button.addEventListener("click", () => toggleConversation(block, conversation.id));
  block.appendChild(button);
  block.appendChild(details);
  return block;
}

async function toggleConversation(block, id) {
  const details = block.querySelector(".conversation-details");
  const button = block.querySelector(".conversation-toggle");
  const willOpen = details.hidden;
  details.hidden = !willOpen;
  button.setAttribute("aria-expanded", String(willOpen));
  button.textContent = willOpen ? t("ui.conv.collapse") : t("ui.conv.open");
  if (!willOpen || details.dataset.loaded || details.dataset.loading) return;
  if (state.expanded[id]) {
    fillConversationDetails(details, state.expanded[id], id);
    details.dataset.loaded = "true";
    return;
  }
  const date = state.day;
  const generation = state.dayRequest;
  details.dataset.loading = "true";
  details.setAttribute("aria-busy", "true");
  details.textContent = t("ui.conv.loading");
  const result = await fetchJson(`/ui/api/conversation/${encodeURIComponent(id)}`);
  delete details.dataset.loading;
  details.setAttribute("aria-busy", "false");
  if (date !== state.day || generation !== state.dayRequest) return;
  details.textContent = "";
  if (!result.ok) {
    emptyState(details, t("ui.conv.failed"), t("ui.conv.failed_note", { detail: result.detail }), true);
    return;
  }
  state.expanded[id] = result.data;
  details.dataset.loaded = "true";
  fillConversationDetails(details, result.data, id);
}

function fillConversationDetails(details, data, id = data.id) {
  details.textContent = "";
  const content = create("div", "detail-content");
  content.setAttribute("tabindex", "0");
  content.setAttribute("aria-label", t("ui.conv.details_label"));
  const facts = list(data.facts);
  const tasks = list(data.tasks).filter(item => !SIDE_TASKS.includes(item.status));
  content.appendChild(create("h3", "details-title", t("ui.conv.facts", { n: facts.length })));
  if (!facts.length) content.appendChild(create("p", "muted", t("ui.conv.no_facts")));
  for (const fact of facts) {
    const row = create("div", "fact-row");
    row.innerHTML = `${fact.said ? `<span class="fact-time">${escapeHtml(fact.said)}</span>` : ""}${escapeHtml(fact.text)}`;
    content.appendChild(row);
  }
  content.appendChild(create("h3", "details-title", t("ui.conv.tasks", { n: tasks.length })));
  if (!tasks.length) content.appendChild(create("p", "muted", t("ui.conv.no_tasks")));
  for (const task of tasks) content.appendChild(renderTask(task));
  details.appendChild(content);
  const button = create("button", "show-transcript", t("ui.transcript.show"));
  button.type = "button";
  button.setAttribute("aria-expanded", "false");
  button.setAttribute("aria-controls", `transcript-${id}`);
  button.addEventListener("click", () => loadTranscript(details, id, button));
  details.appendChild(button);
  const message = create("div", "detail-message");
  message.setAttribute("role", "status");
  message.setAttribute("aria-live", "polite");
  details.appendChild(message);
}

async function loadTranscript(details, id, button) {
  if (button.disabled) return;
  if (Object.prototype.hasOwnProperty.call(state.transcripts, id)) {
    renderTranscript(details, id, button);
    return;
  }
  const date = state.day;
  const generation = state.dayRequest;
  const message = details.querySelector(".detail-message");
  button.disabled = true;
  message.textContent = t("ui.transcript.loading");
  const result = await fetchJson(`/ui/api/conversation/${encodeURIComponent(id)}?with_utterances=true`);
  button.disabled = false;
  if (date !== state.day || generation !== state.dayRequest) return;
  if (!result.ok) {
    message.textContent = t("ui.transcript.failed", { detail: result.detail });
    return;
  }
  message.textContent = "";
  state.transcripts[id] = list(result.data.transcript);
  renderTranscript(details, id, button);
}

function privateBadge(value) {
  return value === true ? `<span class="private-badge">${escapeHtml(t("ui.private"))}</span>` : "";
}

function renderTranscript(details, id, button) {
  const existing = details.querySelector(".transcript");
  if (existing) {
    existing.remove();
    button.textContent = t("ui.transcript.show");
    button.setAttribute("aria-expanded", "false");
    return;
  }
  const rows = state.transcripts[id] || [];
  const box = create("div", "transcript");
  box.id = `transcript-${id}`;
  box.setAttribute("tabindex", "0");
  box.setAttribute("aria-label", t("ui.transcript.label"));
  if (!rows.length) box.textContent = t("ui.transcript.empty");
  for (const row of rows) {
    const line = create("div", "transcript-row");
    line.innerHTML = `<span class="transcript-time">${escapeHtml(row.started)}</span>${row.speaker ? `<span class="transcript-speaker">${escapeHtml(row.speaker)}:</span>` : ""}${privateBadge(row.is_private)}<div>${escapeHtml(row.text)}</div>`;
    box.appendChild(line);
  }
  details.appendChild(box);
  button.textContent = t("ui.transcript.hide");
  button.setAttribute("aria-expanded", "true");
}

// ---------- поиск ----------

async function runSearch() {
  const query = els.searchQ.value.trim();
  const request = ++state.searchRequest;
  els.searchResults.textContent = "";
  els.searchResults.setAttribute("aria-busy", query ? "true" : "false");
  if (!query) {
    els.searchNote.textContent = t("ui.search.enter");
    return;
  }
  els.searchNote.textContent = t("ui.search.searching");
  const result = await fetchJson(`/ui/api/search?q=${encodeURIComponent(query)}&limit=20`);
  if (request !== state.searchRequest) return;
  els.searchResults.setAttribute("aria-busy", "false");
  if (!result.ok) {
    els.searchNote.textContent = t("ui.search.failed", { detail: result.detail });
    return;
  }
  const rows = list(result.data.results);
  els.searchNote.textContent = rows.length ? `${tn("ui.n.results", rows.length)}${rows.length === 20 ? t("ui.search.first20") : ""}` : t("ui.search.nothing");
  for (const row of rows) {
    const item = create("div", "search-result");
    const meta = [row.started, row.speaker || t("ui.search.no_speaker"), row.conversation_id ? t("ui.search.conversation", { id: row.conversation_id }) : ""].filter(Boolean);
    item.innerHTML = `<div class="search-meta">${escapeHtml(meta.join(" · "))}${privateBadge(row.is_private)}</div><div class="search-text">${escapeHtml(row.text)}</div>`;
    els.searchResults.appendChild(item);
  }
}

// ---------- диагностика ----------

async function loadQuality() {
  const date = state.day;
  const request = ++state.qualityRequest;
  els.qualityBody.textContent = t("ui.quality.loading");
  const result = await fetchJson(`/ui/api/quality?date=${encodeURIComponent(date)}`);
  if (request !== state.qualityRequest || date !== state.day) return;
  els.qualityBody.textContent = "";
  if (!result.ok) {
    emptyState(els.qualityBody, t("ui.quality.unavailable"), result.detail, true);
    return;
  }
  const data = result.data;
  const totals = create("div", "quality-totals");
  for (const [num, label] of [[data.total, t("ui.quality.total")], [data.accepted, t("ui.quality.accepted")], [data.rejected, t("ui.quality.rejected")], [data.flagged, t("ui.quality.flagged")]]) {
    const cell = create("div", "quality-total");
    cell.innerHTML = `<div class="num">${number(num)}</div><div class="label">${escapeHtml(label)}</div>`;
    totals.appendChild(cell);
  }
  els.qualityBody.appendChild(totals);
  for (const reason of list(data.by_reason)) {
    const row = create("div", "quality-reason");
    row.innerHTML = `<span>${escapeHtml(reason.title)}</span><span>${number(reason.count)}</span>`;
    els.qualityBody.appendChild(row);
  }
  if (!number(data.total)) els.qualityBody.appendChild(create("p", "muted", t("ui.quality.none")));
  else if (!list(data.by_reason).length) els.qualityBody.appendChild(create("p", "muted", t("ui.quality.no_reasons")));
  const filter = data.enforce === true ? t("ui.quality.enforce_on") : data.enforce === false ? t("ui.quality.enforce_off") : t("ui.quality.enforce_unknown");
  els.qualityBody.appendChild(create("p", "quality-note", filter));
  if (data.note) els.qualityBody.appendChild(create("p", "quality-note", data.note));
}

// ---------- 1.2.0: morning brief (top of the Day tab) ----------

async function loadBrief() {
  const request = ++state.briefRequest;
  const result = await fetchJson(`/ui/api/brief?date=${encodeURIComponent(todayIso())}`);
  if (request !== state.briefRequest) return;
  if (!result.ok) {
    els.dayBrief.hidden = true;
    return;
  }
  renderBrief(result.data);
}

function renderBrief(data) {
  els.dayBrief.textContent = "";
  els.dayBrief.hidden = false;
  els.dayBrief.className = "day-brief" + (data.complete ? "" : " is-partial");
  els.dayBrief.appendChild(create("div", "eyebrow", t("ui.brief.heading")));
  const lines = list(data.lines);
  if (lines.length) els.dayBrief.appendChild(create("p", "brief-first", lines[0]));
  for (const line of lines.slice(1)) els.dayBrief.appendChild(create("p", "brief-line", line));
  const records = list(data.records);
  if (records.length && !data.complete) {
    const box = create("details", "brief-records");
    box.appendChild(create("summary", "", t("ui.brief.records", { n: records.length })));
    for (const record of records) {
      const row = create("div", "brief-record brief-" + (record.status === "ready" ? "ready" : "pending"), record.label || "");
      box.appendChild(row);
    }
    els.dayBrief.appendChild(box);
  }
  const sources = [...list(data.mine), ...list(data.promised)].filter(item => item.conversation_id != null).slice(0, 6);
  if (sources.length) {
    const box = create("div", "brief-sources");
    for (const item of sources) {
      const link = create("button", "brief-source", t("ui.brief.source", { text: item.text || "", date: item.conversation_date || "", id: item.conversation_id }));
      link.type = "button";
      link.addEventListener("click", () => openConversation(item.conversation_date, item.conversation_id));
      box.appendChild(link);
    }
    els.dayBrief.appendChild(box);
  }
  if (data.retry) {
    const button = create("button", "button-primary", t("ui.brief.retry"));
    button.type = "button";
    button.addEventListener("click", () => batchAction("start"));
    els.dayBrief.appendChild(button);
  }
}

// ---------- 1.2.0: fast lane, one call ----------

function renderPendingCalls(calls) {
  els.dayCalls.textContent = "";
  if (!calls.length) return;
  els.dayCalls.appendChild(create("div", "eyebrow", t("ui.quick.heading")));
  for (const call of calls) els.dayCalls.appendChild(renderCallCard(call));
}

function renderCallCard(call) {
  const block = create("article", "conversation call-card");
  block.dataset.callId = String(call.call_id);
  const head = create("div", "conversation-head");
  head.appendChild(create("span", "conversation-time", call.time || ""));
  head.appendChild(create("span", "conversation-status", call.person || t("ui.quick.unknown_person")));
  block.appendChild(head);
  const status = create("p", "conversation-summary call-status", call.label || "");
  block.appendChild(status);
  const button = create("button", "button-primary", t(call.status === "failed" ? "ui.quick.retry" : "ui.quick.button"));
  button.type = "button";
  button.addEventListener("click", () => processCall(call.call_id, block));
  button.disabled = call.can_process === false;
  block.appendChild(button);
  const note = call.can_process === false && call.message ? call.message : call.status === "failed" && call.error ? call.error : "";
  const message = create("p", "action-message" + (call.can_process === false ? " is-error" : ""), note);
  block.appendChild(message);
  return block;
}

async function processCall(callId, block) {
  const button = block.querySelector("button");
  const message = block.querySelector(".action-message");
  if (button) button.disabled = true;
  if (message) {
    message.className = "action-message";
    message.textContent = t("ui.quick.starting");
  }
  let data = null;
  try {
    const response = await fetch(`/ui/api/calls/${encodeURIComponent(callId)}/process`, { method: "POST" });
    data = await response.json();
  } catch (error) {
    data = null;
  }
  if (!data || data.started !== true) {
    if (button) button.disabled = false;
    if (message) {
      message.className = "action-message is-error";
      message.textContent = (data && (data.message || data.detail)) || t("ui.err.no_answer");
    }
    return;
  }
  pollCall(callId, block);
}

async function pollCall(callId, block) {
  const status = block.querySelector(".call-status");
  const message = block.querySelector(".action-message");
  const result = await fetchJson(`/ui/api/calls/${encodeURIComponent(callId)}`);
  if (!result.ok) {
    if (message) message.textContent = result.detail;
    return;
  }
  const card = result.data;
  if (status) status.textContent = card.label || "";
  if (card.status === "processing" || card.status === "queued" || card.status === "transcribed") {
    if (message) message.textContent = "";
    state.callTimers[callId] = setTimeout(() => pollCall(callId, block), 4000);
    return;
  }
  if (card.status === "analysed" && card.conversation_id != null) {
    const old = block.querySelector("button");
    if (old) old.hidden = true;
    const open = create("button", "button-primary", t("ui.quick.open"));
    open.type = "button";
    open.addEventListener("click", () => openConversation(dateIso(new Date(card.started_at * 1000)), card.conversation_id));
    block.appendChild(open);
    if (message) message.textContent = card.summary || "";
    return;
  }
  loadDay();
}

function openConversation(date, id) {
  state.focus = Number(id);
  setTab("day");
  setDay(date || todayIso());
}

function focusConversation() {
  if (state.focus == null) return;
  const id = state.focus;
  state.focus = null;
  const block = Array.from(els.dayFeed.children).find(child => child.dataset && Number(child.dataset.id) === id);
  if (!block) return;
  toggleConversation(block, id);
  if (typeof block.scrollIntoView === "function") block.scrollIntoView({ behavior: "smooth", block: "start" });
}

// ---------- 1.3.0: Follow-ups / Tails tab ----------

function tailFilterItems(items, section) {
  if (SIDE_TASKS.includes(section)) return items.filter(item => item.status === section);
  if (section === "new") return items.filter(item => item.status === "new");
  if (section === "mine") return items.filter(item => (item.owner || "me") === "me" && (item.status === "open" || item.status === "delegated"));
  if (section === "theirs") return items.filter(item => item.owner === "them" && (item.status === "open" || item.status === "delegated"));
  if (section === "done") return items.filter(item => item.status === "done");
  return [];
}

function tailSectionLabel(section) {
  const labels = {
    new: t("ui.tails.section.new"),
    mine: t("ui.tails.section.mine"),
    theirs: t("ui.tails.section.theirs"),
    personal: t("ui.tails.section.personal"),
    review: t("ui.tails.section.review"),
    filtered: t("ui.tails.section.filtered"),
    done: t("ui.tails.section.done"),
  };
  return labels[section] || section;
}

function tailEmptyCopy(section) {
  if (SIDE_TASKS.includes(section)) return [t("ui.tails.empty.secondary"), t("ui.tails.empty.secondary_note")];
  const copy = {
    new: [t("ui.tails.empty.new"), t("ui.tails.empty.new_note")],
    mine: [t("ui.tails.empty.mine"), t("ui.tails.empty.mine_note")],
    theirs: [t("ui.tails.empty.theirs"), t("ui.tails.empty.theirs_note")],
    done: [t("ui.tails.empty.done"), t("ui.tails.empty.done_note")],
  };
  return copy[section] || copy.new;
}

function groupFreshTails(items) {
  const map = new Map();
  for (const item of items) {
    const key = item.call_id ? `c:${item.call_id}` : item.conversation_id != null ? `v:${item.conversation_id}` : `i:${item.id}`;
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(item);
  }
  const groups = [];
  for (const groupItems of map.values()) {
    const first = groupItems[0];
    const person = groupItems.find(it => it.person)?.person || null;
    const summary = groupItems.find(it => it.summary)?.summary || null;
    const saidValues = groupItems.map(it => it.said_at).filter(v => typeof v === "number" && Number.isFinite(v));
    const saidAt = saidValues.length ? Math.min(...saidValues) : null;
    groups.push({ callId: first.call_id, conversationId: first.conversation_id, person, summary, saidAt, items: groupItems });
  }
  return groups;
}

async function loadTails() {
  const request = ++state.tailsRequest;
  const source = state.tailsSource;
  els.tailsBody.setAttribute("aria-busy", "true");
  if (!state.tailsLoaded) emptyState(els.tailsBody, t("ui.tails.loading"));
  const result = await fetchJson(`/ui/api/tails?status=all&source=${encodeURIComponent(source)}&limit=1000`);
  if (request !== state.tailsRequest) return;
  els.tailsBody.setAttribute("aria-busy", "false");
  if (!result.ok) {
    emptyState(els.tailsBody, t("ui.tails.failed"), result.detail, true);
    return;
  }
  state.tailsLoaded = true;
  state.tailsItems = list(result.data.items);
  if (source === "call" && result.data.counts) renderTailsBadge(result.data.counts);
  renderTails();
}

function renderTailsSections() {
  els.tailsSections.textContent = "";
  for (const section of TAIL_SECTIONS) {
    const count = tailFilterItems(state.tailsItems, section).length;
    const pill = create("button", "filter-pill" + (state.tailsSection === section ? " is-active" : ""));
    pill.type = "button";
    pill.dataset.section = section;
    pill.appendChild(create("span", "", tailSectionLabel(section)));
    pill.appendChild(create("span", "filter-pill-count", String(count)));
    pill.addEventListener("click", () => {
      state.tailsSection = section;
      renderTails();
    });
    els.tailsSections.appendChild(pill);
  }
}

function renderTailSideBadge(item) {
  const mine = (item.owner || "me") === "me";
  const person = item.person || t("ui.tails.unknown_person");
  const text = mine ? t("ui.tails.side.me", { person }) : t("ui.tails.side.them", { person });
  return create("span", "tail-side " + (mine ? "tail-side-me" : "tail-side-them"), text);
}

function makeTailActionButton(label, className, item, action) {
  const button = create("button", className, label);
  button.type = "button";
  button.disabled = state.tailBusy[item.id] === true;
  button.addEventListener("click", () => tailAction(item.id, action));
  return button;
}

function renderTailCard(item, inNewGroup) {
  const card = create("article", "tail-card" + (item.status === "done" ? " tail-card-done" : ""));
  card.dataset.tailId = String(item.id);
  const top = create("div", "tail-card-top");
  top.appendChild(renderTailSideBadge(item));
  if (item.due) top.appendChild(create("span", "tail-meta-pill", t("ui.tails.due", { due: item.due })));
  if (item.status === "delegated") top.appendChild(create("span", "tail-meta-pill", t("ui.tails.delegated")));
  if (!inNewGroup && typeof item.said_at === "number") top.appendChild(create("span", "tail-when", whenLabel(item.said_at)));
  card.appendChild(top);
  card.appendChild(create("p", "tail-text", item.text || t("ui.task.no_text")));

  const actions = create("div", "tail-actions");
  if (item.status === "new" || SIDE_TASKS.includes(item.status)) {
    actions.appendChild(makeTailActionButton(t("ui.tails.accept"), "button-primary", item, "accept"));
    actions.appendChild(makeTailActionButton(t("ui.tails.delegate"), "button-tonal", item, "delegate"));
    actions.appendChild(makeTailActionButton(t("ui.tails.flip"), "", item, "flip"));
    actions.appendChild(makeTailActionButton(t("ui.tails.dismiss"), "button-ghost", item, "dismiss"));
  } else if (item.status === "done") {
    actions.appendChild(makeTailActionButton(t("ui.tails.reopen"), "button-tonal", item, "reopen"));
  } else {
    actions.appendChild(makeTailActionButton(t("ui.tails.done"), "button-primary", item, "done"));
    actions.appendChild(makeTailActionButton(t("ui.tails.flip"), "", item, "flip"));
    if (item.status !== "delegated") actions.appendChild(makeTailActionButton(t("ui.tails.delegate"), "button-tonal", item, "delegate"));
  }
  if (!inNewGroup && item.conversation_id != null) {
    const jump = create("button", "button-ghost", t("ui.tails.open_conv"));
    jump.type = "button";
    jump.addEventListener("click", () => jumpFromTail(item));
    actions.appendChild(jump);
  }
  card.appendChild(actions);
  return card;
}

function jumpFromTail(item) {
  if (item.conversation_id == null) return;
  const date = typeof item.said_at === "number" && Number.isFinite(item.said_at) ? dateIso(new Date(item.said_at * 1000)) : todayIso();
  openConversation(date, item.conversation_id);
}

function renderTails() {
  renderTailsSections();
  els.tailsBody.textContent = "";
  const visible = tailFilterItems(state.tailsItems, state.tailsSection);
  if (!visible.length) {
    const [title, note] = tailEmptyCopy(state.tailsSection);
    emptyState(els.tailsBody, title, note);
    return;
  }
  if (state.tailsSection === "new" || SIDE_TASKS.includes(state.tailsSection)) {
    for (const group of groupFreshTails(visible)) {
      const box = create("div", "tail-group");
      const head = create("div", "tail-group-head");
      const who = create("div", "tail-group-who");
      who.appendChild(create("span", "tail-person", group.person || t("ui.tails.unknown_person")));
      if (group.saidAt != null) who.appendChild(create("span", "tail-when", whenLabel(group.saidAt)));
      head.appendChild(who);
      if (group.conversationId != null) {
        const jump = create("button", "button-ghost", t("ui.tails.open_conv"));
        jump.type = "button";
        jump.addEventListener("click", () => jumpFromTail({ conversation_id: group.conversationId, said_at: group.saidAt }));
        head.appendChild(jump);
      }
      box.appendChild(head);
      if (group.summary) box.appendChild(create("p", "tail-group-summary", group.summary));
      const listBox = create("div", "tail-group-items");
      for (const item of group.items) listBox.appendChild(renderTailCard(item, true));
      box.appendChild(listBox);
      els.tailsBody.appendChild(box);
    }
    return;
  }
  for (const item of visible) els.tailsBody.appendChild(renderTailCard(item, false));
}

async function tailAction(id, action) {
  if (state.tailBusy[id]) return;
  state.tailBusy[id] = true;
  els.tailsMessage.className = "action-message";
  els.tailsMessage.textContent = "";
  renderTails();
  const result = await fetchJson(`/ui/api/tails/${encodeURIComponent(id)}/action`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action }),
  });
  delete state.tailBusy[id];
  if (!result.ok || !result.data.item) {
    els.tailsMessage.className = "action-message is-error";
    els.tailsMessage.textContent = t("ui.tails.action_failed", { detail: result.detail || t("ui.err.bad_response") });
    renderTails();
    return;
  }
  const updated = result.data.item;
  state.tailsItems = state.tailsItems.map(item => (item.id === updated.id ? updated : item));
  if (state.tailsSource === "call") {
    const freshCount = tailFilterItems(state.tailsItems, "new").length;
    renderTailsBadge({ new: freshCount });
  }
  renderTails();
  refreshStatus();
}

// ---------- 1.2.0 / 1.3.0: recording pulse, 24h timeline and alert settings ----------

function hhmm(seconds) {
  if (typeof seconds !== "number" || !Number.isFinite(seconds)) return "";
  return new Date(seconds * 1000).toLocaleTimeString(I18N.lang, { hour: "2-digit", minute: "2-digit" });
}

async function loadPulse() {
  const request = ++state.pulseRequest;
  const result = await fetchJson(`/ui/api/pulse?date=${encodeURIComponent(todayIso())}`);
  if (request !== state.pulseRequest) return;
  if (!result.ok) {
    emptyState(els.pulseBody, t("ui.pulse.failed"), result.detail, true);
    return;
  }
  renderPulse(result.data);
}

function dayStartSeconds(iso) {
  const [y, m, d] = iso.split("-").map(Number);
  return Math.floor(new Date(y, m - 1, d, 0, 0, 0).getTime() / 1000);
}

function renderPulseTimeline(intervals) {
  const wrap = create("div", "pulse-timeline");
  wrap.appendChild(create("div", "pulse-timeline-title", t("ui.pulse.timeline_label")));
  const track = create("div", "pulse-track");
  const start = dayStartSeconds(todayIso());
  const span = 86400;
  const nowSec = Math.floor(Date.now() / 1000);
  for (const item of intervals) {
    const from = typeof item.from === "number" ? item.from : start;
    const to = item.open ? Math.min(nowSec, start + span) : (typeof item.to === "number" ? item.to : from);
    const leftPct = Math.max(0, Math.min(100, ((from - start) / span) * 100));
    const widthPct = Math.max(0.6, Math.min(100 - leftPct, ((Math.max(to, from) - from) / span) * 100));
    const seg = create("div", `pulse-seg pulse-seg-${item.state || "unknown"}`);
    seg.setAttribute("style", `left:${leftPct.toFixed(2)}%;width:${widthPct.toFixed(2)}%`);
    track.appendChild(seg);
  }
  wrap.appendChild(track);
  const ticks = create("div", "pulse-ticks");
  for (const mark of ["00:00", "06:00", "12:00", "18:00", "24:00"]) ticks.appendChild(create("span", "", mark));
  wrap.appendChild(ticks);
  const legend = create("div", "pulse-legend");
  for (const [kind, label] of [
    ["ok", t("ui.pulse.legend.ok")],
    ["pendant_off", t("ui.pulse.legend.pendant_off")],
    ["no_reports", t("ui.pulse.legend.no_reports")],
    ["private", t("ui.pulse.legend.private")],
  ]) {
    const item = create("span", "pulse-legend-item");
    item.appendChild(create("span", `pulse-swatch pulse-swatch-${kind}`));
    item.appendChild(create("span", "", label));
    legend.appendChild(item);
  }
  wrap.appendChild(legend);
  return wrap;
}

function renderPulse(data) {
  els.pulseBody.textContent = "";
  els.pulseBody.appendChild(create("p", "pulse-line" + (data.state === "no_reports" ? " is-error" : ""), data.line || ""));
  const intervals = list(data.intervals);
  els.pulseBody.appendChild(renderPulseTimeline(intervals));
  if (intervals.length) {
    for (const item of intervals) {
      const to = item.open ? t("ui.pulse.now") : hhmm(item.to);
      els.pulseBody.appendChild(create("div", "pulse-interval pulse-" + item.state, t("ui.pulse.interval", { from: hhmm(item.from), to, label: item.label || item.state })));
    }
  } else {
    els.pulseBody.appendChild(create("p", "muted", t("ui.pulse.no_intervals")));
  }
  const phone = data.phone_alerts || {};
  const got = phone.current ? t("ui.pulse.phone_got", { time: hhmm(phone.at) }) : t("ui.pulse.phone_not_yet");
  els.pulseBody.appendChild(create("p", "control-note", got));
  fillAlerts(data.alerts || {}, data.telegram_ready === true);
}

const WEEKDAYS = [1, 2, 3, 4, 5, 6, 7];

function fillAlerts(alerts, telegramReady) {
  els.alertsDays.textContent = "";
  const days = new Set(list(alerts.days));
  for (const day of WEEKDAYS) {
    const label = create("label", "check");
    const box = create("input", "");
    box.type = "checkbox";
    box.value = String(day);
    box.checked = days.has(day);
    box.dataset.day = String(day);
    label.appendChild(box);
    label.appendChild(create("span", "", t(`ui.weekday.${day}`)));
    els.alertsDays.appendChild(label);
  }
  els.alertsFrom.value = alerts.from || "08:30";
  els.alertsTo.value = alerts.to || "19:00";
  els.alertsThreshold.value = String(alerts.threshold_min || 5);
  els.alertsSaturday.value = alerts.saturday || "";
  els.alertsPhone.checked = alerts.phone !== false;
  els.alertsTelegram.checked = alerts.telegram === true;
  els.alertsTelegram.disabled = !telegramReady;
  els.alertsTelegramNote.textContent = telegramReady ? t("ui.alerts.telegram_ready") : t("ui.alerts.telegram_unavailable");
}

async function saveAlerts() {
  const days = Array.from(els.alertsDays.children)
    .map(label => label.children[0])
    .filter(box => box && box.checked)
    .map(box => Number(box.dataset.day));
  const body = {
    days,
    from: els.alertsFrom.value,
    to: els.alertsTo.value,
    threshold_min: Number(els.alertsThreshold.value),
    saturday: els.alertsSaturday.value || null,
    phone: els.alertsPhone.checked === true,
    telegram: els.alertsTelegram.checked === true,
  };
  els.alertsMessage.className = "action-message";
  els.alertsMessage.textContent = t("ui.alerts.saving");
  const result = await fetchJson("/ui/api/alerts", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!result.ok) {
    els.alertsMessage.className = "action-message is-error";
    els.alertsMessage.textContent = t("ui.alerts.failed", { detail: result.detail });
    return;
  }
  els.alertsMessage.textContent = t("ui.alerts.saved", { version: result.data.version });
  loadPulse();
}

// ---------- вкладки ----------

function setTab(name) {
  state.tab = TABS.includes(name) ? name : "day";
  for (const tab of TABS) {
    const active = tab === state.tab;
    const button = document.getElementById(`tab-${tab}`);
    button.className = "tab" + (active ? " is-active" : "");
    button.setAttribute("aria-selected", String(active));
    document.getElementById(`view-${tab}`).hidden = !active;
  }
  if (state.tab === "tails") loadTails();
  if (state.tab === "system" && !state.doctorLoaded) runDoctor();
  if (state.tab === "system") loadPulse();
  if (state.tab === "search" && typeof els.searchQ.focus === "function") els.searchQ.focus();
}

// ---------- проверка системы ----------

function renderDoctor(data) {
  els.doctorBody.textContent = "";
  const verdict = ({ ok: "ok", warn: "warn", fail: "fail" })[data.verdict] || "warn";
  els.doctorBody.appendChild(create("p", `doctor-verdict${verdict === "fail" ? " is-error" : ""}`, data.verdict_text || ""));
  for (const check of list(data.checks)) {
    const status = ({ ok: "ok", warn: "warn", fail: "fail" })[check.status] || "warn";
    const row = create("div", `doctor-row doctor-${status}`);
    const mark = create("span", "doctor-mark", ({ ok: "✓", warn: "!", fail: "×" })[status]);
    mark.setAttribute("aria-label", t(`ui.doctor.status.${status}`));
    row.appendChild(mark);
    const text = create("div", "doctor-text");
    text.appendChild(create("strong", "", check.title || check.code || ""));
    text.appendChild(create("span", "", check.detail || ""));
    if (check.hint) text.appendChild(create("span", "doctor-hint", check.hint));
    row.appendChild(text);
    els.doctorBody.appendChild(row);
  }
  els.systemDot.hidden = verdict === "ok";
  els.systemDot.className = "tab-dot" + (verdict === "fail" ? " is-fail" : "");
}

async function runDoctor() {
  const request = ++state.doctorRequest;
  state.doctorLoaded = true;
  els.doctorRun.disabled = true;
  emptyState(els.doctorBody, t("ui.doctor.running"));
  const result = await fetchJson("/ui/api/doctor");
  if (request !== state.doctorRequest) return;
  els.doctorRun.disabled = false;
  if (!result.ok) {
    emptyState(els.doctorBody, t("ui.doctor.failed"), result.detail, true);
    return;
  }
  renderDoctor(result.data);
}

async function openPath(what) {
  els.systemMessage.className = "action-message";
  els.systemMessage.textContent = "";
  const result = await fetchJson(`/ui/api/open?what=${encodeURIComponent(what)}`, { method: "POST" });
  if (result.ok && result.data.opened === true) return;
  els.systemMessage.className = "action-message is-error";
  els.systemMessage.textContent = result.ok ? t("ui.open.missing", { path: result.data.path || "" }) : t("ui.open.failed", { detail: result.detail });
}

// ---------- язык интерфейса ----------

async function changeLanguage(code) {
  els.langSelect.disabled = true;
  const result = await fetchJson(`/ui/api/language?lang=${encodeURIComponent(code)}`, { method: "POST" });
  if (result.ok) {
    globalThis.location?.reload();
    return;
  }
  els.langSelect.disabled = false;
  els.actionMessage.className = "action-message is-error";
  els.actionMessage.textContent = t("ui.lang.failed", { detail: result.detail });
}

// ---------- запуск ----------

function init() {
  els.dayDate.value = state.day;
  els.btnMute.addEventListener("click", () => privacyAction("/privacy/mute?minutes=30"));
  els.btnPause.addEventListener("click", () => privacyAction("/privacy/pause"));
  els.btnResume.addEventListener("click", () => privacyAction("/privacy/unmute"));
  els.dayDate.addEventListener("change", () => setDay(els.dayDate.value));
  els.dayPrev.addEventListener("click", () => setDay(shiftIso(state.day, -1)));
  els.dayNext.addEventListener("click", () => setDay(shiftIso(state.day, 1)));
  els.dayToday.addEventListener("click", () => setDay(todayIso()));
  els.langSelect.addEventListener("change", () => changeLanguage(els.langSelect.value));
  els.btnBatch.addEventListener("click", () => batchAction("start"));
  els.btnBatchStop.addEventListener("click", () => batchAction("stop"));
  els.doctorRun.addEventListener("click", () => runDoctor());
  els.pulseRefresh.addEventListener("click", () => loadPulse());
  els.tailsRefresh.addEventListener("click", () => loadTails());
  els.tailsSource.addEventListener("change", () => {
    state.tailsSource = els.tailsSource.value || "call";
    loadTails();
  });
  els.alertsForm.addEventListener("submit", event => {
    event.preventDefault();
    saveAlerts();
  });
  for (const tab of TABS) document.getElementById(`tab-${tab}`).addEventListener("click", () => setTab(tab));
  for (const [id, what] of Object.entries(OPEN_BUTTONS)) document.getElementById(id).addEventListener("click", () => openPath(what));
  els.searchForm.addEventListener("submit", event => {
    event.preventDefault();
    runSearch();
  });
  const wanted = String(globalThis.location?.hash || "").slice(1);
  if (TABS.includes(wanted) && wanted !== "day") setTab(wanted);
  refreshStatus();
  setInterval(refreshStatus, STATUS_INTERVAL_MS);
  loadDay();
  loadQuality();
}

document.addEventListener("DOMContentLoaded", init);
