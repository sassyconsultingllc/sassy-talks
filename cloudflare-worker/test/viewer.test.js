// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
import { describe, it, expect } from "vitest";
import { handleViewerRoute } from "../src/viewer.js";

// The landing page script is emitted from a JS template literal, so a source
// typo there (an unescaped backslash) only shows up as a SyntaxError in the
// browser. Parse and run what the Worker actually serves.
const ID = "vIfFSl-6I1qQ4_fNrQ13Kw";

async function landingScripts() {
  const url = new URL(`https://relay.sassyconsultingllc.com/v/${ID}`);
  const res = handleViewerRoute(new Request(url), url);
  expect(res.status).toBe(200);
  const html = await res.text();
  return [...html.matchAll(/<script[^>]*>([\s\S]*?)<\/script>/g)].map((m) => m[1]);
}

function fakeEl() {
  const attrs = {};
  return {
    style: {}, textContent: "", attrs, listeners: {},
    setAttribute(k, v) { attrs[k] = v; },
    getAttribute(k) { return attrs[k]; },
    addEventListener(t, f) { this.listeners[t] = f; },
  };
}

describe("invite landing page", () => {
  it("serves inline scripts that parse", async () => {
    const scripts = await landingScripts();
    expect(scripts.length).toBeGreaterThan(0);
    for (const src of scripts) expect(() => new Function(src)).not.toThrow();
  });

  it("points Open at the sassy-talks:// link with the key fragment kept", async () => {
    const [main] = await landingScripts();
    const els = {};
    const document = {
      getElementById: (id) => (els[id] ??= fakeEl()),
      addEventListener() {},
      hidden: false,
    };
    const location = {
      href: `https://relay.sassyconsultingllc.com/v/${ID}#k3y_Value-1`,
      hash: "#k3y_Value-1",
    };
    const navigator = { userAgent: "Mozilla/5.0 (Linux; Android 15)", clipboard: {} };
    new Function("document", "location", "navigator", "window", main)(
      document, location, navigator, { location, navigator, addEventListener() {} },
    );
    expect(els.open.getAttribute("href")).toBe(`sassy-talks://v/${ID}#k3y_Value-1`);
  });
});
