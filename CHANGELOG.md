<!--
   Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
   Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
   CodeMark: SCLLC1-sassytalkie-TRE5664GFP4D
-->
# Changelog

All notable changes to SassyTalkie. Format loosely follows
[Keep a Changelog](https://keepachangelog.com); versions map to Android
`versionName` (versionCode in parentheses).

## [3.2.19] (95) - Unreleased

Full security and reliability workup (PR #64). Ledger: `.workup/LEDGER.md`.

### Added
- **SOS works without a license (Android):** when the trial is spent or a
  license lapses, the radio stays connected in safety mode. SOS sends and
  alerts as normal; voice talk and listening are locked in native code until
  the app is unlocked. A banner explains this, with an Unlock button.
- **SOS on every platform:** iOS and desktop now receive and show a peer's
  SOS (banner, alert sound, time-sensitive notification on iOS). Android
  raises an alarm-class notification per sender.
- **Invite confirmation:** an invite link no longer silently replaces a
  live channel; it asks first, and is refused while your own SOS is active.

### Fixed
- SOS coordinates and notes never go out unencrypted; SOS arms and retries
  when the radio is still starting; SOS gets through relay rate limits and
  wakes phones with a high-priority push.
- SOS and clear frames are accepted across real-world clock skew (24 h back,
  1 h ahead); only the device that raised an SOS can clear it.
- Replayed old audio is refused on all platforms.
- Native stability: a crashed audio thread no longer takes the app down
  through a poisoned lock; a WiFi Direct drop keeps Bluetooth audio up.
- Desktop: no plaintext or unauthenticated LAN audio; PTT release always
  lands; TLS pins checked over the validated chain.
- iOS: no longer stuck showing "Transmitting".
- MDM enrollment token is enforced on join.
- Diagnostics and logs no longer include room ids.

### Changed
- Privacy policy v3.0.0 and matching Play Data safety answers.

### Not verified
- On-device smoke on Android and iOS; relay deploy of the worker changes.

## [3.2.18] (94) - Submitted to Play production

### Fixed
- **Invite page Open button (relay, PR #48):** fixed in repo; reaches users
  only after `wrangler deploy` of the sassytalk-relay worker. Not live until
  that deploy is done and verified.
- **Probe-echo race (Android, PR #49):** healthy link could be marked
  degraded from an RTT computed against a zero timestamp.
- **Dependency patches (PR #50):** RustSec lockfile bumps and rebuilt JNI
  libs, previously merged with no version bump. Android did not use ringbuf;
  that part of #50 affects iOS/desktop only.

### Pending review
- Fix PRs #51-61 are open and pending review; none are in this release
  until merged. This entry must be updated to name whichever of them land
  before 3.2.18 ships.

### Not verified
- Relay deployment of the invite fix, FCM wake on a physical phone (app
  killed and warm), and Play Console highest versionCode. Confirm 94 is
  above every versionCode already uploaded before uploading.

## [3.2.17] (93) - 2026-12-14

Found by running the 3.2.16 release build on an emulator against the live
relay, with the app process frozen to stand in for a sleeping phone.

### Fixed
- **A missed call was mostly dropped on replay (relay, Android):** the relay
  sent a reconnecting phone its missed audio as one burst, and the app queued
  only 64 inbound packets, so a 6 s call that ended before the phone
  reconnected played back as about 2 s. The relay now paces the replay in
  at 100 frames a second (5x real time), which a released client can keep up
  with. The app's inbound queue now holds a full replay window and no longer
  discards replayed audio as too old while it waits to be read; live audio
  is still bounded by the 1.2 s age limit. On the emulator the same call now
  plays back as 5.2 to 5.8 s with no gaps; the first 0.2 to 0.8 s is still
  clipped.
- **A restarted app lost the start of a call (Android):** a process the system
  killed and restarted reconnected without asking for replay, so it heard a
  call only from the moment it rejoined. The service now remembers when audio
  last arrived (written at most once a second, only while audio is coming in)
  and the restarted radio asks the relay for what came after.

## [3.2.16] (92) - 2026-12-14

Long-session reachability: two phones in a session for a long time could
stop reaching each other until one app was reopened.

### Fixed
- **A phone back from sleep kept a dead relay socket (Android):** the relay
  drops a socket that is silent for 8 s, and heartbeat timers stop while the
  phone sleeps. On waking, the app still counted the socket as connected
  until OkHttp noticed, up to 30 s later. Sends went nowhere, and a wake
  push that found the radio "connected" did nothing. The client now treats
  a gap of 10 s in its own sends as proof the relay dropped it and re-dials
  at once: on the keepalive tick, on a wake push, on a PTT press and when
  the radio screen opens.
- **Wake push that did not last (Android):** the push held the CPU only
  while its handler ran, so the phone could sleep again before the relay
  was back. The service now takes its activity wake lock for a wake push.
- **The transmission that woke a phone was lost (Android):** a reconnect
  after more than 15 s of silence asks for no replay, which is every wake
  from sleep. The wake push's timestamp is now the replay cursor, so the
  phone hears the call it was woken for.
- **Idle phones push-woke each other all day (Android):** any awake phone
  sent a relay WAKE every 2 s for each quiet peer, and again whenever a
  peer's socket closed, so the relay pushed each sleeping phone every 10 s.
  That drained both batteries, and a steady stream of high-priority pushes
  that show nothing is what gets an app's pushes delayed. Idle nudges now
  go over Bluetooth only, every 30 s. A PTT press and an SOS still wake
  peers through the relay; an SOS now sends the WAKE itself.
- **No push for a phone that had just gone to sleep (relay):** a silent
  socket counted as attached until the sweeper closed it 8 to 10 s later,
  so a talker in that window woke nobody. A socket silent for 6 s no longer
  counts as attached for wake pushes.
- **Reconnect chain could end (Android):** a retry that found no relay URL
  returned without scheduling another, and a 400/401/403 from `/auth`
  disabled reconnecting until the app restarted. Both now keep retrying,
  the second every 5 minutes.
- **Presence upload was one-shot (Android):** a failed upload left the
  phone with no push registration until the next relay connect. It now
  retries three times.

## [3.2.15] (91) - 2026-11-21

### Fixed
- **Radio restart refused in the background:** when Android restarted the
  service after killing the app, some builds refuse a background
  foreground start that includes the microphone type. The service then
  stopped and was never restarted. It now retries without the microphone
  type, so the phone stays reachable; a press it can't capture for is
  dropped by the existing mic watchdog.
- **Crash loop on a headless resume:** an error during the background
  resume (encrypted prefs, native init) was uncaught and crashed the
  process, which the sticky restart then repeated. It is now caught and
  logged.
- **Headless connect that failed stayed failed:** a radio resumed before
  the network was up had no screen to retry from. The network callback is
  now registered after a failed connect too, so it connects once a network
  appears.
- The Wi-Fi multicast lock is acquired and released under its own lock,
  and a destroyed service no longer posts a notification.

### Build
- A local `bundlePlayRelease` with no release credentials now fails
  instead of silently signing the AAB with the debug key. The guard
  matched `bundlerelease` and missed flavored task names.

## [3.2.14] (90) - 2026-11-17

### Fixed
- **Radio back after Android kills the app:** the foreground service came
  back on its own, but the radio stayed in standby until the app was opened,
  because only the radio screen started the transports. The service now runs
  the same start-up (native init, session restore, identity, saved settings)
  and connects by itself, so the phone is reachable again without anyone
  touching it. It does this only when opening the app would go straight to
  the radio: a saved session, profile set, entitled, microphone permission
  granted.
- **Wake push with no relay client:** a wake that arrives while nothing has
  started the radio no longer waits 15 s for a screen that may never open;
  the service connects itself.
- **A wake push turned the restart off:** the wake path returned
  `START_NOT_STICKY`, so after one wake Android would not restart the service
  if it later killed the process. It stays sticky now.
- **Desktop and iPhone talkers on Android:** since 3.2 Android read a v1
  frame's timestamp (milliseconds, 20 apart) as a frame counter, so every
  frame from a desktop or iPhone looked like a 19-frame loss: it waited out the
  reorder window and the decoder was reset each time. v1 frames are now
  decoded in order as they arrive; duplicates from a second transport are
  still dropped. Found with a headless desktop peer while testing this
  release.
- **Leaving the app:** the relay socket is closed when the app is closed for
  good. Before, it stayed open with no heartbeat until the relay dropped it
  about 8 s later.

### Changed
- One connection manager per process, shared by the screen and the service.
  Connection attempts are serialized, an attempt overtaken by a disconnect or
  session change never reports itself connected, and opening the radio screen
  keeps an existing connection instead of reconnecting.

## [3.2.13] (89) - 2026-11-17

The November audit of the PTT path (#38) and a closing pass over every
surface. The relay changes are live: the #38 ones since 2026-11-14, the rest
since 2026-11-17 (worker version b6a4fac8), and the `promo_attempts` table
from `schema/licenses.sql` was added to the production database the same day.

### Fixed
- **Sessions forgotten on restart (Android):** at startup the app checks
  whether its session store is a plaintext file left by an old build and
  deletes it if so. The check read only the first 256 characters, but
  entries are stored in hash order, so on many installs an encrypted session
  came first, the store was taken for plaintext, and every saved session and
  the cohort history were deleted on each cold start. The whole file is now
  read, and an encrypted store is never wiped. Present since at least 3.1.13.
- **Control frames after a channel switch or key refresh (Android):** the
  sealed-control sequence restarted at 1 when the codec was rebuilt under the
  same process epoch, so every peer's replay window rejected the sender's SOS,
  heartbeat and floor frames. The sequence and replay window now live for the
  process.
- **Control frames after re-pairing (iPhone):** the shared Rust codec had the
  same restart, on every key install. `ControlAuthState` carries the sequence
  and replay window across rebuilds.
- **Phantom peers:** liveness was seeded with raw BLE addresses, which never
  heartbeat, so each Bluetooth peer left a permanently stale twin that doubled
  the roster and re-sent WAKE on every cooldown. Liveness and targeted control
  frames are keyed on the authenticated install id.
- **SOS that reached nobody:** the banner said "Broadcasting SOS" with no
  transport up. It now says the beacon has not been sent, and retries every
  second until one takes it. Only the device that raised an emergency can
  clear it.
- **Stuck "transmitting":** a microphone that cannot start, or stops
  delivering, drops the PTT latch and counts a failed transmission. Negative
  `AudioRecord.read` and `AudioTrack.write` results are treated as errors.
- **End Session:** the live and staged transport keys are cleared, so nothing
  is sent or accepted under the ended session's key.
- **Audio mode:** the phone's audio mode is restored even when a routing call
  fails after the mode change.
- **Whole-clip mode:** a clip arriving, queued or playing at disconnect is
  kept in history.
- **Emergency beacon:** it re-anchors when the wall clock steps backwards
  instead of waiting for the clock to catch up.
- **Names:** device names and audit details are truncated on a character
  boundary.
- **Bluetooth:** GATT connects over LE, services are discovered when the MTU
  request is refused, a failed scan is reported, the insecure RFCOMM socket is
  dialed first (no pairing prompt), failed dials back off, a bad frame length
  drops the link instead of garbling every later frame, and idle links are
  kept alive.
- **Relay reconnect (Android):** a stalled connect is abandoned after 25 s,
  retries are jittered, the socket is re-dialed at once when Wi-Fi is lost,
  and the wake-push registration is refreshed on every relay open.
- **Wi-Fi to mobile data (Android):** losing Wi-Fi could go unnoticed,
  because the check asked the system for the active network while it still
  named the Wi-Fi that had just gone. The session stayed labelled "WiFi +
  Relay" on mobile data. Loss is now judged from the networks the app tracks,
  and recovery tries the relay before Bluetooth, so the screen no longer says
  "No local link" while the relay is reconnecting. When Wi-Fi returns, the
  local Wi-Fi path is restored once the network is validated.
- **Relay after an outage (Android):** a retry scheduled during an outage
  could be most of a minute away, which held the relay, and an SOS waiting on
  it, down long after the phone was back online. The relay is dialed as soon
  as a network becomes available. Frames that could not be sent because the
  socket was down are no longer counted as send drops.
- **Relay client after teardown (Android):** an automatic retry that raced
  "disconnect" could bring the closed client back as a second socket in the
  room, and a callback arriving after shutdown could crash the app. Retries
  can no longer revive a closed client.
- **Relay preferred over Bluetooth (Android):** when the relay reconnected
  during the Bluetooth search that follows a lost link, the finished search
  switched the session back to Bluetooth or to "No local link".
- **"Channel busy" with nobody talking (desktop, iPhone):** an idle Android
  phone sends a one-frame silent presence beacon every ~10 s, and these
  clients took the floor for 1.5 s on any audio frame, so about one press in
  six was refused. Beacons no longer take the floor.
- **Relay close handshake:** the relay never answered a client's Close frame,
  so the client timed out with 1006 and the half-closed socket stayed in the
  room, counted against its 16-peer limit and still sent every frame.
- **Relay wake pushes:** sockets the relay is closing no longer count as
  attached, so a dead peer gets its push. An FCM `INVALID_ARGUMENT` no longer
  deletes the presence row, and APNs device tokens are URL-encoded.
- **Relay limits:** inbound frames are capped at 64 KiB, and promo attempts
  are counted atomically in D1 before the lookup.
- **Relay `/ws` with a legacy token:** the query `peer` is forwarded to the
  room only when it is a valid peer id; otherwise the room falls back to its
  own bounded parse. (Node's test runtime rejected a non-Latin-1 value with
  an error; Cloudflare's runtime accepted it, so production never returned
  a 500.)
- **Logs:** the room id is no longer written to logcat in full: wake pushes,
  relay setup, session create/import/clear and the diagnostics line keep at
  most its first 8 characters. The AEAD-failure lines (IP and Bluetooth) are
  rate-limited.

### Added
- **Bluetooth audio between unpaired phones (Android 10+):** audio runs over a
  BLE L2CAP channel. Each phone publishes its channel on a new read-only GATT
  characteristic and the lower tie-break nonce dials, so there is no pairing
  and no system prompt. Peers without the characteristic, and Android 7 to 9,
  keep classic RFCOMM.
- **Lower bitrate on mobile data (Android):** transmit drops from 64 kbps to
  24 kbps while relay audio is leaving over mobile data, and returns to
  64 kbps on Wi-Fi. Receivers need no change. The current rate is in the
  native diagnostics (`codec.bitrate_bps`).
- **Relay burst allowance:** the per-socket limit is a token bucket (120
  messages a second sustained, 600 burst) instead of a fixed one-second
  window, which dropped the backlog a phone flushes after a cellular stall.

### Changed
- **CI:** the Rust files the audit touched are rustfmt-clean, which the
  `Rust format, clippy, and native tests` job requires. That job failed on
  `main` after the #17 and #38 merges.

### Tested
- Unit tests pass: core 223, Android native 67, iPhone 17, desktop 71,
  relay 55, Android JVM 356 (both flavors).
- Upgrade from the 3.2.10 release to this release build on an Android 15
  emulator: session kept, relay connects, PTT, SOS raise / stand-down, SOS
  with no connection, Wi-Fi to mobile data and back (bitrate follows).
- Two peers through the production relay: the app and a headless desktop-core
  peer exchanged sealed audio both ways; floor start/stop, EOT_ACK and the
  roster worked.

### Not verified
- The BLE L2CAP audio link between two unpaired phones needs two physical
  phones; the emulator has no Bluetooth radio.
- The 24 kbps rate and the relay burst allowance have not been measured on a
  weak cell.

## [3.2.12] (88) - 2026-11-09

Merges the July swarm-audit branch (#17) and the desktop npm bumps (#36).

### Fixed
- **Android presence:** `WalkieService` now gives the PTT coordinator a real
  `PresenceSensor`, so heartbeats carry actual presence instead of always
  "listening".
- **Android people list:** mute, favorite and remove act on the running state
  machine's user registry, not a separate copy that the UI never read.
- **Android rotation:** `MainActivity` no longer shuts down the backend and
  service on a configuration change, only when the user actually leaves.
- **Android session key:** the sealed-relay session key is zeroized when it is
  replaced or cleared.
- **Desktop VOX:** the VOX setting now gates outbound frames by level; before,
  it was stored but never used.

### Added
- **Relay rate limiting:** per-IP fixed-window limits on `/auth`, `/presence`
  and `/share` (takes effect on the next relay deploy).
- **Desktop recent sessions:** a persisted cohort history (no key material).
- **Core:** bitrate guard; `pqc`, `channels` and `emergency` behind the default
  `roadmap` feature.

### Changed
- **Desktop deps:** nanoid 3.3.18, postcss 8.5.26, browserslist 4.28.9,
  baseline-browser-mapping 2.11.35.

## [3.2.11] (87) - 2026-11-09

### Fixed
- **Partner-offline notices:** the relay's PARTNER_OFFLINE notice (sent when a
  peer's socket goes stale or closes) was rejected by Android as an
  unauthenticated control frame, since the relay holds no room key. Android
  now accepts it only from the relay socket, treats it as a presence hint
  (log plus the existing rate-limited wake), ignores notices about itself,
  and drops repeats for the same peer within 30 s.
- **Relay notice storm:** a stale socket that lingered after hibernation was
  re-announced on every 2 s alarm sweep (16 notices in about 45 s during the
  smoke test). The relay now announces each socket once, skips the close
  handler's notice if the sweeper already sent it, and no longer tells a
  peer's own reconnected socket that the peer went offline.

## [3.2.10] (86) - 2026-11-08

### Changed
- **Android relay battery use:** the relay outbound pump no longer polls every
  20 ms while idle. With nothing to send it backs off to 250 ms (about 4
  wakeups/s instead of 50), returns to 20 ms while PTT is held and for 2 s
  after the last packet, and PTT start wakes it immediately.

## [3.2.9] (85) - 2026-11-08

versionCode 84 (3.2.8) was already used on Google Play; this is the same
work re-cut under a new versionCode.

### Changed
- **Android UI overhaul:** bottom tab bar (Radio, Activity, People, Settings)
  replaces the radio screen's overflow menu; one dark theme with a single teal
  accent, orange only on air, red only for SOS. The radio screen shows link
  status, peer count and encryption in one line under the title, invite and
  SOS in the header, and in place of the channel card a "Playing clip" card
  with progress and skip, "X is talking" cards for clips still arriving, or an
  ON AIR card with a timer while transmitting. End Session moved to People;
  About moved under Settings; PTT geometry sliders sit behind Small / Large /
  Full width presets. The diagnostics chip moved off the screen headers.
- **Whole-clip receive (Android):** each incoming transmission is buffered
  until it has fully arrived (1.2 s of no frames), then played start to
  finish. No live passthrough, so network jitter can no longer chop playback.
  Per-speaker buffer raised from 10 s to 300 s (the TX limit); replay history
  capped at 5 minutes of audio in total. iOS and desktop keep live playback
  for now (`AudioCache::set_whole_clip_mode`).
- **Audio quality:** Opus 64 kbps, complexity 10, full-fidelity (AUDIO) mode
  on Android, iOS and desktop (was 32 kbps VoIP, complexity 5 on Android).
  Hardware AGC off by default (it compressed and pumped on whistles and loud
  voices).
- **Android:** screenshots and screen recording allowed on every screen while
  the "Show diagnostics panel" setting is on, for debug sessions.

### Fixed
- **Transmissions longer than ~10 s broke on the receiver:** focus and the
  speaker route were dropped 5 s into speech (stay-hot timer armed once at
  speech start), the per-speaker buffer dropped every frame after 10 s, and a
  queued clip was dumped into a ~1 s playout buffer, keeping only its last
  second.
- **False "Not reaching peer" on every relay transmission:** receivers sent
  RECV_ACK only for Bluetooth audio. They now also send it for relay and
  Wi-Fi audio, but only while peer audio is actually arriving, and the same
  loop keeps the floor held (it was released 1.5 s into each relay
  transmission). Authenticated control frames carrying our own sender id
  (echoes) are now ignored instead of being treated as a peer.
- **Presence beacons played as 20 ms clips** every 10 s, starting the speaker
  and taking the phone line each time.
- **Local builds shipped stale native code:** the committed `jniLibs` were
  from Sep 22; rebuilt with cargo-ndk.
- **Android R8 (Play "DEX code optimization below threshold", 12%):**
  proguard-rules.pro blanket-kept Compose, Firebase, all of Play Services,
  ML Kit, CameraX, Material and security-crypto, so R8 barely ran. Rules
  now keep only what JNI or reflection needs (SassyTalkNative,
  TranscriptionBridge, ContextCompat.checkSelfPermission, native methods)
  plus Firebase/ML Kit ComponentRegistrar constructors, which R8 otherwise
  strips and which silently kill the QR scanner and translator. ~97% of
  classes are now obfuscated; verified on a minified build.
- **Android RX audio focus race:** the RX stay-hot timer ran on
  Dispatchers.Default and could abandon audio focus and drop the route
  keeper right after a quick reply re-took them. Focus/route state is now
  confined to the main thread.
- **Senders silently inaudible on desktop and iPhone (since 3.2):** the
  authenticated control plane treated any frame starting below 0x10 as a
  legacy hint. Sealed audio starts with a per-session random nonce prefix,
  so in 1 session in 16 a sender was dropped entirely by desktop and iOS
  listeners until it restarted. Legacy hints are now single-byte only.
- **Reconnect catch-up (since 3.2.6):** every reconnect asked the relay for
  `catchup=1`, and no client unwrapped OP_REPLAY_FRAME, so up to 30 s of
  replay went into the AEAD as garbage (diagnostics read it as a key
  mismatch). Clients now unwrap replays, drop replayed control, and ask only
  for the gap they missed (`since=`, 15 s cap). Relay: no self-echo or stale
  control in replays; 13-byte PTT_START_V2 wakes offline peers again.
- **Desktop:** receiving indicator and incoming chime never fired (3.2.7);
  Linux build (stylesheet case, libsecret vault that never compiled);
  invite links pasted inside chat text.
- **iOS:** relay stayed offline after one failed /auth; app stuck on
  "Receiving"; status messages overwritten every 100 ms; init failed without
  Wi-Fi multicast; one Opus decoder shared by every relay talker; AirPods /
  route changes silenced audio; render thread took the global lock; stale mic
  audio at the start of each press; random per-launch identity; channel
  stepper past the 8 sessions support; mic left hot after preemption or the
  60 s limit; PaywallView did not compile for iOS 14; no StoreKit
  `Transaction.updates` listener; restore without `AppStore.sync()`; promo
  users who later bought were locked out when the promo lapsed.

### Added
- **Desktop floor control:** claims and releases the floor with
  PTT_START_V2/STOP_V2, refuses "Channel busy", yields to emergency / lower
  epoch, EOT_ACKs peers, 60 s safety limit (Android/iOS parity).
- **CI:** first green run. iOS simulator build (Rust + Swift) with a bridging
  header vs Rust FFI drift check; Android SDK and CMake 4 fixes.

## [3.2.7] (83 Android / 85 iOS) - 2026-09-24

### Added
- **iOS promo unlock:** paywall promo-code field redeems relay `/license/promo`
  into a local time-limited receipt (parity with Play Entitlements + LicensePromo);
  StoreKit purchase/restore unchanged; promo stays visible if StoreKit fails.
- **iOS presence registration:** request notification permission, register for
  remote notifications, and POST `/presence` with Authorization Bearer and a
  real APNs device token when one exists (peer-bound capability). No empty or
  invented tokens. Wake `kind|type=wake` warm-reconnects the relay.
- **iOS APNs wake path:** presence `platform=apns` routes wakes through Apple
  HTTP/2 (FCM unchanged for Android); enable remote-notification + aps-environment.

### Fixed
- **Play paywall promo fallback:** restore friends & family promo-code entry on
  the Play gate so a BillingClient disconnect is not a dead end.
- **Play Billing disconnect handling:** do not treat
  `onBillingServiceDisconnected` as a fatal catalog failure while
  `enableAutoServiceReconnection()` is active; Retry still calls
  `startConnection`. Clarify that BillingClient's own
  `"Service connection is disconnected."` debugMessage is Play's response
  (common on sideloaded play-flavor APKs), not an intentional app teardown.
- **Desktop share-link parity:** accept Android `sassy-talks://` /
  `sassytalk://` invite pastes (not only https), and fetch `/share/<id>` with
  the same TLS pin-set as the relay WebSocket. Desktop product version aligned
  to 3.2.7 for release tracking.

### Changed
- **iOS product tree:** merge the audited iPhone Xcode project into
  `ios-native/` (aligned to marketing 3.2.7). Android versionCode stays 83;
  iOS `CURRENT_PROJECT_VERSION` is 84 for the presence + promo parity work.
  Kept live iOS relay/auth (peer + catchup), TLS pins, StoreKit paywall, share
  links, and floor FFI — the zip snapshot was older on those surfaces and was
  not copied over Android/core.

## [3.2.6] (82) - 2026-09-22

### Fixed
- **Merged audit fixes on main:** presence requests authenticate against the
  relay, FCM wake payloads accept either field shape, catchup after reconnect,
  and Play builds no longer redeem relay promo codes.

## [3.2.5] (81) - 2026-08-17

### Changed
- **Rebuilt both arm64-v8a and x86_64 native libs** from current Rust source
  (`cargo ndk`) so the shipping `.so` files match the floor-arbitration /
  `ptt_frames` consolidation already in tree. VersionCode 81 / versionName
  3.2.5 — no app Kotlin feature delta beyond the native rebuild (verified from
  the release commit).

## [3.2.4] (80) - 2026-08-17

### Changed
- **Target / compile SDK 35 → 36 (Android 16).** Play stops accepting updates
  that still target API 35 after 31 August 2026. Edge-to-edge, predictive back
  (`enableOnBackInvokedCallback` + Compose `BackHandler`), and unrestricted
  large-screen orientation were already in place from the Android 15 work —
  this release is the version bump Play's policy requires so production
  uploads can continue.

## [3.2.3] (79) - 2026-08-16

### Changed
- **Google Play Billing Library 7.1.1 → 9.1.0.** Play stops accepting updates
  that still ship Billing Library 7 after 31 August 2026. The paywall already
  used the ProductDetails / QueryPurchasesParams APIs, so the live change is
  the 8.x listener (`QueryProductDetailsResult.productDetailsList`) plus
  `enableAutoServiceReconnection()` so a dropped Play connection retries
  instead of hanging Restore. Next publishing deadline moves to 31 August 2028.

## [3.2.2] (78) - 2026-08-16

### Changed
- **Custom deep-link scheme is now `sassy-talks://`.** Registered in the
  manifest alongside the previous `sassytalk://`, which is still accepted on
  the way in — invites get pasted into chats and left there, and a link shared
  last week is live until it expires, so dropping the old scheme would turn
  every one of them into a dead tap. New links are minted with the new scheme
  only. The relay's `/v/` viewer page (the fallback for a click that does not
  resolve via App Links) now fires the new scheme too; that half takes effect
  on the next worker deploy.
  - Verified on-device: `sassy-talks://`, legacy `sassytalk://`, and the
    verified https App Link all open MainActivity rather than a browser.

### Added
- **Trial countdown before the paywall.** The trial worked but arrived
  unannounced — five sessions of a working radio, then a wall with no lead-up.
  The radio screen now shows a muted "2 free sessions left" / "Last free
  session" card with an Upgrade shortcut, for the last two sessions only:
  counting down from five nags someone who has barely started, and saying
  nothing is how the wall becomes a surprise.
- **The gate explains itself.** Both flavors distinguish "you used your 5 free
  sessions" from "this build arrived locked". A bare paywall after five working
  sessions reads as the app breaking rather than as a transaction.

### Fixed
- The gate is a dead end by design, but the new Upgrade shortcut made that a
  trap: a user who tapped it with sessions still left could not get back to the
  radio. Back now works from the gate while the trial is unspent, and only
  then — once it is gone the gate is final again.

## [3.2.1] (77) - 2026-08-16

### Fixed
- **Phones crashed on start after the 3.2 update.** `3.2` added JNI methods
  (`nativeSetSpeakerPreference`, `nativeReassertRxRoute`,
  `nativeHasLiveAudioPath`) and rebuilt only the x86_64 native library.
  Physical devices load arm64, which was still the 3.1.20 binary, so
  `setSpeakerphonePreference()` threw `UnsatisfiedLinkError` on the first
  launch after permissions. Both ABIs are now rebuilt together, and the
  JNI wrappers catch `Throwable` so a missing symbol logs instead of
  taking the process down. CI now also checks those 3.2 symbols exist in
  **both** `.so` files.

## [3.2] (76) - 2026-08-15

### Fixed
- **Jitter between two PTT radios.** The 400 ms “peer speaking” LED was being
  used as the transmit lock, so a normal cellular gap looked like a free
  channel, the second radio keyed up, and the live jitter buffer dumped both
  streams. Floor occupancy is now a separate hold (1.5 s of audio silence,
  300 ms after PTT_STOP). Incoming audio re-asserts the floor even if the LED
  already blinked off. The cache no longer treats a gap between two peers as
  network jitter, no longer drops the first talker's prebuffer on overlap, and
  no longer plays a second peer's beacon into the live talker's speaker.

### Added
- Authenticated control plane, deterministic floor/emergency preemption, TLS
  pin helpers, relay connection state, FCM wake policy, and technical-audit
  export — the uncommitted audit remediations that this Play build ships.

## [3.1.23] (75) - 2026-08-10

### Changed
- **Paywall now waits for 5 sessions that actually had a peer.** Previously the
  gate could greet a user before they had ever heard the radio work. "Value" is
  deliberately defined as a session with at least one peer present — not an app
  launch, and not a session created, because a walkie-talkie with nobody on the
  other end has demonstrated nothing, and hosting a QR nobody scans must not
  cost a free session. Counting is by distinct session id, so rejoining the same
  channel all day is one session, not a drained trial.
  - Every gate routes through one predicate (`TrialGate.mayUseRadio`) — the UI
    gate, `AutoConnectManager`, and all three `WalkieService` transport gates.
    Changing only the UI would have produced the worst version of this: a trial
    user on the radio screen whose transports silently refuse to connect.
  - The silent post-launch entitlement refresh also had to be taught about the
    trial; taking the server answer at face value would have dropped trial users
    onto the paywall a beat after launch, from a background coroutine.
  - Soft gate by design: it lives in SharedPreferences and clearing app data
    resets it. Hardening would need a server round-trip per join, which breaks
    the offline/mesh case the radio exists for.

### Fixed
- **Invite links now open straight into the session.** A tapped invite imported
  the session and then parked on the Auth screen waiting for a Continue press —
  a second confirmation of the decision the user just made by tapping the link,
  which read as "the link didn't work". It now goes straight to the radio, with
  the same relay teardown the Continue button did so the joiner lands in the
  imported room rather than the previous one. Verified that a URL click opens
  the app rather than the browser (App Links domain verification: verified).

## [3.1.22] (74) - 2026-08-10

### Added
- **Post-update state reset.** An in-place update keeps every byte of prior
  state while the binary underneath it changes: native caches and counters
  describe a process that no longer exists, and the relay socket is bound to
  the old one. That is why "just reinstall it" kept working as a fix — the
  update path never did the cleanup. On a version change the app now clears
  the derived state (audio cache, timeline, diagnostic counters).
  - Triggered by a startup version check, not only by
    `ACTION_MY_PACKAGE_REPLACED`: a force-stopped app never receives that
    broadcast and OEM battery managers force-stop aggressively, so the devices
    most likely to need the reset are the least likely to get the broadcast.
    The receiver is an accelerator that does the work before the app is opened.
  - Session keys, profile and entitlement are deliberately PRESERVED. Wiping
    them on every Play update would log every user out of their channel and
    force a QR re-pair with their host, which is worse than the staleness it
    fixes and would defeat the stored-credential rejoin path. Set
    `update_full_reset` for literal fresh-install semantics; off by default
    because the cost lands on the user.
  - Verified on real in-place updates: reset fires on 73->74 before first
    launch, does not fire on first install, does not repeat on relaunch, and a
    session established before a 74->75 update is restored afterwards.

## [3.1.21] (73) - 2026-08-09

### Fixed
- **PTT position could push the button off-screen and over the hint text.**
  Found by driving the new sliders to their limits rather than trusting mid-range
  values. Two distinct causes, both from `offset` not participating in layout:
  X had no bound at all, so a 2x-wide button at full left offset ran past the
  screen edge; and Y shifted only the drawing, sliding the button on top of the
  hint row while its neighbours stayed put. X is now clamped against the real
  measured width via `BoxWithConstraints`, and Y is applied as padding so the
  Column reflows and nothing can overlap at any slider combination.

## [3.1.20] (72) - 2026-08-09

### Changed
- **PTT button is fully adjustable.** A fixed 240dp centred circle assumed one
  grip; the radio actually gets held left-handed, right-handed, thumbed from the
  bottom edge, or palmed in a mount, and a circle has the least horizontal reach
  per unit of area. Settings now expose size, width scale, roundness, and X/Y
  position, with a reset. Roundness is a spectrum rather than a preset list:
  100% = circle (stadium when wide), 0% = rectangle, anything between = rounded
  rect. Default is now 1.25x wider than tall, so the resting shape is a stadium
  with materially more horizontal contact area.
- **Emergency SOS moved to the overflow menu.** On the radio screen it competed
  for space with the enlarged PTT target and sat where a sliding thumb lands.
  Menu -> item -> confirm is deliberate enough that the long-press gesture is no
  longer needed, and it frees the area under the PTT entirely.

### Fixed
- **Cohort re-entry claimed a QR scan was required when it was not.** Joined
  cohorts were labelled "Rejoin - Scan" unconditionally, even though the full
  session JSON (including the room key) is kept in EncryptedSharedPreferences on
  the original import and re-importing it restores the session outright. Users
  were being sent back to a host for a fresh QR to recover a session they still
  held. The row now checks for stored credentials and only says "Scan" when one
  is genuinely needed.

### Added
- **Pre/post-encryption tracing.** Bounded, frame-budgeted logging of each audio
  frame before and after AEAD, so encryption can be verified from outside the
  process instead of taken on faith. Debug builds arm it automatically for the
  first 3 frames of a transmission; it logs fragments of live mic audio, so it
  is budgeted rather than a persistent switch.

## [3.1.19] (71) - 2026-08-09

### Added
- **Relay transfer diagnostics.** New native counter module (`diag.rs`) plus
  `nativeDiagSnapshot()` and `scripts/relay-diag.sh`, which reads every
  attached adb device at once and prints a verdict. It separates the three
  causes of "audio isn't getting through" that look identical from one device:
  nothing arriving (wrong room / WS down / peer silent), arriving but not
  decrypting (peers on different session keys), and arriving fine (problem is
  downstream). The middle case was previously invisible - `packets_received`
  counts wire arrivals, not frames that survive AEAD, so two peers on
  mismatched keys showed healthy counters and silent audio.
- Snapshot is emitted to logcat under tag `SassyDiag` while diagnostics are
  enabled, deliberately instead of an exported broadcast receiver - that would
  be a standing surface leaking the session room id to any app on the device
  in exchange for a debugging convenience.

### Fixed
- **Diagnostics panel CAPTURE / CODEC sections could never update.** Their only
  producer was the Kotlin `PttAudioPipeline`, which is never constructed
  anywhere in the app - capture, codec and crypto all run in Rust, so Kotlin
  never saw a frame and the panel showed boot defaults forever. Now fed from
  the native snapshot (verified live: 149 frames in 3s = 50fps, Opus 29B/frame).
  GATE remains unfed - its producer is the same dead class - and needs the gate
  decision surfaced from Rust.
- **Flaky test masking a real failure.** `disabled_is_exact_noop` failed ~1 run
  in 3 because the NS enable/atten flags are process-global and parallel tests
  raced them. Serialising them made the suite deterministic and revealed that
  `denoise_improves_snr_on_noisy_tone` fails consistently: the 1kHz fundamental
  comes out ~41dB down against the 12dB the assertion allows. That test is now
  `#[ignore]`d with the finding recorded rather than loosened - noise
  suppression is user-facing and this needs a speech-like stimulus to judge.

## [3.1.18] (70) — 2026-08-08

### Changed
- **CI builds the native libs from source.** The release workflow never
  compiled Rust — it packaged whatever `libsassytalkie.so` happened to be
  committed, which made the checked-in binary the real release artifact and
  let x86_64 drift three releases behind (see 3.1.16). It also only triggered
  on `android-app/**`, so a change to the audio engine, transport or protocol
  produced no build at all. Now: triggers on `android-native/**` and `core/**`
  too, installs NDK 27.1.12297006 (pinned to Gradle's `ndkVersion`), runs the
  core unit tests, builds BOTH ABIs in one `cargo ndk` invocation, and fails
  the build if either ABI is missing or has lost an exported JNI symbol.
- **`ship.sh` refuses to ship a stale native lib.** New preflight: fails if
  any Rust source is newer than either committed `.so`, or if the APK/AAB
  predates the libs they are meant to contain — with the exact rebuild command
  in the error. Caught a real staleness case on its first run.

### Fixed
- **Idle battery drain.** Three loops woke far more often than they did work:
  the peer stale-check ticked every 1s even with zero peers tracked (3,600
  wakeups/hour to evaluate an empty set — now 5s while idle, snapping back to
  1s the moment a peer appears, well inside the 8s stale threshold); the
  transport-advisory loop woke every 2s but only acted on every 5th tick (now
  a plain 10s tick — same refresh rate, 1/5 the wakeups); and the cohort
  snapshotter crossed JNI for the full user list every 30s even with no
  session established (now early-outs on `isAuthenticated`).
- **JNI calls in the composition body.** `isEncrypted()` and
  `getTransportName()` were read directly during composition, so every
  recompose of the radio screen — pulse animation, TX/RX state, roster
  changes, emergency banners — crossed the JNI boundary. Hoisted into state
  refreshed on the advisory tick and on connection-state changes. The
  press-time `isEncrypted()` gate is deliberately left live: it authorises
  transmission and must not read a cached value.

## [3.1.17] (69) — 2026-08-08

### Fixed
- **CRITICAL: radio screen crashed on entry.** `LiveTranslationOverlay` was
  given `Modifier.padding(horizontal = (-16).dp)` to bleed past the parent
  Column's inset, but Compose's padding modifier rejects negative values and
  throws `IllegalArgumentException: Padding must be non-negative` when the
  modifier is *constructed* — so every composition of MainScreen died. Present
  since 6b8d717, shipped in **3.1.15 (67)** and **3.1.16 (68)**. Replaced with
  the supported idiom: a custom `layout` that measures wider and places itself
  back by the inset, reporting the original width so siblings are unaffected.
  Anyone on 3.1.15/3.1.16 should update.

### Added
- **Emergency / SOS beacons — the life-safety path is live.** `emergency.rs`
  had shipped as dead code since it was written: full codec, beacon cadence
  and man-down state machine with 22 passing tests, but no JNI binding and no
  UI, so pressing anything produced no wire frame. Now wired end to end.
  - Long-press "HOLD FOR SOS" on the radio screen raises a beacon (long-press
    only — a tap-to-fire distress control beside a 240dp PTT target would
    misfire constantly). Re-broadcasts on the core-owned 5s cadence until
    stood down; "I'M OK" sends the one-shot clear.
  - Inbound beacons render as a full-width red card above everything else,
    with sender, kind, age, note and coordinates when present.
  - **Payloads are AEAD-sealed with the session key.** Control frames
    otherwise cross the relay in cleartext, so an attached GPS fix would have
    handed the relay operator a live location feed for whoever is in distress.
    With no session key the beacon still goes out — a distress call is not
    gated on key state — but without coordinates, and the receiver labels it
    "unverified sender".
  - 12 instrumented tests exercise the real JNI + sealing on-device; 5 unit
    tests guard the opcode space.

### Changed
- **Opcode registry unified in `core/src/protocol.rs`.** `emergency.rs` had
  self-allocated OP_MANDOWN=0x1B / OP_EMERGENCY_CLEAR=0x1C after checking only
  the Rust constants — but Kotlin's `ControlFrame` held a second, larger
  registry that already used 0x1B/0x1C for the hybrid PQC handshake. Wiring
  emergency as written would have routed a man-down beacon into
  `handleHybridInit`, parsing a life-safety frame as a key exchange. Man-down
  moved to 0x1D, clear to 0x1E, every opcode now lives in one file, and
  `all_opcodes_are_unique` (Rust) + `EmergencyOpcodeTest` (Kotlin) guard both
  halves. Nothing shipped at the colliding values, so there is no interop
  break.

## [3.1.16] (68) — 2026-08-08

### Fixed
- **x86_64 devices shipped three releases of stale native code.** The committed
  `jniLibs/x86_64/libsassytalkie.so` was last built 2026-07-26, but the Rust
  sources changed in 3.1.13, 3.1.14, and 3.1.15 (BT RFCOMM gate, RX priority,
  adaptive jitter, comm-mode stay-hot release). Only the arm64-v8a lib was
  rebuilt for those releases, so Chromebooks, x86 tablets, and every emulator
  ran 3.1.12-era audio/transport code while reporting 3.1.15. Both ABIs are
  now rebuilt from the same tree in one `cargo ndk` invocation.

### Changed
- Fresh native build of `libsassytalkie.so` for arm64-v8a + x86_64. No Kotlin
  or Rust source changes — this release exists to correct the shipped binary.

## [3.1.15] (67) — 2026-08-01

### Fixed
- **"Takes up a phone line" while service runs.** WalkieService no longer holds
  `AudioFocusRequest(USAGE_VOICE_COMMUNICATION)` for its whole lifetime; that
  told Android a voice call was in progress, snapped the volume rocker to
  `STREAM_VOICE_CALL`, and blocked conference-call add-line + normal dialer
  routing. Focus is now requested on the first inbound audio frame and
  abandoned after 5 s of silence (stay-hot window keeps back-to-back "copy?"
  bursts snappy).
- **Same for `MODE_IN_COMMUNICATION` on Moto/Xiaomi.** The Rust RX thread
  released `AudioTrack` + comm-mode only when the whole session ended;
  now releases after 5 s of silence and re-engages on the next burst,
  matching the Kotlin stay-hot window so the phone stays "free" between
  transmissions on quirked devices.
- **VPN/backpressure stall latency.** Cellular WS retry ceiling cut 64 ms →
  15 ms (`SEND_RETRY_MAX` 8→3, `SEND_RETRY_SLEEP_MS` 8→5). Outbound queue's
  drop-oldest policy still handles loss shaping; pump now moves on 4× faster
  when the socket buffer is chronically full.

### Changed
- **Adaptive jitter visible.** `AudioCache.status_json` now exposes
  `jitter_base_frames`, `jitter_adaptive_extra`, `jitter_effective_frames`,
  and `jitter_ewma_ms`. Diagnostics dump + debug overlay show
  `base+extra=effective, ewma=Xms` so you can see the controller reacting.
- **Adaptive controller test.** Unit test proves
  `note_live_arrival_jitter` climbs under sustained 60 ms gaps and decays
  back to 0 under steady 20 ms arrivals.

### Deferred
- **Real UDP transport.** Cloudflare Workers still has no WebTransport
  server termination ([workerd#6454](https://github.com/cloudflare/workerd/discussions/6454)),
  so #1 from the "remove jitter" plan is unshippable here. Real UDP requires
  either WebRTC data channels (Android + iOS + Tauri) or moving the relay
  off Workers to a host that speaks HTTP/3 — both need explicit sign-off.

## [3.1.14] — 2026-07-29

### Fixed
- **Relay soft backpressure.** Durable Object no longer hard-closes sockets on
  the first rate overshoot or a single `peer.send` failure — soft-drops excess
  frames and only closes after sustained abuse / consecutive send failures.
  Text JSON pings now refresh DO liveness; alarm arming left the audio hot path.
- **Silent OkHttp TX drops.** Cellular outbound pump retries when
  `WebSocket.send` returns false (buffer full); previously ignored → looked
  like ~30% relay packet loss under cellular backpressure.
- **Diagnostics panel.** RX pkt/s wired; RTT/HB age from liveness (incl. relay
  peers); queue/ws drop counters + local drop %; jitter prebuffer shown.

### Changed
- Live jitter default **5 frames (100 ms)** + adaptive boost from inter-arrival
  EWMA; longer reorder wait (60 ms) and drain age (35 ms); cellular queues
  256 frames; dual-path congestion skip at ~75% full.
- **Encryption:** no weakening — dual-path already encrypts once; AES-GCM kept.

## [3.1.13] (65) — 2026-07-27

### Fixed
- **Bluetooth silent TX.** Failover/connected/PTT now require an RFCOMM data
  link (BLE alone is control-plane). RFCOMM retry + “Linking Bluetooth…” UI;
  PTT refuses with a clear reason when no audio path is ready.
- **Minimized loudspeaker jitter.** FGS holds AudioFocus, renews WakeLock on
  inbound RX, and bumps jitter prebuffer while backgrounded.
- **Share “Open in SassyTalk”.** Viewer uses App Link → custom scheme →
  intent:// with paste fallback (worker deploy required for live page).

### Changed
- iOS `MARKETING_VERSION` aligned to **3.1.13** / build **65**.
- GitHub Actions **Build iOS** now runs on published releases so macOS
  runners can produce the matching iOS build automatically.

## [3.1.6] (58) — 2026-07-15

### Fixed
- **Permission-screen crash on notification deny.** POST_NOTIFICATIONS (and
  Bluetooth) are now optional: startup gates only on mic + camera, the results
  callback no longer auto-re-requests (a permanently-denied permission answered
  instantly, looping the request until ANR), and a permanently-denied core
  permission routes to the app's Settings page instead of a dead button.
- **Dead PTT button while roster shows peers.** The on-screen PTT now falls
  back to the native IP pipeline when `PttCoordinator` is absent (Bluetooth
  off/unpermitted or entitlement not yet cached at init) — the same fallback
  the notification-shade toggle and hardware PTT already had. BT transport
  init also retries on entitlement unlock and Main-screen mount instead of
  being skipped once per session, and a rejected press now explains itself on
  the hint line instead of eating the touch.
- **Keyboard resize.** IME insets were applied twice (root `safeDrawing` +
  per-screen `imePadding`), shifting content by 2x the keyboard height; the
  root now excludes IME and `windowSoftInputMode="adjustResize"` pins the
  behavior across OEM defaults.
- **QR session screen.** Continue renders directly above the generated QR
  (was: below the share buttons inside a scrolling column — off-screen on
  phones), the inner scroll is gone, and the duplicate Active Session card is
  suppressed while the generated QR is on screen.
- **Paywall promo/license entry hidden by keyboard.** Both gate screens now
  scroll and imePadding so the code field rides above the IME (typed text was
  invisible under the keyboard); typed text is white on a filled container
  with a teal cursor for contrast.
- **Session crypto wiped by back-navigation.** The radio screen's back arrow
  called native `disconnect()`, which nulls the transport's AEAD session —
  re-entering via Continue then rejected every PTT press ("Authenticate via
  QR first") while presence still showed peers. Back is now pure navigation
  (End Session remains the hard teardown), and Continue re-arms crypto from
  the persisted channel session if a wipe already happened.
- **Debug builds re-locked onto the paywall.** `refresh()` lacked the debug
  entitlement bypass `isUnlockedCached` has, so the silent post-startup
  reconciliation flipped dev installs onto the gate a beat after launch.

### Added
- **Invite links inside the session.** The radio screen's Session QR dialog
  now has the same Copy Link / Share Link actions as the Auth screen — no
  more backing out of the session to mint an invite.

## [3.1.5] (57) — 2026-07-14

### Added
- **In-app diagnostics panel.** Settings toggle shows live relay room, cellular
  stats, peer counts, and copyable debug dump for remote join troubleshooting.

### Fixed
- **Remote invite links.** `sassytalk://` deep links, https invite URL import,
  and Enter Code tab paste fallback; screenshots allowed on auth/QR screens.
- **Relay join stability.** Disabled auto PQC on relay peers; zombie socket and
  transport-steal fixes; same-name self-echo no longer drops peer audio.

### Changed
- Fresh native rebuild (`libsassytalkie.so`) from `main` merge.

## [3.1.1] (52) — 2026-07-07

### Added
- **Play paywall promo redemption.** Friends & family can enter a promo code
  on the Play build paywall (relay `/license/promo`) without a Google Play
  purchase. Receipt refresh mirrors the direct-license offline model.

## [3.1.0] (51) — 2026-07-07

### Added
- **Picture-in-picture.** Leaving the main radio screen while connected
  auto-enters PiP with channel, transport, and TX/RX status.
- **Efficient QR rendering.** Shared `QrBitmap` utility generates at display
  size with bulk pixel writes instead of oversized `setPixel` loops.

### Changed
- **Edge-to-edge (Android 15).** API 35 theme disables contrast scrims,
  cutout mode is `always`, navigation bar uses dark icons, and insets are
  applied once at the activity root (no double-padding on child screens).
- **Predictive back** enabled for Android 13+.
- Removed dead legacy XML layout, unused drawables, and WalkieService
  network-type polling (badge was removed earlier).
- Profile and auth screens use `imePadding()` for keyboard overlap.
- PiP overlay live-updates channel/transport; auto-enter enabled on Android 12+.
- End-session and entitlement refresh use coordinator-safe threading.
- **Android 12+ splash screen** with branded slate background on cold start.
- Removed unused AppCompat/Material/ConstraintLayout dependencies (~legacy XML).

## [3.0.2] (50) — 2026-07-07

### Fixed
- **Paywall infinite loading.** Play billing catalog load now times out after
  15s, surfaces errors when the unlock product is missing or Play is
  unavailable, and offers Retry / Restore instead of a stuck "Loading…" button.

## [3.0.1] (49) — 2026-07-07

### Fixed
- **PTT orchestration.** All transmit paths (on-screen, notification shade,
  hardware key, Bluetooth media button) now route through `PttCoordinator` so
  BLE wake, RFCOMM pump, and reach watchdog run consistently.
- **"Not reaching peer" false alarm.** Main screen now uses the watchdog's
  `peerReachFailed` signal instead of an inverted reach indicator.
- **Users tab offline labels.** Registry peers without heartbeats yet show
  "On channel"; "Out of contact" only when liveness tracking confirms STALE.
- **Relay WebSocket leak.** Reconnecting cellular relay tears down the
  previous client before opening a new one.
- **Peer registry eviction.** Peers are removed from the user registry when
  they leave the channel.
- **UI polish.** Centralized cache-status polling, QR generation off the main
  thread, fixed snackbar overlay layout, hold-vs-tap PTT hint text, and
  deduplicated incoming-audio vs cache strip display.

## [3.0.0] (48) — 2026-07-07

### Added
- **Transport Advisor.** The app now scores available encrypted audio planes
  (WiFi multicast, Cloudflare relay, Bluetooth) and tells you which path is
  active and whether a better one is reachable. When cellular is down, it
  confirms Bluetooth fallback; when WiFi returns, it advises switching for
  lower latency. Advisories appear inline on the main screen and as toasts on
  meaningful path changes.
- **Active audio-plane badge.** Connection status now shows the encrypted PTT
  transport plane (not just the OS network type), color-coded: green = WiFi,
  orange = relay, cyan = Bluetooth.

### Changed
- Consolidates the v2.9.0 paywall (Play IAP + direct license key) with the
  full multi-transport encrypted PTT stack into the shipping 3.0 release.

## [2.9.0] (47) — 2026-07-03

### Added
- **Distribution flavors.** The app now builds as two variants with identical
  features and the same `applicationId`:
  - **Play** — free install with a one-time in-app unlock
    (`sassytalkie_unlock`) through Google Play Billing. Purchases restore
    automatically on reinstall or a second device; refunds revoke on the next
    online launch.
  - **Direct** (website APK) — unlocks with a license key or promo code.
    One license covers up to 3 devices; activation issues a 30-day offline
    receipt that silently renews whenever the app is online, so off-grid use
    keeps working.
- **License service** on the relay worker (`/license/*`): activation,
  revalidation, device deactivation, plus operator endpoints for issuing and
  revoking keys. Keys and device ids are stored only as salted HMACs — the
  server never persists a raw key. Keys carry 100 bits of CSPRNG entropy.
- **Promo codes**: shareable codes with redemption caps and optional expiry,
  entered in the same activation field. Device-bound and idempotent — a
  re-entry refreshes the unlock instead of consuming another redemption.
- **Verified App Links**: `assetlinks.json` now serves the release signing
  cert, so `https://relay.sassyconsultingllc.com/v/…` invite links open the
  sideloaded app directly instead of the browser landing page.

### Changed
- Invite deep-links imported while the app is locked now hold at the unlock
  screen (the session still imports and is live immediately after unlock).
- **Edge-to-edge display** using the modern API: content draws full-bleed
  behind transparent system bars with proper inset handling (fixes the Play
  Console "deprecated edge-to-edge APIs" and "may not display for all users"
  advisories on Android 15+).
- **Rotation and large screens**: the portrait lock is gone — the app now
  rotates and resizes on tablets, foldables, and split-screen. A live session
  (audio engine, transport, PTT) survives rotation without interruption.
- Release artifacts are flavor-qualified: website APK =
  `app-direct-release.apk`, Play AAB = `app-play-release.aab`; CI and the
  ship pipeline updated to match.

### Security
- Entitlement state lives in Android-Keystore-encrypted storage, same as
  session keys.
- License endpoints fail closed when server secrets are unconfigured.

## [2.8.1] (46) — 2026-06-25

### Added
- **Cross-platform invite links.** `https://relay…/v/<id>#<key>` now imports
  on Android, iOS, and desktop. The decryption key rides in the URL fragment
  and never reaches the server; the shared Rust core performs one audited
  AES-256-GCM open on every platform (byte-parity proven against Android's
  Java encrypter with an independent known-answer vector).
- Browser landing page for recipients without the app (`/v/<id>`): open-app /
  install chooser that resolves the key entirely client-side.
- `/.well-known/assetlinks.json` and `apple-app-site-association` served from
  the relay so tapped invites can open the app directly (Universal/App Links).
- Desktop: paste an invite link straight into the join field — auto-detected
  vs raw QR JSON. iOS: `onOpenURL` handler + associated-domains entitlement.

### Fixed
- Android share-link generation aligned to the worker `/share` contract —
  fixes the "no token" copy-link failure and dead invite links.

## [2.7.6] (45) — 2026-06-23

Baseline for this changelog: 16 KB page-size support, hybrid post-quantum
key exchange (X25519 + ML-KEM) with auto-upgrade on 2-party sessions,
WiFi → relay → Bluetooth transport fallback with auto-recovery, sealed-sender
blinding, group mix-mode, live transcription feed. Earlier history lives in
the git log.
