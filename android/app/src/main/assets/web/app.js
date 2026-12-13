"use strict";

/* The page is served by the app's own server on 127.0.0.1; this token proves a request is ours. */
const TOKEN = (location.hash.match(/t=([0-9a-f]+)/) || [])[1] || sessionStorage.getItem("ml-token") || "";
if (TOKEN) sessionStorage.setItem("ml-token", TOKEN);
history.replaceState(null, "", "/");

async function api(method, path, body) {
  const res = await fetch("/api/" + path, {
    method,
    headers: { "x-ml-token": TOKEN },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json().catch(() => ({}));
  if (!data.ok) throw new Error(data.error && data.ok === false ? data.error : "Request failed.");
  return data;
}

const $ = (id) => document.getElementById(id);
function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (k === "class") node.className = v;
    else if (k.startsWith("on")) node.addEventListener(k.slice(2), v);
    else node.setAttribute(k, v);
  }
  node.append(...children.filter((c) => c !== null && c !== undefined && c !== false));
  return node;
}
function showError(id, message) {
  const node = $(id);
  node.textContent = message || "";
  node.hidden = !message;
}

/* ── Formatting ── */
function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return "";
  if (bytes < 1048576) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  if (bytes < 1073741824) return `${(bytes / 1048576).toFixed(1)} MB`;
  return `${(bytes / 1073741824).toFixed(2)} GB`;
}
function formatDuration(sec) {
  if (sec == null || !Number.isFinite(sec)) return "";
  const s = Math.max(0, Math.round(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = String(s % 60).padStart(2, "0");
  return h ? `${h}:${String(m).padStart(2, "0")}:${r}` : `${m}:${r}`;
}

/* ── Quality list (same rules as bot/src/downloader.js) ── */
const TIERS = [
  { id: "2160", label: "4K Ultra HD", tag: "2160p", min: 3600, max: 99999 },
  { id: "1440", label: "2K QHD", tag: "1440p", min: 2400, max: 3599 },
  { id: "1080", label: "Full HD", tag: "1080p", min: 1800, max: 2399 },
  { id: "720", label: "HD", tag: "720p", min: 1200, max: 1799 },
  { id: "480", label: "SD", tag: "480p", min: 800, max: 1199 },
  { id: "360", label: "Compact", tag: "360p", min: 580, max: 799 },
];
const isDirect = (f) => !/m3u8|hls/i.test(f.protocol || "");
function sizeOf(f, duration) {
  if (!f) return null;
  if (f.filesize > 0) return f.filesize;
  if (f.filesize_approx > 0) return f.filesize_approx;
  const rate = f.tbr || (f.vbr || 0) + (f.abr || 0);
  return rate > 0 && duration > 0 ? Math.round(((rate * 1000) / 8) * duration) : null;
}
function longEdge(f) {
  const h = Number(f.height || 0);
  const w = Number(f.width || 0);
  if (w && h) return Math.max(w, h);
  return h ? Math.round((h * 16) / 9) : 0;
}
function videoRank(f) {
  const c = String(f.vcodec || "").toLowerCase();
  return [
    isDirect(f) ? 1 : 0,
    f.filesize > 0 ? 1 : 0,
    /^avc1|h264/.test(c) ? 3 : /^vp0?9/.test(c) ? 2 : /^av0?1/.test(c) ? 1 : 0,
    Number(f.tbr || 0),
  ];
}
function compareVideo(a, b) {
  const x = videoRank(a);
  const y = videoRank(b);
  for (let i = 0; i < x.length; i++) if (x[i] !== y[i]) return y[i] - x[i];
  return 0;
}

function buildQualities(info) {
  const formats = info.formats || [];
  const duration = Number(info.duration) || 0;
  const audioOnly = formats.filter((f) => f.vcodec === "none" && f.acodec && f.acodec !== "none");
  const bestAudio = (webm) =>
    [...audioOnly].sort((a, b) => {
      const match = (f) =>
        webm ? f.ext === "webm" || /opus/i.test(f.acodec) : f.ext === "m4a" || /^mp4a|aac/i.test(f.acodec);
      return (
        isDirect(b) - isDirect(a) || match(b) - match(a) || (b.abr || b.tbr || 0) - (a.abr || a.tbr || 0)
      );
    })[0] || null;
  const mp4Audio = bestAudio(false);
  const webmAudio = bestAudio(true) || mp4Audio;
  const streams = formats.filter((f) => f.vcodec && f.vcodec !== "none" && (f.height || f.width));

  // One row for the best stream in [pool], with the audio it will be merged with.
  const videoRow = (pool) => {
    const best = [...pool].sort(compareVideo)[0];
    const muxed = best.acodec && best.acodec !== "none";
    const codec = String(best.vcodec || "");
    const h264 = /^(avc1|h264)/i.test(codec) || (!codec && best.ext === "mp4");
    const webmAudioOk = Boolean(webmAudio && (webmAudio.ext === "webm" || /opus|vorbis/i.test(webmAudio.acodec)));
    const vp9 = best.ext === "webm" || /^vp0?9/i.test(codec);
    const webm = !h264 && vp9 && (muxed ? best.ext === "webm" : webmAudioOk);
    const format = h264 || (!webm && best.ext === "mp4") ? "mp4" : webm ? "webm" : "any";
    const audio = webm ? webmAudio : mp4Audio;
    const video = sizeOf(best, duration);
    const total = video ? (muxed ? video : video + (sizeOf(audio, duration) || 0)) : null;

    return {
      fps: best.fps >= 48 ? Math.round(best.fps) : null,
      size: formatBytes(total),
      downloadType: "video",
      format,
      formatId: best.format_id ? (muxed || !audio?.format_id ? String(best.format_id) : `${best.format_id}+${audio.format_id}`) : null,
    };
  };

  const rows = [];
  for (const tier of TIERS) {
    let pool = streams.filter((f) => {
      const long = longEdge(f);
      return tier.id === "2160" ? long >= 3600 && long <= 4200 : long >= tier.min && long <= tier.max;
    });
    if (tier.id === "2160" && !pool.length) pool = streams.filter((f) => longEdge(f) >= 3600);
    if (pool.length) rows.push({ id: tier.id, label: tier.label, tag: tier.tag, quality: tier.id, ...videoRow(pool) });
  }

  // Smaller than every tier, or a site that gives no sizes: offer the best video there is.
  // Never pick by list position: the first format can be sound only.
  if (!rows.length) {
    rows.push({
      id: "best",
      label: "Original Video",
      tag: info.height ? `${Math.min(2160, info.height)}p` : "Video",
      quality: "2160",
      ...(streams.length
        ? videoRow(streams)
        : { size: formatBytes(info.filesize || info.filesize_approx), downloadType: "video", format: "mp4", formatId: null }),
    });
  }
  const maxHeight = rows[0].id !== "best" ? Number(rows[0].id) : info.height || null;

  rows.push({
    id: "audio",
    label: "MP3 Audio",
    tag: "Best",
    size: formatBytes(duration ? Math.round(30625 * duration) + 150000 : sizeOf(mp4Audio, duration)),
    downloadType: "audio",
    format: "mp3",
    quality: "best",
  });
  if (info.thumbnail) {
    rows.push({ id: "thumbnail", label: "Thumbnail", tag: "Image", downloadType: "thumbnail", format: "jpg", quality: "best" });
  }
  return { rows, maxHeight };
}

/* ── Navigation ── */
const TABS = ["home", "saved", "about"];
const ACTIVE = ["queued", "downloading", "retrying", "postprocessing", "saving"]; // job states still under way
const tabButtons = [...document.querySelectorAll("[data-tab]")];
const markTab = (index) => tabButtons.forEach((b, i) => b.classList.toggle("on", i === index));

/* The glass lens under the tabs. CSS animates it off the main thread, so page work can't stall it. */
const lens = (() => {
  const node = document.querySelector(".blob");
  let x = 0, held = false;
  const draw = () => (node.style.transform = `translateX(${x * 100}%) scale(${held ? 1.1 : 1})`);
  return {
    go(position) { x = position; draw(); },
    hold(on) { held = on; draw(); },
  };
})();
let view = "";
/* The Lick tab keeps what was opened on it (a video or a playlist) until "New link" or Back. */
let homeView = "home";
let homeScroll = 0;
const tabOf = (name) => (name === "result" || name === "playlist" ? "home" : name);
function show(name) {
  if (view === name) return;
  const returning = name === homeView && name !== "home" && TABS.includes(view);
  if (view === homeView) homeScroll = window.scrollY;
  if (name === "result" || name === "playlist") homeView = name;
  // Screens slide in from the side their tab is on; a result rises from below.
  const from = TABS.indexOf(tabOf(view));
  const to = TABS.indexOf(tabOf(name));
  const main = $("main").style;
  const sideways = from >= 0 && to >= 0 && from !== to;
  main.setProperty("--enter-x", sideways ? `${to > from ? 28 : -28}px` : "0px");
  main.setProperty("--enter-y", sideways ? "0px" : "10px");
  view = name;
  for (const node of document.querySelectorAll(".view")) node.hidden = node.id !== `view-${name}`;
  $("tabs").hidden = name === "setup";
  const tab = tabOf(name);
  const index = TABS.indexOf(tab);
  if (index >= 0) {
    lens.go(index);
    markTab(index);
    for (const b of tabButtons) {
      if (b.dataset.tab === tab) b.setAttribute("aria-current", "page");
      else b.removeAttribute("aria-current");
    }
  }
  window.scrollTo(0, returning ? homeScroll : 0);
  if (tab === "home") pollJobs();
  if (returning && name === "playlist" && current.rows.length) checkSaved();
  if (name === "saved") loadHistory();
  if (name === "about") loadVersions();
  if (name === "about") loadParallel();
  if (name === "saved" || name === "about") loadFolder();
}
/* Android back button: returns true when the page used it. */
window.onBack = () => {
  if (!$("offer").hidden) {
    $("offer").hidden = true;
    return true;
  }
  if (isSubView()) {
    leaveResult();
    show("home");
    return true;
  }
  if (view === "saved" || view === "about") {
    show(homeView);
    return true;
  }
  return false;
};

/* ── First launch ── */
let setupTimer = null;
function renderSetup(s) {
  $("parts").replaceChildren(
    ...s.parts.map((p) =>
      el("li", {}, el("span", {}, p.name, el("small", {}, p.from)), el("b", p.ok ? { class: "ok" } : {}, p.ok ? "Ready" : "Needed")),
    ),
  );
  const working = s.phase === "working";
  $("setup-progress").hidden = !working;
  $("setup-go").disabled = working;
  $("setup-go").textContent = working ? "Setting up…" : s.phase === "error" ? "Try again" : "Download and set up";
  showError("setup-error", s.phase === "error" ? s.error : "");
  const ratio = s.total > 0 ? Math.min(1, s.done / s.total) : 0;
  $("setup-step").textContent = s.step;
  $("setup-pct").textContent = s.total > 0 ? `${formatBytes(s.done) || "0 KB"} / ${formatBytes(s.total)}` : "";
  $("setup-fill").style.transform = `translateX(${s.total > 0 ? ratio * 100 - 100 : 0}%)`;
  $("setup-fill").parentElement.classList.toggle("skeleton", working && !s.total);
  $("setup-size").textContent = `About ${Math.round(s.downloadSize / 1e6)} MB, once. ${formatBytes(s.freeBytes)} free on this phone.`;
}
async function pollSetup() {
  clearTimeout(setupTimer);
  const s = await api("GET", "setup");
  if (view === "setup") renderSetup(s);
  if (view === "about") renderVersions(s);
  if (s.phase === "working") setupTimer = setTimeout(pollSetup, 400);
  else if (s.ready && view === "setup") {
    show("home");
    takeShared();
  }
}
$("setup-go").addEventListener("click", async () => {
  await api("POST", "setup", {});
  pollSetup();
});

/* ── Settings ── */
function showFolder({ name }) {
  $("folder-name").textContent = name;
  $("folder-hint").textContent = name;
}
const loadFolder = async () => showFolder(await api("GET", "folder"));
window.onFolder = loadFolder; // the system picker has closed
$("folder-pick").addEventListener("click", () => api("POST", "folder/pick"));

const parallelButtons = [...$("parallel").children];
const showParallel = ({ count }) =>
  parallelButtons.forEach((b, i) => b.setAttribute("aria-pressed", String(i + 1 === count)));
const loadParallel = async () => showParallel(await api("GET", "parallel"));
parallelButtons.forEach((b, i) =>
  b.addEventListener("click", async () => showParallel(await api("POST", "parallel", { count: i + 1 }))));
let updating = false;
let latest = null; // result of the last check for updates
let shownVersions = "";
function renderVersions(s) {
  const state = JSON.stringify([s.phase, s.step, s.error, s.appVersion, s.ytdlpVersion, latest, updating]);
  if (state === shownVersions) return;
  shownVersions = state;
  const working = s.phase === "working";
  const app = latest?.app;
  $("versions").replaceChildren(
    el("li", {}, el("span", {}, "Media Licker", el("small", {}, s.appVersion)),
      el("b", app && !app.newer ? { class: "ok" } : {}, app ? (app.newer ? `${app.latest} available` : "Up to date") : "")),
  );
  $("get-app").hidden = !latest?.app.newer;
  $("get-app").textContent = latest?.app.newer ? `Get Media Licker ${latest.app.latest}` : "";
  if (updating && !working) {
    updating = false;
    if (s.phase !== "error") latest.ytdlp.newer = false;
    $("update-note").textContent = s.phase === "error" ? s.error : "The downloader is up to date.";
  }
}
async function loadVersions() {
  renderVersions(await api("GET", "setup"));
}
$("check").addEventListener("click", async () => {
  $("check").disabled = true;
  $("check").textContent = "Checking…";
  try {
    latest = await api("GET", "updates");
    $("update-note").textContent = latest.app.newer ? "A new version is ready." : "You have the latest version.";
    await loadVersions();
    // The part that reads the sites changes often, so a check brings it up to date by itself.
    if (latest.ytdlp.newer) {
      await api("POST", "setup", { update: true });
      $("update-note").textContent = "Updating the downloader…";
      updating = true;
      pollSetup();
    }
  } catch (err) {
    $("update-note").textContent = err.message;
  }
  $("check").disabled = false;
  $("check").textContent = "Check for updates";
});
$("get-app").addEventListener("click", () => api("POST", "open-url", { url: latest.app.url }));
$("share-app").addEventListener("click", () => api("POST", "share-app", {}));
for (const b of document.querySelectorAll("[data-link]")) {
  b.addEventListener("click", () => api("POST", "open-url", { url: b.dataset.link }));
}

/* ── Link box ── */
function findLink(text) {
  const m = String(text || "").match(/https?:\/\/\S+/);
  if (!m) return null;
  try {
    return new URL(m[0]).hostname.includes(".") ? m[0] : null;
  } catch {
    return null;
  }
}
$("form").addEventListener("submit", (e) => {
  e.preventDefault();
  const url = findLink($("url").value);
  if (!url) return showError("home-error", "Please enter a valid http:// or https:// media link.");
  openLink(url);
});
$("url").addEventListener("paste", (e) => {
  const url = findLink(e.clipboardData.getData("text"));
  if (url) {
    e.preventDefault();
    openLink(url);
  }
});
$("url").addEventListener("input", () => showError("home-error", ""));
$("paste").addEventListener("click", async () => {
  const { text } = await api("GET", "clipboard");
  const url = findLink(text);
  if (url) openLink(url);
  else showError("home-error", "There is no link on your clipboard.");
});
$("back").addEventListener("click", () => window.onBack());
$("retry").addEventListener("click", () => openLink(current.url));

/* ── Qualities for one link ── */
const current = { url: "", info: null, rows: [], jobs: {}, token: 0 };
let probeTimer = null;

function probeMessage(s) {
  if (s < 4) return "Inspecting your link…";
  if (s < 10) return "Reading the available qualities…";
  if (s < 20) return "Measuring exact file sizes…";
  if (s < 40) return "Some sites take a little longer…";
  return "Still working, hang tight…";
}
const isSubView = () => view === "result" || view === "playlist";
/* A YouTube link that names a playlist. Mixes are endless, and Watch later needs a sign-in. */
function playlistOf(url) {
  try {
    const u = new URL(url);
    const list = u.searchParams.get("list");
    if (!/^(?:[\w-]+\.)*(?:youtube\.com|youtu\.be)$/i.test(u.hostname) || !list || /^(RD|WL|LL)/.test(list)) return null;
    return { url: `https://www.youtube.com/playlist?list=${encodeURIComponent(list)}`, only: u.pathname === "/playlist" };
  } catch {
    return null;
  }
}
function leaveResult() {
  homeView = "home";
  current.token++;
  clearInterval(probeTimer);
  $("url").value = "";
}
async function openLink(url) {
  const list = playlistOf(url);
  if (list?.only) return openPlaylist(list.url);
  $("whole-list").hidden = !list;
  const token = ++current.token;
  $("offer").hidden = true;
  Object.assign(current, { url, info: null, rows: [], jobs: {} });
  $("url").value = url;
  $("url").blur();
  showError("home-error", "");
  showError("result-error", "");
  $("retry").hidden = true;
  $("qualities").replaceChildren();
  $("kinds").hidden = $("clip").hidden = true;
  $("pills").replaceChildren();
  $("title").textContent = url;
  $("thumb").className = "thumb skeleton";
  $("thumb").replaceChildren();
  $("probe").hidden = false;
  const quick = quickThumb(url);
  if (quick) showThumb(quick);
  show("result");
  preview(url, token);

  const started = Date.now();
  const tick = () => {
    const s = Math.floor((Date.now() - started) / 1000);
    $("probe-msg").textContent = probeMessage(s);
    $("probe-time").textContent = `${s}s`;
  };
  tick();
  clearInterval(probeTimer);
  probeTimer = setInterval(tick, 1000);

  try {
    const { info } = await api("POST", "probe", { url });
    if (token !== current.token) return;
    renderResult(info);
  } catch (err) {
    if (token !== current.token) return;
    if (!$("thumb").querySelector("img")) {
      noThumb("No preview");
    }
    showError("result-error", err.message);
    $("retry").hidden = false;
  }
  clearInterval(probeTimer);
  $("probe").hidden = true;
}

function noThumb(text) {
  $("thumb").className = "thumb none";
  $("thumb").textContent = text;
}
function showThumb(src) {
  const img = el("img", { src: src.replace(/^http:/, "https:"), alt: "" });
  img.addEventListener("error", () => noThumb("No thumbnail"));
  img.addEventListener("load", () => $("thumb").classList.remove("skeleton"));
  $("thumb").className = "thumb skeleton";
  $("thumb").replaceChildren(img);
}
/* YouTube thumbnails have a fixed address, so they need no lookup at all. */
function quickThumb(url) {
  const m = url.match(/(?:youtu\.be\/|youtube\.com\/(?:watch\?(?:[^#]*&)?v=|shorts\/|live\/|embed\/))([\w-]{11})/);
  return m && `https://i.ytimg.com/vi/${m[1]}/hqdefault.jpg`;
}
/* Title and picture from the site itself, usually seconds before the qualities are ready. */
async function preview(url, token) {
  try {
    const { preview } = await api("POST", "preview", { url });
    if (token !== current.token || current.info) return;
    if (preview.title) $("title").textContent = preview.title;
    if (preview.thumbnail && !$("thumb").querySelector("img")) showThumb(preview.thumbnail);
  } catch {
    /* the full lookup reports problems */
  }
}

function renderResult(info) {
  current.info = info;
  const { rows, maxHeight } = buildQualities(info);
  current.rows = rows;
  $("title").textContent = info.title || "Untitled";
  // A preview picture already on screen stays; swapping it would only flicker.
  if (!$("thumb").querySelector("img")) {
    $("thumb").className = "thumb";
    if (info.thumbnail) showThumb(info.thumbnail);
    else noThumb("No thumbnail");
  }
  $("pills").replaceChildren(
    ...[info.extractor_key, formatDuration(info.duration), maxHeight && `Max ${maxHeight >= 2160 ? "4K (2160p)" : `${maxHeight}p`}`]
      .filter(Boolean)
      .map((t) => el("span", {}, t)),
  );
  $("qualities").replaceChildren(...rows.map(qualityRow));
  $("kinds").hidden = false;
  $("clip").hidden = false;
  $("clip").open = false;
  $("clip-start").value = $("clip-end").value = "";
  showKind("all");
}

/* ── Clip a part ── Same reading of times as Clip.kt. */
function parseTime(text) {
  const parts = text.split(/[:.]/);
  if (parts.length > 3 || !parts.every((p) => /^\d{1,5}$/.test(p))) return null;
  return parts.reduce((total, p) => total * 60 + Number(p), 0);
}
function readClip(duration) {
  const from = $("clip-start").value.trim();
  const to = $("clip-end").value.trim();
  if (!from && !to) return {};
  const start = from ? parseTime(from) : 0;
  if (start === null) throw new Error("Write the start like 1:30.");
  let end = to ? parseTime(to) : duration || undefined;
  if (end === null) throw new Error("Write the end like 1:30.");
  if (duration) {
    if (start >= duration) throw new Error(`The video is only ${formatDuration(duration)} long.`);
    end = Math.min(end, Math.floor(duration));
  }
  if (end <= start) throw new Error("The clip must end after it starts.");
  return { clipStart: start, clipEnd: end };
}
/* New times make the rows offer a new download. */
for (const id of ["clip-start", "clip-end"]) {
  $(id).addEventListener("input", () => {
    showError("result-error", "");
    current.jobs = {};
    $("qualities").replaceChildren(...current.rows.map(qualityRow));
    showKind(kindButtons.find((b) => b.getAttribute("aria-pressed") === "true")?.dataset.kind || "all");
  });
}

/* All, only video or only audio. Rows are hidden, not rebuilt, so progress bars carry on. */
const kindButtons = [...document.querySelectorAll("[data-kind]")];
function showKind(kind) {
  [...$("qualities").children].forEach((row, i) => (row.hidden = kind !== "all" && current.rows[i].downloadType !== kind));
  for (const b of kindButtons) b.setAttribute("aria-pressed", String(b.dataset.kind === kind));
}
kindButtons.forEach((b) => b.addEventListener("click", () => showKind(b.dataset.kind)));

function qualityRow(opt, i) {
  const action = el("button", { type: "button", class: "btn primary" }, "Download");
  const fill = el("i");
  const stage = el("span");
  const pct = el("span", { class: "mono" });
  const bytes = el("span");
  const speed = el("span");
  const error = el("p", { class: "error", hidden: "" });
  const progress = el(
    "div",
    { class: "progress", hidden: "" },
    el("div", { class: "progress-head" }, stage, pct),
    el("div", { class: "track" }, fill),
    el("div", { class: "stats mono" }, bytes, speed),
  );
  const node = el(
    "div",
    { class: "row" },
    el(
      "div",
      { class: "row-top" },
      el(
        "div",
        {},
        el("div", { class: "row-name" }, opt.label),
        el(
          "div",
          { class: "tags mono" },
          el("span", opt.id === "2160" ? { class: "k4" } : {}, opt.tag + (opt.fps ? ` ${opt.fps}fps` : "")),
          el("span", {}, opt.format === "any" ? "ORIGINAL" : opt.format.toUpperCase()),
          opt.size && el("span", { class: "size" }, opt.size),
        ),
      ),
      action,
    ),
    progress,
    error,
  );
  node.style.animationDelay = `${i * 45}ms`;

  opt.update = (job) => {
    const active = ACTIVE.includes(job.status);
    node.classList.add("active");
    progress.hidden = job.status === "error" || job.status === "canceled";
    const v = jobView(job);
    stage.textContent = v.stage;
    pct.textContent = `${v.percent}%`;
    fill.style.transform = `translateX(${v.percent - 100}%)`;
    bytes.textContent = v.bytes;
    speed.textContent = v.speed;
    error.textContent = job.error || "";
    error.hidden = job.status !== "error";
    action.disabled = false;
    action.className = active ? "btn danger" : "btn primary";
    action.textContent = active ? "Cancel" : job.status === "completed" ? "Open" : "Download";
    opt.job = job;
  };

  action.addEventListener("click", async () => {
    const job = opt.job;
    showError("result-error", "");
    try {
      if (job && ACTIVE.includes(job.status)) {
        await api("POST", `jobs/${job.id}/cancel`);
        pollJobs();
      } else if (job?.status === "completed") {
        await api("POST", `history/${job.id}/open`);
      } else {
        action.disabled = true;
        const clip = opt.downloadType === "thumbnail" ? {} : readClip(current.info.duration);
        const { job: created } = await api("POST", "jobs", {
          ...clip,
          url: current.url,
          downloadType: opt.downloadType,
          format: opt.format,
          quality: opt.quality,
          formatId: opt.formatId || "",
          label: opt.downloadType === "video" ? `${opt.tag} ${opt.format === "any" ? "video" : opt.format.toUpperCase()}` : opt.label,
          title: current.info.title || "",
          thumbnail: (current.info.thumbnail || "").replace(/^http:/, "https:"),
        });
        current.jobs[opt.id] = created.id;
        opt.update(created);
        show("saved"); // progress lives there
      }
    } catch (err) {
      action.disabled = false;
      showError("result-error", err.message);
    }
  });
  return node;
}

/* ── Playlists ── */
let quality = "720";
let folder = "";

async function openPlaylist(url) {
  const token = ++current.token;
  clearInterval(probeTimer);
  $("offer").hidden = true;
  Object.assign(current, { url, info: null, rows: [], jobs: {} });
  $("url").value = url;
  $("url").blur();
  showError("home-error", "");
  showError("pl-error", "");
  $("pl-retry").hidden = true;
  $("pl-body").hidden = true;
  $("pl-title").textContent = "";
  $("pl-title").className = "media-title skeleton ghost-title";
  $("pl-cover").className = "thumb skeleton";
  $("pl-cover").replaceChildren();
  $("pl-ghost").replaceChildren(...Array.from({ length: 4 }, () =>
    el("div", { class: "pl-row" }, el("i", { class: "skeleton" }), el("span", {}, el("i", { class: "skeleton" }), el("i", { class: "skeleton" })))));
  $("pl-ghost").hidden = false;
  $("pl-pills").replaceChildren();
  $("pl-probe").hidden = false;
  $("pl-cover").hidden = false;
  const started = Date.now();
  const tick = () => {
    const s = Math.floor((Date.now() - started) / 1000);
    $("pl-msg").textContent = s < 15 ? "Reading the playlist…" : "YouTube is slow to answer, still trying…";
    $("pl-time").textContent = `${s}s`;
  };
  tick();
  probeTimer = setInterval(tick, 1000);
  show("playlist");
  playlistCover(url, token);
  try {
    const { playlist } = await api("POST", "playlist", { url });
    if (token !== current.token) return;
    renderPlaylist(playlist);
  } catch (err) {
    if (token !== current.token) return;
    showError("pl-error", err.message);
    $("pl-retry").hidden = false;
    plTitle($("pl-title").textContent || "Playlist");
    if (!$("pl-cover").querySelector("img")) $("pl-cover").hidden = true;
  }
  $("pl-ghost").hidden = true;
  clearInterval(probeTimer);
  $("pl-probe").hidden = true;
}

function plTitle(text) {
  $("pl-title").className = "media-title";
  $("pl-title").textContent = text;
}
function showCover(src) {
  const img = el("img", { alt: "" });
  img.addEventListener("load", () => $("pl-cover").classList.remove("skeleton"));
  img.src = src;
  $("pl-cover").replaceChildren(img);
}
/* The site names the playlist and its cover in about a second, long before the list is read. */
async function playlistCover(url, token) {
  try {
    const { preview } = await api("POST", "preview", { url });
    if (token !== current.token) return;
    if (preview.title) plTitle(preview.title);
    if (preview.thumbnail && !$("pl-cover").querySelector("img")) showCover(preview.thumbnail);
  } catch {
    /* the listing reports problems */
  }
}

function renderPlaylist(list) {
  folder = list.title;
  plTitle(list.title);
  if (!$("pl-cover").querySelector("img")) showCover(list.entries[0].thumbnail.replace("mqdefault", "hqdefault"));
  const shown = list.entries.length;
  $("pl-pills").replaceChildren(
    ...[list.uploader, `${list.total} videos`, shown < list.total && `${shown} can be saved here`]
      .filter(Boolean)
      .map((t) => el("span", {}, t)),
  );
  current.rows = list.entries.map(playlistRow);
  $("pl-items").replaceChildren(...current.rows.map((r) => r.node));
  $("pl-body").hidden = false;
  showQuality(quality);
}

const plLabel = () => (quality === "mp3" ? "MP3 Audio" : `${quality}p MP4`);
let plan = { ready: false, rate: 0, free: 0 };
let anyway = false; // a second tap downloads more than the phone has room for
/* Which of these are already on the phone at this quality, and how much room is left. */
async function checkSaved() {
  const { rows } = current;
  const label = plLabel();
  plan.ready = false;
  refreshPlaylist();
  try {
    const answer = await api("POST", "plan", { urls: rows.map((r) => r.entry.url), label });
    if (rows !== current.rows || label !== plLabel()) return;
    plan = { ...answer, ready: true };
    rows.forEach((row, i) => {
      if (answer.have[i] === row.have) return;
      row.have = answer.have[i];
      row.box.checked = !row.have; // only new videos are fetched; tick one to save it again
      if (!row.job) row.paint();
    });
  } catch (err) {
    showError("pl-error", err.message);
    plan = { ready: true, rate: 0, free: 0 };
  }
  refreshPlaylist();
}

function playlistRow(entry, i) {
  const box = el("input", { type: "checkbox" });
  box.checked = true;
  box.addEventListener("change", () => {
    anyway = false;
    refreshPlaylist();
  });
  const meta = el("small", { class: "mono" }, formatDuration(entry.duration));
  const picture = el("img", { alt: "", loading: "lazy" });
  const frame = el("i", { class: "pl-thumb skeleton" }, picture);
  picture.addEventListener("load", () => frame.classList.remove("skeleton"));
  picture.src = entry.thumbnail;
  const node = el("label", { class: "pl-row" }, box, frame,
    el("span", {}, el("b", {}, entry.title), meta));
  const row = { id: `p${i}`, entry, box, node, job: null, have: false };
  row.paint = () => {
    meta.textContent = row.have ? "Already saved" : formatDuration(entry.duration);
    meta.className = `mono ${row.have ? "done" : ""}`;
  };
  node.style.setProperty("--i", Math.min(i, 8)); // only the rows on screen arrive in turn
  row.update = (job) => {
    row.job = job;
    meta.textContent = {
      queued: "Waiting…",
      retrying: job.limited ? "YouTube asked to slow down…" : "Connection lost, retrying…",
      downloading: `Downloading ${Math.round(job.percent || 0)}%`,
      postprocessing: "Merging…",
      saving: "Saving…",
      completed: "Saved",
      canceled: "Cancelled",
      error: job.error || "Failed",
    }[job.status];
    meta.className = `mono ${job.status === "completed" ? "done" : job.status === "error" ? "bad" : ""}`;
  };
  return row;
}

/* Ticked videos that are neither saved nor on their way. */
const waiting = () => current.rows.filter((r) => r.box.checked && !["completed", ...ACTIVE].includes(r.job?.status));
const running = () => current.rows.filter((r) => ACTIVE.includes(r.job?.status));
let queuing = false;
function refreshPlaylist() {
  const ticked = current.rows.filter((r) => r.box.checked).length;
  const fresh = current.rows.filter((r) => !r.have).length;
  const saved = current.rows.filter((r) => r.job?.status === "completed").length;
  $("pl-count").textContent = `${ticked} of ${current.rows.length} selected${saved ? ` · ${saved} saved` : ""}`;
  $("pl-toggle").textContent = allPicked() ? "Select none" : "Select all";
  const busy = running().length;
  const next = waiting().length;
  const go = $("pl-go");
  go.disabled = queuing || (!busy && (!next || !plan.ready));
  const need = plan.rate * waiting().reduce((sum, r) => sum + (r.entry.duration || 600), 0);
  const short = Boolean(plan.ready && plan.rate && need > plan.free - 200e6);
  const space = $("pl-space");
  space.hidden = busy > 0 || !next || !plan.ready || !plan.rate;
  space.className = short ? "error" : "fine";
  space.textContent = !short
    ? `About ${formatBytes(need)} · ${formatBytes(plan.free)} free`
    : need > plan.free
      ? `Needs about ${formatBytes(need)}, you have ${formatBytes(plan.free)} free.`
      : `Needs about ${formatBytes(need)} of your ${formatBytes(plan.free)}. The phone would be nearly full.`;
  go.className = busy ? "btn danger wide" : "btn primary wide";
  const failed = next && waiting().every((r) => r.job?.status === "error");
  go.textContent = queuing ? "Adding to the queue…" : busy ? `Cancel ${busy} left` : next
    ? failed ? `Retry ${next} failed` : short && anyway ? "Download anyway" : `Download ${next} ${quality === "mp3" ? "MP3" : "video"}${next === 1 ? "" : "s"}`
    : ticked || !fresh ? "All saved" : "Select videos";
  go.dataset.short = short ? "1" : "";
}
/* "All" means all that are new; if there is nothing new, everything. */
function allPicked() {
  const fresh = current.rows.filter((r) => !r.have);
  return (fresh.length ? fresh : current.rows).every((r) => r.box.checked);
}

const qualityButtons = [...document.querySelectorAll("[data-q]")];
function showQuality(q) {
  quality = q;
  for (const b of qualityButtons) b.setAttribute("aria-pressed", String(b.dataset.q === q));
  anyway = false;
  if (current.rows.length) checkSaved();
}
qualityButtons.forEach((b) => b.addEventListener("click", () => showQuality(b.dataset.q)));
$("pl-toggle").addEventListener("click", () => {
  const all = !allPicked();
  const fresh = current.rows.some((r) => !r.have);
  current.rows.forEach((r) => (r.box.checked = all && !(fresh && r.have)));
  anyway = false;
  refreshPlaylist();
});
$("pl-go").addEventListener("click", async () => {
  showError("pl-error", "");
  const busy = running();
  const { jobs } = current; // stays with this playlist even if another link is opened meanwhile
  if (!busy.length && $("pl-go").dataset.short && !anyway) {
    anyway = true;
    return refreshPlaylist();
  }
  anyway = false;
  const audio = quality === "mp3";
  const choice = {
    downloadType: audio ? "audio" : "video",
    format: audio ? "mp3" : "mp4",
    quality: audio ? "best" : quality,
    formatId: "",
    label: plLabel(),
    folder,
  };
  const chosen = waiting();
  queuing = true;
  refreshPlaylist();
  try {
    if (busy.length) await Promise.all(busy.map((r) => api("POST", `jobs/${r.job.id}/cancel`)));
    else {
      for (const r of chosen) {
        const { job } = await api("POST", "jobs", { ...choice, url: r.entry.url, title: r.entry.title, thumbnail: r.entry.thumbnail });
        jobs[r.id] = job.id;
        r.update(job);
        if (r === chosen[0]) show("saved");
      }
    }
  } catch (err) {
    showError("pl-error", err.message);
  }
  queuing = false;
  pollJobs(); // the Files page may hold the rest of the queue by now
  await null;
  refreshPlaylist();
});
$("pl-back").addEventListener("click", () => window.onBack());
$("pl-retry").addEventListener("click", () => openPlaylist(current.url));
$("whole-list").addEventListener("click", () => openPlaylist(playlistOf(current.url).url));

/* ── Jobs ── */
function jobView(job) {
  const percent = job.status === "completed" ? 100 : Math.round(job.percent || 0);
  const stage = {
    queued: "Waiting for a free slot…",
    retrying: "Connection lost, retrying…",
    downloading: "Downloading…",
    postprocessing: "Merging on your phone…",
    saving: "Saving to Downloads…",
    completed: "Saved to your phone",
    canceled: "Cancelled",
    error: "Download stopped",
  }[job.status];
  const running = job.status === "downloading";
  return {
    stage: job.limited ? "YouTube asked to slow down, waiting…" : stage,
    percent,
    bytes: running && job.total ? `${formatBytes(job.downloaded)} / ${formatBytes(job.total)}` : "",
    speed: running && job.speed ? `${formatBytes(job.speed)}/s` : "",
  };
}

const cards = new Map();
function jobCard(job) {
  let card = cards.get(job.id);
  if (!card) {
    const stage = el("span");
    const pct = el("span", { class: "mono" });
    const fill = el("i");
    const speed = el("div", { class: "card-meta mono" });
    const error = el("p", { class: "error", hidden: "" });
    const action = el("button", { type: "button", class: "btn" });
    const title = el("div", { class: "card-title" }, job.title);
    const node = el(
      "article",
      { class: "card-surface card" },
      el("div", { class: "card-top" }, thumbOf(job), el("div", {}, title, el("div", { class: "card-meta mono" }, job.label))),
      el("div", { class: "progress" }, el("div", { class: "progress-head" }, stage, pct), el("div", { class: "track" }, fill), speed),
      error,
      el("div", { class: "card-actions" }, action),
    );
    action.addEventListener("click", async () => {
      const latest = card.job;
      const active = latest.status !== "error";
      await api("POST", active ? `jobs/${latest.id}/cancel` : `history/${latest.id}/forget`);
      pollJobs();
    });
    card = { node, stage, pct, fill, speed, error, action, job };
    cards.set(job.id, card);
  }
  card.job = job;
  const v = jobView(job);
  card.stage.textContent = v.stage;
  card.pct.textContent = `${v.percent}%`;
  card.fill.style.transform = `translateX(${v.percent - 100}%)`;
  card.speed.textContent = [v.bytes, v.speed].filter(Boolean).join(" · ");
  card.error.textContent = job.error || "";
  card.error.hidden = !job.error;
  card.action.textContent = job.status === "error" ? "Dismiss" : "Cancel";
  card.action.className = job.status === "error" ? "btn" : "btn danger";
  return card.node;
}
function thumbOf(item) {
  const placeholder = () => el("span", { class: "card-thumb" }, item.type === "audio" ? "MP3" : item.type === "thumbnail" ? "JPG" : "VID");
  if (!item.thumbnail) return placeholder();
  const img = el("img", { class: "card-thumb", src: item.thumbnail, alt: "" });
  img.addEventListener("error", () => img.replaceWith(placeholder()));
  return img;
}
/* Only touch the DOM when the set of cards changes, so progress bars glide instead of restarting. */
function syncList(container, nodes) {
  if (nodes.length === container.children.length && nodes.every((n, i) => container.children[i] === n)) return;
  container.replaceChildren(...nodes);
}

// Two taps, so one stray touch cannot throw away a long queue.
let cancelArmed = null;
function disarmCancelAll() {
  clearTimeout(cancelArmed);
  cancelArmed = null;
  $("cancel-all").textContent = "Cancel all";
}
$("cancel-all").addEventListener("click", async () => {
  if (!cancelArmed) {
    $("cancel-all").textContent = "Tap again to confirm";
    cancelArmed = setTimeout(disarmCancelAll, 3000);
    return;
  }
  disarmCancelAll();
  await api("POST", "jobs/all/cancel");
  pollJobs();
});

let jobTimer = null;
let finished = new Set();
async function pollJobs() {
  clearTimeout(jobTimer);
  const { jobs } = await api("GET", "jobs");
  const byId = new Map(jobs.map((j) => [j.id, j]));
  for (const opt of current.rows) {
    const job = byId.get(current.jobs[opt.id]);
    if (job) opt.update(job);
  }
  if (view === "playlist" && current.rows.length) refreshPlaylist();
  const rank = (j) => (j.status === "error" ? 2 : j.status === "queued" ? 1 : 0);
  const pending = jobs.filter((j) => [...ACTIVE, "error"].includes(j.status))
    .sort((a, b) => rank(a) - rank(b) || a.created - b.created);
  const active = pending.filter((j) => j.status !== "error");
  // Each card exists once, so it is shown in whichever list is on screen.
  syncList($(view === "saved" ? "saved-jobs" : "home-jobs"), pending.map(jobCard));
  $("badge").hidden = !active.length;
  $("badge").textContent = active.length;
  $("dl-row").hidden = !pending.length;
  $("cancel-all").hidden = active.length < 2;
  if (active.length < 2) disarmCancelAll();
  $("dl-head").textContent = active.length ? `Downloading ${active.length}` : "Not finished";
  $("done-head").hidden = !pending.length;
  const done = jobs.filter((j) => j.status === "completed" && !finished.has(j.id));
  if (done.length) {
    done.forEach((j) => finished.add(j.id));
    if (view === "saved") loadHistory();
  }
  if (active.length) jobTimer = setTimeout(pollJobs, 600);
}

/* ── Saved ── */
let shownHistory = "";
async function loadHistory() {
  showError("saved-error", "");
  const { items } = await api("GET", "history");
  pollJobs();
  const state = JSON.stringify(items);
  if (state === shownHistory) return;
  shownHistory = state;
  files = items;
  renderHistory();
}

let files = [];
let fileKind = "all";
const kindOf = (item) => (item.mime.startsWith("video/") ? "video" : item.mime.startsWith("audio/") ? "audio" : "image");
/* The saved files that match the search and the chip, in the chosen order. */
function shownFiles() {
  const words = $("search").value.toLowerCase().split(/\s+/).filter(Boolean);
  const order = {
    new: (a, b) => b.time - a.time,
    name: (a, b) => a.title.localeCompare(b.title, undefined, { numeric: true }),
    size: (a, b) => b.size - a.size,
  }[$("sort").value];
  return files
    .filter((f) => fileKind === "all" || kindOf(f) === fileKind)
    .filter((f) => words.every((w) => `${f.title} ${f.label}`.toLowerCase().includes(w)))
    .sort(order);
}

function fileCard(item) {
  const kind = kindOf(item);
  const run = async (name, body) => {
    showError("saved-error", "");
    try {
      await api("POST", `history/${item.id}/${name}`, body);
      if (name === "delete") loadHistory();
    } catch (err) {
      showError("saved-error", err.message);
      window.scrollTo({ top: 0, behavior: "smooth" });
    }
  };
  // Previous and next in the player follow the list as it is on screen.
  const play = () => run("play", { queue: shownFiles().filter((f) => kindOf(f) === kind).map((f) => f.id) });
  let armed = null; // deleting cannot be undone, so it takes a second tap
  const remove = el("button", { type: "button", class: "btn" }, "Delete");
  remove.addEventListener("click", () => {
    if (armed) {
      clearTimeout(armed);
      return run("delete");
    }
    remove.textContent = "Confirm";
    remove.className = "btn danger";
    armed = setTimeout(() => {
      armed = null;
      remove.textContent = "Delete";
      remove.className = "btn";
    }, 3000);
  });
  return el(
    "article",
    { class: "card-surface card" },
    el("div", { class: "card-top" }, thumbOf(item),
      el("div", {}, el("div", { class: "card-title" }, item.title),
        el("div", { class: "card-meta mono" }, [item.label, formatBytes(item.size)].filter(Boolean).join(" · ")))),
    el("div", { class: "card-actions" },
      kind === "image"
        ? el("button", { type: "button", class: "btn primary", onclick: () => run("open") }, "Open")
        : el("button", { type: "button", class: "btn primary", onclick: play }, "Play"),
      el("button", { type: "button", class: "btn", onclick: () => run("share") }, "Share"),
      remove),
  );
}

function renderHistory() {
  $("find").hidden = !files.length;
  if (!files.length) {
    $("history").replaceChildren(
      el("div", { class: "card-surface empty" }, "No files yet. Paste a link and your downloads will show up here.",
        el("button", { type: "button", class: "btn primary", onclick: () => (leaveResult(), show("home")) }, "Paste a link")),
    );
    return;
  }
  const shown = shownFiles();
  $("history").replaceChildren(
    ...(shown.length ? shown.map(fileCard) : [el("div", { class: "card-surface empty" }, "Nothing matches that.")]),
  );
}
$("search").addEventListener("input", renderHistory);
$("sort").addEventListener("change", renderHistory);
const fileButtons = [...document.querySelectorAll("[data-files]")];
fileButtons.forEach((b) =>
  b.addEventListener("click", () => {
    fileKind = b.dataset.files;
    for (const other of fileButtons) other.setAttribute("aria-pressed", String(other === b));
    renderHistory();
  }),
);

/* ── Links shared from other apps ── */
async function takeShared() {
  if (view === "setup") return;
  const { url, files } = await api("GET", "shared");
  if (url) openLink(url);
  else if (files) show("saved"); // opened from a download notification
}
window.onShared = takeShared;

/* ── A link already copied when the app is opened: ask before using it ── */
async function offerCopied() {
  if (view === "" || view === "setup") return;
  const token = current.token;
  const { url } = await api("GET", "copied");
  // Dropped if another link was opened meanwhile, or this one is already on screen.
  if (!url || token !== current.token || (homeView !== "home" && (playlistOf(url)?.url ?? url) === current.url)) return;
  $("offer-url").textContent = url;
  $("offer").hidden = false;
}
window.onFocused = () => {
  offerCopied();
  pollJobs(); // downloads may have been started from the share popup meanwhile
};
$("offer-no").addEventListener("click", () => ($("offer").hidden = true));
$("offer").addEventListener("click", (e) => e.target === $("offer") && ($("offer").hidden = true));
$("offer-yes").addEventListener("click", () => openLink($("offer-url").textContent));

/* The keyboard is up when the page is much shorter than it has been at this width. */
let tall = [innerWidth, innerHeight];
addEventListener("resize", () => {
  if (innerWidth !== tall[0] || innerHeight > tall[1]) tall = [innerWidth, innerHeight];
  document.body.classList.toggle("typing", tall[1] - innerHeight > 150);
});

/* ── Start ── */
function selectTab(index) {
  const tab = TABS[index];
  const target = tab === "home" ? homeView : tab;
  if (view === target) {
    lens.go(index);
    markTab(index);
    window.scrollTo({ top: 0, behavior: "smooth" });
  } else show(target);
}

(() => {
  const bar = $("tabs");
  let pointer = null;
  let at = 0;

  /* Which tab position (fractional) is under the finger; soft resistance past either end. */
  function position(clientX) {
    const box = bar.getBoundingClientRect();
    const width = (box.width - 10) / TABS.length;
    const raw = (clientX - box.left - 5) / width - 0.5;
    const max = TABS.length - 1;
    if (raw < 0) return raw * 0.25;
    if (raw > max) return max + (raw - max) * 0.25;
    return raw;
  }
  const nearest = (p) => Math.max(0, Math.min(TABS.length - 1, Math.round(p)));
  let hover = -1;
  function follow(p) {
    at = p;
    const index = nearest(p);
    if (index !== hover) {
      hover = index;
      markTab(index);
    }
  }

  let startX = 0;
  let dragged = false;
  let speed = 0; // tab widths per second
  let movedAt = 0;
  bar.addEventListener("pointerdown", (e) => {
    if (pointer !== null) return;
    pointer = e.pointerId;
    startX = e.clientX;
    dragged = false;
    speed = 0;
    movedAt = e.timeStamp;
    bar.setPointerCapture(pointer);
    bar.classList.add("held");
    hover = -1;
    follow(position(e.clientX));
    lens.hold(true);
    lens.go(nearest(at));
    // the screen changes as the finger lands, not when it lifts
    if (TABS[nearest(at)] !== view) selectTab(nearest(at));
  });
  bar.addEventListener("pointermove", (e) => {
    if (e.pointerId !== pointer) return;
    if (Math.abs(e.clientX - startX) > 6) dragged = true;
    if (!dragged) return;
    const next = position(e.clientX);
    speed = (next - at) / Math.max(e.timeStamp - movedAt, 8) * 1000;
    movedAt = e.timeStamp;
    bar.classList.add("dragging");
    follow(next);
    lens.go(at);
  });
  function release(e, cancelled) {
    if (e.pointerId !== pointer) return;
    pointer = null;
    bar.classList.remove("held", "dragging");
    lens.hold(false);
    if (cancelled) {
      const index = TABS.indexOf(isSubView() ? "home" : view);
      lens.go(index);
      markTab(index);
      return;
    }
    // A flick carries on to the next tab.
    const flung = dragged && e.timeStamp - movedAt < 80;
    selectTab(nearest(flung ? at + speed * 0.06 : at));
  }
  bar.addEventListener("pointerup", (e) => release(e, false));
  bar.addEventListener("pointercancel", (e) => release(e, true));
  // Keyboard and screen readers send a click with no pointer behind it.
  tabButtons.forEach((b, i) => b.addEventListener("click", (e) => e.detail === 0 && selectTab(i)));
})();

[
  ["01", "Quality-first inspection.", "Only the resolutions the source really has, up to 4K, with true byte sizes."],
  ["02", "Single-pass extraction.", "H.264 MP4 or native 2K and 4K WEBM, put together on your phone."],
  ["03", "Straight to Downloads.", "Pieces retry on their own, and temporary files are removed right after."],
].forEach(([num, title, copy], i) => {
  const card = el("article", { class: "stamp" },
    el("div", {}, el("span", { class: "num" }, num), el("h3", {}, title), el("p", {}, copy)),
    el("div"));
  card.lastChild.innerHTML = ART[i]; // our own bundled artwork
  $("stamps").append(card);
});

(async () => {
  const s = await api("GET", "setup");
  if (s.ready) {
    show("home");
    takeShared().then(offerCopied);
    loadHistory();
    loadVersions();
  } else {
    show("setup");
    renderSetup(s);
    if (s.phase === "working") pollSetup();
  }
})().catch((err) => {
  show("setup");
  showError("setup-error", err.message);
});
