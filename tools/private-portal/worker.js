/**
 * OwnTV Private Playlist Hub — Single-file Cloudflare Worker + KV backend.
 *
 * Features:
 * - Password-protected private web UI (Arabic, mobile-first)
 * - Two-way profile sync: the OwnTV app pushes its real profiles to /api/profiles so you can
 *   pick any profile (e.g. if you have 5 profiles) and add playlists directly inside it.
 * - Add / edit / delete playlists of all 4 types:
 *     1) Xtream Codes (Live / Movies / Series toggles)
 *     2) M3U URL
 *     3) M3U File Upload (stored in KV and served via private HTTPS URL)
 *     4) Stalker Portal (Live / Movies / Series toggles)
 * - Automatic & manual subscription expiry checker:
 *     - Xtream: queries player_api.php (user_info.exp_date + status)
 *     - Stalker/Ministra: MAG250 handshake + get_profile + account_info (matches OwnTV_Core StalkerExpiry.kt)
 *     - App push endpoint: POST /api/expiry (lets the TV app report expiry for portals that block datacenter IPs)
 *     - Manual override inside the Edit modal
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

const STALKER_UA =
  "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3";
const STALKER_EXPIRY_KEYS = [
  "end_date",
  "exp_date",
  "expire_date",
  "expire_billing_date",
  "tariff_expired_date",
];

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
      const built = await buildPlaylistEntry(id, body, null, env);
      if (built.error) return json({ error: built.error }, 400);
      const entry = built.entry;
      // Best-effort initial expiry check on creation (unless user provided a manual value).
      if (entry.expSource !== "manual" && (entry.type === "xtream" || entry.type === "stalker" || entry.type === "m3u")) {
        const exp = await checkPlaylistExpiry(entry);
        if (exp.error !== "unsupported") applyExpiry(entry, exp);
      }
      list.push(entry);
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry });
    }

    // Batch expiry refresh for all playlists
    if (path === "/api/playlists/check-expiry" && request.method === "POST") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const body = await request.json().catch(() => ({}));
      const force = Boolean(body.force);
      const list = await loadPlaylists(env);
      const results = await Promise.all(
        list.map(async (p) => {
          if (p.expSource === "manual" && !force) return { id: p.id, skipped: true };
          if (p.type !== "xtream" && p.type !== "stalker" && p.type !== "m3u") return { id: p.id, skipped: true };
          const exp = await checkPlaylistExpiry(p);
          if (exp.error === "unsupported") return { id: p.id, skipped: true };
          applyExpiry(p, exp);
          return { id: p.id, expDate: p.expDate, expStatus: p.expStatus, expError: p.expError };
        }),
      );
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, results, playlists: list });
    }

    // App-side expiry push (for portals that block Cloudflare datacenter IPs)
    if (path === "/api/expiry" && request.method === "POST") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const body = await request.json().catch(() => ({}));
      const items = Array.isArray(body.items) ? body.items : body.id ? [body] : [];
      const list = await loadPlaylists(env);
      let updated = 0;
      const now = Date.now();
      for (const it of items) {
        if (!it) continue;
        const target = list.find(
          (p) =>
            (it.id && p.id === String(it.id)) ||
            (it.name && p.name.trim().toLowerCase() === String(it.name).trim().toLowerCase()),
        );
        if (!target) continue;
        const val = String(it.expDate || it.expires || "").trim();
        if (!val) continue;
        target.expDate = val;
        target.expStatus = String(it.expStatus || "").trim() || (val === "unlimited" ? "Unlimited" : "");
        target.expSource = "app";
        target.expError = "";
        target.expCheckedAt = now;
        updated++;
      }
      if (updated > 0) await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, updated });
    }

    // Single-playlist expiry check
    if (
      path.startsWith("/api/playlists/") &&
      path.endsWith("/check-expiry") &&
      request.method === "POST"
    ) {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const id = decodeURIComponent(
        path.slice("/api/playlists/".length, -"/check-expiry".length),
      );
      const list = await loadPlaylists(env);
      const target = list.find((x) => x.id === id);
      if (!target) return json({ error: "Not found" }, 404);
      const exp = await checkPlaylistExpiry(target);
      applyExpiry(target, exp);
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry: target });
    }

    // Edit an existing playlist (preserves id & fileId when unchanged)
    if (path.startsWith("/api/playlists/") && request.method === "PUT") {
      if (!isAuthorized(request, url, env)) return json({ error: "Unauthorized" }, 401);
      const id = decodeURIComponent(path.replace("/api/playlists/", ""));
      const list = await loadPlaylists(env);
      const idx = list.findIndex((x) => x.id === id);
      if (idx === -1) return json({ error: "Not found" }, 404);
      const existing = list[idx];
      const body = await request.json();
      const built = await buildPlaylistEntry(existing.id, { ...body, type: body.type || existing.type }, existing, env);
      if (built.error) return json({ error: built.error }, 400);
      const updated = built.entry;
      updated.rev = (Number(existing.rev) || 1) + 1;
      updated.updatedAt = Date.now();

      const credsChanged =
        existing.type !== updated.type ||
        existing.server !== updated.server ||
        existing.username !== updated.username ||
        existing.password !== updated.password ||
        existing.portalUrl !== updated.portalUrl ||
        existing.mac !== updated.mac ||
        existing.serialNumber !== updated.serialNumber ||
        existing.login !== updated.login ||
        existing.url !== updated.url;

      if (updated.expSource === "manual") {
        // Keep user's explicit manual expiry value.
      } else if (credsChanged || !existing.expDate) {
        if (updated.type === "xtream" || updated.type === "stalker" || updated.type === "m3u") {
          const exp = await checkPlaylistExpiry(updated);
          if (exp.error !== "unsupported") applyExpiry(updated, exp);
        } else {
          updated.expDate = "";
          updated.expStatus = "";
          updated.expError = "";
          updated.expSource = "";
        }
      } else {
        updated.expDate = existing.expDate || "";
        updated.expStatus = existing.expStatus || "";
        updated.expError = existing.expError || "";
        updated.expSource = existing.expSource || "";
        updated.expCheckedAt = existing.expCheckedAt || 0;
      }

      list[idx] = updated;
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry: updated });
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

async function buildPlaylistEntry(id, body, existing, env) {
  const type = String(body.type || existing?.type || "").toLowerCase();
  const rawPid = body.profileId === undefined ? existing?.profileId : Number(body.profileId);
  const entry = {
    id,
    type,
    name: String(body.name ?? existing?.name ?? "Playlist").trim() || "Playlist",
    profileId: Number.isFinite(rawPid) && rawPid > 0 ? rawPid : null,
    profileName: String(body.profileName ?? existing?.profileName ?? "").trim(),
    userAgent: String(body.userAgent ?? existing?.userAgent ?? "").trim(),
    httpReferer: String(body.httpReferer ?? existing?.httpReferer ?? "").trim(),
    autoRefresh: String(body.autoRefresh ?? existing?.autoRefresh ?? "OFF"),
  };

  if (body.manualExpiry !== undefined) {
    const manual = String(body.manualExpiry || "").trim();
    if (manual) {
      entry.expDate = manual;
      entry.expStatus = manual === "unlimited" ? "Unlimited" : "";
      entry.expSource = "manual";
      entry.expError = "";
      entry.expCheckedAt = Date.now();
    } else if (existing?.expSource === "manual") {
      // Cleared manual override -> trigger fresh auto check.
      entry.expSource = "";
      entry.expDate = "";
      entry.expStatus = "";
    } else if (existing) {
      entry.expSource = existing.expSource || "";
      entry.expDate = existing.expDate || "";
      entry.expStatus = existing.expStatus || "";
      entry.expError = existing.expError || "";
      entry.expCheckedAt = existing.expCheckedAt || 0;
    }
  } else if (existing) {
    entry.expSource = existing.expSource || "";
    entry.expDate = existing.expDate || "";
    entry.expStatus = existing.expStatus || "";
    entry.expError = existing.expError || "";
    entry.expCheckedAt = existing.expCheckedAt || 0;
  }

  if (type === "xtream") {
    entry.server = String(body.server ?? existing?.server ?? "").trim();
    entry.username = String(body.username ?? existing?.username ?? "").trim();
    entry.password = String(body.password ?? existing?.password ?? "").trim();
    entry.epgUrl = String(body.epgUrl ?? existing?.epgUrl ?? "").trim();
    entry.live = body.live !== undefined ? Boolean(body.live) : (existing?.live !== false);
    entry.movies = body.movies !== undefined ? Boolean(body.movies) : (existing?.movies !== false);
    entry.series = body.series !== undefined ? Boolean(body.series) : (existing?.series !== false);
  } else if (type === "m3u") {
    entry.url = String(body.url ?? existing?.url ?? "").trim();
    entry.epgUrl = String(body.epgUrl ?? existing?.epgUrl ?? "").trim();
    entry.live = body.live !== undefined ? Boolean(body.live) : (existing?.live !== false);
    entry.movies = body.movies !== undefined ? Boolean(body.movies) : (existing?.movies !== false);
    entry.series = body.series !== undefined ? Boolean(body.series) : (existing?.series !== false);
  } else if (type === "m3u_file") {
    const content = String(body.fileContent || "");
    if (content.trim()) {
      const fileId = existing?.fileId || id;
      entry.fileId = fileId;
      await env.PORTAL_KV.put(FILE_PREFIX + fileId, content);
    } else if (existing?.fileId) {
      entry.fileId = existing.fileId;
    } else {
      return { error: "Empty M3U file" };
    }
    entry.live = body.live !== undefined ? Boolean(body.live) : (existing?.live !== false);
    entry.movies = body.movies !== undefined ? Boolean(body.movies) : (existing?.movies !== false);
    entry.series = body.series !== undefined ? Boolean(body.series) : (existing?.series !== false);
  } else if (type === "stalker") {
    entry.portalUrl = String(body.portalUrl ?? existing?.portalUrl ?? "").trim();
    entry.mac = String(body.mac ?? existing?.mac ?? "").trim();
    entry.serialNumber = String(body.serialNumber ?? existing?.serialNumber ?? "").trim();
    entry.deviceId = String(body.deviceId ?? existing?.deviceId ?? "").trim();
    entry.deviceId2 = String(body.deviceId2 ?? existing?.deviceId2 ?? "").trim();
    entry.signature = String(body.signature ?? existing?.signature ?? "").trim();
    entry.login = String(body.login ?? existing?.login ?? "").trim();
    entry.password = String(body.password ?? existing?.password ?? "").trim();
    entry.live = body.live !== undefined ? Boolean(body.live) : (existing?.live !== false);
    entry.movies = body.movies !== undefined ? Boolean(body.movies) : Boolean(existing?.movies);
    entry.series = body.series !== undefined ? Boolean(body.series) : Boolean(existing?.series);
  } else {
    return { error: "Unsupported type" };
  }
  return { entry };
}

function applyExpiry(entry, exp) {
  entry.expCheckedAt = Date.now();
  entry.expSource = "worker";
  if (exp.ok) {
    entry.expDate = exp.expDate || "";
    entry.expStatus = exp.expStatus || "";
    entry.expError = "";
  } else {
    // Keep any previously known date if a transient check failed.
    if (!entry.expDate) entry.expDate = "";
    if (!entry.expStatus) entry.expStatus = "";
    entry.expError = exp.error || "check_failed";
  }
}

function parseXtreamFromM3u(rawUrl) {
  try {
    const u = new URL(String(rawUrl || "").trim());
    const user = u.searchParams.get("username");
    const pass = u.searchParams.get("password");
    if (!user || pass === null) return null;
    if (!/\/get\.php$/i.test(u.pathname) && !/\/player_api\.php$/i.test(u.pathname)) return null;
    return { server: u.origin, username: user, password: pass };
  } catch {
    return null;
  }
}

async function checkPlaylistExpiry(entry) {
  try {
    if (entry.type === "xtream") return await fetchXtreamExpiry(entry);
    if (entry.type === "stalker") return await fetchStalkerExpiry(entry);
    if (entry.type === "m3u") {
      const xt = parseXtreamFromM3u(entry.url);
      if (xt) return await fetchXtreamExpiry({ ...entry, ...xt });
    }
    return { ok: false, error: "unsupported" };
  } catch (e) {
    const msg = String(e?.message || "timeout").slice(0, 60);
    return { ok: false, error: msg.includes("abort") || msg.includes("timed out") ? "timeout" : "unreachable" };
  }
}

async function fetchXtreamExpiry(entry) {
  let base = String(entry.server || "").trim().replace(/\/+$/, "");
  if (!base || !entry.username) return { ok: false, error: "missing_creds" };
  if (!/^https?:\/\//i.test(base)) base = "http://" + base;
  const apiUrl =
    `${base}/player_api.php?username=${encodeURIComponent(entry.username)}` +
    `&password=${encodeURIComponent(entry.password || "")}`;
  const resp = await fetch(apiUrl, {
    headers: { "User-Agent": entry.userAgent || "IPTVSmartersPlayer" },
    signal: AbortSignal.timeout(7000),
  });
  if (!resp.ok) return { ok: false, error: `HTTP ${resp.status}` };
  const data = await resp.json().catch(() => null);
  const ui = data && data.user_info;
  if (!ui) return { ok: false, error: "invalid_response" };
  const status = String(ui.status || "").trim();
  const rawExp = ui.exp_date;
  let expDate = "";
  if (rawExp === null || rawExp === undefined || String(rawExp).trim() === "" || String(rawExp).toLowerCase() === "null" || String(rawExp) === "0") {
    expDate = "unlimited";
  } else if (/^\d+$/.test(String(rawExp).trim())) {
    const secs = Number(String(rawExp).trim());
    expDate = secs > 0 ? new Date(secs * 1000).toISOString().slice(0, 10) : "unlimited";
  } else {
    expDate = String(rawExp).trim();
  }
  return { ok: true, expDate, expStatus: status };
}

function stalkerCandidates(portalUrl) {
  let raw = String(portalUrl || "").trim().replace(/\/+$/, "");
  if (!raw) return [];
  if (!/^https?:\/\//i.test(raw)) raw = "http://" + raw;
  let origin = raw;
  try {
    origin = new URL(raw).origin;
  } catch {
    return [];
  }
  const out = [];
  if (/\.php(\?|$)/i.test(raw)) {
    out.push(raw.split("?")[0]);
  } else if (/\/c$/i.test(raw)) {
    const root = raw.slice(0, -2);
    out.push(`${root}/portal.php`, `${root}/server/load.php`, `${raw}/server/load.php`);
  } else {
    out.push(`${raw}/portal.php`, `${raw}/server/load.php`, `${raw}/c/server/load.php`);
  }
  const unique = [...new Set(out)];
  return unique.map((endpoint) => ({ endpoint, referer: `${origin}/c/` }));
}

function looksLikeExpiryValue(v) {
  const s = String(v ?? "").trim();
  return s.length > 0 && s.toLowerCase() !== "null" && !s.startsWith("0000") && s !== "0";
}

function extractStalkerExpiry(fields) {
  for (const key of STALKER_EXPIRY_KEYS) {
    if (looksLikeExpiryValue(fields[key])) return String(fields[key]).trim();
  }
  const phone = String(fields.phone ?? "").trim();
  if (looksLikeExpiryValue(phone) && /(\d{4}|\d{1,2}[./-]\d{1,2})/.test(phone)) {
    return phone;
  }
  return "";
}

async function fetchStalkerJson(endpoint, query, headers) {
  const sep = endpoint.includes("?") ? "&" : "?";
  const resp = await fetch(`${endpoint}${sep}${query}`, {
    headers,
    signal: AbortSignal.timeout(7000),
  });
  if (!resp.ok) return { _http: resp.status };
  const text = await resp.text();
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function flattenObjectStrings(obj, out = {}) {
  if (!obj || typeof obj !== "object") return out;
  for (const [k, v] of Object.entries(obj)) {
    if (v === null || v === undefined) continue;
    if (typeof v === "string" || typeof v === "number" || typeof v === "boolean") {
      out[k] = String(v);
    }
  }
  return out;
}

async function fetchStalkerExpiry(entry) {
  const mac = String(entry.mac || "").trim().toUpperCase();
  if (!entry.portalUrl || !mac) return { ok: false, error: "missing_creds" };
  const candidates = stalkerCandidates(entry.portalUrl);
  if (!candidates.length) return { ok: false, error: "invalid_url" };

  let lastErr = "unreachable";
  for (const cand of candidates) {
    try {
      const baseHeaders = {
        "User-Agent": entry.userAgent || STALKER_UA,
        "Referer": entry.httpReferer || cand.referer,
        "Cookie": `mac=${encodeURIComponent(mac)}; stb_lang=en; timezone=UTC`,
        "X-User-Agent": "Model: MAG250; Link: WiFi",
      };
      const hs = await fetchStalkerJson(
        cand.endpoint,
        "type=stb&action=handshake&token=&prehash=0&JsHttpRequest=1-xml",
        baseHeaders,
      );
      if (!hs || hs._http) {
        if (hs?._http) lastErr = `HTTP ${hs._http}`;
        continue;
      }
      const token = hs?.js?.token;
      if (!token) {
        lastErr = "auth_failed";
        continue;
      }
      const authHeaders = { ...baseHeaders, Authorization: `Bearer ${token}` };
      const fields = {};
      const sn = entry.serialNumber ? `&sn=${encodeURIComponent(entry.serialNumber)}` : "";
      const dev1 = entry.deviceId ? `&device_id=${encodeURIComponent(entry.deviceId)}` : "";
      const dev2 = entry.deviceId2 ? `&device_id2=${encodeURIComponent(entry.deviceId2)}` : "";
      const sig = entry.signature ? `&signature=${encodeURIComponent(entry.signature)}` : "";

      const profile = await fetchStalkerJson(
        cand.endpoint,
        `type=stb&action=get_profile&hd=1&stb_type=MAG250&mac=${encodeURIComponent(mac)}${sn}${dev1}${dev2}${sig}&prehash=0&JsHttpRequest=1-xml`,
        authHeaders,
      );
      if (profile?.js && typeof profile.js === "object") flattenObjectStrings(profile.js, fields);

      const account = await fetchStalkerJson(
        cand.endpoint,
        "type=account_info&action=get_main_info&JsHttpRequest=1-xml",
        authHeaders,
      );
      if (account?.js && typeof account.js === "object") {
        // account_info wins over get_profile when present.
        flattenObjectStrings(account.js, fields);
      }

      const expDate = extractStalkerExpiry(fields);
      const status = String(fields.status || fields.account_status || "").trim();
      if (expDate) return { ok: true, expDate, expStatus: status === "1" ? "Active" : status };
      return { ok: false, error: "not_provided" };
    } catch (e) {
      lastErr = String(e?.message || "").includes("abort") ? "timeout" : "blocked";
    }
  }
  return { ok: false, error: lastErr };
}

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
  button.edit{background:#1f6feb;border-color:#388bfd;width:auto;margin:0;padding:6px 12px;font-size:13px}
  button.del{background:#b62324;border-color:#da3633;width:auto;margin:0;padding:6px 12px;font-size:13px}
  button.chk{background:#21262d;border-color:#30363d;width:auto;margin:0;padding:6px 9px;font-size:13px}
  button:disabled{opacity:.55;cursor:wait}
  .row{display:flex;gap:10px;flex-wrap:wrap}
  .row>div{flex:1;min-width:180px}
  .checks{display:flex;gap:18px;flex-wrap:wrap;margin-top:10px;align-items:center}
  .checks label{display:flex;align-items:center;margin:0;color:#e6edf3;font-size:14px}
  .profiles{display:flex;gap:8px;flex-wrap:wrap;margin-top:10px}
  .prof{background:#0d1117;border:1px solid #30363d;border-radius:12px;padding:10px 14px;cursor:pointer;display:flex;align-items:center;gap:8px;width:auto;margin:0;font-weight:500;color:#e6edf3}
  .prof.active{background:#1f6feb;border-color:#388bfd;color:#fff}
  .count{background:rgba(255,255,255,.14);border-radius:999px;padding:1px 7px;font-size:12px}
  .item{display:flex;justify-content:space-between;align-items:center;padding:12px 0;border-bottom:1px solid #21262d;gap:12px}
  .item:last-child{border-bottom:none}
  .info{flex:1;min-width:0}
  .actions{display:flex;gap:6px;align-items:center;flex-shrink:0}
  .badge{display:inline-block;padding:2px 8px;border-radius:999px;background:#1f6feb;font-size:11px;margin-right:4px}
  .pbadge{display:inline-block;padding:2px 8px;border-radius:999px;background:#30363d;font-size:11px;margin-right:4px;color:#c9d1d9}
  .exp{font-size:12px;margin-top:4px;display:inline-block;padding:2px 8px;border-radius:6px;background:#21262d;color:#8b949e}
  .exp.ok{background:rgba(46,160,67,.16);color:#3fb950}
  .exp.warn{background:rgba(210,153,34,.18);color:#d29922}
  .exp.bad{background:rgba(248,81,73,.18);color:#f85149}
  .exp.info{background:rgba(56,139,253,.14);color:#79c0ff}
  .muted{color:#8b949e;font-size:13px;margin-top:3px}
  .hide{display:none!important}
  .headRow{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
  .modalBg{position:fixed;inset:0;background:rgba(0,0,0,.72);display:flex;align-items:flex-start;justify-content:center;padding:16px;overflow-y:auto;z-index:99}
  .modal{background:#161b22;border:1px solid #30363d;border-radius:14px;padding:18px;width:100%;max-width:560px;margin:24px auto}
  .modalBtns{display:flex;gap:10px;margin-top:16px}
  .modalBtns button{margin-top:0}
  .modalBtns button.cancel{background:#21262d;border-color:#30363d;width:auto;padding:10px 20px}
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
        <div class="checks">
          <label><input id="m3u_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="m3u_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="m3u_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="f_m3u_file" class="hide">
        <label>اختر ملف M3U / M3U8</label>
        <input id="m3u_file" type="file" accept=".m3u,.m3u8,.txt" />
        <div class="checks">
          <label><input id="m3uf_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="m3uf_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="m3uf_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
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
      <div class="headRow" style="margin-bottom:6px">
        <h2 id="listTitle" style="margin:0">القوائم المحفوظة</h2>
        <button class="sec" id="chkAllBtn" onclick="checkAllExpiry()">🔄 فحص الصلاحية للكل</button>
      </div>
      <div id="chkMsg" class="muted" style="margin-bottom:6px"></div>
      <div id="list"></div>
    </div>
  </div>

  <!-- Edit Modal -->
  <div id="editModal" class="modalBg hide" onclick="if(event.target===this)closeEdit()">
    <div class="modal">
      <div class="headRow">
        <h2>✏️ تعديل القائمة <span id="ed_type_badge" class="badge"></span></h2>
        <button class="sec" onclick="closeEdit()">✕</button>
      </div>
      <input type="hidden" id="ed_id" />
      <input type="hidden" id="ed_type" />
      <div class="row">
        <div>
          <label>اسم القائمة</label>
          <input id="ed_name" />
        </div>
        <div>
          <label>البروفايل</label>
          <select id="ed_profile"></select>
        </div>
      </div>

      <div id="ed_f_xtream" class="hide">
        <div class="row">
          <div><label>Server URL</label><input id="ed_xt_server" dir="ltr" /></div>
          <div><label>Username</label><input id="ed_xt_user" dir="ltr" /></div>
          <div><label>Password</label><input id="ed_xt_pass" dir="ltr" /></div>
        </div>
        <label>EPG URL (اختياري)</label><input id="ed_xt_epg" dir="ltr" />
        <div class="checks">
          <label><input id="ed_xt_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_xt_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_xt_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_m3u" class="hide">
        <label>رابط M3U / M3U8</label><input id="ed_m3u_url" dir="ltr" />
        <label>EPG URL (اختياري)</label><input id="ed_m3u_epg" dir="ltr" />
        <div class="checks">
          <label><input id="ed_m3u_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_m3u_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_m3u_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_m3u_file" class="hide">
        <label>استبدال ملف M3U (اختياري — اتركه فارغاً للإبقاء على الملف الحالي)</label>
        <input id="ed_m3u_file" type="file" accept=".m3u,.m3u8,.txt" />
        <div class="checks">
          <label><input id="ed_m3uf_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_m3uf_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_m3uf_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_stalker" class="hide">
        <div class="row">
          <div><label>Portal URL</label><input id="ed_st_url" dir="ltr" /></div>
          <div><label>MAC Address</label><input id="ed_st_mac" dir="ltr" /></div>
        </div>
        <div class="row">
          <div><label>Serial Number (اختياري)</label><input id="ed_st_sn" dir="ltr" /></div>
          <div><label>Login (اختياري)</label><input id="ed_st_login" dir="ltr" /></div>
          <div><label>Password (اختياري)</label><input id="ed_st_pass" dir="ltr" /></div>
        </div>
        <div class="row">
          <div><label>Device ID (اختياري)</label><input id="ed_st_d1" dir="ltr" /></div>
          <div><label>Device ID 2 (اختياري)</label><input id="ed_st_d2" dir="ltr" /></div>
          <div><label>Signature (اختياري)</label><input id="ed_st_sig" dir="ltr" /></div>
        </div>
        <div class="checks">
          <label><input id="ed_st_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_st_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_st_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div class="row">
        <div><label>User-Agent (اختياري)</label><input id="ed_ua" dir="ltr" /></div>
        <div><label>Referer (اختياري)</label><input id="ed_ref" dir="ltr" /></div>
      </div>
      <label>تاريخ الانتهاء يدوياً (اختياري — اتركه فارغاً للفحص التلقائي)</label>
      <input id="ed_exp" placeholder="مثال: 2027-05-15" dir="ltr" />
      <div class="muted" style="margin-top:8px">
        التعديلات تُحفظ فوراً في كلاود فلير. (لتطبيق التعديل على قائمة مُزامنة مسبقاً داخل التطبيق اضغط «إعادة تعيين المتزامنة» ثم «مزامنة الآن».)
      </div>
      <div id="ed_msg" style="margin-top:8px;font-size:13px;color:#f85149"></div>
      <div class="modalBtns">
        <button id="ed_save_btn" onclick="saveEdit()">حفظ التعديلات</button>
        <button class="cancel" onclick="closeEdit()">إلغاء</button>
      </div>
    </div>
  </div>

<script>
const tokenInput = document.getElementById('token');
tokenInput.value = localStorage.getItem('owntv_portal_token') || '';
let allProfiles = [];
let allPlaylists = [];
let selectedProfile = null;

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

function parseDaysLeft(val) {
  const s = String(val || '').trim();
  if (!s) return null;
  let d = null;
  if (/^\\d{4}-\\d{2}-\\d{2}/.test(s)) {
    d = new Date(s.slice(0, 10) + 'T00:00:00Z');
  } else {
    const m = s.match(/^(\\d{1,2})[./-](\\d{1,2})[./-](\\d{4})/);
    if (m) d = new Date(\`\${m[3]}-\${m[2].padStart(2,'0')}-\${m[1].padStart(2,'0')}T00:00:00Z\`);
    else {
      const t = Date.parse(s);
      if (!isNaN(t)) d = new Date(t);
    }
  }
  if (!d || isNaN(d.getTime())) return null;
  return Math.ceil((d.getTime() - Date.now()) / 86400000);
}

function renderExpiryBadge(p) {
  const val = String(p.expDate || '').trim();
  const src = p.expSource === 'manual' ? ' (يدوي)' : (p.expSource === 'app' ? ' (من التطبيق)' : '');
  if (val.toLowerCase() === 'unlimited') {
    return \`<div class="exp info">♾️ غير محدود\${src}</div>\`;
  }
  if (val) {
    const days = parseDaysLeft(val);
    if (days !== null) {
      if (days < 0) return \`<div class="exp bad">⛔ منتهي: \${esc(val)} (منذ \${Math.abs(days)} يوم)\${src}</div>\`;
      if (days <= 14) return \`<div class="exp warn">⚠️ ينتهي: \${esc(val)} (متبقي \${days} يوم)\${src}</div>\`;
      return \`<div class="exp ok">📅 ينتهي: \${esc(val)} (متبقي \${days} يوم)\${src}</div>\`;
    }
    return \`<div class="exp ok">📅 الصلاحية: \${esc(val)}\${src}</div>\`;
  }
  if (p.type === 'm3u' || p.type === 'm3u_file') {
    return '';
  }
  if (p.expError) {
    const map = {
      timeout: 'انتهى وقت الاتصال بالسيرفر',
      blocked: 'السيرفر رفض فحص كلاود فلير',
      auth_failed: 'فشل تسجيل الدخول للسيرفر',
      not_provided: 'السيرفر لا يُرجع تاريخ الانتهاء',
      unreachable: 'تعذّر الوصول للسيرفر',
      missing_creds: 'بيانات الدخول غير مكتملة',
      invalid_response: 'رد غير معروف من السيرفر',
    };
    const reason = map[p.expError] || p.expError;
    return \`<div class="exp">❓ الصلاحية: \${esc(reason)}</div>\`;
  }
  return \`<div class="exp">⏳ اضغط 🔄 لفحص الصلاحية</div>\`;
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
    const scope = (p.type === 'xtream' || p.type === 'stalker' || p.type === 'm3u' || p.type === 'm3u_file')
      ? \`<div class="muted">\${p.live !== false ? 'Live ✓ ' : ''}\${p.movies ? 'Movies ✓ ' : ''}\${p.series ? 'Series ✓' : ''}</div>\`
      : '';
    const isXtM3u = p.type === 'm3u' && /\/(get|player_api)\.php/i.test(p.url || '') && /username=/i.test(p.url || '');
    const checkBtn = (p.type === 'xtream' || p.type === 'stalker' || isXtM3u)
      ? \`<button class="chk" title="فحص الصلاحية" onclick="checkOneExpiry('\${esc(p.id)}', this)">🔄</button>\`
      : '';
    return \`
      <div class="item">
        <div class="info">
          <div>
            <strong>\${esc(p.name)}</strong>
            <span class="badge">\${esc(p.type)}</span>
            \${profTag}
          </div>
          \${renderExpiryBadge(p)}
          \${scope}
        </div>
        <div class="actions">
          \${checkBtn}
          <button class="edit" onclick="openEdit('\${esc(p.id)}')">تعديل</button>
          <button class="del" onclick="del('\${esc(p.id)}')">حذف</button>
        </div>
      </div>\`;
  }).join('');
}

function esc(s){return String(s||'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}

function openEdit(id) {
  const p = allPlaylists.find(x => x.id === id);
  if (!p) return;
  document.getElementById('ed_id').value = p.id;
  document.getElementById('ed_type').value = p.type;
  document.getElementById('ed_type_badge').textContent = p.type;
  document.getElementById('ed_name').value = p.name || '';
  document.getElementById('ed_ua').value = p.userAgent || '';
  document.getElementById('ed_ref').value = p.httpReferer || '';
  document.getElementById('ed_exp').value = p.expSource === 'manual' ? (p.expDate || '') : '';
  document.getElementById('ed_msg').textContent = '';

  const profSel = document.getElementById('ed_profile');
  const opts = ['<option value="">البروفايل النشط (الافتراضي)</option>'];
  for (const pr of allProfiles) {
    const sel = Number(p.profileId) === pr.id ? 'selected' : '';
    opts.push(\`<option value="\${pr.id}" \${sel}>\${esc(pr.name)}</option>\`);
  }
  profSel.innerHTML = opts.join('');

  for (const k of ['xtream','m3u','m3u_file','stalker']) {
    document.getElementById('ed_f_' + k).classList.toggle('hide', k !== p.type);
  }
  if (p.type === 'xtream') {
    document.getElementById('ed_xt_server').value = p.server || '';
    document.getElementById('ed_xt_user').value = p.username || '';
    document.getElementById('ed_xt_pass').value = p.password || '';
    document.getElementById('ed_xt_epg').value = p.epgUrl || '';
    document.getElementById('ed_xt_live').checked = p.live !== false;
    document.getElementById('ed_xt_movies').checked = p.movies !== false;
    document.getElementById('ed_xt_series').checked = p.series !== false;
  } else if (p.type === 'm3u') {
    document.getElementById('ed_m3u_url').value = p.url || '';
    document.getElementById('ed_m3u_epg').value = p.epgUrl || '';
    document.getElementById('ed_m3u_live').checked = p.live !== false;
    document.getElementById('ed_m3u_movies').checked = Boolean(p.movies);
    document.getElementById('ed_m3u_series').checked = Boolean(p.series);
  } else if (p.type === 'm3u_file') {
    document.getElementById('ed_m3u_file').value = '';
    document.getElementById('ed_m3uf_live').checked = p.live !== false;
    document.getElementById('ed_m3uf_movies').checked = Boolean(p.movies);
    document.getElementById('ed_m3uf_series').checked = Boolean(p.series);
  } else if (p.type === 'stalker') {
    document.getElementById('ed_st_url').value = p.portalUrl || '';
    document.getElementById('ed_st_mac').value = p.mac || '';
    document.getElementById('ed_st_sn').value = p.serialNumber || '';
    document.getElementById('ed_st_login').value = p.login || '';
    document.getElementById('ed_st_pass').value = p.password || '';
    document.getElementById('ed_st_d1').value = p.deviceId || '';
    document.getElementById('ed_st_d2').value = p.deviceId2 || '';
    document.getElementById('ed_st_sig').value = p.signature || '';
    document.getElementById('ed_st_live').checked = p.live !== false;
    document.getElementById('ed_st_movies').checked = Boolean(p.movies);
    document.getElementById('ed_st_series').checked = Boolean(p.series);
  }
  document.getElementById('editModal').classList.remove('hide');
}

function closeEdit() {
  document.getElementById('editModal').classList.add('hide');
}

async function saveEdit() {
  const id = document.getElementById('ed_id').value;
  const type = document.getElementById('ed_type').value;
  const pidRaw = document.getElementById('ed_profile').value;
  const pid = pidRaw ? Number(pidRaw) : null;
  const prof = pid ? allProfiles.find(pr => pr.id === pid) : null;

  const payload = {
    type,
    name: document.getElementById('ed_name').value.trim(),
    profileId: pid,
    profileName: prof ? prof.name : '',
    userAgent: document.getElementById('ed_ua').value.trim(),
    httpReferer: document.getElementById('ed_ref').value.trim(),
    manualExpiry: document.getElementById('ed_exp').value.trim(),
  };
  if (type === 'xtream') {
    payload.server = document.getElementById('ed_xt_server').value.trim();
    payload.username = document.getElementById('ed_xt_user').value.trim();
    payload.password = document.getElementById('ed_xt_pass').value.trim();
    payload.epgUrl = document.getElementById('ed_xt_epg').value.trim();
    payload.live = document.getElementById('ed_xt_live').checked;
    payload.movies = document.getElementById('ed_xt_movies').checked;
    payload.series = document.getElementById('ed_xt_series').checked;
  } else if (type === 'm3u') {
    payload.url = document.getElementById('ed_m3u_url').value.trim();
    payload.epgUrl = document.getElementById('ed_m3u_epg').value.trim();
    payload.live = document.getElementById('ed_m3u_live').checked;
    payload.movies = document.getElementById('ed_m3u_movies').checked;
    payload.series = document.getElementById('ed_m3u_series').checked;
  } else if (type === 'm3u_file') {
    const f = document.getElementById('ed_m3u_file').files[0];
    if (f) payload.fileContent = await f.text();
    payload.live = document.getElementById('ed_m3uf_live').checked;
    payload.movies = document.getElementById('ed_m3uf_movies').checked;
    payload.series = document.getElementById('ed_m3uf_series').checked;
  } else if (type === 'stalker') {
    payload.portalUrl = document.getElementById('ed_st_url').value.trim();
    payload.mac = document.getElementById('ed_st_mac').value.trim();
    payload.serialNumber = document.getElementById('ed_st_sn').value.trim();
    payload.login = document.getElementById('ed_st_login').value.trim();
    payload.password = document.getElementById('ed_st_pass').value.trim();
    payload.deviceId = document.getElementById('ed_st_d1').value.trim();
    payload.deviceId2 = document.getElementById('ed_st_d2').value.trim();
    payload.signature = document.getElementById('ed_st_sig').value.trim();
    payload.live = document.getElementById('ed_st_live').checked;
    payload.movies = document.getElementById('ed_st_movies').checked;
    payload.series = document.getElementById('ed_st_series').checked;
  }

  const btn = document.getElementById('ed_save_btn');
  btn.disabled = true;
  btn.textContent = 'جارٍ الحفظ...';
  try {
    const r = await fetch('/api/playlists/' + encodeURIComponent(id), {
      method: 'PUT',
      headers: headers(),
      body: JSON.stringify(payload),
    });
    if (!r.ok) {
      document.getElementById('ed_msg').textContent = 'فشل حفظ التعديلات';
      return;
    }
    closeEdit();
    await refreshAll(false);
  } finally {
    btn.disabled = false;
    btn.textContent = 'حفظ التعديلات';
  }
}

async function checkOneExpiry(id, btn) {
  if (btn) { btn.disabled = true; btn.textContent = '…'; }
  try {
    await fetch('/api/playlists/' + encodeURIComponent(id) + '/check-expiry', {
      method: 'POST',
      headers: headers(),
    });
    await refreshAll(false);
  } finally {
    if (btn) { btn.disabled = false; btn.textContent = '🔄'; }
  }
}

async function checkAllExpiry() {
  const btn = document.getElementById('chkAllBtn');
  const msg = document.getElementById('chkMsg');
  btn.disabled = true;
  msg.textContent = 'جارٍ فحص الصلاحية لجميع القوائم...';
  try {
    const r = await fetch('/api/playlists/check-expiry', {
      method: 'POST',
      headers: headers(),
      body: JSON.stringify({}),
    });
    if (r.ok) {
      msg.textContent = 'اكتمل فحص الصلاحية.';
      await refreshAll(false);
    } else {
      msg.textContent = 'تعذّر فحص الصلاحية.';
    }
  } finally {
    btn.disabled = false;
  }
}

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
    payload.live = document.getElementById('m3u_live').checked;
    payload.movies = document.getElementById('m3u_movies').checked;
    payload.series = document.getElementById('m3u_series').checked;
  } else if (type === 'm3u_file') {
    const f = document.getElementById('m3u_file').files[0];
    if (!f) { alert('اختر ملف M3U أولاً'); return; }
    payload.fileContent = await f.text();
    payload.live = document.getElementById('m3uf_live').checked;
    payload.movies = document.getElementById('m3uf_movies').checked;
    payload.series = document.getElementById('m3uf_series').checked;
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
  if (!confirm('متأكد من حذف هذه القائمة؟')) return;
  await fetch('/api/playlists/' + encodeURIComponent(id), { method:'DELETE', headers: headers() });
  await refreshAll(false);
}
if (tokenInput.value) { refreshAll(false); }
</script>
</body>
</html>`;
