"use strict";
// Records with MediaRecorder. Every recording is kept ON THIS DEVICE (IndexedDB) for KEEP_DAYS and then deleted
// automatically; it is also uploaded to the encrypted vault, which deletes its copy after the same period.
const $ = id => document.getElementById(id);
const KEEP_DAYS = 7, DAY = 86400000;
const MIME = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/mp4"].find(t => window.MediaRecorder && MediaRecorder.isTypeSupported(t)) || "";
const APP_NAMES = { whatsapp: "WhatsApp", phone: "Phone", meet: "Meet", other: "Other" };
let rec, stream, chunks = [], t0 = 0, tick, wakeLock, ctx, raf;

// ---------- IndexedDB: local recordings (kept KEEP_DAYS, uploaded flag tracks the vault copy) ----------
const db = new Promise((ok, err) => {
  const r = indexedDB.open("recorder", 2);
  r.onupgradeneeded = () => {
    const d = r.result;
    if (d.objectStoreNames.contains("outbox")) d.deleteObjectStore("outbox");      // v1 layout
    if (!d.objectStoreNames.contains("local")) d.createObjectStore("local", { keyPath: "key", autoIncrement: true });
  };
  r.onsuccess = () => ok(r.result); r.onerror = () => err(r.error);
});
const tx = async (mode, fn) => { const d = await db; return new Promise((ok, err) => {
  const t = d.transaction("local", mode); const req = fn(t.objectStore("local"));
  t.oncomplete = () => ok(req && req.result); t.onerror = () => err(t.error); }); };
const localAdd = item => tx("readwrite", s => s.add(item));
const localAll = () => tx("readonly", s => s.getAll());
const localPut = item => tx("readwrite", s => s.put(item));
const localDel = key => tx("readwrite", s => s.delete(key));

async function purgeLocal() {
  const cutoff = Date.now() - KEEP_DAYS * DAY;
  for (const it of await localAll()) if (it.savedAt < cutoff) await localDel(it.key);
}

async function flush() {
  await purgeLocal();
  for (const it of (await localAll()).filter(x => !x.uploaded)) {
    const fd = new FormData();
    fd.append("audio", it.blob, it.name);
    for (const k of ["title", "contact", "source", "call_app", "duration_s", "consent", "device", "started_at", "folder"]) fd.append(k, it[k]);
    try {
      const r = await fetch("/api/recordings", { method: "POST", body: fd });
      if (r.status === 401) { location.href = "/login"; return; }
      if (r.ok) { it.uploaded = true; await localPut(it); }
      else { it.error = (await r.json()).detail; await localPut(it); }
    } catch { break; }   // offline: the copy stays on the device, retried every minute
  }
  renderLocal(); load();
}
window.addEventListener("online", flush);
setInterval(flush, 60000);

// ---------- recording ----------
const fmt = s => { s = Math.floor(s); return `${String(Math.floor(s / 60)).padStart(2, "0")}:${String(s % 60).padStart(2, "0")}`; };
// Fixed folders, no date levels (same names as the phone app and Google Drive).
const FOLDERS = { whatsapp: "WhatsApp Calls / Voice calls", phone: "Voice Calls" };
const autoFolder = (app) => FOLDERS[app] || "Other Calls";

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
  rec.start(5000);
  t0 = Date.now();
  tick = setInterval(() => $("timer").textContent = fmt((Date.now() - t0) / 1000), 500);
  try { wakeLock = await navigator.wakeLock?.request("screen"); } catch { /* optional */ }
  meter(stream);
  $("btnRec").disabled = true; $("btnStop").disabled = false;
  $("status").textContent = $("callApp").value === "whatsapp"
    ? "Recording… now switch the WhatsApp call to SPEAKER and keep this screen on." : "Recording… keep this screen on.";
}
const stop = () => { if (rec && rec.state !== "inactive") rec.stop(); };

async function save() {
  clearInterval(tick); cancelAnimationFrame(raf); ctx?.close();
  stream.getTracks().forEach(t => t.stop()); wakeLock?.release?.();
  const type = (rec.mimeType || "audio/webm").split(";")[0];
  const app = $("callApp").value;
  await localAdd({ blob: new Blob(chunks, { type }), name: `rec-${t0}.${type.split("/")[1]}`, savedAt: Date.now(), uploaded: false,
    title: $("title").value || `${APP_NAMES[app]} call ${new Date(t0).toLocaleString()}`, contact: $("contact").value,
    source: "speaker", call_app: app, duration_s: (Date.now() - t0) / 1000, consent: $("consent").checked,
    device: navigator.userAgentData?.platform || navigator.platform || "", started_at: new Date(t0).toISOString(),
    folder: $("folder").value.trim() || autoFolder(app, t0) });
  $("btnRec").disabled = false; $("btnStop").disabled = true; $("timer").textContent = "00:00";
  $("status").textContent = `Saved on this device for ${KEEP_DAYS} days, uploading to the vault…`;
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
    await localAdd({ blob: f, name: f.name, savedAt: Date.now(), uploaded: false, title: f.name.replace(/\.[^.]+$/, ""),
      contact: "", source: "import", call_app: "phone", duration_s: 0, consent: false, device: "",
      started_at: new Date(f.lastModified).toISOString(), folder: $("folder").value.trim() || autoFolder("phone", f.lastModified) });
  }
  e.target.value = ""; flush();
});

// ---------- UI helpers ----------
const el = (tag, props = {}, ...kids) => { const n = Object.assign(document.createElement(tag), props); n.append(...kids); return n; };
const badge = (txt, cls = "") => el("span", { className: "badge " + cls, textContent: txt });
const daysLeft = ms => Math.max(0, Math.ceil((ms + KEEP_DAYS * DAY - Date.now()) / DAY));

async function renderLocal() {
  const ul = $("localList"); ul.replaceChildren();
  const items = (await localAll()).sort((a, b) => b.savedAt - a.savedAt);
  $("keepNote").textContent = `· ${items.length} kept ${KEEP_DAYS} days, then deleted automatically`;
  for (const it of items) {
    const url = URL.createObjectURL(it.blob);
    const h = el("div", {}, it.title, badge(it.folder), it.uploaded ? badge("in vault", "ok") : badge(it.error ? "upload refused" : "uploading…"));
    const m = el("div", { className: "meta" }, `${new Date(it.started_at).toLocaleString()} · ${fmt(it.duration_s)} · `,
      el("span", { className: daysLeft(it.savedAt) <= 1 ? "left" : "", textContent: `${daysLeft(it.savedAt)} day(s) left on device` }));
    const a = el("audio", { controls: true, preload: "none", src: url });
    const dl = el("a", { href: url, download: it.name, textContent: "Save file", className: "badge" });
    const del = el("button", { className: "ghost", textContent: "Remove from device" });
    del.onclick = async () => { if (confirm("Remove the copy on this device? The vault copy stays.")) { await localDel(it.key); renderLocal(); } };
    ul.append(el("li", {}, h, m, a, dl, del));
  }
}

async function loadFolders() {
  const r = await fetch("/api/folders"); if (!r.ok) return;
  const list = await r.json(), sel = $("folderFilter"), cur = sel.value;
  sel.replaceChildren(el("option", { value: "", textContent: "All folders" }),
    ...list.map(f => el("option", { value: f.folder, textContent: `${f.folder} (${f.n})` })));
  sel.value = cur;
  $("folderList").replaceChildren(...list.map(f => el("option", { value: f.folder })));
}

const SPAM_AT = 0.6;

async function labelCaller(name) {
  const label = prompt(`Label for ${name} (e.g. Family, Broker, Bank) — leave empty for none`, "");
  if (label === null) return;
  const spam = confirm(`Mark ${name} as SPAM?\nOK = spam, Cancel = not spam`);
  const fd = new FormData(); fd.append("display", name); fd.append("label", label); fd.append("spam", spam);
  await fetch("/api/contacts", { method: "POST", body: fd }); load();
}

async function details(x, box, audio) {
  const r = await fetch(`/api/recordings/${x.id}/insights`); if (!r.ok) return;
  const i = await r.json();
  box.replaceChildren();
  if (i.status !== "done") {
    box.append(el("p", { className: "hint", textContent: i.status === "failed" ? `Transcription failed: ${i.error}` :
      "Transcribing on the server… (a few minutes per call)" }));
    const again = el("button", { className: "ghost", textContent: "Try again" });
    again.onclick = async () => { await fetch(`/api/recordings/${x.id}/reprocess`, { method: "POST" }); details(x, box, audio); };
    if (i.status === "failed") box.append(again);
    return;
  }
  const LANG = { en: "English", hi: "Hindi", mr: "Marathi", hinglish: "Hinglish" };
  if (i.summary) box.append(el("p", {}, el("b", { textContent: "Summary: " }), i.summary));
  if (i.summary_local) box.append(el("p", { lang: i.language === "hinglish" ? "hi-Latn" : i.language },
    el("b", { textContent: `${LANG[i.language] || i.language}: ` }), i.summary_local));
  if (i.intent) box.append(badge(`intent: ${i.intent}`, ["spam", "fraud"].includes(i.intent) ? "spam" : ""));
  if (i.actions.length) box.append(el("b", { textContent: "Action items" }), el("ul", {}, ...i.actions.map(a => el("li", { textContent: a }))));
  if (i.spam_reasons.length) box.append(el("p", { className: "hint", textContent: `Spam signals (${Math.round(i.spam_score * 100)}%): ${i.spam_reasons.join(", ")}` }));
  const tr = el("details", {}, el("summary", { textContent: `Transcript (${LANG[i.language] || i.language || "?"}) · ${i.engine}` }));
  for (const sg of i.segments) {
    const line = el("span", { className: "seg" }, el("b", { textContent: fmt(sg.start) }), sg.text);
    line.onclick = () => { audio.currentTime = sg.start; audio.play(); };          // tap a line to hear it
    tr.append(line);
  }
  box.append(tr);
}

async function load() {
  const r = await fetch(`/api/recordings?q=${encodeURIComponent($("q").value)}&folder=${encodeURIComponent($("folderFilter").value)}`);
  if (r.status === 401) { location.href = "/login"; return; }
  const ul = $("list"); ul.replaceChildren();
  for (const x of await r.json()) {
    const spam = x.contact_spam || (x.spam_score || 0) >= SPAM_AT;
    const h = el("div", {}, x.title, badge(x.folder), x.call_app ? badge(x.call_app) : "",
      x.contact_label ? badge(x.contact_label, "ok") : "",
      spam ? badge(x.contact_spam ? "SPAM" : "likely spam", "spam") : "",
      x.status && x.status !== "done" ? badge(x.status === "failed" ? "transcript failed" : "transcribing…", "warn") : "",
      badge(x.consent ? "consent" : "no consent", x.consent ? "ok" : ""));
    const m = el("div", { className: "meta", textContent:
      `${new Date(x.started_at).toLocaleString()} · ${x.contact || "—"} · ${fmt(x.duration_s)} · ${(x.bytes / 1048576).toFixed(1)} MB` });
    const parts = [h, m];
    if (x.snippet) parts.push(el("div", { className: "snip", textContent: x.snippet }));
    else if (x.summary) parts.push(el("div", { className: "meta", textContent: x.summary }));
    const a = el((x.mime || "").startsWith("video/") ? "video" : "audio", { playsInline: true, controls: true, preload: "none", src: `/api/recordings/${x.id}/audio` });
    const box = el("div", { className: "ins" });
    const more = el("details", {}, el("summary", { textContent: "Summary, action items, transcript" }), box);
    more.addEventListener("toggle", () => more.open && details(x, box, a));
    const btns = [];
    if (x.contact) { const lb = el("button", { className: "ghost", textContent: "Label caller" }); lb.onclick = () => labelCaller(x.contact); btns.push(lb); }
    const mv = el("button", { className: "ghost", textContent: "Move" });
    mv.onclick = async () => { const f = prompt("Move to folder", x.folder); if (!f) return;
      const fd = new FormData(); fd.append("folder", f);
      const r = await fetch(`/api/recordings/${x.id}`, { method: "PATCH", body: fd });
      if (!r.ok) alert((await r.json()).detail); load(); };
    const del = el("button", { className: "ghost", textContent: "Delete" });
    del.onclick = async () => { if (confirm("Delete this recording from the vault for good?")) { await fetch(`/api/recordings/${x.id}`, { method: "DELETE" }); load(); } };
    ul.append(el("li", {}, ...parts, a, more, ...btns, mv, del));
  }
  loadFolders();
}

async function loadAssistant() {
  const r = await fetch("/api/drive"); if (!r.ok) return;
  const d = await r.json(), box = $("driveBox"), q = d.queue || {};
  const btn = (t, f, cls = "") => { const b = el("button", { textContent: t, className: cls }); b.onclick = f; return b; };
  box.replaceChildren(el("span", {}, "Google Drive ",
    badge(!d.configured ? "not set up on server" : d.needs_reconnect ? "reconnect needed" : d.connected ? "connected" : "off",
      d.connected ? "ok" : d.needs_reconnect ? "warn" : "")));
  if (d.configured && (!d.connected || d.needs_reconnect))
    box.append(btn(d.needs_reconnect ? "Reconnect Drive" : "Connect Drive", () => location.href = "/drive/connect", "rec"));
  if (d.connected) {
    box.append(btn("Copy all again", async () => { await fetch("/api/drive/resync", { method: "POST" }); loadAssistant(); }, "ghost"),
      btn("Disconnect", async () => { if (confirm("Stop copying calls to Google Drive? Files already there stay.")) {
        await fetch("/api/drive/disconnect", { method: "POST" }); loadAssistant(); } }, "ghost"));
  }
  if (d.configured && !d.client_from_env) box.append(btn("Change Google client", async () => {
    if (!confirm("Forget the saved Google client ID/secret (and disconnect) so you can paste them again?")) return;
    await fetch("/api/drive/client", { method: "DELETE" }); loadAssistant(); }, "ghost"));
  if (!d.configured) {
    const id = el("input", { placeholder: "Client ID (…apps.googleusercontent.com)", autocomplete: "off" });
    const sec = el("input", { placeholder: "Client secret (GOCSPX-…)", type: "password", autocomplete: "off" });
    const save = btn("Save and connect", async () => {
      const fd = new FormData(); fd.append("client_id", id.value); fd.append("client_secret", sec.value);
      const r = await fetch("/api/drive/client", { method: "POST", body: fd });
      if (!r.ok) { alert((await r.json()).detail); return; }
      location.href = "/drive/connect";
    }, "rec");
    box.append(el("div", { className: "setup" },
      el("p", { className: "hint", textContent: "One-time: create a Google OAuth client (Web application) with this " +
        "redirect URI, then paste its ID and secret here." }),
      el("code", { textContent: d.redirect_uri }), id, sec, save));
  }
  const when = q.last_sync ? new Date(q.last_sync).toLocaleString() : "never";
  $("driveNote").textContent = d.configured ? `Each call's ${d.audio ? "recording (audio) and " : ""}summary + transcript ` +
    `go to “${d.root} / month / app” in your Drive and stay there after the 7-day purge. Copied ${q.done || 0}, ` +
    `waiting ${q.pending || 0}${q.failed ? `, failed ${q.failed}` : ""}. Last copy: ${when}.` +
    (q.last_error ? ` Last error: ${q.last_error}` : "") : "";
  const s = await fetch("/api/screening/events"); if (!s.ok) return;
  const ev = await s.json();
  $("screenSum").textContent = `Screened calls (${ev.length}, last 7 days)`;
  $("screened").replaceChildren(...ev.map(e => el("li", {},
    el("div", {}, e.number, badge(e.action, e.action === "reject" ? "spam" : "warn"), e.sms_sent ? badge("SMS sent", "ok") : "",
      e.contact_label ? badge(e.contact_label) : ""),
    el("div", { className: "meta", textContent: `${new Date(e.at).toLocaleString()} · ${e.reason}` }))));
}

let qt; $("q").addEventListener("input", () => { clearTimeout(qt); qt = setTimeout(load, 250); });
$("folderFilter").addEventListener("change", load);
$("callApp").addEventListener("change", () => $("folder").placeholder = "Auto: " + autoFolder($("callApp").value, Date.now()));
$("btnRec").onclick = start; $("btnStop").onclick = stop;
if (!window.MediaRecorder) { $("btnRec").disabled = true; $("status").textContent = "This browser can't record audio."; }
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js");
navigator.storage?.persist?.();      // ask the browser not to evict local recordings under storage pressure
fetch("/api/config").then(r => r.ok && r.json()).then(c => c && ($("vaultNote").textContent =
  c.retention_days ? `· auto-deleted after ${c.retention_days} days` : "· kept until you delete"));
$("callApp").dispatchEvent(new Event("change"));
loadAssistant();
flush();
