// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
import { describe, it, expect, vi } from "vitest";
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

describe("invite landing page direct-to-room flow", () => {
  async function landingHtml() {
    const url = new URL(`https://relay.sassyconsultingllc.com/v/${ID}`);
    const res = handleViewerRoute(new Request(url), url);
    return { res, html: await res.text() };
  }

  function runPage({ userAgent, fetchImpl, hash = "#k3y_Value-1" }) {
    return landingScripts().then(([main]) => {
      const els = {};
      const document = {
        getElementById: (id) => (els[id] ??= fakeEl()),
        addEventListener() {},
        hidden: false,
      };
      const location = {
        href: `https://relay.sassyconsultingllc.com/v/${ID}${hash}`,
        hash,
      };
      const navigator = { userAgent };
      const window = { location, navigator, addEventListener() {} };
      if (fetchImpl) window.fetch = fetchImpl;
      new Function("document", "location", "navigator", "window", main)(
        document, location, navigator, window,
      );
      return { els, location };
    });
  }

  it("has no copy/paste step anywhere on the page", async () => {
    const { html } = await landingHtml();
    expect(html).not.toMatch(/copy invite|paste|enter code/i);
    expect(html).toContain("no code to enter");
  });

  it("auto-opens the app on Android without a second tap", async () => {
    const { location } = await runPage({
      userAgent: "Mozilla/5.0 (Linux; Android 15)",
    });
    expect(location.href).toBe(`sassy-talks://v/${ID}#k3y_Value-1`);
  });

  it("does not auto-open on desktop, Open still targets the room", async () => {
    const { els, location } = await runPage({
      userAgent: "Mozilla/5.0 (X11; Linux x86_64)",
    });
    expect(location.href).toContain("https://relay.sassyconsultingllc.com/v/");
    expect(els.open.getAttribute("href")).toBe(`sassy-talks://v/${ID}#k3y_Value-1`);
  });

  it("intent fallback carries the key and the Play fallback", async () => {
    vi.useFakeTimers();
    try {
      const { els, location } = await runPage({
        userAgent: "Mozilla/5.0 (Linux; Android 15)",
      });
      // Auto-open already fired the scheme; the intent attempt follows.
      vi.advanceTimersByTime(700);
      expect(location.href).toContain(`intent://v/${ID}#Intent;scheme=sassy-talks;`);
      expect(location.href).toContain("package=com.sassyconsulting.sassytalkie");
      expect(location.href).toContain("S.invite_key=k3y_Value-1");
      expect(location.href).toContain("S.browser_fallback_url=");
      expect(decodeURIComponent(location.href)).toContain("play.google.com");
      expect(els.open.getAttribute("href")).toBe(`sassy-talks://v/${ID}#k3y_Value-1`);
    } finally {
      vi.useRealTimers();
    }
  });

  it("expired invite shows a clear message and does not open the app", async () => {
    const fetchImpl = async () => ({ status: 404 });
    const { els, location } = await runPage({
      userAgent: "Mozilla/5.0 (Linux; Android 15)",
      fetchImpl,
    });
    // Let the HEAD promise settle.
    await Promise.resolve();
    await Promise.resolve();
    expect(els.warn.textContent).toContain("expired or was already used");
    expect(els.open.getAttribute("aria-disabled")).toBe("true");
    expect(location.href).toContain("https://relay.sassyconsultingllc.com/v/");
  });

  it("missing key fragment explains itself and disables Open", async () => {
    const { els, location } = await runPage({
      userAgent: "Mozilla/5.0 (Linux; Android 15)",
      hash: "",
    });
    expect(els.warn.textContent).toContain("incomplete");
    expect(els.open.getAttribute("aria-disabled")).toBe("true");
    expect(location.href).toContain("https://relay.sassyconsultingllc.com/v/");
  });

  it("invalid invite id gets a friendly 404, not a dead end", async () => {
    const url = new URL("https://relay.sassyconsultingllc.com/v/nope");
    const res = handleViewerRoute(new Request(url), url);
    expect(res.status).toBe(404);
    const html = await res.text();
    expect(html).toContain("isn't valid");
    expect(html).toContain("play.google.com");
    expect(html).not.toMatch(/paste|enter code/i);
  });
});
