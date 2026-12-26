/**
 * OwnTV Private Playlist Hub — Single-file Cloudflare Worker + KV backend.
 *
 * Features:
 * - Password-protected private web UI (Arabic, mobile-first)
 * - Two-way profile sync: the OwnTV app pushes its real profiles to /api/profiles so you can
 *   pick any profile (e.g. if you have 5 profiles) and add playlists directly inside it.
 * - Add / delete playlists of all 4 types:
 *     1) Xtream Codes (Live / Movies / Series toggles)
 *     2) M3U URL
 *     3) M3U File Upload (stored in KV and served via private HTTPS URL)
 *     4) Stalker Portal (Live / Movies / Series toggles)
 * - Private JSON manifest endpoint (/api/manifest) consumed automatically by OwnTV
 *   without ever needing QR codes or LAN discovery.
 *
 * Required Cloudflare bindings:
 * - KV Namespace binding: PORTAL_KV
 * - Secret env var: PORTAL_PASSWORD (your private login & API token)
 */

const MANIFEST_KEY = "playlists_json";
const PROFILES_KEY = "app_profiles_json";
const FILE_PREFIX = "m3u_file:";

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/api/profiles" && request.method === "GET") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      return json({ profiles: await loadProfiles(env) });
    }

    if (path === "/api/profiles" && request.method === "POST") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const body = await request.json().catch(() => ({}));
      const raw = Array.isArray(body.profiles) ? body.profiles : [];
      const cleaned = raw
        .filter((p) => p && Number(p.id) > 0 && String(p.name || "").trim().length > 0)
        .map((p) => ({
          id: Number(p.id),
          name: String(p.name).trim(),
          isKids: Boolean(p.isKids),
          avatarId: Number(p.avatarId || 0),
        }));
      await env.PORTAL_KV.put(PROFILES_KEY, JSON.stringify(cleaned));
      return json({ ok: true, count: cleaned.length, profiles: cleaned });
    }

    if (path === "/api/manifest" && request.method === "GET") {
      if (!isAuthorized(request, url, env)) {
        return json({ error: "Unauthorized" }, 401);
      }
      const list = await loadPlaylists(env);
      const token = env.PORTAL_PASSWORD || "";
      const out = list.map((p) => {
        if (p.type === "m3u_file" && p.fileId) {
          return {
            ...p,
            type: "m3u",
            url: `${url.origin}/api/files/${encodeURIComponent(p.fileId)}.m3u?token=${encodeURIComponent(token)}`,
          };
        }
        return p;
      });
      return json({ version: 2, profiles: await loadProfiles(env), playlists: out });
    }

    if (path.startsWith("/api/files/") && request.method === "GET") {
      if (!isAuthorized(request, url, env)) {
        return new Response("Unauthorized", { status: 401 });
      }
      const fileId = decodeURIComponent(path.replace("/api/files/", "").replace(/\.m3u8?$/i, ""));
      const content = await env.PORTAL_KV.get(FILE_PREFIX + fileId);
      if (content === null) return new Response("Not found", { status: 404 });
      return new Response(content, {
        headers: { "Content-Type": "audio/x-mpegurl; charset=utf-8" },
      });
    }

    if (path === "/api/playlists" && request.method === "GET") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      return json({
        profiles: await loadProfiles(env),
        playlists: await loadPlaylists(env),
      });
    }

    if (path === "/api/playlists" && request.method === "POST") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const body = await request.json();
      const list = await loadPlaylists(env);
      const id = body.id || `${body.type || "p"}_${Date.now()}`;
      const rawPid = Number(body.profileId);
      const entry = {
        id,
        type: String(body.type || "").toLowerCase(),
        name: String(body.name || "Playlist").trim(),
        profileId: Number.isFinite(rawPid) && rawPid > 0 ? rawPid : null,
        profileName: String(body.profileName || "").trim(),
        userAgent: String(body.userAgent || "").trim(),
        httpReferer: String(body.httpReferer || "").trim(),
        autoRefresh: String(body.autoRefresh || "OFF"),
      };
      if (entry.type === "xtream") {
        entry.server = String(body.server || "").trim();
        entry.username = String(body.username || "").trim();
        entry.password = String(body.password || "").trim();
        entry.epgUrl = String(body.epgUrl || "").trim();
        entry.live = body.live !== false;
        entry.movies = body.movies !== false;
        entry.series = body.series !== false;
      } else if (entry.type === "m3u") {
        entry.url = String(body.url || "").trim();
        entry.epgUrl = String(body.epgUrl || "").trim();
      } else if (entry.type === "m3u_file") {
        const content = String(body.fileContent || "");
        if (!content.trim()) return json({ error: "Empty M3U file" }, 400);
        entry.fileId = id;
        await env.PORTAL_KV.put(FILE_PREFIX + id, content);
      } else if (entry.type === "stalker") {
        entry.portalUrl = String(body.portalUrl || "").trim();
        entry.mac = String(body.mac || "").trim();
        entry.serialNumber = String(body.serialNumber || "").trim();
        entry.deviceId = String(body.deviceId || "").trim();
        entry.deviceId2 = String(body.deviceId2 || "").trim();
        entry.signature = String(body.signature || "").trim();
        entry.login = String(body.login || "").trim();
        entry.password = String(body.password || "").trim();
        entry.live = body.live !== false;
        entry.movies = Boolean(body.movies);
        entry.series = Boolean(body.series);
      } else {
        return json({ error: "Unsupported type" }, 400);
      }
      list.push(entry);
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry });
    }

    if (path.startsWith("/api/playlists/") && request.method === "DELETE") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const id = decodeURIComponent(path.replace("/api/playlists/", ""));
      const list = await loadPlaylists(env);
      const target = list.find((x) => x.id === id);
      if (target && target.fileId) {
        await env.PORTAL_KV.delete(FILE_PREFIX + target.fileId);
      }
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list.filter((x) => x.id !== id)));
      return json({ ok: true });
    }

    return new Response(HTML_PAGE, {
      headers: { "Content-Type": "text/html; charset=utf-8" },
    });
  },
};

function isAuthorized(request, url, env) {
  const secret = env.PORTAL_PASSWORD;
  if (!secret) return false;
  const auth = request.headers.get("Authorization") || "";
  const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  const headerKey = (request.headers.get("X-Portal-Key") || "").trim();
  const queryKey = (url.searchParams.get("token") || url.searchParams.get("key") || "").trim();
  return bearer === secret || headerKey === secret || queryKey === secret;
}

async function loadPlaylists(env) {
  const raw = await env.PORTAL_KV.get(MANIFEST_KEY);
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

async function loadProfiles(env) {
  const raw = await env.PORTAL_KV.get(PROFILES_KEY);
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data, null, 2), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}

const HTML_PAGE = `<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>OwnTV Private Playlist Hub</title>
<style>
  body{font-family:system-ui,-apple-system,sans-serif;background:#0d1117;color:#e6edf3;max-width:860px;margin:0 auto;padding:18px}
  h1,h2{margin:0 0 10px}
  h1{font-size:22px}
  h2{font-size:18px}
  .card{background:#161b22;border:1px solid #30363d;border-radius:14px;padding:16px;margin-bottom:14px}
  label{display:block;font-size:13px;color:#8b949e;margin:10px 0 4px}
  input,select,textarea,button{width:100%;box-sizing:border-box;padding:10px;border-radius:8px;border:1px solid #30363d;background:#0d1117;color:#e6edf3;font-size:14px}
  input[type=checkbox]{width:auto;margin-left:6px;transform:scale(1.15)}
  button{background:#238636;border-color:#2ea043;cursor:pointer;font-weight:600;margin-top:12px}
  button.sec{background:#21262d;border-color:#30363d;width:auto;margin:0;padding:8px 14px;font-size:13px}
  button.del{background:#b62324;border-color:#da3633;width:auto;margin:0;padding:6px 12px}
  .row{display:flex;gap:10px;flex-wrap:wrap}
  .row>div{flex:1;min-width:180px}
  .checks{display:flex;gap:18px;flex-wrap:wrap;margin-top:10px;align-items:center}
  .checks label{display:flex;align-items:center;margin:0;color:#e6edf3;font-size:14px}
  .profiles{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}
  .prof{background:#0d1117;border:1px solid #30363d;border-radius:12px;padding:10px 14px;cursor:pointer;display:flex;align-items:center;gap:8px;width:auto;margin:0;font-weight:500;color:#e6edf3}
  .prof.active{background:#1f6feb;border-color:#388bfd;color:#fff}
  .count{background:rgba(255,255,255,.14);border-radius:999px;padding:1px 7px;font-size:12px}
  .item{display:flex;justify-content:space-between;align-items:center;padding:10px 0;border-bottom:1px solid #21262d;gap:12px}
  .item:last-child{border-bottom:none}
  .badge{display:inline-block;padding:2px 8px;border-radius:999px;background:#1f6feb;font-size:11px;margin-right:4px}
  .pbadge{display:inline-block;padding:2px 8px;border-radius:999px;background:#30363d;font-size:11px;margin-right:4px;color:#c9d1d9}
  .muted{color:#8b949e;font-size:13px}
  .hide{display:none}
  .headRow{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
</style>
</head>
<body>
  <h1>📺 OwnTV Private Playlist Hub</h1>
  <div id="loginCard" class="card">
    <label>كلمة المرور / Access Token</label>
    <input id="token" type="password" placeholder="أدخل الرمز السري" />
    <button onclick="login()">دخول وتحميل البروفايلات والقوائم</button>
  </div>

  <div id="app" class="hide">
    <div class="card">
      <div class="headRow">
        <h2>👤 اختر البروفايل</h2>
        <div style="display:flex;gap:8px">
          <button class="sec" onclick="refreshAll()">تحديث</button>
          <button class="sec" onclick="logout()">خروج</button>
        </div>
      </div>
      <div id="profHint" class="muted"></div>
      <div id="profiles" class="profiles"></div>
    </div>

    <div class="card">
      <h2 id="addTitle">إضافة قائمة جديدة</h2>
      <label>نوع القائمة</label>
      <select id="type" onchange="toggleFields()">
        <option value="stalker">Stalker Portal</option>
        <option value="xtream">Xtream Codes</option>
        <option value="m3u">M3U URL</option>
        <option value="m3u_file">M3U File Upload</option>
      </select>
      <label>اسم القائمة</label>
      <input id="name" placeholder="مثال: اشتراكي الرئيسي" />

      <div id="f_xtream" class="hide">
        <div class="row">
          <div><label>Server URL</label><input id="xt_server" placeholder="http://server:8080" dir="ltr" /></div>
          <div><label>Username</label><input id="xt_user" dir="ltr" /></div>
          <div><label>Password</label><input id="xt_pass" dir="ltr" /></div>
        </div>
        <label>EPG URL (اختياري)</label><input id="xt_epg" dir="ltr" />
        <div class="checks">
          <label><input id="xt_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="xt_movies" type="checkbox" checked /> Movies (أفلام)</label>
          <label><input id="xt_series" type="checkbox" checked /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="f_m3u" class="hide">
        <label>رابط M3U / M3U8</label><input id="m3u_url" placeholder="https://example.com/playlist.m3u8" dir="ltr" />
        <label>EPG URL (اختياري)</label><input id="m3u_epg" dir="ltr" />
      </div>

      <div id="f_m3u_file" class="hide">
        <label>اختر ملف M3U / M3U8</label>
        <input id="m3u_file" type="file" accept=".m3u,.m3u8,.txt" />
      </div>

      <div id="f_stalker">
        <div class="row">
          <div><label>Portal URL</label><input id="st_url" placeholder="http://portal/c/" dir="ltr" /></div>
          <div><label>MAC Address</label><input id="st_mac" placeholder="00:1A:79:XX:XX:XX" dir="ltr" /></div>
        </div>
        <div class="row">
          <div><label>Serial Number (اختياري)</label><input id="st_sn" dir="ltr" /></div>
          <div><label>Login (اختياري)</label><input id="st_login" dir="ltr" /></div>
          <div><label>Password (اختياري)</label><input id="st_pass" dir="ltr" /></div>
        </div>
        <div class="checks">
          <label><input id="st_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="st_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="st_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div class="row">
        <div><label>User-Agent (اختياري)</label><input id="ua" dir="ltr" /></div>
        <div><label>Referer (اختياري)</label><input id="ref" dir="ltr" /></div>
      </div>
      <button onclick="addPlaylist()">إضافة القائمة لهذا البروفايل</button>
      <div id="msg" style="margin-top:8px;font-size:13px;color:#3fb950"></div>
    </div>

    <div class="card">
      <h2 id="listTitle">القوائم المحفوظة</h2>
      <div id="list"></div>
    </div>
  </div>

<script>
const tokenInput = document.getElementById('token');
tokenInput.value = localStorage.getItem('owntv_portal_token') || '';
let allProfiles = [];
let allPlaylists = [];
let selectedProfile = null; // null = default/all

function toggleFields() {
  const t = document.getElementById('type').value;
  for (const k of ['xtream','m3u','m3u_file','stalker']) {
    document.getElementById('f_' + k).classList.toggle('hide', k !== t);
  }
}
function headers() {
  return { 'Content-Type':'application/json', 'Authorization':'Bearer ' + tokenInput.value.trim() };
}
function logout() {
  localStorage.removeItem('owntv_portal_token');
  document.getElementById('app').classList.add('hide');
  document.getElementById('loginCard').classList.remove('hide');
}
async function login() {
  const tok = tokenInput.value.trim();
  if (!tok) return;
  localStorage.setItem('owntv_portal_token', tok);
  await refreshAll(true);
}
async function refreshAll(fromLogin) {
  const r = await fetch('/api/playlists', { headers: headers() });
  if (!r.ok) {
    if (fromLogin) alert('كلمة المرور غير صحيحة');
    return;
  }
  const data = await r.json();
  allProfiles = data.profiles || [];
  allPlaylists = data.playlists || [];
  if (selectedProfile && !allProfiles.some(p => p.id === selectedProfile.id)) {
    selectedProfile = null;
  }
  if (!selectedProfile && allProfiles.length === 1) {
    selectedProfile = allProfiles[0];
  }
  document.getElementById('loginCard').classList.add('hide');
  document.getElementById('app').classList.remove('hide');
  renderProfiles();
  renderPlaylists();
}
function selectProfile(id) {
  selectedProfile = id === null ? null : (allProfiles.find(p => p.id === id) || null);
  renderProfiles();
  renderPlaylists();
}
function countForProfile(pid) {
  if (pid === null) return allPlaylists.length;
  return allPlaylists.filter(p => Number(p.profileId) === pid).length;
}
function renderProfiles() {
  const box = document.getElementById('profiles');
  const hint = document.getElementById('profHint');
  if (!allProfiles.length) {
    hint.textContent = 'لم تصل البروفايلات من التطبيق بعد — افتح التطبيق على التلفزيون واضغط «مزامنة الآن» وستظهر كل بروفايلاتك هنا تلقائياً.';
  } else {
    hint.textContent = 'اختر البروفايل الذي تريد إضافة القوائم بداخله:';
  }
  const buttons = [
    \`<button class="prof \${selectedProfile === null ? 'active' : ''}" onclick="selectProfile(null)">الكل / الافتراضي <span class="count">\${countForProfile(null)}</span></button>\`
  ];
  for (const p of allProfiles) {
    const active = selectedProfile && selectedProfile.id === p.id;
    const icon = p.isKids ? '🧒' : '👤';
    buttons.push(\`<button class="prof \${active ? 'active' : ''}" onclick="selectProfile(\${p.id})">\${icon} \${esc(p.name)} <span class="count">\${countForProfile(p.id)}</span></button>\`);
  }
  box.innerHTML = buttons.join('');
  document.getElementById('addTitle').textContent = selectedProfile
    ? 'إضافة قائمة داخل بروفايل: ' + selectedProfile.name
    : 'إضافة قائمة (تُضاف إلى البروفايل النشط بالتطبيق)';
  document.getElementById('listTitle').textContent = selectedProfile
    ? 'القوائم المحفوظة في: ' + selectedProfile.name
    : 'جميع القوائم المحفوظة';
}
function renderPlaylists() {
  const el = document.getElementById('list');
  const items = selectedProfile
    ? allPlaylists.filter(p => Number(p.profileId) === selectedProfile.id)
    : allPlaylists;
  if (!items.length) {
    el.innerHTML = '<div class="muted">لا توجد قوائم هنا بعد.</div>';
    return;
  }
  el.innerHTML = items.map(p => {
    const profTag = p.profileName ? \`<span class="pbadge">\${esc(p.profileName)}</span>\` : '<span class="pbadge">البروفايل النشط</span>';
    const scope = (p.type === 'xtream' || p.type === 'stalker')
      ? \`<div class="muted">\${p.live !== false ? 'Live ✓ ' : ''}\${p.movies ? 'Movies ✓ ' : ''}\${p.series ? 'Series ✓' : ''}</div>\`
      : '';
    return \`
      <div class="item">
        <div>
          <strong>\${esc(p.name)}</strong>
          <span class="badge">\${esc(p.type)}</span>
          \${profTag}
          \${scope}
        </div>
        <button class="del" onclick="del('\${esc(p.id)}')">حذف</button>
      </div>\`;
  }).join('');
}
function esc(s){return String(s||'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]))}
async function addPlaylist() {
  const type = document.getElementById('type').value;
  const payload = {
    type,
    name: document.getElementById('name').value.trim(),
    profileId: selectedProfile ? selectedProfile.id : null,
    profileName: selectedProfile ? selectedProfile.name : '',
    userAgent: document.getElementById('ua').value.trim(),
    httpReferer: document.getElementById('ref').value.trim(),
  };
  if (type === 'xtream') {
    payload.server = document.getElementById('xt_server').value.trim();
    payload.username = document.getElementById('xt_user').value.trim();
    payload.password = document.getElementById('xt_pass').value.trim();
    payload.epgUrl = document.getElementById('xt_epg').value.trim();
    payload.live = document.getElementById('xt_live').checked;
    payload.movies = document.getElementById('xt_movies').checked;
    payload.series = document.getElementById('xt_series').checked;
  } else if (type === 'm3u') {
    payload.url = document.getElementById('m3u_url').value.trim();
    payload.epgUrl = document.getElementById('m3u_epg').value.trim();
  } else if (type === 'm3u_file') {
    const f = document.getElementById('m3u_file').files[0];
    if (!f) { alert('اختر ملف M3U أولاً'); return; }
    payload.fileContent = await f.text();
  } else if (type === 'stalker') {
    payload.portalUrl = document.getElementById('st_url').value.trim();
    payload.mac = document.getElementById('st_mac').value.trim();
    payload.serialNumber = document.getElementById('st_sn').value.trim();
    payload.login = document.getElementById('st_login').value.trim();
    payload.password = document.getElementById('st_pass').value.trim();
    payload.live = document.getElementById('st_live').checked;
    payload.movies = document.getElementById('st_movies').checked;
    payload.series = document.getElementById('st_series').checked;
  }
  const r = await fetch('/api/playlists', { method:'POST', headers: headers(), body: JSON.stringify(payload) });
  if (!r.ok) { alert('فشلت الإضافة'); return; }
  const target = selectedProfile ? (' داخل بروفايل «' + selectedProfile.name + '»') : '';
  document.getElementById('msg').textContent = 'تمت الإضافة' + target + '! افتح التطبيق أو اضغط «مزامنة الآن».';
  await refreshAll(false);
}
async function del(id) {
  await fetch('/api/playlists/' + encodeURIComponent(id), { method:'DELETE', headers: headers() });
  await refreshAll(false);
}
if (tokenInput.value) { refreshAll(false); }
</script>
</body>
</html>`;
