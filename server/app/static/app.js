"use strict";
// Records with MediaRecorder, keeps every finished recording in IndexedDB until the server has it
// (survives a dropped network or a closed tab), then lists/plays recordings from the vault.
const $ = id => document.getElementById(id);
const MIME = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/mp4"].find(t => window.MediaRecorder && MediaRecorder.isTypeSupported(t)) || "";
let rec, stream, chunks = [], t0 = 0, tick, wakeLock, ctx, raf;

// ---------- IndexedDB outbox ----------
const db = new Promise((ok, err) => {
  const r = indexedDB.open("recorder", 1);
  r.onupgradeneeded = () => r.result.createObjectStore("outbox", { keyPath: "key", autoIncrement: true });
  r.onsuccess = () => ok(r.result); r.onerror = () => err(r.error);
});
const tx = async (mode, fn) => { const d = await db; return new Promise((ok, err) => {
  const t = d.transaction("outbox", mode); const req = fn(t.objectStore("outbox"));
  t.oncomplete = () => ok(req && req.result); t.onerror = () => err(t.error); }); };
const outboxAdd = item => tx("readwrite", s => s.add(item));
const outboxAll = () => tx("readonly", s => s.getAll());
const outboxDel = key => tx("readwrite", s => s.delete(key));

async function flush() {
  const items = await outboxAll();
  $("queue").textContent = items.length ? `${items.length} waiting to upload…` : "";
  for (const it of items) {
    const fd = new FormData();
    fd.append("audio", it.blob, it.name);
    for (const k of ["title", "contact", "source", "call_app", "duration_s", "consent", "device", "started_at"]) fd.append(k, it[k]);
    try {
      const r = await fetch("/api/recordings", { method: "POST", body: fd });
      if (r.status === 401) { location.href = "/login"; return; }
      if (r.ok || r.status === 413 || r.status === 415) await outboxDel(it.key);   // done, or never acceptable
      if (!r.ok) $("status").textContent = `Upload refused: ${(await r.json()).detail}`;
    } catch { break; }   // offline: try again later
  }
  const left = (await outboxAll()).length;
  $("queue").textContent = left ? `${left} waiting to upload (offline?)` : "";
  load();
}
window.addEventListener("online", flush);
setInterval(flush, 60000);

// ---------- recording ----------
function fmt(s) { s = Math.floor(s); return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`; }

async function start() {
  if (!$("consent").checked && !confirm("Recording without telling the other person may be unlawful. Continue?")) return;
  try {
    // Echo cancellation off: with the call on speaker it would cancel the far side's voice.
    stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: true } });
  } catch (e) { $("status").textContent = "Microphone blocked: " + e.message; return; }
  chunks = [];
  rec = new MediaRecorder(stream, MIME ? { mimeType: MIME, audioBitsPerSecond: 32000 } : undefined);
  rec.ondataavailable = e => e.data.size && chunks.push(e.data);
  rec.onstop = save;
  rec.start(5000);                                   // 5 s slices: little is lost if the tab is killed
  t0 = Date.now();
  tick = setInterval(() => $("timer").textContent = fmt((Date.now() - t0) / 1000), 500);
  try { wakeLock = await navigator.wakeLock?.request("screen"); } catch { /* optional */ }
  meter(stream);
  $("btnRec").disabled = true; $("btnStop").disabled = false;
  $("status").textContent = "Recording… keep this screen open.";
}

function stop() { rec?.state !== "inactive" && rec.stop(); }

async function save() {
  clearInterval(tick); cancelAnimationFrame(raf); ctx?.close();
  stream.getTracks().forEach(t => t.stop()); wakeLock?.release?.();
  const type = (rec.mimeType || "audio/webm").split(";")[0];
  const blob = new Blob(chunks, { type });
  const startedAt = new Date(t0).toISOString();
  await outboxAdd({ blob, name: `rec-${t0}.${type.split("/")[1]}`, title: $("title").value || `Call ${new Date(t0).toLocaleString()}`,
    contact: $("contact").value, source: "speaker", call_app: $("callApp").value, duration_s: (Date.now() - t0) / 1000,
    consent: $("consent").checked, device: navigator.userAgentData?.platform || navigator.platform || "", started_at: startedAt });
  $("btnRec").disabled = false; $("btnStop").disabled = true; $("timer").textContent = "00:00";
  $("status").textContent = "Saved on this device, uploading…";
  $("title").value = ""; $("contact").value = ""; $("consent").checked = false;
  flush();
}

function meter(s) {
  ctx = new AudioContext(); const an = ctx.createAnalyser(); an.fftSize = 256;
  ctx.createMediaStreamSource(s).connect(an);
  const c = $("meter"), g = c.getContext("2d"), buf = new Uint8Array(an.frequencyBinCount);
  const draw = () => { an.getByteTimeDomainData(buf); let peak = 0;
    for (const v of buf) peak = Math.max(peak, Math.abs(v - 128));
    c.width = c.clientWidth; g.fillStyle = peak > 100 ? "#ef4444" : "#22c55e"; g.fillRect(0, 0, c.width * peak / 128, c.height);
    raf = requestAnimationFrame(draw); };
  draw();
}

// ---------- import dialer recordings ----------
$("import").addEventListener("change", async e => {
  for (const f of e.target.files) {
    await outboxAdd({ blob: f, name: f.name, title: f.name.replace(/\.[^.]+$/, ""), contact: "", source: "import", call_app: "phone",
      duration_s: 0, consent: false, device: "", started_at: new Date(f.lastModified).toISOString() });
  }
  e.target.value = ""; flush();
});

// ---------- library ----------
async function load() {
  const r = await fetch("/api/recordings?q=" + encodeURIComponent($("q").value));
  if (r.status === 401) { location.href = "/login"; return; }
  const ul = $("list"); ul.replaceChildren();
  for (const x of await r.json()) {
    const li = document.createElement("li");
    const h = document.createElement("div"); h.textContent = x.title;
    for (const [txt, cls] of [[x.call_app, ""], [x.consent ? "consent" : "no consent", x.consent ? "ok" : ""]]) {
      if (!txt) continue; const b = document.createElement("span"); b.className = "badge " + cls; b.textContent = txt; h.append(b); }
    const m = document.createElement("div"); m.className = "meta";
    m.textContent = `${new Date(x.started_at).toLocaleString()} · ${x.contact || "—"} · ${fmt(x.duration_s)} · ${(x.bytes / 1048576).toFixed(1)} MB`;
    const a = document.createElement("audio"); a.controls = true; a.preload = "none"; a.src = `/api/recordings/${x.id}/audio`;
    const del = document.createElement("button"); del.className = "ghost"; del.textContent = "Delete";
    del.onclick = async () => { if (confirm("Delete this recording for good?")) { await fetch(`/api/recordings/${x.id}`, { method: "DELETE" }); load(); } };
    li.append(h, m, a, del); ul.append(li);
  }
}
let qt; $("q").addEventListener("input", () => { clearTimeout(qt); qt = setTimeout(load, 250); });
$("btnRec").onclick = start; $("btnStop").onclick = stop;
if (!window.MediaRecorder) { $("btnRec").disabled = true; $("status").textContent = "This browser can't record audio."; }
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js");
flush();
