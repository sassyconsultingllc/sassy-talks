// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
import { describe, it, expect } from "vitest";
import { handleShareRoute } from "../src/share.js";

// HEAD /share/<id> backs the invite page's expiry check. It must report
// existence without consuming a one-time (burn) invite.
const ID = "vIfFSl-6I1qQ4_fNrQ13Kw";

function envWith(blob) {
  const store = new Map();
  if (blob) store.set(`share:${ID}`, { value: blob, metadata: { burn: true } });
  return {
    store,
    SHARES: {
      async get(key) {
        return store.get(key)?.value ?? null;
      },
      async getWithMetadata(key) {
        const row = store.get(key);
        return row
          ? { value: row.value, metadata: row.metadata }
          : { value: null, metadata: null };
      },
      async delete(key) {
        store.delete(key);
      },
    },
  };
}

describe("HEAD /share/<id>", () => {
  it("200 for a live invite and does not burn it", async () => {
    const env = envWith(new Uint8Array([1, 2, 3]).buffer);
    const url = new URL(`https://relay.sassyconsultingllc.com/share/${ID}`);
    const res = await handleShareRoute(new Request(url, { method: "HEAD" }), env, url);
    expect(res.status).toBe(200);
    expect(env.store.has(`share:${ID}`)).toBe(true);
    // The real GET afterwards still works (and only then burns).
    const get = await handleShareRoute(new Request(url), env, url);
    expect(get.status).toBe(200);
    expect(env.store.has(`share:${ID}`)).toBe(false);
  });

  it("404 for an expired/used invite", async () => {
    const env = envWith(null);
    const url = new URL(`https://relay.sassyconsultingllc.com/share/${ID}`);
    const res = await handleShareRoute(new Request(url, { method: "HEAD" }), env, url);
    expect(res.status).toBe(404);
  });
});
