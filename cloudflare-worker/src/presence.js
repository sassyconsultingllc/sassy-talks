// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-NQVZ3ZHQVPBR
/**
 * presence.js — Push presence registry for the SassyTalk relay.
 *
 * Maps (room, peer) → device token (+ platform) in the SHARES KV namespace so
 * the Durable Object can wake offline peers with FCM (Android) or APNs (iOS)
 * when a transmission starts.
 *
 * Consumed by:
 *   ptt-relay-worker.js → handlePresenceRoute (HTTP register/unregister)
 *   ptt-relay.js (DO)   → listPresence / dropPresence / getPresenceVersion
 *
 * Privacy: a presence row holds only a random per-install peer ID and a push
 * token. No audio, no content, no real identity. platform is "fcm" (default)
 * or "apns". Rows self-expire (tokens rotate), so an abandoned install leaves
 * nothing behind for long.
 *
 * KV layout (all under the SHARES binding):
 *   presence2:<enc(roomId)>:<enc(peerId)>   value = token
 *     metadata = { peer, token, platform, ts }
 *   presence-ver:<roomId>        value = monotonically-increasing version int
 *
 * enc() is encodeURIComponent, which escapes ':' so neither component can
 * contain the separator and one room's prefix can never match another room's
 * rows. Rows written by older relays used the unescaped layout
 * `presence:<roomId>:<peerId>`; those are still read (and cleaned up on
 * re-register / unregister) but only when their metadata proves which room
 * and peer they belong to. They expire within PRESENCE_TTL_SEC of the deploy,
 * after which the legacy read can be removed.
 *
 * Rows per room are capped at MAX_PRESENCE_PER_ROOM; registering a new peer
 * beyond that evicts the least recently registered row (clients re-register
 * on every connect, so live installs stay fresh and stale installs go first).
 */

import { verifyCapabilityIdentity, extractToken, isValidRoomId, secretsFor } from "./relay-auth.js";

// FCM tokens rotate; a stale row should disappear on its own even if the app
// never gets the chance to DELETE it. 30 days comfortably outlives a token.
const PRESENCE_TTL_SEC = 60 * 60 * 24 * 30;
const MAX_PEER_ID_LEN = 64;
// FCM registration tokens are ~150–300 chars today; cap well above that but
// far below KV's 25 MiB value limit so a malformed client can't bloat storage.
const MAX_TOKEN_LEN = 4096;

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, DELETE, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

// Well above the room's live capacity (MAX_PEERS_PER_ROOM = 16 in
// ptt-relay.js): rows are metadata-only, and an evicted row is a member whose
// phone is not woken for an SOS, so the cap only guards against abuse.
export const MAX_PRESENCE_PER_ROOM = 128;

const enc = (s) => encodeURIComponent(s);
export const presenceKey = (roomId, peerId) => `presence2:${enc(roomId)}:${enc(peerId)}`;
const presencePrefix = (roomId) => `presence2:${enc(roomId)}:`;
const legacyPresenceKey = (roomId, peerId) => `presence:${roomId}:${peerId}`;
const legacyPresencePrefix = (roomId) => `presence:${roomId}:`;
const versionKey = (roomId) => `presence-ver:${roomId}`;

// encodeURIComponent throws on lone surrogates; such a peer id is rejected.
const isValidPeer = (p) => {
  if (typeof p !== "string" || p.length === 0 || p.length > MAX_PEER_ID_LEN) return false;
  try { encodeURIComponent(p); return true; } catch { return false; }
};
const isValidToken = (t) => typeof t === "string" && t.length > 0 && t.length <= MAX_TOKEN_LEN;

/**
 * HTTP entry point. Returns a Response for /presence, or null so the worker
 * can keep routing other paths.
 *
 * POST   /presence  { room, peer, token|fcm_token, platform? }
 *                   platform: "fcm" (default) | "apns"
 *                   Authorization: Bearer <capToken>
 * DELETE /presence  { room, peer }  Authorization: Bearer <capToken>
 */
export async function handlePresenceRoute(request, env, url) {
  if (url.pathname !== "/presence") return null;

  if (request.method === "OPTIONS") {
    return new Response(null, { headers: CORS_HEADERS });
  }
  if (!env.SHARES) return json({ error: "presence store unavailable" }, 503);

  if (request.method === "POST") return registerPresence(request, env);
  if (request.method === "DELETE") return unregisterPresence(request, env);
  return json({ error: "Method not allowed" }, 405);
}

async function registerPresence(request, env) {
  const body = await safeJson(request);
  if (!body) return json({ error: "Invalid JSON body" }, 400);

  const room = body.room;
  const peer = body.peer;
  const token = body.fcm_token ?? body.token;
  // Default fcm so Android clients that omit platform keep working.
  const platform = body.platform === "apns" ? "apns" : "fcm";
  if (!isValidRoomId(room)) return json({ error: "Missing or invalid room" }, 400);
  if (!isValidPeer(peer)) return json({ error: "Missing or invalid peer" }, 400);
  if (!isValidToken(token)) return json({ error: "Missing or invalid fcm_token" }, 400);

  const identity = await verifyCapabilityIdentity(
    extractToken(request, new URL(request.url)), room, secretsFor(env),
  );
  if (identity.error) return json({ error: identity.error }, 401);
  if (identity.peer && identity.peer !== peer) {
    return json({ error: "Token peer identity mismatch" }, 403);
  }

  await enforceRoomCap(env, room, peer);
  await env.SHARES.put(presenceKey(room, peer), token, {
    expirationTtl: PRESENCE_TTL_SEC,
    metadata: { peer, token, platform, ts: Date.now() },
  });
  await deleteLegacyRow(env, room, peer);
  await bumpVersion(env, room);
  return json({ ok: true });
}

/**
 * Keep a room at most MAX_PRESENCE_PER_ROOM rows once `peer` is (re)written.
 * Re-registering an existing peer never evicts anyone. KV list is eventually
 * consistent, so the cap is approximate under concurrent registrations.
 */
async function enforceRoomCap(env, room, peer) {
  const rows = await listRows(env, room);
  if (rows.some((r) => r.peer === peer)) return;
  const excess = rows.length - (MAX_PRESENCE_PER_ROOM - 1);
  if (excess <= 0) return;
  rows.sort((a, b) => a.ts - b.ts);
  for (const victim of rows.slice(0, excess)) {
    await env.SHARES.delete(victim.key);
  }
}

async function unregisterPresence(request, env) {
  const body = await safeJson(request);
  if (!body) return json({ error: "Invalid JSON body" }, 400);

  const room = body.room;
  const peer = body.peer;
  if (!isValidRoomId(room)) return json({ error: "Missing or invalid room" }, 400);
  if (!isValidPeer(peer)) return json({ error: "Missing or invalid peer" }, 400);

  const identity = await verifyCapabilityIdentity(
    extractToken(request, new URL(request.url)), room, secretsFor(env),
  );
  if (identity.error) return json({ error: identity.error }, 401);
  if (identity.peer && identity.peer !== peer) {
    return json({ error: "Token peer identity mismatch" }, 403);
  }

  await dropPresence(env, room, peer);
  return json({ ok: true });
}

/**
 * List registered (peer, token, platform) rows for a room, most recently
 * registered first and at most MAX_PRESENCE_PER_ROOM. Used by the DO's wake
 * fan-out. Reads only KV list metadata, so the cost is list calls, never a
 * get per row. platform defaults to "fcm".
 */
export async function listPresence(env, roomId) {
  if (!env || !env.SHARES || !roomId) return [];
  const rows = await listRows(env, roomId);
  rows.sort((a, b) => b.ts - a.ts);
  return rows.slice(0, MAX_PRESENCE_PER_ROOM)
    .map(({ peer, token, platform }) => ({ peer, token, platform }));
}

/**
 * Every row for the room: { key, peer, token, platform, ts }. Rows under the
 * current layout first; legacy rows are added only when their metadata names
 * a peer whose legacy key for THIS room is exactly the listed key (a row of
 * room "R:x" listed under prefix "presence:R:" fails that check) and the peer
 * has no current-layout row. Legacy rows without metadata cannot be
 * attributed to a room and are skipped; they expire on their own.
 */
async function listRows(env, roomId) {
  const rows = [];
  const seen = new Set();
  for (const k of await listKeys(env, presencePrefix(roomId))) {
    const md = k.metadata;
    if (!md || typeof md.peer !== "string" || !md.token) continue;
    if (k.name !== presenceKey(roomId, md.peer) || seen.has(md.peer)) continue;
    seen.add(md.peer);
    rows.push(rowFrom(k.name, md));
  }
  for (const k of await listKeys(env, legacyPresencePrefix(roomId))) {
    const md = k.metadata;
    if (!md || typeof md.peer !== "string" || !md.token) continue;
    if (k.name !== legacyPresenceKey(roomId, md.peer) || seen.has(md.peer)) continue;
    seen.add(md.peer);
    rows.push(rowFrom(k.name, md));
  }
  return rows;
}

function rowFrom(key, md) {
  return {
    key,
    peer: md.peer,
    token: md.token,
    platform: md.platform === "apns" ? "apns" : "fcm",
    ts: Number.isFinite(md.ts) ? md.ts : 0,
  };
}

// Pages are bounded: the cap keeps real rooms far below one page, so a
// runaway prefix cannot turn one wake into unbounded list calls.
const MAX_LIST_PAGES = 4;
async function listKeys(env, prefix) {
  const out = [];
  let cursor;
  let pages = 0;
  do {
    const res = await env.SHARES.list({ prefix, cursor, limit: 1000 });
    out.push(...res.keys);
    cursor = res.list_complete ? undefined : res.cursor;
  } while (cursor && ++pages < MAX_LIST_PAGES);
  return out;
}

/**
 * Delete the legacy-layout row for (roomId, peer) only if its metadata shows
 * it is that peer's row: under the old layout the same key could also be
 * another room's row for a peer id containing ':'.
 */
async function deleteLegacyRow(env, roomId, peer) {
  const key = legacyPresenceKey(roomId, peer);
  const { value, metadata } = await env.SHARES.getWithMetadata(key);
  if (value && metadata && metadata.peer === peer) {
    await env.SHARES.delete(key);
  }
}

/** Remove a single presence row and bump the room version. */
export async function dropPresence(env, roomId, peer) {
  if (!env || !env.SHARES || !roomId || !peer) return;
  await env.SHARES.delete(presenceKey(roomId, peer));
  await deleteLegacyRow(env, roomId, peer);
  await bumpVersion(env, roomId);
}

/**
 * Current presence version for a room. The DO caches its presence list and
 * compares this stamp to decide whether to refetch — lets a DELETE invalidate
 * the cache without an inter-DO RPC. Returns 0 when unset.
 */
export async function getPresenceVersion(env, roomId) {
  if (!env || !env.SHARES || !roomId) return 0;
  const v = await env.SHARES.get(versionKey(roomId));
  const n = v ? Number.parseInt(v, 10) : 0;
  return Number.isFinite(n) ? n : 0;
}

async function bumpVersion(env, roomId) {
  // Read-modify-write. KV is eventually consistent and we don't need a strict
  // counter — any change in value is enough to invalidate the DO's cache. A
  // lost increment under a race just means one extra presence refetch.
  const cur = await getPresenceVersion(env, roomId);
  // Roll over well before precision loss; the absolute value is irrelevant,
  // only that consecutive writes differ.
  const next = (cur + 1) % 1_000_000_000;
  await env.SHARES.put(versionKey(roomId), String(next), { expirationTtl: PRESENCE_TTL_SEC });
}

async function safeJson(request, maxBytes = 8192) {
  const len = parseInt(request.headers.get("Content-Length") || "0", 10);
  if (len > maxBytes) return null;
  try {
    const text = await request.text();
    if (text.length > maxBytes) return null;
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...CORS_HEADERS },
  });
}
