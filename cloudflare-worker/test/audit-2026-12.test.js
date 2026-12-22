// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// Regression tests for the 2026-12 relay sweep (RELAY-009/010/019/021/022/023/026/027).
import { describe, it, expect, vi } from "vitest";
import worker, { healthResponse } from "../src/ptt-relay-worker.js";
import { handlePresenceRoute, listPresence, MAX_PRESENCE_PER_ROOM, presenceKey } from "../src/presence.js";
import {
  PttRoom, authLapse, textByteLength, TOKEN_OVERRUN_SEC, REAUTH_CLOSE_CODE, AUTH_CLOSE_QUIET_MS, isLivenessFrame, MAX_AUTH_CLOSES_PER_SWEEP,
} from "../src/ptt-relay.js";
import { hmacSha256Hex, keyIdFor } from "../src/relay-auth.js";
import { handleViewerRoute } from "../src/viewer.js";

const SECRET = "test-secret-0123456789abcdef";

function kv() {
  const m = new Map();
  return {
    m,
    async get(k) { return m.has(k) ? m.get(k).value : null; },
    async getWithMetadata(k) {
      const e = m.get(k);
      return e ? { value: e.value, metadata: e.metadata ?? null } : { value: null, metadata: null };
    },
    async put(k, value, opts = {}) { m.set(k, { value, metadata: opts.metadata }); },
    async delete(k) { m.delete(k); },
    async list({ prefix }) {
      const keys = [...m.keys()].filter((k) => k.startsWith(prefix)).sort()
        .map((name) => ({ name, metadata: m.get(name).metadata }));
      return { keys, list_complete: true };
    },
  };
}

async function legacyToken(room, secret = SECRET) {
  const exp = Math.floor(Date.now() / 1000) + 300;
  return `${exp}.${await hmacSha256Hex(`${room}.${exp}`, secret)}`;
}

async function presence(env, method, room, peer, token = "tok-" + peer) {
  const req = new Request("https://relay.test/presence", {
    method,
    headers: { Authorization: `Bearer ${await legacyToken(room)}`, "Content-Type": "application/json" },
    body: JSON.stringify({ room, peer, token }),
  });
  return handlePresenceRoute(req, env, new URL(req.url));
}

describe("RELAY-009 presence keys cannot collide across rooms", () => {
  it("a room never lists or deletes another room's rows when ids contain ':'", async () => {
    const env = { AUTH_SECRET: SECRET, SHARES: kv() };
    const R = "roomAAAA";
    expect((await presence(env, "POST", "roomAAAA:x", "p")).status).toBe(200);
    expect((await presence(env, "POST", R, "q")).status).toBe(200);

    expect((await listPresence(env, R)).map((r) => r.peer)).toEqual(["q"]);
    expect((await listPresence(env, "roomAAAA:x")).map((r) => r.peer)).toEqual(["p"]);

    // R's member tries to delete peer "x:p" in R: must not touch room R:x.
    await presence(env, "DELETE", R, "x:p");
    expect((await listPresence(env, "roomAAAA:x")).map((r) => r.peer)).toEqual(["p"]);
  });

  it("legacy rows stay readable only for the room their metadata proves", async () => {
    const env = { AUTH_SECRET: SECRET, SHARES: kv() };
    // Old layout: presence:<room>:<peer>. This row belongs to room "roomAAAA:x".
    await env.SHARES.put("presence:roomAAAA:x:p", "old", { metadata: { peer: "p", token: "old" } });
    await env.SHARES.put("presence:roomAAAA:solo", "x", { metadata: { peer: "solo", token: "x" } });
    await env.SHARES.put("presence:roomAAAA:nometa", "y");
    expect((await listPresence(env, "roomAAAA:x")).map((r) => r.peer)).toEqual(["p"]);
    expect((await listPresence(env, "roomAAAA")).map((r) => r.peer)).toEqual(["solo"]);

    // Re-registering migrates the row to the new layout and removes the old one.
    await presence(env, "POST", "roomAAAA:x", "p", "new");
    expect(env.SHARES.m.has("presence:roomAAAA:x:p")).toBe(false);
    expect(env.SHARES.m.has(presenceKey("roomAAAA:x", "p"))).toBe(true);
    expect(await listPresence(env, "roomAAAA:x")).toEqual([{ peer: "p", token: "new", platform: "fcm" }]);
  });
});

describe("RELAY-010 presence rows per room are capped", () => {
  it("evicts the least recently registered row beyond the cap", async () => {
    const env = { AUTH_SECRET: SECRET, SHARES: kv() };
    const now = vi.spyOn(Date, "now");
    let t = 1_800_000_000_000;
    now.mockImplementation(() => t);
    try {
      for (let i = 0; i <= MAX_PRESENCE_PER_ROOM; i++) {
        t += 1000;
        expect((await presence(env, "POST", "roomBBBB", `peer${i}`)).status).toBe(200);
      }
      const peers = (await listPresence(env, "roomBBBB")).map((r) => r.peer);
      expect(peers.length).toBe(MAX_PRESENCE_PER_ROOM);
      expect(peers).not.toContain("peer0");
      expect(peers[0]).toBe(`peer${MAX_PRESENCE_PER_ROOM}`);
      // Re-registering an existing peer evicts nobody.
      t += 1000;
      await presence(env, "POST", "roomBBBB", "peer1");
      expect((await listPresence(env, "roomBBBB")).length).toBe(MAX_PRESENCE_PER_ROOM);
    } finally {
      now.mockRestore();
    }
  });
});

describe("RELAY-019 viewer copy does not promise single use", () => {
  it("never calls the invite one-time", async () => {
    const res = handleViewerRoute(new Request("https://relay.test/v/abcdefghijklmnopqrstuv"),
      new URL("https://relay.test/v/abcdefghijklmnopqrstuv"));
    const html = await res.text();
    expect(html).not.toMatch(/one-time/i);
    expect(html).not.toContain("already used");
  });
});

describe("RELAY-021 preflight reaches the route handlers", () => {
  it("/presence and /share preflights allow Authorization and DELETE", async () => {
    const env = { SHARES: kv() };
    for (const path of ["/presence", "/share", "/share/abcdefghijklmnop"]) {
      const res = await worker.fetch(new Request(`https://relay.test${path}`, { method: "OPTIONS" }), env);
      expect(res.headers.get("Access-Control-Allow-Headers")).toContain("Authorization");
      expect(res.headers.get("Access-Control-Allow-Methods")).toContain("DELETE");
    }
    const other = await worker.fetch(new Request("https://relay.test/health", { method: "OPTIONS" }), env);
    expect(other.status).toBe(200);
    expect(other.headers.get("Access-Control-Allow-Headers")).toBe("Content-Type");
  });
});

describe("RELAY-022 health reveals no configuration names", () => {
  const full = { AUTH_SECRET: "s", PTT_RELAY: {}, SHARES: {} };
  it("is ok without the optional license database", async () => {
    const res = healthResponse(full);
    expect(res.status).toBe(200);
    expect((await res.json()).status).toBe("ok");
  });
  it("reports degraded without naming what is missing", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const noAuth = healthResponse({ ...full, AUTH_SECRET: undefined });
      expect(noAuth.status).toBe(503);
      const body = await noAuth.text();
      expect(JSON.parse(body)).toEqual({ service: "sassytalk-relay", status: "degraded" });
      expect(body).not.toContain("AUTH_SECRET");
      const noKv = healthResponse({ ...full, SHARES: undefined });
      expect(noKv.status).toBe(200);
      expect(await noKv.text()).not.toContain("SHARES");
    } finally {
      warn.mockRestore();
    }
  });
});

function sock(att) {
  return {
    att, sent: [], closeCode: null, closeReason: null, readyState: 1,
    deserializeAttachment() { return this.att; },
    serializeAttachment(a) { this.att = a; },
    close(code, reason) { this.closeCode = code; this.closeReason = reason; },
    send(f) { this.sent.push(f); },
  };
}
function room(sockets, env = {}) {
  const r = Object.create(PttRoom.prototype);
  r.env = env;
  r.roomId = "roomCCCC";
  r.sessions = new Map();
  r.sendFailCounts = new Map();
  r.bufferUntilMs = 0;
  r.audioBuffer = [];
  r.audioBufferBytes = 0;
  r.droppedRateLimited = 0;
  r.firePushesForOfflinePeers = async () => {};
  r.ctx = {
    getWebSockets: () => sockets,
    storage: { setAlarm: async () => {} },
    waitUntil: () => {},
  };
  return r;
}

describe("RELAY-023 socket authorization lapses", () => {
  it("authLapse: expiry plus overrun, rotated key, and legacy sockets", () => {
    const now = 2_000_000_000;
    const ids = new Set(["k1"]);
    expect(authLapse({ tokenExpSec: now - TOKEN_OVERRUN_SEC + 5, keyId: "k1" }, now, ids)).toBeNull();
    expect(authLapse({ tokenExpSec: now - TOKEN_OVERRUN_SEC - 5, keyId: "k1" }, now, ids)).toBe("Token expired");
    expect(authLapse({ tokenExpSec: now, keyId: "old" }, now, ids)).toBe("Key rotated");
    expect(authLapse({}, now, ids)).toBeNull(); // admitted before tracking
    expect(authLapse({ tokenExpSec: now, keyId: "old" }, now, new Set())).toBeNull(); // misconfig
  });

  it("the sweeper closes a rotated-out socket with a reconnect code, but not during an emergency", async () => {
    const env = { AUTH_SECRET: SECRET };
    const fresh = sock({ peer: "a", lastSeenMs: Date.now(), tokenExpSec: Math.floor(Date.now() / 1000) + 300, keyId: await keyIdFor(SECRET) });
    const stale = sock({ peer: "b", lastSeenMs: Date.now(), tokenExpSec: Math.floor(Date.now() / 1000) + 300, keyId: await keyIdFor("retired") });
    const r = room([fresh, stale], env);

    r.emergencyWakeUntilMs = Date.now() + 60_000;
    await r.alarm();
    expect(stale.closeCode).toBeNull();

    r.emergencyWakeUntilMs = 0;
    await r.alarm();
    expect(stale.closeCode).toBe(REAUTH_CLOSE_CODE);
    expect(stale.closeCode).toBe(1001);
    expect(fresh.closeCode).toBeNull();
    expect(fresh.sent.length).toBe(1); // PARTNER_OFFLINE for b
  });

  it("a lapse close waits for a quiet room and is spread over sweeps", async () => {
    const env = { AUTH_SECRET: SECRET };
    const retired = await keyIdFor("retired");
    const exp = Math.floor(Date.now() / 1000) + 300;
    const socks = [0, 1, 2].map((i) => sock({ peer: `p${i}`, lastSeenMs: Date.now(), tokenExpSec: exp, keyId: retired }));
    const r = room(socks, env);

    r.lastTrafficMs = Date.now() - 1_000; // someone is mid-transmission
    await r.alarm();
    expect(socks.every((s) => s.closeCode === null)).toBe(true);

    r.lastTrafficMs = Date.now() - AUTH_CLOSE_QUIET_MS;
    await r.alarm();
    expect(socks.filter((s) => s.closeCode === REAUTH_CLOSE_CODE).length).toBe(MAX_AUTH_CLOSES_PER_SWEEP);
  });

  it("isLivenessFrame: bare and enveloped heartbeats/acks only", () => {
    const env = (hint) => { const b = new Uint8Array(100); b[0] = 0x18; b[1] = 97; b[3] = 1; b[4] = hint; return b; };
    expect(isLivenessFrame(env(0x10))).toBe(true);
    expect(isLivenessFrame(env(0x12))).toBe(true);
    expect(isLivenessFrame(env(0x16))).toBe(false);
    expect(isLivenessFrame(env(0x1a))).toBe(false);
    const bare = new Uint8Array(30); bare[0] = 0x10; bare[1] = 27;
    expect(isLivenessFrame(bare)).toBe(true);
    expect(isLivenessFrame(new Uint8Array(500))).toBe(false);
  });

  it("heartbeats and small control frames do not keep the room busy", async () => {
    const ws = sock({ peer: "a", lastSeenMs: Date.now() });
    const r = room([ws], { AUTH_SECRET: SECRET });
    r.sessions.set(ws, ws.att);
    r.lastTrafficMs = 0;
    try { await r.webSocketMessage(ws, new Uint8Array(8).buffer); } catch { /* fan-out not modelled */ }
    expect(r.lastTrafficMs).toBe(0);
    // A heartbeat inside the authenticated envelope (~108 B) stays quiet.
    const env = new Uint8Array(108);
    env[0] = 0x18; env[1] = 105; env[2] = 0; env[3] = 1; env[4] = 0x10;
    try { await r.webSocketMessage(ws, env.buffer); } catch { /* fan-out not modelled */ }
    expect(r.lastTrafficMs).toBe(0);
    // A sealed PTT stop or a voice frame marks the room busy.
    env[4] = 0x16;
    try { await r.webSocketMessage(ws, env.buffer); } catch { /* fan-out not modelled */ }
    expect(r.lastTrafficMs).toBeGreaterThan(0);
    r.lastTrafficMs = 0;
    try { await r.webSocketMessage(ws, new Uint8Array(200).buffer); } catch { /* fan-out not modelled */ }
    expect(r.lastTrafficMs).toBeGreaterThan(0);
  });

  it("in-band reauth extends the socket; a token for another room is refused", async () => {
    const env = { AUTH_SECRET: SECRET };
    const ws = sock({ peer: "a", authClass: "legacy", tokenVersion: 1, lastSeenMs: Date.now(), tokenExpSec: 1, keyId: "old" });
    const r = room([ws], env);
    r.sessions.set(ws, ws.att);

    await r.webSocketMessage(ws, JSON.stringify({ type: "reauth", token: await legacyToken("otherRoom1") }));
    expect(JSON.parse(ws.sent.at(-1))).toEqual({ type: "error", code: "reauth_failed" });
    expect(ws.att.tokenExpSec).toBe(1);

    await r.webSocketMessage(ws, JSON.stringify({ type: "reauth", token: await legacyToken("roomCCCC") }));
    const ok = JSON.parse(ws.sent.at(-1));
    expect(ok.type).toBe("reauth_ok");
    expect(ws.att.tokenExpSec).toBe(ok.expires_at);
    expect(ws.att.keyId).toBe(await keyIdFor(SECRET));
  });

  it("the worker forwards token expiry and key id to the room", async () => {
    let forwarded;
    const env = {
      AUTH_SECRET: SECRET,
      PTT_RELAY: { idFromName: () => "id", get: () => ({ fetch: async (req) => { forwarded = req; return new Response("ok"); } }) },
    };
    const token = await legacyToken("roomDDDD");
    await worker.fetch(new Request(`https://relay.test/ws?room=roomDDDD&token=${token}`, { headers: { Upgrade: "websocket" } }), env);
    expect(forwarded.headers.get("X-Sassy-Token-Exp")).toBe(token.split(".")[0]);
    expect(forwarded.headers.get("X-Sassy-Key-Id")).toBe(await keyIdFor(SECRET));
  });
});

describe("RELAY-026 text frame size is measured in UTF-8 bytes", () => {
  it("counts multi-byte characters", () => {
    expect(textByteLength("abc")).toBe(3);
    expect(textByteLength("\u20ac".repeat(30_000))).toBe(90_000);
  });
  it("closes a text frame over the cap in bytes even when under it in UTF-16 units", async () => {
    const ws = sock({ peer: "a", lastSeenMs: Date.now() });
    const r = room([ws]);
    await r.webSocketMessage(ws, "\u20ac".repeat(30_000)); // 30k units, 90 KB
    expect(ws.closeCode).toBe(1009);
  });
});

describe("RELAY-027 rate-limited senders", () => {
  const ctl = () => new Uint8Array([0x16, 12, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]).buffer; // PTT_STOP_V2
  const audio = () => new Uint8Array(80).fill(7).buffer;
  const emptyBucket = () => ({
    peer: "a", lastSeenMs: Date.now() - 7_000, rateTokens: 0,
    rateRefillMs: Date.now(), windowStartMs: Date.now(), msgCount: 0,
  });

  it("forwards a small control frame, refreshes liveness and notifies the sender on drop", async () => {
    const sender = sock(emptyBucket());
    const other = sock({ peer: "b", lastSeenMs: Date.now() });
    const r = room([sender, other]);
    r.sessions.set(sender, sender.att);

    await r.webSocketMessage(sender, audio());
    expect(other.sent.length).toBe(0);
    expect(Date.now() - sender.att.lastSeenMs).toBeLessThan(1000);
    expect(sender.sent.map((m) => JSON.parse(m))).toEqual([{ type: "rate_limited" }]);

    await r.webSocketMessage(sender, audio()); // notice is throttled
    expect(sender.sent.length).toBe(1);

    await r.webSocketMessage(sender, ctl());
    expect(other.sent.length).toBe(1); // the release still reaches peers
  });

  it("bounds the control exemption per window", async () => {
    const sender = sock(emptyBucket());
    const other = sock({ peer: "b", lastSeenMs: Date.now() });
    const r = room([sender, other]);
    r.sessions.set(sender, sender.att);
    for (let i = 0; i < 25; i++) await r.webSocketMessage(sender, ctl());
    expect(other.sent.length).toBe(10);
  });
});
