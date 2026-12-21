// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-6NT2F2PAVM7X
/**
 * PTT Relay — Durable Object WebSocket server for SassyTalkie cellular transport.
 *
 * Each "room" is a separate Durable Object instance (keyed by session_id).
 * All WebSocket connections within the same room receive each other's binary
 * audio frames. The relay is a blind forwarder — it never decrypts audio.
 *
 * Protocol:
 *   Binary messages → broadcast to all other peers in the room
 *   Text messages   → JSON control (ping/pong, peer_joined, peer_left)
 *
 * Uses WebSocket Hibernation so idle rooms don't consume memory.
 *
 * Security:
 *   - Room capacity capped at MAX_PEERS_PER_ROOM (prevents abuse)
 *   - Dead sockets pruned on send failure
 *   - Device name length capped
 *   - All audio is end-to-end encrypted (AES-256-GCM) — relay never sees plaintext
 */

import { DurableObject } from "cloudflare:workers";
import { listPresence, dropPresence, getPresenceVersion } from "./presence.js";
import { routeWakePush, anyWakeTransportConfigured } from "./wake-push.js";
import { verifyCapabilityIdentity, secretsFor, keyIdFor } from "./relay-auth.js";

const MAX_PEERS_PER_ROOM = 16;
const MAX_DEVICE_NAME_LEN = 100;
const MAX_PEER_ID_LEN = 64;
const HEARTBEAT_STALE_MS = 8_000;
const SWEEP_INTERVAL_MS  = 2_000;
// Reserved server-administration messages. No current client needs these.
// Keep the deny-list explicit so future handlers cannot accidentally make a
// room-wide action available to ordinary/legacy sockets.
const PRIVILEGED_TEXT_CONTROLS = new Set([
  "kick", "kick_peer", "close_room", "set_role", "grant_terminal", "revoke_member",
]);

// FCM wake-push throttling. A push only fires when an OP_WAKE (0x17) or
// OP_PTT_START_V2 (0x15) frame is broadcast AND a registered peer has no
// active WS in this DO. Per-peer cooldown so a chatty operator can't turn
// the relay into an FCM spam pump.
const FCM_PUSH_COOLDOWN_MS = 10_000;
// Per-ROOM push budget on top of the per-peer cooldown. The per-peer cooldown
// alone lets an authorized peer cycle through N offline peers and wake all of
// them every 10 s on demand (each wake = a presence read + an FCM OAuth/send).
// This bounds total pushes a single room can emit per window regardless of how
// many offline peers exist or how often a sender fires trigger frames.
const FCM_ROOM_PUSH_BUDGET = 30;       // max pushes per room per window
const FCM_ROOM_PUSH_WINDOW_MS = 60_000;
// Re-fetch presence list at most this often. Reads are cheap but a busy
// room with 50 audio frames/sec doesn't need fresh presence every frame.
const PRESENCE_CACHE_TTL_MS = 5_000;

// Opcodes that should trigger an FCM wake fan-out to offline peers.
// Each entry maps opcode → expected exact payload length (in bytes, the u16
// at TLV positions 1..2). The byte-precise length check disambiguates real
// control frames from audio nonce bytes that happen to start with the same
// opcode value.
const PUSH_TRIGGER_FRAME_SHAPES = {
  // OP_PTT_START_V2 — [epoch:u64][startSeq:u32] plus, since 3.2, a trailing
  // emergency-priority byte (core::ptt_frames). Accepting only 12 meant every
  // current unsealed PTT start silently stopped waking offline peers.
  0x15: [12, 13],
  0x17: [16],  // OP_WAKE         — [epoch:u64][senderTsMs:u64]
};
// Inner-opcode hints (authenticated-envelope byte 4) for distress beacons:
// OP_EMERGENCY 0x1A and OP_MANDOWN 0x1D. OP_EMERGENCY_CLEAR (0x1E) is not a
// distress signal and gets no priority.
const EMERGENCY_HINTS = new Set([0x1a, 0x1d]);
// Emergency frames bypass the per-socket token bucket, but at most one per
// this interval per socket so the hint cannot be used to flood a room.
const EMERGENCY_RATE_EXEMPT_MS = 500;
// After an emergency frame, wake pushes in the room ignore the room budget
// for this long. Beacons repeat every 5 s, so this stays armed while the
// emergency is live and lapses a minute after stand-down.
const EMERGENCY_WAKE_WINDOW_MS = 60_000;

// Token lifetime on a live socket. The token is checked at upgrade; current
// clients never re-authenticate in-band, so a socket is allowed to outlive its
// token by TOKEN_OVERRUN_SEC before the sweeper closes it. A client that sends
// {"type":"reauth","token":...} with a fresh token extends its socket. A
// socket admitted by a key that has since left the active set (AUTH_SECRET
// rotated and the previous-key window closed) is closed at the next sweep.
// Both closes use 1001, which every client treats as "reconnect", and a
// reconnect fetches a fresh token. Neither close runs while the room has a
// live emergency.
export const TOKEN_OVERRUN_SEC = 6 * 60 * 60;
export const REAUTH_CLOSE_CODE = 1001;
// A lapse close waits until the room has carried no voice or payload
// frame for this long, so it never cuts into a transmission or the
// reply to one, and closes at most this many sockets per sweep so a key
// rotation reconnects a busy room gradually.
export const AUTH_CLOSE_QUIET_MS = 10_000;
export const MAX_AUTH_CLOSES_PER_SWEEP = 2;

/**
 * Why a socket's authorization has lapsed, or null when it is still good.
 * Sockets admitted before expiry/key tracking existed carry neither field
 * and are left alone. An empty active-key set means AUTH_SECRET is unset, a
 * misconfiguration that must not drop every live socket.
 */
export function authLapse(session, nowSec, activeKeyIds) {
  if (!session) return null;
  if (Number.isFinite(session.tokenExpSec) &&
      nowSec > session.tokenExpSec + TOKEN_OVERRUN_SEC) {
    return "Token expired";
  }
  if (session.keyId && activeKeyIds && activeKeyIds.size > 0 &&
      !activeKeyIds.has(session.keyId)) {
    return "Key rotated";
  }
  return null;
}

// Rate-limit relief for small control frames (PTT_STOP, floor release, ...).
// When a sender's bucket is empty, up to this many control-shaped frames of
// at most CONTROL_EXEMPT_MAX_BYTES per second (a PTT_STOP_V2 inside the
// authenticated envelope is 81 B plus the sender id plus the inner frame,
// about 130 B with a 36-character install id)
// still go through, so a release is not lost and peers are not left showing a
// stuck talker.
const CONTROL_EXEMPT_PER_SEC = 10;
const CONTROL_EXEMPT_MAX_BYTES = 192;
// At most one {"type":"rate_limited"} notice per socket per this interval.
const RATE_NOTICE_INTERVAL_MS = 1_000;

/** UTF-8 byte length of a text frame, without encoding short strings. */
export function textByteLength(str) {
  // Every UTF-16 unit encodes to at most 3 bytes.
  if (str.length * 3 <= MAX_INBOUND_FRAME_BYTES) return str.length;
  return new TextEncoder().encode(str).byteLength;
}

/**
 * True for an authenticated control envelope whose (GCM-AAD-bound) hint says
 * it carries an emergency / man-down beacon. The relay cannot verify the
 * hint, so it only buys delivery priority (rate-limit exemption, wake budget
 * bypass, alerting push), never authorization.
 */
/**
 * Room ids are the relay's join capability; peer ids address push wakes.
 * Persisted logs get an 8-character prefix only, enough to correlate.
 */
export function logId(id) {
  const s = String(id ?? "");
  return s.length > 8 ? `${s.slice(0, 8)}…` : s;
}

export function looksLikeEmergency(bytes) {
  if (bytes.length < 5 || bytes[0] !== 0x18) return false;
  const payloadLen = bytes[1] | (bytes[2] << 8);
  return bytes.length === 3 + payloadLen && payloadLen >= 30 &&
    bytes[3] === 1 && EMERGENCY_HINTS.has(bytes[4]);
}

export function looksLikeTrigger(bytes) {
  if (bytes.length < 3) return false;
  if (looksLikeEmergency(bytes)) return true;
  // Authenticated control envelope v1:
  // [0x18][len:u16][version=1][inner-opcode hint][nonce||ciphertext].
  // The hint is GCM AAD and receivers reject tampering. The blind relay cannot
  // verify it, so it is used only to request a rate-limited wake push—not as
  // authorization for any privileged action.
  if (bytes[0] === 0x18) {
    const payloadLen = bytes[1] | (bytes[2] << 8);
    return bytes.length === 3 + payloadLen && payloadLen >= 30 &&
      bytes[3] === 1 && (bytes[4] === 0x15 || bytes[4] === 0x17);
  }
  const allowed = PUSH_TRIGGER_FRAME_SHAPES[bytes[0]];
  if (allowed === undefined) return false;
  const payloadLen = bytes[1] | (bytes[2] << 8);
  if (!allowed.includes(payloadLen)) return false;
  if (bytes.length < 3 + payloadLen) return false;
  return true;
}

/**
 * Peer ids that count as reachable over a live socket, so need no wake push.
 *
 * A phone that goes to sleep stops sending but leaves its socket open until
 * the sweeper reaps it, 8 to 10 s later. For those seconds it used to count as
 * attached, so a talker who keyed up just after the other phone slept got no
 * push for it, and the per-transmission trigger had already been spent. A
 * client heartbeats every 2 to 4 s; one silent for ATTACHED_FRESH_MS is
 * treated as asleep. A push to a phone that turns out to be awake is harmless.
 */
export const ATTACHED_FRESH_MS = 6_000;
export function attachedPeers(sockets, nowMs) {
  const attached = new Set();
  for (const { session: s, readyState } of sockets) {
    if (!s || !s.peer) continue;
    if (s.offlineNotified || s.closing) continue;
    if (typeof readyState === "number" && readyState !== 1) continue;
    if (s.lastSeenMs && nowMs - s.lastSeenMs > ATTACHED_FRESH_MS) continue;
    attached.add(s.peer);
  }
  return attached;
}

/**
 * Same classifier the clients use (core::protocol::is_control_frame_shape):
 * opcode 0x10..0x20 AND a TLV length that exactly covers the frame. Sealed
 * control (0x18) matches; sealed audio (random nonce first) practically never.
 */
// HEARTBEAT, RECV_ACK, EOT_ACK: periodic liveness traffic, not a transmission.
const LIVENESS_OPS = new Set([0x10, 0x11, 0x12]);

/**
 * A heartbeat or ack, bare or inside the authenticated control envelope
 * (0x18, version 1, inner-opcode hint at byte 4). Tiny frames count too.
 */
export function isLivenessFrame(bytes) {
  if (bytes.length <= 16) return true;
  if (!isControlFrameShape(bytes)) return false;
  if (bytes[0] === 0x18) return bytes.length >= 5 && bytes[3] === 1 && LIVENESS_OPS.has(bytes[4]);
  return LIVENESS_OPS.has(bytes[0]);
}

export function isControlFrameShape(bytes) {
  if (bytes.length < 3 || bytes[0] < 0x10 || bytes[0] > 0x20) return false;
  const payloadLen = bytes[1] | (bytes[2] << 8);
  return bytes.length === 3 + payloadLen;
}

/**
 * Which retained frames a reconnecting peer should be replayed. Pure so the
 * policy is unit-testable without a Durable Object:
 *   - only frames newer than `cutoff`, and never older than the TTL;
 *   - never the requester's own transmissions (it would hear itself);
 *   - never control frames: catch-up is for audio, and a stale PTT_START or
 *     heartbeat replayed seconds later corrupts floor/liveness state.
 */
export function selectReplayFrames(buffer, cutoff, nowMs, requesterPeer) {
  const floor = Math.max(cutoff, nowMs - BUFFER_TTL_MS);
  const out = [];
  for (const entry of buffer) {
    if (entry.ts <= floor) continue;
    if (requesterPeer && entry.from === requesterPeer) continue;
    if (isControlFrameShape(entry.frame)) continue;
    out.push(entry);
  }
  return out;
}

/**
 * Pick the WebSocket subprotocol to echo. A client that carries its token as a
 * `sassytalk.<token>` subprotocol (see relay-auth extractToken) offered a list;
 * RFC 6455 clients fail the handshake unless the 101 selects one of them.
 * Returns null when nothing sassytalk-shaped was offered.
 */
export function selectSubprotocol(header) {
  if (!header) return null;
  for (const part of header.split(",")) {
    const p = part.trim();
    if (p === "sassytalk" || p.startsWith("sassytalk.")) return p;
  }
  return null;
}

// Per-socket rate limit. Normal PTT traffic is ~50 frames/sec (20 ms Opus
// frames — see codec.rs CODEC_FRAME_SIZE=960 @ 48 kHz). 120 messages/sec is
// ~2.4x headroom for bursts (e.g. recovery after a brief network stall) but
// cuts off a runaway client well below the rate that could meaningfully spike
// DO billing.
// Soft-drop (don't close) until SOFT_RATE_CLOSE_MULT × the cap within the
// same window — closing on the first overshoot used to flap the socket and
// show up as ~20–40% "packet loss" during post-stall catch-up.
const MAX_MESSAGES_PER_SEC = 120;
const SOFT_RATE_CLOSE_MULT = 3; // hard-close only at 360 msg/s sustained
const RATE_WINDOW_MS = 1_000;
// Token bucket, not a fixed window. A phone on a weak cellular uplink does not
// send 50 evenly spaced frames a second: TCP stalls for a second or three and
// then delivers the whole backlog at once. A fixed 120/s window threw away
// everything past the 120th frame of each such flush, the decoder reset on the
// resulting gap, and that sender sounded garbled to the whole room while LAN
// peers were fine. The bucket lets a sender spend up to RATE_BURST_TOKENS in
// one flush (~10 s of saved-up audio) while the sustained rate — the thing
// that bounds DO billing — stays at MAX_MESSAGES_PER_SEC.
const RATE_BURST_TOKENS = 600;
// Consecutive peer.send failures before we force-close that peer. A single
// backpressured send used to kill the receiver mid-talk (fan-out catch →
// close), which looked like high loss on the sender's diagnostics.
const SEND_FAIL_CLOSE_THRESHOLD = 3;
// Largest frame a client may send. Audio frames are a few hundred bytes and
// hybrid-PQC rekey frames a few KB; anything near this is abuse. Without a
// cap one member could fan out multi-megabyte frames to the whole room and
// push the Durable Object past its memory limit.
const MAX_INBOUND_FRAME_BYTES = 64 * 1024;

// ── Store-and-forward (async voice / catch-up) ────────────────────────────
// A bounded, DO-local in-memory ring buffer of the most recent broadcast
// audio frames. A peer woken by an FCM push (or recovering from a network
// drop) can reconnect with `?catchup=1` (or `?since=<ms>`) and be replayed
// the audio it missed, wrapped as OP_REPLAY_FRAME (0x19) frames.
//
// The buffer is intentionally NOT persisted to ctx.storage — appending on the
// 50 fps audio hot path must add zero storage round-trips. Losing it across
// hibernation is acceptable: catch-up is best-effort voicemail, not the
// primary delivery path (live fan-out + FCM wake already cover that). This
// mirrors `lastFcmPushMs` / `presenceCache`, which are likewise RAM-only.
//
// Bounds are enforced by BOTH count and bytes, whichever trips first, with an
// O(1) shift of the oldest entry. At ~50 fps a 30 s window is ~1500 frames;
// the byte cap protects against larger frames (or higher rates) blowing RAM.
const BUFFER_MAX_FRAMES = 1500;        // ~30 s of audio at 50 fps (20 ms Opus)
const BUFFER_MAX_BYTES  = 2 * 1024 * 1024; // ~2 MB hard cap regardless of count
const BUFFER_TTL_MS     = 30_000;      // drop frames older than this on replay
export const REPLAY_CHUNK = 10;        // frames per replay chunk
export const REPLAY_CHUNK_GAP_MS = 100; // pause between chunks: 100 frames/s, 5x real time

/**
 * Build a PARTNER_OFFLINE TLV binary frame for the given peerId.
 * Frame layout:
 *   [0]      opcode: u8  = 0x14
 *   [1..2]   payload_len: u16 LE  = 1 + peer_id_bytes.length
 *   [3]      peer_id_len: u8
 *   [4..]    peer_id bytes (UTF-8)
 */
export function buildPartnerOfflineFrame(peerId) {
  const idBytes = new TextEncoder().encode(peerId);
  const len = 1 + idBytes.length; // peer_id_len:u8 + peer_id bytes
  const out = new Uint8Array(3 + len);
  out[0] = 0x14; // OP_PARTNER_OFFLINE
  out[1] = len & 0xFF;
  out[2] = (len >> 8) & 0xFF; // u16 LE payload length
  out[3] = idBytes.length; // peer_id_len: u8
  out.set(idBytes, 4);
  return out;
}

/**
 * Wrap a previously-broadcast audio frame as an OP_REPLAY_FRAME (0x19) for
 * catch-up delivery. NOTE: this is NOT the standard `encode_tlv`
 * `[op][len:u16 LE][payload]` shape — per core/src/protocol.rs the replay
 * frame carries a peer_id LENGTH (not a payload length) right after the
 * opcode, then the original audio appended raw to the end of the message:
 *
 *   [0]      opcode: u8        = 0x19
 *   [1..2]   peer_id_len: u16 LE
 *   [3..]    peer_id bytes (UTF-8)
 *   [...]    original_audio_frame (encrypted: nonce + ciphertext + tag),
 *            copied verbatim — the receiver reads it to end-of-message.
 *
 * The relay forwards blind and never tracks which peer originated a given
 * broadcast frame (the fan-out path does zero parsing), so peer_id is emitted
 * as the EMPTY STRING (peer_id_len = 0). Receivers route replayed audio by the
 * sender epoch embedded inside the encrypted/decoded frame, exactly as they do
 * for live frames — the relay-level peer_id is informational only.
 */
export function buildReplayFrame(audioFrame, peerId = "") {
  const idBytes = new TextEncoder().encode(peerId);
  const out = new Uint8Array(3 + idBytes.length + audioFrame.length);
  out[0] = 0x19; // OP_REPLAY_FRAME
  out[1] = idBytes.length & 0xFF;
  out[2] = (idBytes.length >> 8) & 0xFF; // peer_id_len: u16 LE
  out.set(idBytes, 3);
  out.set(audioFrame, 3 + idBytes.length);
  return out;
}

/**
 * Close code to answer a client's Close frame with. ws.close() throws on the
 * reserved codes a handler can be handed (1005 no status, 1006 abnormal, 1015
 * TLS failure) and on anything outside 1000-4999, so those are answered with a
 * normal 1000.
 */
export function replyCloseCode(code) {
  if (!Number.isInteger(code) || code < 1000 || code > 4999) return 1000;
  if (code === 1004 || code === 1005 || code === 1006 || code === 1015) return 1000;
  return code;
}

// decodeURIComponent throws URIError on malformed percent-sequences (e.g.
// "%GG"). Query params are attacker-influenced (device/peer come from the
// client), so a bad value would otherwise 500 the DO fetch handler.
function safeDecode(s, fallback) {
  try { return decodeURIComponent(s); } catch { return fallback; }
}

export class PttRoom extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    // Map<WebSocket, { id: string, device: string, peer: string, joinedAt: number, lastSeenMs: number }>
    // Restored from serialized attachments on wake-up
    this.sessions = new Map();
    // Treat a freshly woken room as busy, so no lapse close fires before the
    // room has had a chance to show whether a transmission is under way.
    this.lastTrafficMs = Date.now();
    // In-memory shadow of "is the sweeper alarm armed?". Previously we
    // called `ctx.storage.getAlarm()` on every binary frame (~50 reads/sec
    // per active speaker) which is a hot-path storage round-trip both in
    // latency and in billed-op cost. Tracking this in RAM means we only
    // touch storage on (re-)arm and on the alarm callback itself.
    this.alarmArmed = false;
    // FCM-fanout state — DO-local, not persisted. Worst case after hibernation
    // is a single extra push per peer. Audio loss is the dominant cost; over-
    // delivery of wake pushes is benign.
    this.lastFcmPushMs = new Map();      // peerId -> ms
    this.presenceCache = null;           // { list: [{peer, token}], fetchedMs: number }
    // Per-room FCM push budget window (in-memory, see FCM_ROOM_PUSH_* consts).
    this.fcmRoomWindowStartMs = 0;
    this.fcmRoomPushCount = 0;
    // Store-and-forward ring buffer — DO-local, NOT persisted (see the
    // BUFFER_* consts above). Each entry is { ts: number, frame: Uint8Array }.
    // Oldest at index 0; we push to the end and shift the front when over cap.
    // `audioBufferBytes` shadows the summed `frame.length` so the byte-cap trim
    // stays O(1) (no re-summing the array on the hot path).
    this.audioBuffer = [];
    this.audioBufferBytes = 0;
    // Store-and-forward is only useful when a peer might reconnect and ask to
    // catch up. We open a buffering window (this.bufferUntilMs) after any peer
    // disconnect or FCM wake — the only moments a catch-up reconnect can follow.
    // In the steady state (all peers live-connected, nobody dropping) we skip
    // the per-frame copy entirely instead of buffering ~800 frames/sec/room
    // that no one will ever replay.
    this.bufferUntilMs = 0;
    // Per-peer consecutive send-failure counters (WebSocket → count). Cleared
    // on a successful send. Not persisted — hibernation resets to zero which
    // is the safe direction (prefer retry over premature close).
    this.sendFailCounts = new WeakMap();
    // Soft-dropped frames this DO lifetime (rate-limit + send-skip). Useful
    // when correlating client "30% loss" reports against relay behaviour.
    this.droppedFanout = 0;
    this.droppedRateLimited = 0;
    // Cache the room name for FCM data payload. Restored from DO storage on
    // wake — without persistence, a wake-message arriving on a hibernated DO
    // would find roomId=null and silently skip FCM fan-out for offline peers.
    this.roomId = null;
    this.ctx.blockConcurrencyWhile(async () => {
      this.roomId = (await this.ctx.storage.get("roomId")) || null;
    });
  }

  /**
   * Handle incoming HTTP request — must be a WebSocket upgrade.
   * Query params: ?device=NAME&client_id=UUID
   */
  async fetch(request) {
    const url = new URL(request.url);
    const upgradeHeader = request.headers.get("Upgrade");
    const roomParam = url.searchParams.get("room") || "";

    if (!upgradeHeader || upgradeHeader !== "websocket") {
      return new Response("Expected WebSocket upgrade", { status: 426 });
    }
    if (this.roomId && roomParam !== this.roomId) {
      return new Response("Room identity mismatch", { status: 409 });
    }

    // Enforce room capacity
    const currentPeers = this.ctx.getWebSockets().length;
    if (currentPeers >= MAX_PEERS_PER_ROOM) {
      return new Response("Room full", { status: 429 });
    }

    // Create the WebSocket pair
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);

    // Accept with hibernation — the DO can sleep between messages
    this.ctx.acceptWebSocket(server);

    const clientId = crypto.randomUUID();
    const rawDevice = url.searchParams.get("device") || "Unknown";
    const device = safeDecode(rawDevice, "Unknown").substring(0, MAX_DEVICE_NAME_LEN);
    // Stable per-install peer ID (provided by the app — see
    // SassyTalkNative.getStablePeerId on the client). Used to:
    //   1. Match WS sessions against /presence FCM registrations so we know
    //      which registered peers are currently offline.
    //   2. Persist across app restarts so a returning user doesn't accumulate
    //      stale presence rows.
    const rawPeer = url.searchParams.get("peer") || "";
    const queryPeer = safeDecode(rawPeer, "").substring(0, MAX_PEER_ID_LEN);
    // Set only by the front-door worker after token verification. Prefer it to
    // attacker-controlled query data so v2 identity survives into membership.
    const verifiedPeer = request.headers.get("X-Sassy-Verified-Peer") || "";
    const peer = verifiedPeer.substring(0, MAX_PEER_ID_LEN) || queryPeer;
    const subprotocol = selectSubprotocol(request.headers.get("Sec-WebSocket-Protocol"));
    const authClass = request.headers.get("X-Sassy-Verified-Auth-Class") || "none";
    const tokenVersion = Number.parseInt(
      request.headers.get("X-Sassy-Token-Version") || "0", 10,
    ) || 0;
    const tokenExpRaw = Number.parseInt(request.headers.get("X-Sassy-Token-Exp") || "", 10);
    const tokenExpSec = Number.isSafeInteger(tokenExpRaw) ? tokenExpRaw : null;
    const keyId = request.headers.get("X-Sassy-Key-Id") || "";
    // Also remember which room this DO is — needed when firing FCM pushes.
    if (!this.roomId && roomParam) {
      this.roomId = roomParam;
      await this.ctx.storage.put("roomId", this.roomId);
    }

    const session = {
      id: clientId,
      device,
      peer,
      authClass,
      tokenVersion,
      tokenExpSec,
      keyId,
      joinedAt: Date.now(),
      lastSeenMs: Date.now(),
      // Per-socket sliding-window rate limit state. Re-initialised on every
      // restore from hibernation attachment (window has clearly elapsed if we
      // were hibernating), so we don't bother persisting these fields.
      windowStartMs: Date.now(),
      msgCount: 0,
      rateTokens: RATE_BURST_TOKENS,
      rateRefillMs: Date.now(),
    };

    // Persist session info so it survives hibernation
    server.serializeAttachment(session);
    this.sessions.set(server, session);

    // Notify all existing peers about the new connection
    const joinMsg = JSON.stringify({
      type: "peer_joined",
      client_id: clientId,
      device: session.device,
      peers: this.sessions.size,
    });
    this.broadcast(server, joinMsg);

    // Send welcome to the new client
    server.send(JSON.stringify({
      type: "welcome",
      client_id: clientId,
      peers: this.sessions.size,
    }));

    // Store-and-forward catch-up. Only replay when the client explicitly asks
    // (so normal joins don't get a replay blast on top of live audio):
    //   ?catchup=1       → replay the whole retained window
    //   ?since=<ms>      → replay only frames with ts > <ms> (epoch millis)
    // A peer woken by the FCM push reconnects with one of these to hear what
    // it missed. Replay is paced in arrival order, after the welcome, so the
    // client sees its session is live before the catch-up stream starts.
    const wantsCatchup = url.searchParams.get("catchup") === "1";
    const sinceRaw = url.searchParams.get("since");
    const sinceMs = sinceRaw !== null ? Number(sinceRaw) : NaN;
    if (wantsCatchup || Number.isFinite(sinceMs)) {
      // Snapshot the buffer cutoff now; replay runs in waitUntil so it never
      // blocks the 101 handshake response.
      const cutoff = Number.isFinite(sinceMs)
        ? sinceMs
        : Date.now() - BUFFER_TTL_MS;
      this.ctx.waitUntil(this.replayBufferedAudio(server, cutoff, clientId, peer));
    }

    // Start sweeper alarm if not already running. In-memory flag avoids a
    // storage round-trip per connection.
    if (!this.alarmArmed) {
      await this.ctx.storage.setAlarm(Date.now() + SWEEP_INTERVAL_MS);
      this.alarmArmed = true;
    }

    const upgradeHeaders = subprotocol ? { "Sec-WebSocket-Protocol": subprotocol } : undefined;
    return new Response(null, { status: 101, webSocket: client, headers: upgradeHeaders });
  }

  /**
   * Called when a WebSocket receives a message (binary or text).
   * Binary = encrypted audio frame → broadcast to all other peers.
   * Text = control message (ping → pong).
   */
  async webSocketMessage(ws, message) {
    // Restore session from attachment if we just woke from hibernation
    if (!this.sessions.has(ws)) {
      const attachment = ws.deserializeAttachment();
      if (attachment) {
        // Reset rate-limit window on wake — by definition we've been idle.
        attachment.windowStartMs = Date.now();
        attachment.msgCount = 0;
        attachment.rateTokens = RATE_BURST_TOKENS;
        attachment.rateRefillMs = Date.now();
        this.sessions.set(ws, attachment);
      }
    }

    // Size cap before anything copies, parses or fans the frame out.
    const inboundSize = typeof message === "string" ? textByteLength(message) : message.byteLength;
    // Voice, PTT and SOS frames mark the room busy for lapse closes;
    // liveness frames (heartbeats and acks, sent every few seconds) do not,
    // or a connected room would never count as quiet.
    if (typeof message !== "string" && !isLivenessFrame(message instanceof ArrayBuffer
      ? new Uint8Array(message)
      : new Uint8Array(message.buffer, message.byteOffset, message.byteLength))) {
      this.lastTrafficMs = Date.now();
    }
    if (inboundSize > MAX_INBOUND_FRAME_BYTES) {
      this.markClosing(ws);
      try { ws.close(1009, "Frame too large"); } catch { /* already closed */ }
      this.sessions.delete(ws);
      return;
    }

    // Per-socket rate limit. Soft-drop excess frames first; only hard-close
    // on extreme sustained abuse (SOFT_RATE_CLOSE_MULT × cap). Closing on the
    // first overshoot caused reconnect flaps that looked like packet loss.
    const rlSession = this.sessions.get(ws);
    if (rlSession) {
      const now = Date.now();
      if (now - rlSession.windowStartMs >= RATE_WINDOW_MS) {
        rlSession.windowStartMs = now;
        rlSession.msgCount = 0;
      }
      const elapsedMs = Math.max(0, now - (rlSession.rateRefillMs ?? now));
      rlSession.rateRefillMs = now;
      rlSession.rateTokens = Math.min(
        RATE_BURST_TOKENS,
        (rlSession.rateTokens ?? RATE_BURST_TOKENS) + (elapsedMs * MAX_MESSAGES_PER_SEC) / 1000,
      );
      let bucketExempt = false;
      if (rlSession.rateTokens < 1 && typeof message !== "string") {
        const view = message instanceof ArrayBuffer
          ? new Uint8Array(message)
          : new Uint8Array(message.buffer, message.byteOffset, message.byteLength);
        const emergency = looksLikeEmergency(view);
        if (emergency &&
            now - (rlSession.lastEmergencyExemptMs || 0) >= EMERGENCY_RATE_EXEMPT_MS) {
          // A distress beacon is never soft-dropped for rate.
          rlSession.lastEmergencyExemptMs = now;
          bucketExempt = true;
        } else if (!emergency && view.length <= CONTROL_EXEMPT_MAX_BYTES &&
                   isControlFrameShape(view)) {
          // Small control frame: forward within its own per-window budget.
          if (rlSession.controlExemptWindowMs !== rlSession.windowStartMs) {
            rlSession.controlExemptWindowMs = rlSession.windowStartMs;
            rlSession.controlExemptCount = 0;
          }
          if (rlSession.controlExemptCount < CONTROL_EXEMPT_PER_SEC) {
            rlSession.controlExemptCount++;
            bucketExempt = true;
          }
        }
      }
      if (rlSession.rateTokens < 1 && !bucketExempt) {
        // Bucket empty: this sender has outrun the sustained rate for long
        // enough to spend its whole burst allowance. msgCount now counts
        // only over-limit frames in the current window.
        rlSession.msgCount++;
        if (rlSession.msgCount > MAX_MESSAGES_PER_SEC * (SOFT_RATE_CLOSE_MULT - 1)) {
          this.markClosing(ws);
          try { ws.close(1008, "Rate limit exceeded"); } catch {}
          this.sessions.delete(ws);
          return;
        }
        this.droppedRateLimited++;
        // The sender is plainly alive; a dropped frame must not let the
        // sweeper reap it as stale.
        rlSession.lastSeenMs = now;
        if (now - (rlSession.lastRateNoticeMs || 0) >= RATE_NOTICE_INTERVAL_MS) {
          rlSession.lastRateNoticeMs = now;
          try { ws.send(JSON.stringify({ type: "rate_limited" })); } catch { /* peer gone */ }
        }
        return; // soft-drop this frame; keep the socket
      }
      if (!bucketExempt) rlSession.rateTokens -= 1;
    }

    if (typeof message !== "string") {
      // Binary message
      const bytes = message instanceof ArrayBuffer
        ? new Uint8Array(message)
        : new Uint8Array(message.buffer, message.byteOffset, message.byteLength);

      // Liveness refresh — ANY inbound binary frame counts as proof of life,
      // not just OP_HEARTBEAT. Otherwise a 1-peer room (or any client that
      // emits other control frames like OP_WAKE / OP_PTT_START_V2 but doesn't
      // get scheduled HBs out yet) gets falsely closed by the staleness
      // sweeper at the 8-second mark. Audio frames at ~50fps trivially keep
      // a talking peer alive; control frames keep an idle-but-attached peer
      // alive. The 0x10 specific check is kept below as a sanity guard on
      // payload size, but its lastSeenMs touch is now redundant.
      const sessRefresh = this.sessions.get(ws);
      if (sessRefresh) {
        sessRefresh.lastSeenMs = Date.now();
        // serializeAttachment is what survives hibernation; cheap, but avoid
        // doing it more than once per second to keep storage writes bounded
        // when a peer is streaming audio at 50 fps.
        const nowMs = sessRefresh.lastSeenMs;
        if (!sessRefresh.lastAttachWriteMs || (nowMs - sessRefresh.lastAttachWriteMs) > 1000) {
          sessRefresh.lastAttachWriteMs = nowMs;
          ws.serializeAttachment(sessRefresh);
        }
      }

      // Defensive: ensure the sweeper alarm is always armed while sockets
      // are active. Optimistic in-memory flag + waitUntil so the audio
      // fan-out never awaits a storage round-trip on the hot path (that
      // serialization was a contributor to bursty delivery / perceived loss
      // right after hibernation wake).
      if (!this.alarmArmed) {
        this.alarmArmed = true;
        this.ctx.waitUntil(
          this.ctx.storage.setAlarm(Date.now() + SWEEP_INTERVAL_MS)
            .catch(() => { this.alarmArmed = false; }),
        );
      }

      // Binary broadcast to all other peers
      // This is the hot path — zero parsing, zero copying, just fan-out.
      const sockets = this.ctx.getWebSockets();
      for (const peer of sockets) {
        if (peer !== ws) {
          this.safeSend(peer, message);
        }
      }

      // Store-and-forward append — ONLY while a catch-up reconnect is plausible
      // (this.bufferUntilMs, opened on peer disconnect / FCM wake). In the
      // steady state (everyone live, nobody dropping) catch-up is never
      // requested, so we skip the per-frame Uint8Array copy + push + trim
      // entirely — that's ~800 copies/sec saved in a full 16-peer room.
      //
      // Hot-path cost when active: one Uint8Array copy + array push, plus an
      // occasional O(1) front-shift when over cap. NO storage write, NO await.
      // We copy because `bytes` may alias a transient runtime buffer reused
      // after this turn; the copy is also exactly what gets re-emitted later.
      //
      // Control frames (PTT_START/STOP/WAKE/etc.) are tiny and harmless to keep
      // — replaying them is a no-op for receivers — so we buffer every binary
      // frame uniformly rather than branch on opcode in the hot path.
      if (Date.now() <= this.bufferUntilMs) {
        const framed = new Uint8Array(bytes.length);
        framed.set(bytes);
        // `from` lets replay skip a peer's own frames. The relay still never
        // parses audio; this is the sender's socket identity, not content.
        const from = (sessRefresh && (sessRefresh.peer || sessRefresh.id)) || "";
        this.audioBuffer.push({ ts: Date.now(), frame: framed, from });
        this.audioBufferBytes += framed.length;
        // O(1) trim: shift the oldest until both caps are satisfied. `shift()`
        // on a JS array is amortized cheap and we only ever drop a handful per
        // append at steady state (one in, one out once the window is full).
        while (
          this.audioBuffer.length > BUFFER_MAX_FRAMES ||
          this.audioBufferBytes > BUFFER_MAX_BYTES
        ) {
          const evicted = this.audioBuffer.shift();
          if (!evicted) break;
          this.audioBufferBytes -= evicted.frame.length;
        }
      } else if (this.audioBuffer.length > 0) {
        // Window lapsed and no one is around to catch up — release the retained
        // frames so a quiet room doesn't hold ~2 MB until hibernation.
        this.audioBuffer.length = 0;
        this.audioBufferBytes = 0;
      }

      // FCM wake-push fan-out for offline peers. Only fires for OP_WAKE (0x17)
      // or OP_PTT_START_V2 (0x15) — i.e. moments where a sender is actively
      // trying to engage. Runs via waitUntil so it never blocks audio fan-out.
      //
      // Strict TLV-shape check: encrypted audio frames have a 12-byte random
      // nonce as their first bytes, so ~1/128 of them have a first byte of
      // 0x15 or 0x17 and would spuriously trigger FCM fan-out without this
      // guard. Real OP_WAKE has payload length 16 (TLV header at bytes 1..2
      // == 0x10 0x00 LE) and total length 19; real OP_PTT_START_V2 has
      // payload length 12 (0x0C 0x00 LE) and total length 15. Both fit
      // within ~32 bytes — well clear of typical audio frame sizes.
      if (looksLikeTrigger(bytes)) {
        if (looksLikeEmergency(bytes)) {
          this.emergencyWakeUntilMs = Date.now() + EMERGENCY_WAKE_WINDOW_MS;
          this.lastTrafficMs = Date.now();
        }
        this.ctx.waitUntil(this.firePushesForOfflinePeers(sockets));
      }
      return;
    }

    // Text control message
    try {
      const parsed = JSON.parse(message);
      if (parsed.type === "ping") {
        // Text ping must refresh liveness too — otherwise a client that only
        // emits JSON keepalives (or OkHttp protocol pings that never reach
        // this handler) still gets reaped at HEARTBEAT_STALE_MS.
        const sess = this.sessions.get(ws);
        if (sess) {
          sess.lastSeenMs = Date.now();
          try { ws.serializeAttachment(sess); } catch { /* ignore */ }
        }
        try {
          ws.send(JSON.stringify({ type: "pong", ts: Date.now() }));
        } catch { /* peer gone */ }
      } else if (parsed.type === "reauth") {
        await this.handleReauth(ws, parsed.token);
      } else if (PRIVILEGED_TEXT_CONTROLS.has(parsed.type)) {
        const sess = this.sessions.get(ws);
        if (!sess || sess.authClass !== "terminal" || sess.tokenVersion < 2) {
          try {
            ws.send(JSON.stringify({
              type: "error",
              code: "privileged_auth_required",
            }));
          } catch { /* peer gone */ }
          return;
        }
        // Classification is wired, but no privileged operation is currently
        // implemented. Fail closed instead of treating an authenticated class
        // as authorization for behavior that has not been reviewed.
        try {
          ws.send(JSON.stringify({
            type: "error",
            code: "privileged_control_unsupported",
          }));
        } catch { /* peer gone */ }
      }
    } catch {
      // Ignore malformed JSON
    }
  }

  /**
   * In-band token refresh: {"type":"reauth","token":"<fresh /auth token>"}.
   * The token must verify for this room under an active key and keep the
   * socket's identity (same version, auth class and, for v2, peer). On success
   * the socket's expiry and key id move to the new token's.
   */
  async handleReauth(ws, token) {
    const sess = this.sessions.get(ws);
    const reply = (obj) => { try { ws.send(JSON.stringify(obj)); } catch { /* peer gone */ } };
    if (!sess || !this.roomId || typeof token !== "string") {
      reply({ type: "error", code: "reauth_failed" });
      return;
    }
    const secrets = secretsFor(this.env || {});
    const identity = await verifyCapabilityIdentity(token, this.roomId, secrets);
    const sameIdentity = !identity.error &&
      identity.authClass === sess.authClass &&
      identity.version === sess.tokenVersion &&
      (identity.version !== 2 || identity.peer === sess.peer);
    if (!sameIdentity) {
      reply({ type: "error", code: "reauth_failed" });
      return;
    }
    sess.tokenExpSec = identity.expSec;
    sess.keyId = await keyIdFor(secrets[identity.keyIndex]);
    sess.lastSeenMs = Date.now();
    try { ws.serializeAttachment(sess); } catch { /* socket gone */ }
    reply({ type: "reauth_ok", expires_at: identity.expSec });
  }

  /** Ids of the currently active signing keys; recomputed when they change. */
  async activeKeyIds() {
    const secrets = secretsFor(this.env || {});
    const sig = secrets.join("\n");
    if (!this.keyIdCache || this.keyIdCache.sig !== sig) {
      const ids = new Set(await Promise.all(secrets.map((k) => keyIdFor(k))));
      this.keyIdCache = { sig, ids };
    }
    return this.keyIdCache.ids;
  }

  /**
   * Fan-out send with soft backpressure. One failed send no longer kills the
   * peer mid-utterance; we only force-close after SEND_FAIL_CLOSE_THRESHOLD
   * consecutive failures.
   */
  safeSend(peer, message) {
    try {
      peer.send(message);
      this.sendFailCounts.delete(peer);
      return true;
    } catch {
      const fails = (this.sendFailCounts.get(peer) || 0) + 1;
      this.sendFailCounts.set(peer, fails);
      this.droppedFanout++;
      if (fails >= SEND_FAIL_CLOSE_THRESHOLD) {
        this.markClosing(peer);
        try { peer.close(1011, "Send failed"); } catch { /* already closed */ }
        this.sessions.delete(peer);
        this.sendFailCounts.delete(peer);
      }
      return false;
    }
  }

  /**
   * Alarm-based sweeper: runs every SWEEP_INTERVAL_MS.
   * Checks for stale peers (no heartbeat in HEARTBEAT_STALE_MS) and pushes
   * PARTNER_OFFLINE TLV frames to remaining peers before closing the stale socket.
   */
  async alarm() {
    const now = Date.now();
    let liveCount = 0;
    // Authorization lapses are not enforced while the room has a live
    // emergency: a forced reconnect must never cut into distress traffic.
    const emergencyLive = now <= (this.emergencyWakeUntilMs || 0);
    const roomQuiet = now - (this.lastTrafficMs || 0) >= AUTH_CLOSE_QUIET_MS;
    let keyIds = emergencyLive || !roomQuiet ? null : await this.activeKeyIds();
    // Frames can arrive while the key ids are hashed: re-check before closing.
    if (keyIds && (Date.now() - (this.lastTrafficMs || 0) < AUTH_CLOSE_QUIET_MS ||
        Date.now() <= (this.emergencyWakeUntilMs || 0))) {
      keyIds = null;
    }
    let authClosesLeft = MAX_AUTH_CLOSES_PER_SWEEP;
    const nowSec = Math.floor(now / 1000);

    for (const ws of this.ctx.getWebSockets()) {
      if (!this.sessions.has(ws)) {
        const att = ws.deserializeAttachment();
        if (att) this.sessions.set(ws, att);
      }
      const session = this.sessions.get(ws);
      // A socket we already closed can linger in getWebSockets() for a while;
      // re-hydrating its attachment made every sweep announce it again.
      if (session && session.offlineNotified) {
        this.sessions.delete(ws);
        continue;
      }
      if (session && session.lastSeenMs && now - session.lastSeenMs > HEARTBEAT_STALE_MS) {
        // A stale peer is being dropped — it may reconnect with ?catchup.
        this.bufferUntilMs = now + BUFFER_TTL_MS;
        this.announcePartnerOffline(ws, session);
        try { ws.serializeAttachment({ ...session, offlineNotified: true }); } catch {}
        try { ws.close(1001, "Heartbeat stale"); } catch {}
        this.sessions.delete(ws);
      } else if (keyIds && authClosesLeft > 0 && authLapse(session, nowSec, keyIds)) {
        authClosesLeft--;
        // Same close path as a stale socket: peers are told it left, and the
        // client reconnects with a freshly fetched token.
        this.bufferUntilMs = now + BUFFER_TTL_MS;
        this.announcePartnerOffline(ws, session);
        try { ws.serializeAttachment({ ...session, offlineNotified: true }); } catch {}
        try { ws.close(REAUTH_CLOSE_CODE, authLapse(session, nowSec, keyIds)); } catch {}
        this.sessions.delete(ws);
      } else {
        liveCount++;
      }
    }
    // Re-arm based on the AUTHORITATIVE post-loop count. The `liveCount`
    // variable counted sockets seen non-stale during the iteration, but
    // sockets we just `.close()`d may still appear in `getWebSockets()`
    // in the same tick — leading to a leaked alarm in an empty room.
    // Re-query at the end to get the true count after closures settle.
    const remainingSockets = this.ctx.getWebSockets().length;
    if (remainingSockets > 0) {
      await this.ctx.storage.setAlarm(Date.now() + SWEEP_INTERVAL_MS);
      this.alarmArmed = true;
    } else {
      // Room is empty — alarm has already fired (we're inside it) and
      // we're not re-arming, so the flag is now correct.
      this.alarmArmed = false;
    }
  }

  /**
   * Called when a WebSocket connection closes.
   */
  async webSocketClose(ws, code, reason, wasClean) {
    const session = this.sessions.get(ws) || ws.deserializeAttachment() || {};
    this.sessions.delete(ws);
    // Answer the client's Close frame. On this worker's compatibility date the
    // runtime does not do it for us (that came with web_socket_auto_reply_to_close,
    // 2026-04-07). Without the reply the handshake never completes: the client
    // waits out its close timeout and reports 1006, and the half-closed socket
    // stays in getWebSockets(), where it still counts against
    // MAX_PEERS_PER_ROOM and is still handed every frame of the room.
    try { ws.close(replyCloseCode(code), "closing"); } catch { /* already closed */ }

    // A peer just dropped — it may reconnect with ?catchup. Open a buffering
    // window so the store-and-forward ring actually retains what it missed.
    this.bufferUntilMs = Date.now() + BUFFER_TTL_MS;

    // The sweeper already announced (and closed) this socket.
    if (session.offlineNotified) return;
    this.announcePartnerOffline(ws, session);
  }

  /**
   * Push binary PARTNER_OFFLINE TLV to the remaining peers, keyed on the
   * STABLE per-install peer id (not session.id, the per-connection UUID the
   * other side never learned). Skips the leaving socket and any newer socket
   * of the same peer, which would otherwise be told it went offline itself.
   */
  announcePartnerOffline(ws, session) {
    const offlineId = session.peer || session.id || "unknown";
    const frame = buildPartnerOfflineFrame(offlineId);
    for (const peer of this.ctx.getWebSockets()) {
      if (peer === ws) continue;
      const other = this.sessions.get(peer) || peer.deserializeAttachment() || {};
      if (other.offlineNotified) continue;
      if (session.peer && other.peer === session.peer) continue;
      this.safeSend(peer, frame);
    }
  }

  /**
   * Called when a WebSocket encounters an error.
   */
  async webSocketError(ws, error) {
    const session = this.sessions.get(ws) || {};
    console.error(`WebSocket error for ${session.id || "unknown"}: ${error}`);
    this.markClosing(ws);
    this.sessions.delete(ws);
    try { ws.close(1011, "Error"); } catch { /* ignore */ }
  }

  /**
   * Flag a socket this object is closing, so the wake-push path stops
   * treating its peer as attached while the close handshake is pending.
   */
  markClosing(ws) {
    try {
      const att = this.sessions.get(ws) || ws.deserializeAttachment();
      if (att) ws.serializeAttachment({ ...att, closing: true });
    } catch { /* socket already gone */ }
  }

  /**
   * Fire wake pushes (FCM or APNs by presence.platform) to peers registered
   * for /presence that are NOT currently attached as a WebSocket. Triggered
   * from the binary fan-out path on OP_WAKE or OP_PTT_START_V2 frames.
   * Per-peer 10s cooldown.
   *
   * Best-effort: runs inside waitUntil(), so failures are logged but never
   * stall audio delivery to peers that ARE connected.
   */
  async firePushesForOfflinePeers(activeSockets) {
    if (!this.env || !this.env.SHARES) return;
    if (!this.roomId) return;
    if (!anyWakeTransportConfigured(this.env)) return; // neither FCM nor APNs ready

    // Per-room budget: cap total pushes this room can emit per window, on top of
    // the per-peer cooldown. Stops a peer cycling triggers across many offline
    // peers from turning the relay into an FCM/APNs/KV pump.
    const winNow = Date.now();
    if (winNow - this.fcmRoomWindowStartMs > FCM_ROOM_PUSH_WINDOW_MS) {
      this.fcmRoomWindowStartMs = winNow;
      this.fcmRoomPushCount = 0;
    }
    // An active emergency is never silenced by the room budget (D3); the
    // per-peer cooldown still bounds pushes to one per peer per 10 s.
    const emergency = winNow <= (this.emergencyWakeUntilMs || 0);
    if (!emergency && this.fcmRoomPushCount >= FCM_ROOM_PUSH_BUDGET) return; // budget exhausted this window

    // Build the set of currently-attached peerIds.
    // A socket we closed can linger in getWebSockets() until the peer
    // completes the close handshake, which a dead phone never does. Counting
    // it as attached suppressed the wake push for exactly the peer that
    // needed one.
    const attached = attachedPeers(
      activeSockets.map((ws) => ({
        session: this.sessions.get(ws) || ws.deserializeAttachment() || null,
        readyState: ws.readyState,
      })),
      Date.now(),
    );

    // Get the room's presence list (cached briefly to keep KV traffic sane
    // when bursts of wake / PTT_START frames arrive close together).
    // Version stamp lets the /presence DELETE handler invalidate this cache
    // without an inter-DO RPC — we just compare.
    const now = Date.now();
    let liveVersion = null;
    try { liveVersion = await getPresenceVersion(this.env, this.roomId); }
    catch { /* fall through; treat as same-version */ }
    const cacheStale = !this.presenceCache ||
      (now - this.presenceCache.fetchedMs) > PRESENCE_CACHE_TTL_MS ||
      (liveVersion !== null && this.presenceCache.version !== liveVersion);
    if (cacheStale) {
      try {
        const list = await listPresence(this.env, this.roomId);
        this.presenceCache = { list, fetchedMs: now, version: liveVersion };
      } catch (e) {
        console.error("presence list failed:", e.message);
        return;
      }
    }

    for (const row of this.presenceCache.list) {
      const { peer, token, platform } = row;
      if (attached.has(peer)) continue; // peer is online — no push needed
      if (!emergency && this.fcmRoomPushCount >= FCM_ROOM_PUSH_BUDGET) break; // room budget hit
      const lastMs = this.lastFcmPushMs.get(peer) || 0;
      if (now - lastMs < FCM_PUSH_COOLDOWN_MS) continue; // cooled down
      this.lastFcmPushMs.set(peer, now);
      this.fcmRoomPushCount++;
      // We're waking an offline peer — it will reconnect (likely with ?catchup),
      // so open the store-and-forward buffering window to retain the utterance.
      this.bufferUntilMs = now + BUFFER_TTL_MS;

      try {
        const r = await routeWakePush(this.env, { token, platform }, this.roomId, { emergency });
        if (!r.ok && r.stale) {
          // Provider said the token is dead; drop the presence row so we don't
          // keep trying. The app re-registers on next launch / token refresh.
          await dropPresence(this.env, this.roomId, peer);
          // Also drop from cache so this iteration doesn't try again.
          this.presenceCache.list = this.presenceCache.list.filter((p) => p.peer !== peer);
          console.warn(`wake token stale (${platform || "fcm"}), dropped presence: room=${logId(this.roomId)} peer=${logId(peer)}`);
        } else if (!r.ok) {
          console.warn(`wake push failed (${platform || "fcm"}) status=${r.status} room=${logId(this.roomId)} peer=${logId(peer)}: ${r.error}`);
        }
      } catch (e) {
        console.error(`wake push exception room=${logId(this.roomId)} peer=${logId(peer)}: ${e.message}`);
      }
    }
  }

  /**
   * Replay buffered audio frames newer than `cutoff` (epoch ms) to a single
   * just-connected socket, wrapped as OP_REPLAY_FRAME (0x19). Frames are sent
   * in arrival order. Runs inside waitUntil() so it never blocks the WS
   * handshake; best-effort, so a closed socket mid-replay just stops.
   *
   * We snapshot the matching frames up front so concurrent appends to
   * `this.audioBuffer` (the live hot path keeps running) can't shift indices
   * out from under us. peer_id is emitted empty — see buildReplayFrame.
   */
  async replayBufferedAudio(ws, cutoff, clientId, requesterPeer = "") {
    // selectReplayFrames clamps to the TTL even if `since` reaches further
    // back, and drops the requester's own audio and all control frames.
    const pending = selectReplayFrames(this.audioBuffer, cutoff, Date.now(), requesterPeer)
      .map((entry) => entry.frame);
    if (pending.length === 0) return;

    // Pace the replay. Released clients queue 64 inbound packets, drop any
    // that wait more than 1.2 s, and drain at well under 200 frames/s, so a
    // window sent as one burst lost most of a missed call on arrival. At
    // 100 frames/s (5x real time) the receiver keeps up: a 6 s call takes
    // about 1.2 s to replay and a full 30 s window about 6 s.
    let sent = 0;
    for (const frame of pending) {
      try {
        ws.send(buildReplayFrame(frame, ""));
      } catch {
        // Socket closed/failed mid-replay — stop; nothing else to do.
        return;
      }
      sent++;
      if (sent % REPLAY_CHUNK === 0 && sent < pending.length) {
        await new Promise((resolve) => setTimeout(resolve, REPLAY_CHUNK_GAP_MS));
      }
    }
  }

  /**
   * Broadcast a message to all peers except the sender.
   */
  broadcast(sender, message) {
    const sockets = this.ctx.getWebSockets();
    for (const peer of sockets) {
      if (peer !== sender) {
        this.safeSend(peer, message);
      }
    }
  }
}
