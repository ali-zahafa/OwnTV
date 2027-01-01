/**
 * OwnTV Private Playlist Hub — Single-file Cloudflare Worker + KV backend.
 *
 * Features:
 * - Modern frosted-glass UI (Obsidian & Aurora theme, mobile-first, RTL Arabic)
 * - Password login + real WebAuthn Passkey / Biometric unlock (fingerprint / Face ID)
 *   verified cryptographically server-side via Web Crypto ES256 (P-256)
 * - Two-way profile sync with OwnTV (/api/profiles)
 * - Add / edit / delete playlists of all 4 types (Stalker, Xtream, M3U URL, M3U File)
 *   with Live / Movies / Series toggles on every type
 * - Automatic & manual expiry checker:
 *     - Xtream & Xtream-style get.php M3U links (player_api.php)
 *     - Stalker/Ministra portals (MAG250 handshake + get_profile + account_info)
 *     - App push endpoint: POST /api/expiry
 *     - Manual override inside Edit modal
 * - Private JSON manifest endpoint (/api/manifest) consumed automatically by OwnTV
 *
 * Required Cloudflare bindings:
 * - KV Namespace binding: PORTAL_KV
 * - Secret env var: PORTAL_PASSWORD (your private login & API token)
 */

const MANIFEST_KEY = "playlists_json";
const PROFILES_KEY = "app_profiles_json";
const WEBAUTHN_CREDS_KEY = "webauthn_creds_json";
const DEVICE_TOKENS_KEY = "device_tokens_json";
const DEVICE_TOKEN_PREFIX = "dev_tok:";
const FILE_TOKEN_PREFIX = "file_tok:";
const PAIR_PREFIX = "wa_pair:";
const CHALLENGE_PREFIX = "wa_chal:";
const SESSION_PREFIX = "wa_sess:";
const FILE_PREFIX = "m3u_file:";
const SESSION_TTL_SECS = 60 * 60 * 24 * 30; // 30 days
const PAIR_TTL_SECS = 300; // 5 minutes
const FILE_TOKEN_TTL_SECS = 60 * 60 * 24 * 7; // 7 days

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

    // --- WebAuthn Passkey / Biometric endpoints ---
    if (path === "/api/webauthn/status" && request.method === "GET") {
      const creds = await loadWebAuthnCreds(env);
      return json({ enabled: creds.length > 0, count: creds.length });
    }

    if (path === "/api/webauthn/register-options" && request.method === "POST") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
      const challengeBytes = crypto.getRandomValues(new Uint8Array(32));
      const challenge = b64uEncode(challengeBytes);
      const userId = b64uEncode(new TextEncoder().encode("owntv-private-owner"));
      await env.PORTAL_KV.put(CHALLENGE_PREFIX + challenge, JSON.stringify({ kind: "register", at: Date.now() }), {
        expirationTtl: 180,
      });
      const existing = await loadWebAuthnCreds(env);
      return json({
        challenge,
        rp: { name: "Ali TV Hub", id: url.hostname },
        user: { id: userId, name: "owner", displayName: "Ali TV Owner" },
        pubKeyCredParams: [{ type: "public-key", alg: -7 }],
        authenticatorSelection: {
          authenticatorAttachment: "platform",
          userVerification: "required",
          residentKey: "preferred",
        },
        timeout: 60000,
        attestation: "none",
        excludeCredentials: existing.map((c) => ({ id: c.id, type: "public-key" })),
      });
    }

    if (path === "/api/webauthn/register-verify" && request.method === "POST") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
      const body = await request.json().catch(() => ({}));
      const resp = body.response || {};
      const clientDataRaw = b64uDecode(resp.clientDataJSON || "");
      const attObjRaw = b64uDecode(resp.attestationObject || "");
      if (!clientDataRaw.length || !attObjRaw.length) return json({ error: "Invalid attestation payload" }, 400);

      let clientData;
      try {
        clientData = JSON.parse(new TextDecoder().decode(clientDataRaw));
      } catch {
        return json({ error: "Bad clientDataJSON" }, 400);
      }
      if (clientData.type !== "webauthn.create" || clientData.origin !== url.origin) {
        return json({ error: "Origin or type mismatch" }, 400);
      }
      const chalKey = CHALLENGE_PREFIX + String(clientData.challenge || "");
      const chalRaw = await env.PORTAL_KV.get(chalKey);
      if (!chalRaw) return json({ error: "Challenge expired" }, 400);
      await env.PORTAL_KV.delete(chalKey);

      const parsed = parseAttestationObject(attObjRaw);
      if (!parsed) return json({ error: "Unsupported authenticator key (ES256 P-256 required)" }, 400);
      const expectedRpHash = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(url.hostname)));
      if (!bytesEqual(parsed.rpIdHash, expectedRpHash)) {
        return json({ error: "RP ID hash mismatch" }, 400);
      }

      const creds = await loadWebAuthnCreds(env);
      const filtered = creds.filter((c) => c.id !== parsed.credId);
      filtered.push({
        id: parsed.credId,
        x: parsed.x,
        y: parsed.y,
        label: String(body.label || "جهازي").slice(0, 40),
        createdAt: Date.now(),
      });
      await env.PORTAL_KV.put(WEBAUTHN_CREDS_KEY, JSON.stringify(filtered));
      return json({ ok: true, count: filtered.length });
    }

    if (path === "/api/webauthn/login-options" && request.method === "POST") {
      const creds = await loadWebAuthnCreds(env);
      if (!creds.length) return json({ error: "no_biometric" }, 404);
      const challenge = b64uEncode(crypto.getRandomValues(new Uint8Array(32)));
      await env.PORTAL_KV.put(CHALLENGE_PREFIX + challenge, JSON.stringify({ kind: "login", at: Date.now() }), {
        expirationTtl: 180,
      });
      return json({
        challenge,
        rpId: url.hostname,
        allowCredentials: creds.map((c) => ({ id: c.id, type: "public-key" })),
        userVerification: "required",
        timeout: 60000,
      });
    }

    if (path === "/api/webauthn/login-verify" && request.method === "POST") {
      const body = await request.json().catch(() => ({}));
      const credId = String(body.id || body.rawId || "").trim();
      const resp = body.response || {};
      const clientDataRaw = b64uDecode(resp.clientDataJSON || "");
      const authDataRaw = b64uDecode(resp.authenticatorData || "");
      const sigDer = b64uDecode(resp.signature || "");
      if (!credId || !clientDataRaw.length || authDataRaw.length < 37 || !sigDer.length) {
        return json({ error: "Invalid assertion" }, 400);
      }

      let clientData;
      try {
        clientData = JSON.parse(new TextDecoder().decode(clientDataRaw));
      } catch {
        return json({ error: "Bad clientDataJSON" }, 400);
      }
      if (clientData.type !== "webauthn.get" || clientData.origin !== url.origin) {
        return json({ error: "Origin or type mismatch" }, 401);
      }
      const chalKey = CHALLENGE_PREFIX + String(clientData.challenge || "");
      const chalRaw = await env.PORTAL_KV.get(chalKey);
      if (!chalRaw) return json({ error: "Challenge expired" }, 401);
      await env.PORTAL_KV.delete(chalKey);

      const creds = await loadWebAuthnCreds(env);
      const cred = creds.find((c) => c.id === credId);
      if (!cred) return json({ error: "Unknown credential" }, 401);

      const expectedRpHash = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(url.hostname)));
      if (!bytesEqual(authDataRaw.slice(0, 32), expectedRpHash)) {
        return json({ error: "RP ID mismatch" }, 401);
      }
      // Flag bit 0 = User Present (UP)
      if ((authDataRaw[32] & 0x01) === 0) return json({ error: "User presence required" }, 401);

      const clientHash = new Uint8Array(await crypto.subtle.digest("SHA-256", clientDataRaw));
      const signedData = new Uint8Array(authDataRaw.length + clientHash.length);
      signedData.set(authDataRaw, 0);
      signedData.set(clientHash, authDataRaw.length);

      const sigRaw = derToP1363(sigDer);
      if (!sigRaw) return json({ error: "Malformed signature" }, 401);

      const key = await crypto.subtle.importKey(
        "jwk",
        { kty: "EC", crv: "P-256", x: cred.x, y: cred.y },
        { name: "ECDSA", namedCurve: "P-256" },
        false,
        ["verify"],
      );
      const valid = await crypto.subtle.verify(
        { name: "ECDSA", hash: "SHA-256" },
        key,
        sigRaw,
        signedData,
      );
      if (!valid) return json({ error: "Invalid biometric signature" }, 401);

      const sessionToken = "bio_" + b64uEncode(crypto.getRandomValues(new Uint8Array(24)));
      await env.PORTAL_KV.put(SESSION_PREFIX + sessionToken, JSON.stringify({ credId, at: Date.now() }), {
        expirationTtl: SESSION_TTL_SECS,
      });
      return json({ ok: true, sessionToken });
    }

    // --- QR Device Pairing & Revocable Device Tokens (read-only sync scope) ---
    if (path === "/api/pair/start" && request.method === "POST") {
      const code = generatePairCode();
      const pollSecret = b64uEncode(crypto.getRandomValues(new Uint8Array(24)));
      await env.PORTAL_KV.put(
        PAIR_PREFIX + code,
        JSON.stringify({ status: "pending", pollSecret, createdAt: Date.now() }),
        { expirationTtl: PAIR_TTL_SECS },
      );
      return json({
        code,
        pollSecret,
        pairUrl: `${url.origin}/pair?code=${code}`,
        expiresIn: PAIR_TTL_SECS,
      });
    }

    if (path === "/api/pair/poll" && request.method === "GET") {
      const code = (url.searchParams.get("code") || "").trim().toUpperCase();
      const secret = (url.searchParams.get("secret") || "").trim();
      if (!code || !secret) return json({ error: "Missing code or secret" }, 400);
      const raw = await env.PORTAL_KV.get(PAIR_PREFIX + code);
      if (!raw) return json({ status: "expired" }, 404);
      const rec = JSON.parse(raw);
      if (rec.pollSecret !== secret) return json({ error: "Forbidden" }, 403);
      if (rec.status !== "approved" || !rec.deviceToken) {
        return json({ status: "pending" });
      }
      // One-time pickup: remove the pairing record as soon as the TV receives its token.
      await env.PORTAL_KV.delete(PAIR_PREFIX + code);
      return json({
        status: "approved",
        manifestUrl: `${url.origin}/api/manifest`,
        deviceToken: rec.deviceToken,
        deviceId: rec.deviceId,
        label: rec.label || "Ali TV",
      });
    }

    if (path === "/api/pair/approve" && request.method === "POST") {
      if ((await authRole(request, url, env)).role !== "admin") return json({ error: "Unauthorized" }, 401);
      const body = await request.json().catch(() => ({}));
      const code = String(body.code || "").trim().toUpperCase();
      const label = String(body.label || "Ali TV").trim().slice(0, 48) || "Ali TV";
      if (!code) return json({ error: "Missing pairing code" }, 400);
      const raw = await env.PORTAL_KV.get(PAIR_PREFIX + code);
      if (!raw) return json({ error: "Pairing code expired or invalid" }, 404);
      const rec = JSON.parse(raw);
      if (rec.status === "approved") return json({ error: "Already approved" }, 409);

      const deviceId = "devid_" + Date.now() + "_" + b64uEncode(crypto.getRandomValues(new Uint8Array(4)));
      const deviceToken = "dev_" + b64uEncode(crypto.getRandomValues(new Uint8Array(24)));
      const preview = deviceToken.slice(0, 8) + "…" + deviceToken.slice(-4);
      await env.PORTAL_KV.put(DEVICE_TOKEN_PREFIX + deviceToken, JSON.stringify({ deviceId, label, createdAt: Date.now() }));
      const devices = await loadDevices(env);
      devices.push({ id: deviceId, label, preview, token: deviceToken, createdAt: Date.now(), lastSeenAt: 0 });
      await env.PORTAL_KV.put(DEVICE_TOKENS_KEY, JSON.stringify(devices));

      rec.status = "approved";
      rec.deviceId = deviceId;
      rec.deviceToken = deviceToken;
      rec.label = label;
      rec.approvedAt = Date.now();
      await env.PORTAL_KV.put(PAIR_PREFIX + code, JSON.stringify(rec), { expirationTtl: 120 });
      return json({ ok: true, device: { id: deviceId, label, preview, createdAt: Date.now() } });
    }

    if (path === "/api/devices" && request.method === "GET") {
      if ((await authRole(request, url, env)).role !== "admin") return json({ error: "Unauthorized" }, 401);
      const devices = await loadDevices(env);
      return json({
        devices: devices.map((d) => ({
          id: d.id,
          label: d.label,
          preview: d.preview,
          createdAt: d.createdAt || 0,
          lastSeenAt: d.lastSeenAt || 0,
        })),
      });
    }

    if (path.startsWith("/api/devices/") && request.method === "DELETE") {
      if ((await authRole(request, url, env)).role !== "admin") return json({ error: "Unauthorized" }, 401);
      const id = decodeURIComponent(path.replace("/api/devices/", ""));
      const devices = await loadDevices(env);
      const target = devices.find((d) => d.id === id);
      if (target && target.token) {
        await env.PORTAL_KV.delete(DEVICE_TOKEN_PREFIX + target.token);
      }
      await env.PORTAL_KV.put(DEVICE_TOKENS_KEY, JSON.stringify(devices.filter((d) => d.id !== id)));
      return json({ ok: true });
    }

    // --- Core API endpoints ---
    if (path === "/api/profiles" && request.method === "GET") {
      const auth = await authRole(request, url, env);
      if (auth.role !== "admin" && auth.role !== "device") return json({ error: "Unauthorized" }, 401);
      return json({ profiles: await loadProfiles(env) });
    }

    if (path === "/api/profiles" && request.method === "POST") {
      const auth = await authRole(request, url, env);
      if (auth.role !== "admin" && auth.role !== "device") return json({ error: "Unauthorized" }, 401);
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
      const auth = await authRole(request, url, env);
      if (auth.role !== "admin" && auth.role !== "device") {
        return json({ error: "Unauthorized" }, 401);
      }
      // Never embed PORTAL_PASSWORD inside m3u_file URLs!
      // Paired devices reuse their own revocable dev_* token; admin callers get a short-lived read-only m3f_* token.
      let fileToken = auth.role === "device" ? auth.token : "";
      if (!fileToken) {
        fileToken = "m3f_" + b64uEncode(crypto.getRandomValues(new Uint8Array(18)));
        await env.PORTAL_KV.put(FILE_TOKEN_PREFIX + fileToken, "1", { expirationTtl: FILE_TOKEN_TTL_SECS });
      }
      const list = await loadPlaylists(env);
      const out = list.map((p) => {
        if (p.type === "m3u_file" && p.fileId) {
          return {
            ...p,
            type: "m3u",
            url: `${url.origin}/api/files/${encodeURIComponent(p.fileId)}.m3u?token=${encodeURIComponent(fileToken)}`,
          };
        }
        return p;
      });
      return json({ version: 2, profiles: await loadProfiles(env), playlists: out });
    }

    if (path.startsWith("/api/files/") && request.method === "GET") {
      const auth = await authRole(request, url, env);
      if (auth.role === "none") {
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
      if ((await authRole(request, url, env)).role !== "admin") return json({ error: "Unauthorized" }, 401);
      const creds = await loadWebAuthnCreds(env);
      const devices = await loadDevices(env);
      return json({
        profiles: await loadProfiles(env),
        playlists: await loadPlaylists(env),
        biometricEnabled: creds.length > 0,
        deviceCount: devices.length,
      });
    }

    if (path === "/api/playlists" && request.method === "POST") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
      const body = await request.json();
      const list = await loadPlaylists(env);
      const id = body.id || `${body.type || "p"}_${Date.now()}`;
      const built = await buildPlaylistEntry(id, body, null, env);
      if (built.error) return json({ error: built.error }, 400);
      const entry = built.entry;
      if (entry.expSource !== "manual" && (entry.type === "xtream" || entry.type === "stalker" || entry.type === "m3u")) {
        const exp = await checkPlaylistExpiry(entry);
        if (exp.error !== "unsupported") applyExpiry(entry, exp);
      }
      list.push(entry);
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry });
    }

    if (path === "/api/playlists/check-expiry" && request.method === "POST") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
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

    if (path === "/api/expiry" && request.method === "POST") {
      const auth = await authRole(request, url, env);
      if (auth.role !== "admin" && auth.role !== "device") return json({ error: "Unauthorized" }, 401);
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

    if (path.startsWith("/api/playlists/") && path.endsWith("/check-expiry") && request.method === "POST") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
      const id = decodeURIComponent(path.slice("/api/playlists/".length, -"/check-expiry".length));
      const list = await loadPlaylists(env);
      const target = list.find((x) => x.id === id);
      if (!target) return json({ error: "Not found" }, 404);
      const exp = await checkPlaylistExpiry(target);
      applyExpiry(target, exp);
      await env.PORTAL_KV.put(MANIFEST_KEY, JSON.stringify(list));
      return json({ ok: true, entry: target });
    }

    if (path.startsWith("/api/playlists/") && request.method === "PUT") {
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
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
        // Keep manual override.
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
      if (!(await isAuthorized(request, url, env))) return json({ error: "Unauthorized" }, 401);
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
      headers: {
        "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store",
      },
    });
  },
};

// --- Playlist & Expiry helpers ---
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
  return [...new Set(out)].map((endpoint) => ({ endpoint, referer: `${origin}/c/` }));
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
        Referer: entry.httpReferer || cand.referer,
        Cookie: `mac=${encodeURIComponent(mac)}; stb_lang=en; timezone=UTC`,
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
      if (account?.js && typeof account.js === "object") flattenObjectStrings(account.js, fields);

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

// --- Auth & KV helpers ---
async function authRole(request, url, env) {
  const secret = env.PORTAL_PASSWORD;
  const auth = request.headers.get("Authorization") || "";
  const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  const headerKey = (request.headers.get("X-Portal-Key") || "").trim();
  const queryKey = (url.searchParams.get("token") || url.searchParams.get("key") || "").trim();
  const candidate = bearer || headerKey || queryKey;
  if (!candidate) return { role: "none", token: "" };
  if (secret && candidate === secret) return { role: "admin", token: candidate };
  if (candidate.startsWith("bio_")) {
    const sess = await env.PORTAL_KV.get(SESSION_PREFIX + candidate);
    if (sess !== null) return { role: "admin", token: candidate };
  }
  if (candidate.startsWith("dev_")) {
    const dev = await env.PORTAL_KV.get(DEVICE_TOKEN_PREFIX + candidate);
    if (dev !== null) return { role: "device", token: candidate };
  }
  if (candidate.startsWith("m3f_")) {
    const ft = await env.PORTAL_KV.get(FILE_TOKEN_PREFIX + candidate);
    if (ft !== null) return { role: "file", token: candidate };
  }
  return { role: "none", token: "" };
}

async function isAuthorized(request, url, env) {
  return (await authRole(request, url, env)).role === "admin";
}

function generatePairCode() {
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const bytes = crypto.getRandomValues(new Uint8Array(6));
  let code = "";
  for (let i = 0; i < 6; i++) code += alphabet[bytes[i] % alphabet.length];
  return code;
}

async function loadDevices(env) {
  const raw = await env.PORTAL_KV.get(DEVICE_TOKENS_KEY);
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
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

async function loadWebAuthnCreds(env) {
  const raw = await env.PORTAL_KV.get(WEBAUTHN_CREDS_KEY);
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
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" },
  });
}

// --- Minimal WebAuthn / CBOR / DER utilities ---
function b64uEncode(bytes) {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function b64uDecode(str) {
  if (!str) return new Uint8Array(0);
  const pad = str.replace(/-/g, "+").replace(/_/g, "/");
  const full = pad + "=".repeat((4 - (pad.length % 4)) % 4);
  const bin = atob(full);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function bytesEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

function cborDecode(buf, offset = 0) {
  const b = buf[offset];
  const major = b >> 5;
  let info = b & 0x1f;
  let pos = offset + 1;
  const readLen = () => {
    if (info < 24) return info;
    if (info === 24) return buf[pos++];
    if (info === 25) {
      const v = (buf[pos] << 8) | buf[pos + 1];
      pos += 2;
      return v;
    }
    if (info === 26) {
      const v = ((buf[pos] << 24) >>> 0) + (buf[pos + 1] << 16) + (buf[pos + 2] << 8) + buf[pos + 3];
      pos += 4;
      return v;
    }
    throw new Error("Unsupported CBOR int");
  };
  if (major === 0) return { val: readLen(), end: pos };
  if (major === 1) return { val: -1 - readLen(), end: pos };
  if (major === 2) {
    const len = readLen();
    return { val: buf.slice(pos, pos + len), end: pos + len };
  }
  if (major === 3) {
    const len = readLen();
    return { val: new TextDecoder().decode(buf.slice(pos, pos + len)), end: pos + len };
  }
  if (major === 4) {
    const len = readLen();
    const arr = [];
    for (let i = 0; i < len; i++) {
      const r = cborDecode(buf, pos);
      arr.push(r.val);
      pos = r.end;
    }
    return { val: arr, end: pos };
  }
  if (major === 5) {
    const len = readLen();
    const map = new Map();
    for (let i = 0; i < len; i++) {
      const k = cborDecode(buf, pos);
      const v = cborDecode(buf, k.end);
      map.set(k.val, v.val);
      pos = v.end;
    }
    return { val: map, end: pos };
  }
  if (major === 7) {
    if (info === 20) return { val: false, end: pos };
    if (info === 21) return { val: true, end: pos };
    if (info === 22) return { val: null, end: pos };
  }
  throw new Error("Unsupported CBOR type " + major);
}

function parseAttestationObject(attBytes) {
  try {
    const top = cborDecode(attBytes, 0).val;
    const authData = top.get("authData");
    if (!(authData instanceof Uint8Array) || authData.length < 55) return null;
    const rpIdHash = authData.slice(0, 32);
    const flags = authData[32];
    if ((flags & 0x40) === 0) return null; // AT flag required
    const credIdLen = (authData[53] << 8) | authData[54];
    const credIdBytes = authData.slice(55, 55 + credIdLen);
    const coseOffset = 55 + credIdLen;
    const cose = cborDecode(authData, coseOffset).val;
    // COSE EC2 (2), alg ES256 (-7), crv P-256 (1), x (-2), y (-3)
    if (cose.get(1) !== 2 || cose.get(3) !== -7 || cose.get(-1) !== 1) return null;
    const x = cose.get(-2);
    const y = cose.get(-3);
    if (!(x instanceof Uint8Array) || !(y instanceof Uint8Array) || x.length !== 32 || y.length !== 32) return null;
    return {
      rpIdHash,
      credId: b64uEncode(credIdBytes),
      x: b64uEncode(x),
      y: b64uEncode(y),
    };
  } catch {
    return null;
  }
}

function derToP1363(der) {
  try {
    if (der[0] !== 0x30) return null;
    let pos = 2;
    if (der[1] & 0x80) pos = 2 + (der[1] & 0x7f);
    if (der[pos++] !== 0x02) return null;
    const rLen = der[pos++];
    const r = der.slice(pos, pos + rLen);
    pos += rLen;
    if (der[pos++] !== 0x02) return null;
    const sLen = der[pos++];
    const s = der.slice(pos, pos + sLen);
    const out = new Uint8Array(64);
    const rCopy = r.length > 32 ? r.slice(r.length - 32) : r;
    const sCopy = s.length > 32 ? s.slice(s.length - 32) : s;
    out.set(rCopy, 32 - rCopy.length);
    out.set(sCopy, 64 - sCopy.length);
    return out;
  } catch {
    return null;
  }
}

// --- Modern Obsidian & Aurora Glass UI ---
// NOTE: Avoid escaped regex slashes `\/` inside JS template literals — always use new RegExp()!
const HTML_PAGE = `<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<meta name="theme-color" content="#0b0d14" />
<title>Ali TV · Hub</title>
<style>
  :root{
    --bg:#0b0d14;
    --surface:rgba(22,25,35,.82);
    --surface-2:rgba(30,34,48,.78);
    --stroke:rgba(255,255,255,.09);
    --text:#f1f5f9;
    --muted:#94a3b8;
    --primary:#4f8cff;
    --primary-2:#3b75e8;
    --emerald:#164b36;
    --emerald-border:#25855c;
    --emerald-text:#d1fae5;
    --danger:#ef4444;
    --warn:#f59e0b;
    --ok:#22c55e;
    --cyan:#06b6d4;
    --violet:#8b5cf6;
  }
  *{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
  html,body{margin:0;padding:0;min-height:100%;background:var(--bg);color:var(--text);font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
  body{
    background:
      radial-gradient(620px 420px at 85% -5%, rgba(79,140,255,.16), transparent 60%),
      radial-gradient(520px 380px at 10% 10%, rgba(139,92,246,.14), transparent 55%),
      radial-gradient(480px 360px at 50% 100%, rgba(6,182,212,.10), transparent 60%),
      var(--bg);
    background-attachment:fixed;
  }
  .hide{display:none!important}

  /* Login screen — clean glass card matching requested layout */
  .loginWrap{min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px}
  .loginCard{
    width:100%;max-width:420px;background:var(--surface);border:1px solid var(--stroke);
    border-radius:20px;padding:30px 24px 24px;backdrop-filter:blur(22px);
    box-shadow:0 24px 60px rgba(0,0,0,.55);
  }
  .loginCard h1{margin:0 0 8px;font-size:26px;font-weight:800;letter-spacing:-.2px}
  .loginSub{margin:0 0 22px;color:var(--muted);font-size:15px}
  .fieldLabel{display:block;color:var(--muted);font-size:14px;margin:0 0 8px}
  input,select,textarea{
    width:100%;padding:13px 14px;border-radius:12px;border:1px solid var(--stroke);
    background:rgba(9,11,18,.78);color:var(--text);font-size:15px;outline:none;transition:border-color .15s,box-shadow .15s;
  }
  input:focus,select:focus,textarea:focus{border-color:var(--primary);box-shadow:0 0 0 3px rgba(79,140,255,.18)}
  input[type=checkbox]{width:18px;height:18px;accent-color:var(--primary);margin:0;flex-shrink:0}
  button{
    width:100%;border:1px solid transparent;border-radius:12px;padding:13px 16px;
    font-size:15px;font-weight:700;cursor:pointer;color:#fff;transition:transform .08s,opacity .15s,filter .15s;
  }
  button:active{transform:scale(.985)}
  button:disabled{opacity:.55;cursor:wait}
  .btnPrimary{background:linear-gradient(135deg,#5a95ff,#3b75e8);margin-top:16px}
  .btnBio{
    background:linear-gradient(135deg,#18523a,#123f2d);border-color:rgba(52,211,153,.35);
    color:var(--emerald-text);margin-top:12px;
  }
  .forgotRow{margin-top:20px;text-align:right}
  .forgotLink{color:var(--muted);font-size:14px;text-decoration:underline;cursor:pointer;background:none;border:none;width:auto;padding:4px 0;font-weight:500}
  .loginMsg{margin-top:12px;font-size:13px;min-height:18px;color:#f87171}

  /* Main App Shell */
  .shell{max-width:900px;margin:0 auto;padding:16px 14px 96px}
  .topbar{
    display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;
    margin-bottom:16px;padding:14px 16px;border-radius:18px;background:var(--surface);
    border:1px solid var(--stroke);backdrop-filter:blur(18px);
  }
  .brand{display:flex;align-items:center;gap:10px}
  .brandIcon{
    width:40px;height:40px;border-radius:12px;display:flex;align-items:center;justify-content:center;
    background:linear-gradient(135deg,#4f8cff,#8b5cf6);font-size:20px;box-shadow:0 8px 20px rgba(79,140,255,.3);
  }
  .brandTitle{font-size:18px;font-weight:800;line-height:1.1}
  .brandSub{font-size:12px;color:var(--muted)}
  .topActions{display:flex;gap:8px;flex-wrap:wrap}
  .iconBtn{
    width:auto;padding:8px 12px;font-size:13px;font-weight:600;border-radius:10px;
    background:var(--surface-2);border:1px solid var(--stroke);color:var(--text);
  }
  .iconBtn.bioOn{border-color:rgba(52,211,153,.4);color:#6ee7b7}

  /* Stats strip */
  .stats{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-bottom:14px}
  .stat{
    background:var(--surface);border:1px solid var(--stroke);border-radius:14px;padding:12px 14px;
    backdrop-filter:blur(14px);
  }
  .statVal{font-size:22px;font-weight:800;line-height:1.1}
  .statLbl{font-size:12px;color:var(--muted);margin-top:2px}

  /* Profiles + Toolbar */
  .panel{
    background:var(--surface);border:1px solid var(--stroke);border-radius:18px;padding:14px;
    margin-bottom:14px;backdrop-filter:blur(16px);
  }
  .profiles{display:flex;gap:8px;flex-wrap:wrap;margin-top:8px}
  .prof{
    width:auto;padding:9px 14px;border-radius:999px;background:rgba(15,18,28,.85);
    border:1px solid var(--stroke);color:var(--text);font-size:14px;font-weight:600;
    display:inline-flex;align-items:center;gap:8px;
  }
  .prof.active{
    background:linear-gradient(135deg,#4f8cff,#6d5dfc);border-color:transparent;color:#fff;
    box-shadow:0 6px 18px rgba(79,140,255,.32);
  }
  .cnt{background:rgba(255,255,255,.16);border-radius:999px;padding:1px 7px;font-size:11px}

  .toolbar{display:flex;gap:8px;align-items:center;margin-bottom:12px;flex-wrap:wrap}
  .searchBox{flex:1;min-width:180px}
  .searchBox input{padding:11px 14px;border-radius:12px;font-size:14px}
  .addBtn{
    width:auto;padding:11px 16px;border-radius:12px;font-size:14px;
    background:linear-gradient(135deg,#5a95ff,#6d5dfc);white-space:nowrap;
  }
  .chkAllBtn{width:auto;padding:11px 13px;border-radius:12px;font-size:13px;background:var(--surface-2);border:1px solid var(--stroke);white-space:nowrap}

  /* Playlist cards */
  .cards{display:grid;grid-template-columns:1fr;gap:10px}
  @media(min-width:680px){.cards{grid-template-columns:1fr 1fr}}
  .pcard{
    position:relative;overflow:hidden;border-radius:16px;background:rgba(20,24,36,.88);
    border:1px solid var(--stroke);padding:14px 16px 12px;display:flex;flex-direction:column;gap:10px;
    transition:border-color .15s,transform .12s;
  }
  .pcard::before{content:"";position:absolute;top:0;right:0;bottom:0;width:4px;background:var(--accent,var(--primary))}
  .pcard.t-stalker{--accent:#06b6d4}
  .pcard.t-xtream{--accent:#f59e0b}
  .pcard.t-m3u,.pcard.t-m3u_file{--accent:#8b5cf6}
  .phead{display:flex;justify-content:space-between;align-items:flex-start;gap:8px}
  .pname{font-size:17px;font-weight:800;word-break:break-word}
  .pills{display:flex;gap:5px;flex-wrap:wrap;align-items:center;margin-top:4px}
  .pill{font-size:11px;font-weight:700;padding:2px 8px;border-radius:999px;background:rgba(255,255,255,.08);color:#cbd5e1}
  .pill.type-stalker{background:rgba(6,182,212,.18);color:#67e8f9}
  .pill.type-xtream{background:rgba(245,158,11,.18);color:#fcd34d}
  .pill.type-m3u,.pill.type-m3u_file{background:rgba(139,92,246,.2);color:#c4b5fd}
  .exp{font-size:12px;font-weight:600;padding:5px 10px;border-radius:10px;background:rgba(255,255,255,.05);color:var(--muted);display:inline-flex;align-items:center;gap:6px;width:fit-content;max-width:100%}
  .exp.ok{background:rgba(34,197,94,.14);color:#86efac}
  .exp.warn{background:rgba(245,158,11,.18);color:#fcd34d}
  .exp.bad{background:rgba(239,68,68,.18);color:#fca5a5}
  .exp.info{background:rgba(79,140,255,.16);color:#93c5fd}
  .scopeRow{display:flex;gap:6px;flex-wrap:wrap}
  .sc{font-size:11px;color:#cbd5e1;background:rgba(255,255,255,.06);padding:2px 8px;border-radius:8px}
  .pfoot{display:flex;gap:8px;align-items:center;justify-content:flex-end;border-top:1px solid rgba(255,255,255,.06);padding-top:10px;margin-top:auto}
  .actBtn{width:auto;padding:7px 13px;border-radius:10px;font-size:13px;font-weight:700;border:1px solid var(--stroke);background:rgba(255,255,255,.06);color:var(--text)}
  .actBtn.edit{background:rgba(79,140,255,.18);border-color:rgba(79,140,255,.4);color:#bfdbfe}
  .actBtn.del{background:rgba(239,68,68,.16);border-color:rgba(239,68,68,.38);color:#fecaca}

  /* Modal */
  .modalBg{
    position:fixed;inset:0;background:rgba(3,5,10,.78);backdrop-filter:blur(6px);
    display:flex;align-items:flex-start;justify-content:center;padding:14px;overflow-y:auto;z-index:100;
  }
  .modal{
    width:100%;max-width:560px;background:#141824;border:1px solid var(--stroke);
    border-radius:20px;padding:18px;margin:20px auto;box-shadow:0 24px 60px rgba(0,0,0,.6);
  }
  .modalHead{display:flex;justify-content:space-between;align-items:center;margin-bottom:8px}
  .modalHead h2{margin:0;font-size:18px}
  .row{display:flex;gap:10px;flex-wrap:wrap}
  .row>div{flex:1;min-width:170px}
  .field{margin-top:10px}
  .checks{display:flex;gap:14px;flex-wrap:wrap;margin-top:12px}
  .checks label{display:inline-flex;align-items:center;gap:7px;font-size:14px;color:var(--text);cursor:pointer}
  .modalBtns{display:flex;gap:10px;margin-top:16px}
  .modalBtns .cancel{width:auto;padding:12px 20px;background:var(--surface-2);border:1px solid var(--stroke)}
  .muted{color:var(--muted);font-size:13px}
  .toast{
    position:fixed;bottom:18px;left:50%;transform:translateX(-50%);
    background:#1e293b;border:1px solid var(--stroke);color:#f8fafc;
    padding:10px 18px;border-radius:999px;font-size:13px;font-weight:600;
    box-shadow:0 12px 30px rgba(0,0,0,.5);z-index:150;
  }
</style>
</head>
<body>
  <!-- LOGIN VIEW -->
  <div id="loginCard" class="loginWrap">
    <div class="loginCard">
      <h1>دخول</h1>
      <p class="loginSub">اكتب كلمة المرور اللي اخترتها.</p>
      <label class="fieldLabel" for="token">كلمة المرور</label>
      <input id="token" type="password" autocomplete="current-password" onkeydown="if(event.key==='Enter')login()" />
      <button id="loginBtn" class="btnPrimary" onclick="login()">دخول</button>
      <button id="bioLoginBtn" class="btnBio" onclick="loginWithBiometric()">دخول بالبصمة / الوجه</button>
      <div id="loginMsg" class="loginMsg"></div>
      <div class="forgotRow">
        <button class="forgotLink" onclick="showForgot()">نسيت كلمة المرور؟</button>
      </div>
    </div>
  </div>

  <!-- MAIN HUB VIEW -->
  <div id="app" class="shell hide">
    <div class="topbar">
      <div class="brand">
        <div class="brandIcon">📺</div>
        <div>
          <div class="brandTitle">Ali TV Hub</div>
          <div class="brandSub">بوابة الاشتراكات الخاصة</div>
        </div>
      </div>
      <div class="topActions">
        <button id="devicesBtn" class="iconBtn" onclick="openDevices()">📱 الأجهزة</button>
        <button id="bioSetupBtn" class="iconBtn" onclick="registerBiometric()">🔐 تفعيل البصمة</button>
        <button class="iconBtn" onclick="refreshAll(false)">⟳ تحديث</button>
        <button class="iconBtn" onclick="logout()">خروج</button>
      </div>
    </div>

    <div class="stats">
      <div class="stat"><div class="statVal" id="stTotal">0</div><div class="statLbl">إجمالي القوائم</div></div>
      <div class="stat"><div class="statVal" id="stProfs">0</div><div class="statLbl">البروفايلات</div></div>
      <div class="stat"><div class="statVal" id="stSoon" style="color:#fcd34d">0</div><div class="statLbl">قارب على الانتهاء</div></div>
    </div>

    <div class="panel">
      <div class="muted" id="profHint"></div>
      <div class="profiles" id="profiles"></div>
    </div>

    <div class="toolbar">
      <div class="searchBox"><input id="search" placeholder="ابحث عن قائمة..." oninput="renderPlaylists()" /></div>
      <button class="chkAllBtn" id="chkAllBtn" onclick="checkAllExpiry()">🔄 فحص الكل</button>
      <button class="addBtn" onclick="openAdd()">＋ إضافة قائمة</button>
    </div>

    <div id="list" class="cards"></div>
  </div>

  <!-- ADD MODAL -->
  <div id="addModal" class="modalBg hide" onclick="if(event.target===this)closeAdd()">
    <div class="modal">
      <div class="modalHead">
        <h2 id="addTitle">＋ إضافة قائمة جديدة</h2>
        <button class="iconBtn" onclick="closeAdd()">✕</button>
      </div>
      <div class="field">
        <label class="fieldLabel">نوع القائمة</label>
        <select id="type" onchange="toggleFields()">
          <option value="stalker">Stalker Portal</option>
          <option value="xtream">Xtream Codes</option>
          <option value="m3u">M3U URL</option>
          <option value="m3u_file">M3U File Upload</option>
        </select>
      </div>
      <div class="field">
        <label class="fieldLabel">اسم القائمة</label>
        <input id="name" placeholder="مثال: اشتراكي الرئيسي" />
      </div>

      <div id="f_xtream" class="hide">
        <div class="row">
          <div class="field"><label class="fieldLabel">Server URL</label><input id="xt_server" placeholder="http://server:8080" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Username</label><input id="xt_user" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Password</label><input id="xt_pass" dir="ltr" /></div>
        </div>
        <div class="field"><label class="fieldLabel">EPG URL (اختياري)</label><input id="xt_epg" dir="ltr" /></div>
        <div class="checks">
          <label><input id="xt_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="xt_movies" type="checkbox" checked /> Movies (أفلام)</label>
          <label><input id="xt_series" type="checkbox" checked /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="f_m3u" class="hide">
        <div class="field"><label class="fieldLabel">رابط M3U / M3U8</label><input id="m3u_url" placeholder="https://example.com/playlist.m3u8" dir="ltr" /></div>
        <div class="field"><label class="fieldLabel">EPG URL (اختياري)</label><input id="m3u_epg" dir="ltr" /></div>
        <div class="checks">
          <label><input id="m3u_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="m3u_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="m3u_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="f_m3u_file" class="hide">
        <div class="field"><label class="fieldLabel">اختر ملف M3U / M3U8</label><input id="m3u_file" type="file" accept=".m3u,.m3u8,.txt" /></div>
        <div class="checks">
          <label><input id="m3uf_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="m3uf_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="m3uf_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="f_stalker">
        <div class="row">
          <div class="field"><label class="fieldLabel">Portal URL</label><input id="st_url" placeholder="http://portal/c/" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">MAC Address</label><input id="st_mac" placeholder="00:1A:79:XX:XX:XX" dir="ltr" /></div>
        </div>
        <div class="row">
          <div class="field"><label class="fieldLabel">Serial (اختياري)</label><input id="st_sn" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Login (اختياري)</label><input id="st_login" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Password (اختياري)</label><input id="st_pass" dir="ltr" /></div>
        </div>
        <div class="checks">
          <label><input id="st_live" type="checkbox" checked /> Live (بث مباشر)</label>
          <label><input id="st_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="st_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div class="row">
        <div class="field"><label class="fieldLabel">User-Agent (اختياري)</label><input id="ua" dir="ltr" /></div>
        <div class="field"><label class="fieldLabel">Referer (اختياري)</label><input id="ref" dir="ltr" /></div>
      </div>
      <div id="addMsg" class="loginMsg"></div>
      <div class="modalBtns">
        <button id="addSaveBtn" class="btnPrimary" style="margin:0" onclick="addPlaylist()">إضافة القائمة</button>
        <button class="cancel" onclick="closeAdd()">إلغاء</button>
      </div>
    </div>
  </div>

  <!-- EDIT MODAL -->
  <div id="editModal" class="modalBg hide" onclick="if(event.target===this)closeEdit()">
    <div class="modal">
      <div class="modalHead">
        <h2>✏️ تعديل القائمة <span id="ed_type_badge" class="pill"></span></h2>
        <button class="iconBtn" onclick="closeEdit()">✕</button>
      </div>
      <input type="hidden" id="ed_id" />
      <input type="hidden" id="ed_type" />
      <div class="row">
        <div class="field"><label class="fieldLabel">اسم القائمة</label><input id="ed_name" /></div>
        <div class="field"><label class="fieldLabel">البروفايل</label><select id="ed_profile"></select></div>
      </div>

      <div id="ed_f_xtream" class="hide">
        <div class="row">
          <div class="field"><label class="fieldLabel">Server URL</label><input id="ed_xt_server" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Username</label><input id="ed_xt_user" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Password</label><input id="ed_xt_pass" dir="ltr" /></div>
        </div>
        <div class="field"><label class="fieldLabel">EPG URL (اختياري)</label><input id="ed_xt_epg" dir="ltr" /></div>
        <div class="checks">
          <label><input id="ed_xt_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_xt_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_xt_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_m3u" class="hide">
        <div class="field"><label class="fieldLabel">رابط M3U / M3U8</label><input id="ed_m3u_url" dir="ltr" /></div>
        <div class="field"><label class="fieldLabel">EPG URL (اختياري)</label><input id="ed_m3u_epg" dir="ltr" /></div>
        <div class="checks">
          <label><input id="ed_m3u_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_m3u_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_m3u_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_m3u_file" class="hide">
        <div class="field"><label class="fieldLabel">استبدال ملف M3U (اختياري)</label><input id="ed_m3u_file" type="file" accept=".m3u,.m3u8,.txt" /></div>
        <div class="checks">
          <label><input id="ed_m3uf_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_m3uf_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_m3uf_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div id="ed_f_stalker" class="hide">
        <div class="row">
          <div class="field"><label class="fieldLabel">Portal URL</label><input id="ed_st_url" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">MAC Address</label><input id="ed_st_mac" dir="ltr" /></div>
        </div>
        <div class="row">
          <div class="field"><label class="fieldLabel">Serial (اختياري)</label><input id="ed_st_sn" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Login (اختياري)</label><input id="ed_st_login" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Password (اختياري)</label><input id="ed_st_pass" dir="ltr" /></div>
        </div>
        <div class="row">
          <div class="field"><label class="fieldLabel">Device ID</label><input id="ed_st_d1" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Device ID 2</label><input id="ed_st_d2" dir="ltr" /></div>
          <div class="field"><label class="fieldLabel">Signature</label><input id="ed_st_sig" dir="ltr" /></div>
        </div>
        <div class="checks">
          <label><input id="ed_st_live" type="checkbox" /> Live (بث مباشر)</label>
          <label><input id="ed_st_movies" type="checkbox" /> Movies (أفلام)</label>
          <label><input id="ed_st_series" type="checkbox" /> Series (مسلسلات)</label>
        </div>
      </div>

      <div class="row">
        <div class="field"><label class="fieldLabel">User-Agent (اختياري)</label><input id="ed_ua" dir="ltr" /></div>
        <div class="field"><label class="fieldLabel">Referer (اختياري)</label><input id="ed_ref" dir="ltr" /></div>
      </div>
      <div class="field">
        <label class="fieldLabel">تاريخ الانتهاء يدوياً (اختياري — اتركه فارغاً للفحص التلقائي)</label>
        <input id="ed_exp" placeholder="2027-05-15" dir="ltr" />
      </div>
      <div id="ed_msg" class="loginMsg"></div>
      <div class="modalBtns">
        <button id="ed_save_btn" class="btnPrimary" style="margin:0" onclick="saveEdit()">حفظ التعديلات</button>
        <button class="cancel" onclick="closeEdit()">إلغاء</button>
      </div>
    </div>
  </div>

  <!-- DEVICES & QR PAIRING MODAL -->
  <div id="devicesModal" class="modalBg hide" onclick="if(event.target===this)closeDevices()">
    <div class="modal">
      <div class="modalHead">
        <h2>📱 الأجهزة المرتبطة وربط التلفزيون</h2>
        <button class="iconBtn" onclick="closeDevices()">✕</button>
      </div>
      <p class="muted" style="margin-top:0">كل تلفزيون يحصل على مفتاح مزامنة خاص للقراءة فقط (يمكن إلغاؤه فوراً بدون تغيير كلمة مرور البوابة).</p>
      <div class="row" style="margin-bottom:12px">
        <div class="field"><label class="fieldLabel">كود الربط (من شاشة التلفزيون)</label><input id="pair_code" placeholder="مثال: K7P4W2" dir="ltr" style="text-transform:uppercase;letter-spacing:2px;font-weight:700" /></div>
        <div class="field"><label class="fieldLabel">اسم الجهاز</label><input id="pair_label" placeholder="مثال: تلفزيون الصالة" value="Ali TV" /></div>
      </div>
      <button id="pairApproveBtn" class="btnPrimary" style="margin:0 0 12px" onclick="approvePair()">✓ ربط التلفزيون الآن</button>
      <div id="pairMsg" class="loginMsg" style="margin-bottom:12px"></div>
      <div style="border-top:1px solid var(--stroke);padding-top:12px">
        <div class="fieldLabel" style="margin-bottom:8px">الأجهزة المتصلة حالياً</div>
        <div id="devicesList" class="muted">جارٍ التحميل...</div>
      </div>
    </div>
  </div>

  <div id="toast" class="toast hide"></div>

<script>
const STORAGE_KEY = 'owntv_portal_token';
const tokenInput = document.getElementById('token');
let activeToken = localStorage.getItem(STORAGE_KEY) || '';
tokenInput.value = '';
let allProfiles = [];
let allPlaylists = [];
let selectedProfile = null;
let biometricEnabled = false;
const xtM3uPathRx = new RegExp('/(get|player_api)[.]php', 'i');
const xtM3uUserRx = new RegExp('username=', 'i');

function toast(text) {
  const el = document.getElementById('toast');
  el.textContent = text;
  el.classList.remove('hide');
  clearTimeout(window.__toastTimer);
  window.__toastTimer = setTimeout(function() { el.classList.add('hide'); }, 2800);
}
function setLoginMsg(text, ok) {
  const el = document.getElementById('loginMsg');
  el.textContent = text || '';
  el.style.color = ok ? '#6ee7b7' : '#f87171';
}
function showForgot() {
  setLoginMsg('كلمة المرور محفوظة في أسرار GitHub (PORTAL_PASSWORD) وإعدادات Cloudflare Worker.', true);
}
function headers() {
  return { 'Content-Type': 'application/json', 'Authorization': 'Bearer ' + activeToken };
}
function esc(s) {
  return String(s || '').replace(/[&<>"']/g, function(c) {
    return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c];
  });
}
function b64uToBytes(s) {
  const pad = String(s || '').replace(/-/g, '+').replace(/_/g, '/');
  const full = pad + '='.repeat((4 - (pad.length % 4)) % 4);
  const bin = atob(full);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
function bytesToB64u(buf) {
  const bytes = new Uint8Array(buf);
  let s = '';
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
  return btoa(s).replace(/[+]/g, '-').replace(/[/]/g, '_').replace(/=+$/, '');
}

function toggleFields() {
  const t = document.getElementById('type').value;
  ['xtream', 'm3u', 'm3u_file', 'stalker'].forEach(function(k) {
    document.getElementById('f_' + k).classList.toggle('hide', k !== t);
  });
}
function openAdd() {
  document.getElementById('addTitle').textContent = selectedProfile
    ? '＋ إضافة قائمة داخل: ' + selectedProfile.name
    : '＋ إضافة قائمة جديدة';
  document.getElementById('addMsg').textContent = '';
  toggleFields();
  document.getElementById('addModal').classList.remove('hide');
}
function closeAdd() { document.getElementById('addModal').classList.add('hide'); }
function logout() {
  activeToken = '';
  localStorage.removeItem(STORAGE_KEY);
  document.getElementById('app').classList.add('hide');
  document.getElementById('loginCard').classList.remove('hide');
  setLoginMsg('');
}

async function login() {
  const tok = tokenInput.value.trim();
  if (!tok) { setLoginMsg('اكتب كلمة المرور أولاً.'); return; }
  const btn = document.getElementById('loginBtn');
  btn.disabled = true;
  setLoginMsg('جارٍ التحقق...', true);
  try {
    activeToken = tok;
    const ok = await refreshAll(true);
    if (ok) {
      localStorage.setItem(STORAGE_KEY, tok);
      tokenInput.value = '';
      setLoginMsg('');
    } else {
      activeToken = '';
      setLoginMsg('كلمة المرور غير صحيحة.');
    }
  } catch (e) {
    activeToken = '';
    setLoginMsg('تعذّر الاتصال بالخادم، حاول مرة أخرى.');
  } finally {
    btn.disabled = false;
  }
}

async function registerBiometric() {
  if (!window.PublicKeyCredential || !navigator.credentials) {
    toast('متصفحك لا يدعم البصمة / Passkey');
    return;
  }
  const btn = document.getElementById('bioSetupBtn');
  btn.disabled = true;
  try {
    const r = await fetch('/api/webauthn/register-options', { method: 'POST', headers: headers() });
    if (!r.ok) { toast('تعذّر تجهيز البصمة'); return; }
    const opts = await r.json();
    const pub = {
      challenge: b64uToBytes(opts.challenge),
      rp: opts.rp,
      user: {
        id: b64uToBytes(opts.user.id),
        name: opts.user.name,
        displayName: opts.user.displayName,
      },
      pubKeyCredParams: opts.pubKeyCredParams,
      authenticatorSelection: opts.authenticatorSelection,
      timeout: opts.timeout,
      attestation: opts.attestation,
      excludeCredentials: (opts.excludeCredentials || []).map(function(c) {
        return { id: b64uToBytes(c.id), type: 'public-key' };
      }),
    };
    const cred = await navigator.credentials.create({ publicKey: pub });
    if (!cred) { toast('تم إلغاء تفعيل البصمة'); return; }
    const payload = {
      id: cred.id,
      rawId: bytesToB64u(cred.rawId),
      label: navigator.userAgent.includes('Android') ? 'هاتف أندرويد' : 'جهازي',
      response: {
        clientDataJSON: bytesToB64u(cred.response.clientDataJSON),
        attestationObject: bytesToB64u(cred.response.attestationObject),
      },
    };
    const v = await fetch('/api/webauthn/register-verify', { method: 'POST', headers: headers(), body: JSON.stringify(payload) });
    if (!v.ok) { toast('تعذّر حفظ البصمة على الخادم'); return; }
    biometricEnabled = true;
    updateBioButtons();
    toast('تم تفعيل الدخول بالبصمة بنجاح ✓');
  } catch (e) {
    toast('أُلغيت العملية أو الجهاز لا يدعم البصمة');
  } finally {
    btn.disabled = false;
  }
}

async function loginWithBiometric() {
  if (!window.PublicKeyCredential || !navigator.credentials) {
    setLoginMsg('متصفحك لا يدعم الدخول بالبصمة.');
    return;
  }
  const btn = document.getElementById('bioLoginBtn');
  btn.disabled = true;
  setLoginMsg('جارٍ التحقق بالبصمة...', true);
  try {
    const r = await fetch('/api/webauthn/login-options', { method: 'POST' });
    if (r.status === 404) {
      setLoginMsg('سجّل دخولك بكلمة المرور مرة واحدة أولاً ثم اضغط «تفعيل البصمة».');
      return;
    }
    if (!r.ok) { setLoginMsg('تعذّر بدء تسجيل الدخول بالبصمة.'); return; }
    const opts = await r.json();
    const pub = {
      challenge: b64uToBytes(opts.challenge),
      rpId: opts.rpId,
      allowCredentials: (opts.allowCredentials || []).map(function(c) {
        return { id: b64uToBytes(c.id), type: 'public-key' };
      }),
      userVerification: 'required',
      timeout: opts.timeout || 60000,
    };
    const assertion = await navigator.credentials.get({ publicKey: pub });
    if (!assertion) { setLoginMsg('تم إلغاء البصمة.'); return; }
    const payload = {
      id: assertion.id,
      rawId: bytesToB64u(assertion.rawId),
      response: {
        clientDataJSON: bytesToB64u(assertion.response.clientDataJSON),
        authenticatorData: bytesToB64u(assertion.response.authenticatorData),
        signature: bytesToB64u(assertion.response.signature),
      },
    };
    const v = await fetch('/api/webauthn/login-verify', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    if (!v.ok) { setLoginMsg('فشل التحقق من البصمة.'); return; }
    const out = await v.json();
    activeToken = out.sessionToken;
    localStorage.setItem(STORAGE_KEY, activeToken);
    await refreshAll(false);
    setLoginMsg('');
    toast('مرحباً بك ✓');
  } catch (e) {
    setLoginMsg('تم إلغاء البصمة أو لم تتعرف على الجهاز.');
  } finally {
    btn.disabled = false;
  }
}

function updateBioButtons() {
  const setupBtn = document.getElementById('bioSetupBtn');
  if (setupBtn) {
    setupBtn.textContent = biometricEnabled ? '✅ البصمة مفعّلة' : '🔐 تفعيل البصمة';
    setupBtn.classList.toggle('bioOn', biometricEnabled);
  }
}

async function refreshAll(fromLogin) {
  if (!activeToken) return false;
  const r = await fetch('/api/playlists', { headers: headers() });
  if (!r.ok) {
    if (!fromLogin) { logout(); }
    return false;
  }
  const data = await r.json();
  allProfiles = data.profiles || [];
  allPlaylists = data.playlists || [];
  biometricEnabled = Boolean(data.biometricEnabled);
  if (selectedProfile && !allProfiles.some(function(p) { return p.id === selectedProfile.id; })) {
    selectedProfile = null;
  }
  document.getElementById('loginCard').classList.add('hide');
  document.getElementById('app').classList.remove('hide');
  if (pendingPairCode) {
    var codeToOpen = pendingPairCode;
    if (typeof openDevices === 'function') openDevices(codeToOpen);
  }
  updateBioButtons();
  renderStats();
  renderProfiles();
  renderPlaylists();
  return true;
}

function parseDaysLeft(val) {
  const s = String(val || '').trim();
  if (!s || s.toLowerCase() === 'unlimited') return null;
  let d = null;
  const iso = new RegExp('^[0-9]{4}-[0-9]{2}-[0-9]{2}');
  if (iso.test(s)) {
    d = new Date(s.slice(0, 10) + 'T00:00:00Z');
  } else {
    const m = s.match(new RegExp('^([0-9]{1,2})[./-]([0-9]{1,2})[./-]([0-9]{4})'));
    if (m) d = new Date(m[3] + '-' + m[2].padStart(2, '0') + '-' + m[1].padStart(2, '0') + 'T00:00:00Z');
    else {
      const t = Date.parse(s);
      if (!isNaN(t)) d = new Date(t);
    }
  }
  if (!d || isNaN(d.getTime())) return null;
  return Math.ceil((d.getTime() - Date.now()) / 86400000);
}

function renderStats() {
  document.getElementById('stTotal').textContent = allPlaylists.length;
  document.getElementById('stProfs').textContent = allProfiles.length;
  const soon = allPlaylists.filter(function(p) {
    const days = parseDaysLeft(p.expDate);
    return days !== null && days <= 14;
  }).length;
  document.getElementById('stSoon').textContent = soon;
}

function selectProfile(id) {
  selectedProfile = id === null ? null : (allProfiles.find(function(p) { return p.id === id; }) || null);
  renderProfiles();
  renderPlaylists();
}
function countForProfile(pid) {
  if (pid === null) return allPlaylists.length;
  return allPlaylists.filter(function(p) { return Number(p.profileId) === pid; }).length;
}
function renderProfiles() {
  const box = document.getElementById('profiles');
  const hint = document.getElementById('profHint');
  hint.textContent = allProfiles.length
    ? 'اختر البروفايل لتصفية القوائم أو إضافة قائمة جديدة داخله:'
    : 'لم تصل بروفايلات من التطبيق بعد — افتح التطبيق واضغط «مزامنة الآن».';
  const parts = [
    '<button class="prof ' + (selectedProfile === null ? 'active' : '') + '" onclick="selectProfile(null)">الكل <span class="cnt">' + countForProfile(null) + '</span></button>'
  ];
  allProfiles.forEach(function(p) {
    const act = selectedProfile && selectedProfile.id === p.id;
    parts.push('<button class="prof ' + (act ? 'active' : '') + '" onclick="selectProfile(' + p.id + ')">' + (p.isKids ? '🧒 ' : '👤 ') + esc(p.name) + ' <span class="cnt">' + countForProfile(p.id) + '</span></button>');
  });
  box.innerHTML = parts.join('');
}

function renderExpiryBadge(p) {
  const val = String(p.expDate || '').trim();
  const src = p.expSource === 'manual' ? ' · يدوي' : (p.expSource === 'app' ? ' · من التطبيق' : '');
  if (val.toLowerCase() === 'unlimited') return '<div class="exp info">♾️ غير محدود' + src + '</div>';
  if (val) {
    const days = parseDaysLeft(val);
    if (days !== null) {
      if (days < 0) return '<div class="exp bad">⛔ منتهي: ' + esc(val) + ' (منذ ' + Math.abs(days) + ' يوم)' + src + '</div>';
      if (days <= 14) return '<div class="exp warn">⚠️ ' + esc(val) + ' (متبقي ' + days + ' يوم)' + src + '</div>';
      return '<div class="exp ok">📅 ' + esc(val) + ' (متبقي ' + days + ' يوم)' + src + '</div>';
    }
    return '<div class="exp ok">📅 ' + esc(val) + src + '</div>';
  }
  if (p.expError) {
    return '<div class="exp">❓ تعذّر الفحص (' + esc(p.expError) + ')</div>';
  }
  return '';
}

function renderPlaylists() {
  const el = document.getElementById('list');
  const q = (document.getElementById('search').value || '').trim().toLowerCase();
  const items = allPlaylists.filter(function(p) {
    if (selectedProfile && Number(p.profileId) !== selectedProfile.id) return false;
    if (q && !(String(p.name || '').toLowerCase().includes(q) || String(p.type || '').toLowerCase().includes(q))) return false;
    return true;
  });
  if (!items.length) {
    el.innerHTML = '<div class="panel muted">لا توجد قوائم مطابقة هنا بعد.</div>';
    return;
  }
  el.innerHTML = items.map(function(p) {
    const profTag = p.profileName ? '<span class="pill">' + esc(p.profileName) + '</span>' : '<span class="pill">البروفايل النشط</span>';
    const isXtM3u = p.type === 'm3u' && xtM3uPathRx.test(p.url || '') && xtM3uUserRx.test(p.url || '');
    const canCheck = p.type === 'xtream' || p.type === 'stalker' || isXtM3u;
    const scopes = [];
    if (p.live !== false) scopes.push('<span class="sc">✓ Live</span>');
    if (p.movies) scopes.push('<span class="sc">✓ Movies</span>');
    if (p.series) scopes.push('<span class="sc">✓ Series</span>');
    return '<div class="pcard t-' + esc(p.type) + '">' +
      '<div class="phead"><div>' +
        '<div class="pname">' + esc(p.name) + '</div>' +
        '<div class="pills"><span class="pill type-' + esc(p.type) + '">' + esc(p.type) + '</span>' + profTag + '</div>' +
      '</div></div>' +
      renderExpiryBadge(p) +
      '<div class="scopeRow">' + scopes.join('') + '</div>' +
      '<div class="pfoot">' +
        (canCheck ? '<button class="actBtn" title="فحص الصلاحية" onclick="checkOneExpiry(\\'' + esc(p.id) + '\\', this)">🔄</button>' : '') +
        '<button class="actBtn edit" onclick="openEdit(\\'' + esc(p.id) + '\\')">تعديل</button>' +
        '<button class="actBtn del" onclick="del(\\'' + esc(p.id) + '\\')">حذف</button>' +
      '</div>' +
    '</div>';
  }).join('');
}

function openEdit(id) {
  const p = allPlaylists.find(function(x) { return x.id === id; });
  if (!p) return;
  document.getElementById('ed_id').value = p.id;
  document.getElementById('ed_type').value = p.type;
  document.getElementById('ed_type_badge').textContent = p.type;
  document.getElementById('ed_name').value = p.name || '';
  document.getElementById('ed_ua').value = p.userAgent || '';
  document.getElementById('ed_ref').value = p.httpReferer || '';
  document.getElementById('ed_exp').value = p.expSource === 'manual' ? (p.expDate || '') : '';
  document.getElementById('ed_msg').textContent = '';

  const opts = ['<option value="">البروفايل النشط (الافتراضي)</option>'];
  allProfiles.forEach(function(pr) {
    opts.push('<option value="' + pr.id + '"' + (Number(p.profileId) === pr.id ? ' selected' : '') + '>' + esc(pr.name) + '</option>');
  });
  document.getElementById('ed_profile').innerHTML = opts.join('');

  ['xtream', 'm3u', 'm3u_file', 'stalker'].forEach(function(k) {
    document.getElementById('ed_f_' + k).classList.toggle('hide', k !== p.type);
  });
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
function closeEdit() { document.getElementById('editModal').classList.add('hide'); }

async function saveEdit() {
  const id = document.getElementById('ed_id').value;
  const type = document.getElementById('ed_type').value;
  const pidRaw = document.getElementById('ed_profile').value;
  const pid = pidRaw ? Number(pidRaw) : null;
  const prof = pid ? allProfiles.find(function(pr) { return pr.id === pid; }) : null;
  const payload = {
    type: type,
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
  try {
    const r = await fetch('/api/playlists/' + encodeURIComponent(id), { method: 'PUT', headers: headers(), body: JSON.stringify(payload) });
    if (!r.ok) { document.getElementById('ed_msg').textContent = 'فشل حفظ التعديلات.'; return; }
    closeEdit();
    await refreshAll(false);
    toast('تم حفظ التعديلات ✓');
  } finally {
    btn.disabled = false;
  }
}

async function addPlaylist() {
  const type = document.getElementById('type').value;
  const payload = {
    type: type,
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
    if (!f) { document.getElementById('addMsg').textContent = 'اختر ملف M3U أولاً.'; return; }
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
  const btn = document.getElementById('addSaveBtn');
  btn.disabled = true;
  try {
    const r = await fetch('/api/playlists', { method: 'POST', headers: headers(), body: JSON.stringify(payload) });
    if (!r.ok) { document.getElementById('addMsg').textContent = 'فشلت الإضافة.'; return; }
    closeAdd();
    await refreshAll(false);
    toast('تمت الإضافة ✓');
  } finally {
    btn.disabled = false;
  }
}

async function checkOneExpiry(id, btn) {
  if (btn) { btn.disabled = true; btn.textContent = '…'; }
  try {
    await fetch('/api/playlists/' + encodeURIComponent(id) + '/check-expiry', { method: 'POST', headers: headers() });
    await refreshAll(false);
    toast('تم فحص الصلاحية ✓');
  } finally {
    if (btn) { btn.disabled = false; btn.textContent = '🔄'; }
  }
}

async function checkAllExpiry() {
  const btn = document.getElementById('chkAllBtn');
  btn.disabled = true;
  toast('جارٍ فحص الصلاحية للكل...');
  try {
    await fetch('/api/playlists/check-expiry', { method: 'POST', headers: headers(), body: JSON.stringify({}) });
    await refreshAll(false);
    toast('اكتمل فحص الصلاحية ✓');
  } finally {
    btn.disabled = false;
  }
}

async function del(id) {
  if (!confirm('متأكد من حذف هذه القائمة؟')) return;
  await fetch('/api/playlists/' + encodeURIComponent(id), { method: 'DELETE', headers: headers() });
  await refreshAll(false);
  toast('تم حذف القائمة');
}

let pendingPairCode = (new URLSearchParams(window.location.search)).get('code') || '';
function openDevices(prefillCode) {
  document.getElementById('pairMsg').textContent = '';
  if (prefillCode) document.getElementById('pair_code').value = prefillCode.toUpperCase();
  document.getElementById('devicesModal').classList.remove('hide');
  loadDevicesList();
}
function closeDevices() { document.getElementById('devicesModal').classList.add('hide'); }

async function loadDevicesList() {
  const el = document.getElementById('devicesList');
  el.textContent = 'جارٍ التحميل...';
  const r = await fetch('/api/devices', { headers: headers() });
  if (!r.ok) { el.textContent = 'تعذّر تحميل الأجهزة.'; return; }
  const data = await r.json();
  const list = data.devices || [];
  if (!list.length) { el.textContent = 'لا توجد أجهزة مرتبطة بعد. امسح كود QR من التطبيق.'; return; }
  el.innerHTML = list.map(function(d) {
    return '<div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px;border:1px solid var(--stroke);border-radius:12px;margin-bottom:8px;background:var(--surface-2)">' +
      '<div><div style="font-weight:700;color:var(--text)">' + esc(d.label) + '</div>' +
      '<div class="muted" dir="ltr" style="font-size:12px">' + esc(d.preview) + '</div></div>' +
      '<button class="actBtn del" onclick="revokeDevice(\\'' + esc(d.id) + '\\')">إلغاء</button>' +
      '</div>';
  }).join('');
}

async function approvePair() {
  const code = document.getElementById('pair_code').value.trim().toUpperCase();
  const label = document.getElementById('pair_label').value.trim() || 'Ali TV';
  const msg = document.getElementById('pairMsg');
  if (!code) { msg.style.color = '#f87171'; msg.textContent = 'أدخل كود الربط أولاً.'; return; }
  const btn = document.getElementById('pairApproveBtn');
  btn.disabled = true;
  try {
    const r = await fetch('/api/pair/approve', {
      method: 'POST',
      headers: headers(),
      body: JSON.stringify({ code: code, label: label }),
    });
    const out = await r.json().catch(function() { return {}; });
    if (!r.ok) {
      msg.style.color = '#f87171';
      msg.textContent = r.status === 404 ? 'الكود منتهي الصلاحية أو غير صحيح.' : (out.error || 'فشل الربط.');
      return;
    }
    msg.style.color = '#6ee7b7';
    msg.textContent = 'تم ربط التلفزيون بنجاح ✓ — سيتصل تلقائياً خلال ثوانٍ.';
    document.getElementById('pair_code').value = '';
    pendingPairCode = '';
    if (history.replaceState && window.location.search) history.replaceState(null, '', '/');
    await loadDevicesList();
    toast('تم ربط الجهاز بنجاح ✓');
  } finally {
    btn.disabled = false;
  }
}

async function revokeDevice(id) {
  if (!confirm('إلغاء وصول هذا الجهاز فوراً؟')) return;
  const r = await fetch('/api/devices/' + encodeURIComponent(id), { method: 'DELETE', headers: headers() });
  if (r.ok) { toast('تم إلغاء الجهاز'); await loadDevicesList(); }
}

if (pendingPairCode) {
  setLoginMsg('سجّل دخولك أولاً (بالبصمة أو كلمة المرور) للموافقة على ربط الكود: ' + pendingPairCode.toUpperCase(), true);
}

if (activeToken) {
  refreshAll(false).then(function(ok) {
    if (ok && pendingPairCode) openDevices(pendingPairCode);
  });
}
</script>
</body>
</html>`;
