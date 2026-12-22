// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-LYBPWGLDLP56
/**
 * share.js — Encrypted session-share blobs for the SassyTalk relay.
 *
 * Lets one device hand a session invite to another over the internet without
 * the relay ever learning the session key. The CLIENT encrypts the invite
 * locally; only the ciphertext is uploaded. The decryption key travels in the
 * share link's URL #fragment, which browsers and apps never transmit to the
 * server — so the worker stores an opaque blob it cannot read.
 *
 * Consumed by ptt-relay-worker.js → handleShareRoute.
 *
 *   POST   /share?room=<id>  body = ciphertext bytes   → { id, expires_at }
 *                            requires Authorization: Bearer <room capability>
 *   GET    /share/<id>       → ciphertext bytes (application/octet-stream)
 *   HEAD   /share/<id>       → 200/404 existence only; never burns the blob.
 *                              The /v/ landing page uses it to say "expired"
 *                              before opening the app, without consuming a
 *                              burn-after-read invite.
 *   DELETE /share/<id>?room=<id> → revoke early (requires room capability)
 *
 * Auth model: CREATE and DELETE require a capability token for the room the
 * invite belongs to (same token used to open the WebSocket / register presence,
 * verified via relay-auth.js). This stops anonymous storage abuse and stops a
 * third party who learns an id from revoking someone's invite. GET stays open:
 * the recipient is being invited and has no room token yet, so the unguessable
 * 128-bit id *is* the bearer capability — and the blob is useless without the
 * #fragment key anyway.
 *
 * Optional burn-after-read: POST /share?burn=1 deletes the blob on the first
 * successful GET. This is best effort, not a single-use guarantee: KV is
 * eventually consistent, so GETs arriving at other edge locations within
 * about a minute of the first can still be served. User-facing copy must not
 * promise "one-time"; the #fragment key, not the burn, is what protects the
 * invite. KV layout: share:<id> in the SHARES namespace.
 */

import { verifyCapabilityToken, extractToken, isValidRoomId, secretsFor } from "./relay-auth.js";

// Invites are small (a key id, room id, codec params, signature). 64 KiB is
// generous headroom while bounding storage size.
const MAX_BLOB_BYTES = 64 * 1024;
const DEFAULT_TTL_SEC = 60 * 60 * 24 * 7;   // 7 days
const MAX_TTL_SEC = 60 * 60 * 24 * 30;      // 30 days ceiling
const MIN_TTL_SEC = 60;                      // 1 minute floor

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, HEAD, POST, DELETE, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

const shareKey = (id) => `share:${id}`;
const ID_RE = /^[A-Za-z0-9_-]{16,64}$/;

export async function handleShareRoute(request, env, url) {
  const path = url.pathname;
  if (path !== "/share" && !path.startsWith("/share/")) return null;

  if (request.method === "OPTIONS") {
    return new Response(null, { headers: CORS_HEADERS });
  }
  if (!env.SHARES) return json({ error: "share store unavailable" }, 503);

  if (path === "/share" && request.method === "POST") {
    return createShare(request, env, url);
  }
  if (path.startsWith("/share/")) {
    const id = path.slice("/share/".length);
    if (!ID_RE.test(id)) return json({ error: "Invalid share id" }, 400);
    if (request.method === "GET") return readShare(env, id);
    if (request.method === "HEAD") return headShare(env, id);
    if (request.method === "DELETE") return deleteShare(request, env, url, id);
  }
  return json({ error: "Method not allowed" }, 405);
}

async function createShare(request, env, url) {
  // Require a capability token for the room this invite belongs to. Blocks
  // anonymous storage abuse; the creator is already a member of that room.
  const room = url.searchParams.get("room");
  if (!isValidRoomId(room)) return json({ error: "Missing or invalid room" }, 400);
  const capErr = await verifyCapabilityToken(extractToken(request, url), room, secretsFor(env));
  if (capErr) return json({ error: capErr }, 401);

  const buf = await request.arrayBuffer();
  if (!buf || buf.byteLength === 0) return json({ error: "Empty body" }, 400);
  if (buf.byteLength > MAX_BLOB_BYTES) return json({ error: "Blob too large" }, 413);

  let ttl = Number.parseInt(url.searchParams.get("ttl") || "", 10);
  if (!Number.isFinite(ttl)) ttl = DEFAULT_TTL_SEC;
  ttl = Math.max(MIN_TTL_SEC, Math.min(MAX_TTL_SEC, ttl));

  const burn = url.searchParams.get("burn") === "1";
  const id = generateId();
  const expiresAt = Math.floor(Date.now() / 1000) + ttl;

  await env.SHARES.put(shareKey(id), buf, {
    expirationTtl: ttl,
    // Bind the blob to its room so DELETE can authorize the revoker.
    metadata: { burn, room, createdAt: Date.now() },
  });

  return json({ id, expires_at: expiresAt, burn });
}

async function readShare(env, id) {
  const { value, metadata } = await env.SHARES.getWithMetadata(shareKey(id), { type: "arrayBuffer" });
  if (!value) return json({ error: "Not found or expired" }, 404);

  // Burn-after-read: remove on first read. Best effort (see header): near-
  // simultaneous GETs from other locations can still succeed before the
  // delete propagates. The blob is useless without the #fragment key.
  if (metadata && metadata.burn) {
    try { await env.SHARES.delete(shareKey(id)); } catch { /* ignore */ }
  }

  return new Response(value, {
    status: 200,
    headers: {
      "Content-Type": "application/octet-stream",
      "Cache-Control": "no-store",
      ...CORS_HEADERS,
    },
  });
}

async function headShare(env, id) {
  // Existence only. Deliberately no burn handling and no body: checking
  // whether an invite is still live must not consume it. The id is already
  // known to whoever holds the link, and the blob stays useless without the
  // #fragment key, so this reveals nothing GET would not.
  const value = await env.SHARES.get(shareKey(id), { type: "arrayBuffer" });
  return new Response(null, {
    status: value ? 200 : 404,
    headers: { "Cache-Control": "no-store", ...CORS_HEADERS },
  });
}

async function deleteShare(request, env, url, id) {
  // Authorize against the room the blob was created for. Reading metadata first
  // also makes "already gone" return cleanly instead of a silent no-op delete.
  const { value, metadata } = await env.SHARES.getWithMetadata(shareKey(id), { type: "arrayBuffer" });
  if (!value) return json({ error: "Not found or expired" }, 404);
  const room = metadata && metadata.room;
  // Legacy rows (created before room-binding) have no room — fall back to the
  // ?room= param so a future migration can still revoke them with a valid cap.
  const claimRoom = room || url.searchParams.get("room");
  if (!isValidRoomId(claimRoom)) return json({ error: "Missing or invalid room" }, 400);
  const capErr = await verifyCapabilityToken(extractToken(request, url), claimRoom, secretsFor(env));
  if (capErr) return json({ error: capErr }, 401);

  await env.SHARES.delete(shareKey(id));
  return json({ ok: true });
}

/** URL-safe 16-byte random id (base64url, 22 chars). */
function generateId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  let bin = "";
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...CORS_HEADERS },
  });
}
