// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-5IUDZKREFOER
/**
 * viewer.js — Browser landing page for /v/<id> session-invite links.
 *
 * An invite URL looks like:
 *   https://relay.sassyconsultingllc.com/v/<id>#<base64url-key>
 *
 * On Android the app claims this path as a verified App Link (see
 * AndroidManifest pathPrefix "/v/"), so a tap opens SassyTalk directly and this
 * page is never seen. This route is the FALLBACK for everyone else: a recipient
 * without the app installed (iOS, desktop, or any browser, or an Android device
 * where link handling is disabled) would otherwise hit a bare 404. Instead the
 * page opens the app itself (Android auto-attempt: custom scheme, then a
 * package-targeted intent whose Play fallback covers "not installed"), checks
 * invite expiry with a non-burning HEAD /share/<id>, and otherwise offers
 * install links. There is no copy/paste step anywhere in this flow: after
 * installing, tapping the original invite link again lands in the room.
 *
 * Privacy invariant — this route NEVER touches the share blob:
 *   - The decryption key lives only in the URL #fragment, which browsers never
 *     transmit to the server. So the worker cannot see it, and the page resolves
 *     the full deep link entirely client-side from `location.hash`.
 *   - We do NOT fetch GET /share/<id> here and we do NOT burn a burn-after-read blob.
 *     This is a static chooser; the real fetch+decrypt only happens inside the
 *     app after it opens the link.
 *
 * Because the page is identical for every id (the id/key are read client-side),
 * a single static document is served for all of them and is freely cacheable.
 */

// Mirrors share.js ID_RE: base64url, 16–64 chars. An id that can't be a real
// share id gets a 404 so this route stays invisible to scanners.
const ID_RE = /^[A-Za-z0-9_-]{16,64}$/;

const APK_URL = "https://relay.sassyconsultingllc.com/dl/apk";
const PLAY_URL =
  "https://play.google.com/store/apps/details?id=com.sassyconsulting.sassytalkie";

/**
 * Handle GET /v/<id>. Returns a Response for the landing page, or null so the
 * caller falls through to its normal routing (other methods / non-/v/ paths).
 */
export function handleViewerRoute(request, url) {
  const path = url.pathname;
  if (!path.startsWith("/v/")) return null;
  if (request.method !== "GET" && request.method !== "HEAD") return null;

  const id = path.slice("/v/".length);
  if (!ID_RE.test(id)) {
    // A mangled invite is still a person holding a dead link: explain it and
    // give them the install path instead of a bare 404 dead end. Status stays
    // 404 so scanners/crawlers see no live resource here.
    return new Response(INVALID_HTML, {
      status: 404,
      headers: {
        "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store",
        "Content-Security-Policy":
          "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; " +
          "form-action 'none'; frame-ancestors 'none'",
        "X-Content-Type-Options": "nosniff",
        "X-Frame-Options": "DENY",
        "Referrer-Policy": "no-referrer",
      },
    });
  }

  return new Response(LANDING_HTML, {
    status: 200,
    headers: {
      "Content-Type": "text/html; charset=utf-8",
      // Static for every id — safe to cache. Short TTL so a copy/UX tweak rolls
      // out quickly.
      "Cache-Control": "public, max-age=300",
      // Lock the page down: the only network egress is the same-origin HEAD
      // expiry check (which carries the id, never the fragment key), so even a
      // hypothetical injection can't exfiltrate the key.
      "Content-Security-Policy":
        "default-src 'none'; " +
        "style-src 'unsafe-inline' https://fonts.googleapis.com; " +
        "font-src https://fonts.gstatic.com; " +
        "script-src 'unsafe-inline'; connect-src 'self'; " +
        "img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
      "X-Content-Type-Options": "nosniff",
      "X-Frame-Options": "DENY",
      // The fragment is never in a Referer header anyway, but belt-and-braces.
      "Referrer-Policy": "no-referrer",
    },
  });
}

// Single static document. All id/key handling is client-side (see the inline
// script); the server never embeds either. Styling tracks public/sassy-talk.html.
const LANDING_HTML = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>SassyTalk Invite</title>
<meta name="robots" content="noindex">
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap" rel="stylesheet">
<style>
  :root {
    --bg-primary: #0a0a0a;
    --bg-secondary: #111111;
    --text-primary: #ffffff;
    --text-secondary: #a0a0a0;
    --text-tertiary: #606060;
    --accent-primary: #06b6d4;
    --accent-green: #22c55e;
    --border-subtle: #222222;
    --border-medium: #333333;
    --gradient-brand: linear-gradient(90deg, #06b6d4, #22c55e);
  }
  * { margin: 0; padding: 0; box-sizing: border-box; }
  body {
    font-family: 'Inter', -apple-system, BlinkMacSystemFont, sans-serif;
    background: var(--bg-primary);
    color: var(--text-primary);
    line-height: 1.6;
    min-height: 100vh;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 1.5rem;
  }
  .card {
    width: 100%;
    max-width: 420px;
    background: var(--bg-secondary);
    border: 1px solid var(--border-subtle);
    border-radius: 20px;
    padding: 2rem 1.75rem;
    text-align: center;
  }
  .logo {
    display: inline-flex;
    align-items: center;
    gap: 0.6rem;
    font-weight: 700;
    font-size: 1.15rem;
    margin-bottom: 1.5rem;
  }
  .logo-icon {
    width: 36px; height: 36px;
    background: var(--gradient-brand);
    border-radius: 9px;
    display: flex; align-items: center; justify-content: center;
    font-size: 18px; color: #000;
  }
  h1 { font-size: 1.45rem; font-weight: 700; margin-bottom: 0.5rem; }
  .sub { color: var(--text-secondary); font-size: 0.95rem; margin-bottom: 1.75rem; }
  .btn {
    display: block;
    width: 100%;
    padding: 0.85rem 1rem;
    border-radius: 12px;
    font-size: 1rem;
    font-weight: 600;
    text-decoration: none;
    border: 1px solid transparent;
    margin-bottom: 0.75rem;
    transition: transform 0.06s ease, opacity 0.2s ease;
  }
  .btn:active { transform: scale(0.99); }
  .btn-primary { background: var(--gradient-brand); color: #000; }
  .btn-secondary {
    background: var(--bg-primary);
    color: var(--text-primary);
    border-color: var(--border-medium);
    cursor: pointer;
    font-family: inherit;
  }
  .btn[aria-disabled="true"] { opacity: 0.4; pointer-events: none; }
  .status {
    margin-top: 1rem;
    color: var(--text-secondary);
    font-size: 0.88rem;
    line-height: 1.45;
  }
  .install-note {
    margin-top: 0.75rem;
    color: var(--text-secondary);
    font-size: 0.85rem;
    line-height: 1.45;
  }
  .apk { display: inline-block; margin-top: 0.5rem; font-size: 0.85rem; color: var(--text-tertiary); }
  .apk a { color: var(--accent-primary); text-decoration: none; }
  .note {
    margin-top: 1.5rem;
    padding-top: 1.25rem;
    border-top: 1px solid var(--border-subtle);
    color: var(--text-tertiary);
    font-size: 0.78rem;
  }
  .warn {
    display: none;
    background: rgba(239, 68, 68, 0.12);
    border: 1px solid rgba(239, 68, 68, 0.35);
    color: #fca5a5;
    border-radius: 10px;
    padding: 0.7rem 0.85rem;
    font-size: 0.85rem;
    margin-bottom: 1.25rem;
  }
  .lock { color: var(--accent-green); }
</style>
</head>
<body>
  <main class="card">
    <div class="logo"><span class="logo-icon">📡</span><span>SassyTalk</span></div>

    <div id="warn" class="warn" role="alert"></div>

    <h1>You've been invited</h1>
    <p class="sub">Open this encrypted session invite in the SassyTalk app.</p>

    <a id="open" class="btn btn-primary" href="#">Open in SassyTalk</a>
    <a class="btn btn-secondary" href="${PLAY_URL}">Get SassyTalk for Android</a>
    <span class="apk">Sideloading? <a href="${APK_URL}">Download the APK</a></span>

    <p id="status" class="status" aria-live="polite"></p>
    <p class="install-note">
      New here? Install SassyTalk, then tap your invite link again — it opens
      straight into the room. There is no code to enter.
    </p>

    <p class="note">
      <span class="lock">🔒 End-to-end encrypted.</span>
      The decryption key lives only in this link's <code>#</code> fragment and is
      never sent to our servers — this page can't read your session.
    </p>
  </main>

  <script>
    // This script lives inside a JS template literal, where a backslash escape
    // such as \\/ is consumed before the browser sees it. Write slashes in
    // regexes as [/] so the emitted source parses (see viewer.test.js).
    (function () {
      // The full deep link (including the #key fragment) only exists in the
      // browser's address bar — reconstruct it client-side.
      var open = document.getElementById('open');
      var warn = document.getElementById('warn');
      var status = document.getElementById('status');
      var hash = location.hash || '';
      var hasKey = hash.length > 1; // more than a bare '#'
      var fullUrl = location.href;
      var isAndroid = /Android/i.test(navigator.userAgent || '');
      var stillHere = true;
      var inviteLive = true;

      document.addEventListener('visibilitychange', function () {
        if (document.hidden) stillHere = false;
      });

      function inviteId() {
        try {
          return new URL(fullUrl).pathname.replace(/^[/]v[/]/, '');
        } catch (e) {
          return '';
        }
      }

      function appLinkUrl() {
        // Scheme host is "v", so append only "/<id>" — strip the leading "/v"
        // or we'd emit the doubled "sassy-talks://v/v/<id>" the app rejects.
        // The #fragment (the AES key) MUST survive: the custom-scheme
        // intent-filter delivers the whole URL to MainActivity.
        return 'sassy-talks://v/' + inviteId() + hash;
      }

      function intentUrl() {
        // Package-targeted fallback with a Play Store browser fallback for
        // "app not installed". The intent grammar claims the #fragment, so
        // the key rides as the invite_key extra, which MainActivity
        // re-attaches. (The previous intent used the legacy sassytalk scheme
        // and dropped the key entirely, landing recipients on a manual-entry step.)
        return 'intent://v/' + inviteId() +
          '#Intent;scheme=sassy-talks;package=com.sassyconsulting.sassytalkie' +
          ';S.invite_key=' + encodeURIComponent(hash.slice(1)) +
          ';S.browser_fallback_url=' + encodeURIComponent('${PLAY_URL}') + ';end';
      }

      function setStatus(text) {
        if (status) status.textContent = text;
      }

      function showWarn(text) {
        inviteLive = false;
        warn.textContent = text;
        warn.style.display = 'block';
        open.setAttribute('aria-disabled', 'true');
        setStatus('Ask the sender for a new invite, then tap it to join the room.');
      }

      function attemptOpen() {
        if (!hasKey || !inviteLive) return;
        stillHere = true;
        setStatus('Opening SassyTalk…');
        // 1) Custom scheme: preserves the #key, opens the app directly into
        //    the room. No https self-navigation first — reloading this page
        //    cannot trigger an App Link and only delays the join.
        try { window.location.href = appLinkUrl(); } catch (e1) {}
        if (!isAndroid) return;
        setTimeout(function () {
          if (!stillHere) return;
          // 2) Package-targeted intent; Chrome sends a device without the
          //    app to the Play Store via browser_fallback_url.
          try { window.location.href = intentUrl(); } catch (e2) {}
          setTimeout(function () {
            if (!stillHere) return;
            setStatus(
              'If SassyTalk did not open, install it below, then tap your ' +
              'invite link again — it opens straight into the room.'
            );
          }, 1600);
        }, 700);
      }

      if (!hasKey) {
        showWarn(
          'This invite link is incomplete — it is missing the part after #. ' +
          'Ask the sender to send the invite again.'
        );
        return;
      }

      open.setAttribute('href', appLinkUrl());
      open.addEventListener('click', function (ev) {
        ev.preventDefault();
        attemptOpen();
      });

      function begin() {
        // Android: clicking the invite should land in the room, so open the
        // app without waiting for a second tap. Other platforms keep the
        // explicit Open button (scheme auto-launch is unreliable/blocked).
        if (isAndroid) {
          attemptOpen();
        } else {
          setStatus('Tap Open in SassyTalk to join the room.');
        }
      }

      // Expiry check that cannot burn a burn-after-read invite: HEAD reveals only
      // whether the blob exists. The key is never sent — the fetch URL is
      // built from the id alone. Any check failure falls through to opening
      // the app, which reports expiry itself.
      if (window.fetch) {
        window.fetch('/share/' + inviteId(), { method: 'HEAD' })
          .then(function (res) {
            if (res.status === 404) {
              showWarn('This invite is no longer available. It may have expired, been revoked or already been opened.');
            } else {
              begin();
            }
          })
          .catch(begin);
      } else {
        begin();
      }
    })();
  </script>
</body>
</html>`;

// Served (as 404) for /v/<id> where <id> cannot be a real share id.
const INVALID_HTML = `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>SassyTalk Invite</title>
<meta name="robots" content="noindex">
<style>
  body { font-family: sans-serif; background: #0a0a0a; color: #fff; display: flex;
    align-items: center; justify-content: center; min-height: 100vh; margin: 0;
    padding: 1.5rem; box-sizing: border-box; }
  .card { max-width: 420px; background: #111; border: 1px solid #222;
    border-radius: 20px; padding: 2rem 1.75rem; text-align: center; }
  p { color: #a0a0a0; line-height: 1.5; }
  a.btn { display: block; padding: 0.85rem 1rem; border-radius: 12px;
    background: linear-gradient(90deg, #06b6d4, #22c55e); color: #000;
    font-weight: 600; text-decoration: none; margin-top: 1.25rem; }
</style>
</head>
<body>
  <main class="card">
    <h1>This invite link isn't valid</h1>
    <p>It may have been cut off or altered on the way here. Ask the sender for
    a new invite, then tap it to join the room — there is no code to enter.</p>
    <a class="btn" href="${PLAY_URL}">Get SassyTalk for Android</a>
  </main>
</body>
</html>`;
