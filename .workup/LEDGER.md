# Workup ledger: 2026-12-20

Scope: whole repo (Rust core, Android app and native, iOS, Tauri desktop, Cloudflare relay, store and site copy).
Method: 8-lens audit swarm (relay, crypto, native, Android core, Android UI, desktop/iOS, supply chain, website), then fix waves with tests per fix.
Branch: `claude/project-thread-kgjf74` (PR #64). Site fixes: sassyconsultingllc-cloudflare PR #26.

This repository is public. The full finding list, including issues that are
still open, is kept privately with the owner. This ledger lists only what is
fixed or decided.

## Counts

| | Findings | High |
|---|---|---|
| Raised by sweep | 370 | 38 |
| Fixed on this branch or PR #26 | 63 | 33 |
| Already fixed when re-checked (wave 2) | 2 | 0 |
| Mitigated (panic=abort kept; the poisoned-lock abort path removed) | 1 | 1 |
| Owner decision pending (protocol, key rotation, production) | 5 | 3 |
| Open: medium and low, next waves | about 298 | 0 |

## Fixed (by area)

| Area | What changed | Commit |
|---|---|---|
| SOS send | Coordinates/note never go out in the clear; SOS arms and retries when native is not ready; restored indicator is honest | 93332a6, cca9c9a |
| SOS receive | Android alarm notification per sender; iOS banner + time-sensitive notification; desktop banner + alarm; shared core rules (only the raiser clears) | cca9c9a, c83fe71, c8b1cef |
| SOS delivery | Relay rate-limit exemption, room budget bypass, high-priority APNs/FCM alert push | bf06f95 |
| SOS clock skew | Distress beacons accepted across 24 h / 1 h skew; clear stays strict | 44b6abe |
| PTT safety | Native hard max-TX ceiling; desktop release always lands; iOS no longer stuck in Transmitting | a7a054f, aba11af, c83fe71 |
| Crypto | Low-order X25519 rejected; 64-bit desktop nonce prefix; replayed old audio refused on all platforms | ca8f966, f493966 |
| Desktop LAN | No plaintext or unauthenticated LAN audio; encryption cannot be disabled | 36c8cd5 |
| Desktop TLS | Pins checked over the validated chain | 9f19e15 |
| MDM | Enrollment token actually enforced on join | 4a97119 |
| Invites | Confirmation before an invite replaces a live channel | 19a9066 |
| Privacy | Policy v3.0.0, Data safety answers, store copy; diagnostics and logs no longer carry room ids | fd50117, 5a89c8d, dd24dc3 |
| Native stability | Poisoned mutexes recovered; WiFi Direct drop keeps other paths; pending Java exceptions cleared; RX-thread local frames | 4ea2f45, a32e53d, 720ccaa |
| Supply chain | Advisory and yanked-crate lock bumps; CSPRNG license secrets; pinned wrangler | 42fb2bd, a26e83a |
| Relay push | Wake registrations kept on provider config errors | b16676d |
| Native teardown (wave 2) | Shutdown and audio release always complete; failed spawn leaves no orphan thread; failed sends back off instead of disabling TX; session clear wipes room id and handshakes; room ids redacted in logs and stats | 1c135a2, 5c37632 |
| Relay (wave 2) | Collision-free presence keys, 32-row cap; sockets re-authenticate after token expiry or key rotation without cutting a transmission or an SOS; health endpoint names nothing; UTF-8 frame sizes; rate-limited senders stay live | 11c7d9a, 5c37632 |
| License gate (owner decision 2026-12-21) | SOS send and receive work with no license; transports always connect; voice RX and PTT locked in native while unlicensed | e4a8fc5, 9dc54dd |
| Store (site repo) | Paid buyers no longer stranded; app products never get an unusable website key | PR #26 |

## RESWEEP

| Pass | Method | Result |
|---|---|---|
| 1 | Independent review of the whole branch diff | 2 high, 3 medium, 6 low; all fixed (c76c246, store CAS in PR #26) |
| 2 | End-to-end trace of one SOS and one voice frame across Android, iOS, desktop and relay | 1 high, 4 medium fixed (83ce9c1); 2 low noted |
| 3 | Adversarial verification of passes 1-2 | 2 regressions from pass 2 reverted, replay chaining closed (bec2b33) |
| 4 | Scenario walk-through (clock skew, replay, re-raise, buffer mode, duplicate names) | 1 medium fixed (6c24136) |
| 5 | Side effects of pass 4 plus spot-check of riskiest hunks | 1 medium regression fixed (22e15df) |
| 6 | Scenario walk-through of the clear high-water mark | dry on correctness; 2 cosmetic fixed (3330cfd) |
| 7 | CI on head 0f3de93 (Kotlin, Swift, Rust, worker, desktop builds and tests) | dry: all green, macOS universal build included (8fcae05) |
| 8 | Wave 2 independent review | 1 medium, 1 low; both fixed (5c37632) |
| 9 | Wave 2 scenario walk (12 h shift, key rotation, outage, channel switch, 40-phone room, hibernation) | 2 medium fixed: heartbeats kept rooms busy so re-auth never ran; presence cap could drop SOS wakes (now 128) |
| 10 | Verification of pass 9 against real client frame sizes | 1 high (enveloped heartbeats still kept rooms busy), 1 medium (control-frame rate exemption never applied); fixed by opcode hint |
| 11 | Final check of liveness classification against every client's real frames | 1 low race fixed (10a6275); otherwise dry |
| 12 | CI on head 10a6275 (Kotlin, Swift, Rust, worker, desktop) | dry: all green |
| 13 | Independent review of the SOS license change | 1 high (trial spent mid-process never locked voice), 1 medium, 2 low; fixed (9dc54dd) |
| 14 | CI on head 9dc54dd (Kotlin compile and JVM tests, Swift, Rust, worker, desktop) | dry: all green |

Accepted residuals (documented, not fixed here): a malicious room member can
impersonate another member's sender id because control envelopes use the
shared room key (fix: per-device signing keys, tracked with relay room
auth); the audio freshness floor does not relax after more than an hour of
cumulative clock change on one sender; the first audio after a receiver
restart has only the 24 h bound.

## SHIP

| Step | State | Evidence |
|---|---|---|
| BRANCH / COMMIT / PUSH | done | PR #64, PR #26 |
| CI | green on 8fcae05 (iOS sim, Android JVM, Rust fmt/clippy/tests, desktop smoke ubuntu + windows, macOS universal build, worker, 16 KiB alignment) | GitHub checks |
| MERGE / VERSION / TAG / RELEASE / DEPLOY | waiting on owner | SHIP TO: pr |
