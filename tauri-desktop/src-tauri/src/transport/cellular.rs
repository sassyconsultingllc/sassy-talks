// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-B2ZMVUYARSD5
/// Cellular Transport — native WebSocket relay client (desktop)
///
/// Lets the desktop client join an Android session over the internet via the
/// Cloudflare Durable Object relay (`relay.sassyconsultingllc.com`).
///
/// ## Why this is not a copy of the Android module
/// On Android, `cellular_transport.rs` is only a thread-safe queue bridge —
/// the actual WebSocket is owned by Kotlin/OkHttp, which polls/pushes the
/// queues over JNI. The desktop has no Kotlin layer, so this module owns the
/// socket natively (tokio-tungstenite) and drives the full lifecycle: token
/// fetch, dial, read/write pumps, heartbeats, and reconnect.
///
/// ## Wire compatibility with Android (the whole point)
/// The relay is a blind forwarder; it never decrypts. To interoperate with an
/// Android phone in the same room, every byte on the wire must match what the
/// phone produces:
///   - **Keying**: the QR carries a random 32-byte AES key. Both peers load it
///     as a PSK (`sassytalkie_core::crypto::CryptoSession::from_psk`). The relay
///     room id is the QR's `session_id`.
///   - **Audio frame**: `CryptoSession::encrypt(core::wire::pack_wire_frame(..))`
///     → `nonce(12) || ct || tag(16)`, sent as a single binary WS message. The
///     plaintext under the seal is the SHARED wire frame (channel/sender/name/ts
///     header + opus), byte-identical to what the Android phone pushes onto the
///     relay. RX decrypts then `unpack_wire_frame` to recover the Opus.
///   - **Control frames**: opcode `0x10..=0x1F` with a valid TLV length are
///     non-audio (heartbeat, PTT markers, partner-offline, replay). They are
///     skipped on the audio path, exactly as the Kotlin client does.
///   - **Liveness**: the relay sweeps any socket idle > 8 s. Any binary frame
///     refreshes liveness, so we emit a 2 s heartbeat (`OP_HEARTBEAT`) to stay
///     attached while idle and to show up in peers' liveness trackers.
///
/// The public surface deliberately mirrors the UDP `TransportManager`
/// (`send_audio` + `take_audio_receiver` yielding decrypted Opus) so the
/// existing TX/RX threads in `lib.rs` drive either transport with one branch.
///
/// Copyright 2025 Sassy Consulting LLC. All rights reserved.
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use futures_util::{SinkExt, StreamExt};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::header::{HeaderValue, AUTHORIZATION};
use tokio_tungstenite::tungstenite::{Error as WsError, Message};
use tokio_tungstenite::{connect_async_tls_with_config, Connector};
use tracing::{debug, info, warn};

use sassytalkie_core::crypto::CryptoSession;
use sassytalkie_core::floor::{self as floor_policy, FloorState};
use sassytalkie_core::wire;

use super::control;
use super::control_plane::{ControlAction, ControlPlane};
use super::{realtime_channel, RealtimeReceiver, RealtimeSender};

/// Relay WebSocket base (scheme + host). Path (`/ws`, `/auth`) appended per call.
pub const RELAY_WS_BASE: &str = "wss://relay.sassyconsultingllc.com";

/// Reconnect forever on transient failures, with exponential delay capped at
/// one minute. Authentication/configuration failures are terminal.
const RECONNECT_BASE_MS: u64 = 3_000;
const RECONNECT_CAP_MS: u64 = 60_000;
const RELAY_OUTBOUND_CAPACITY: usize = 32;
const RELAY_INBOUND_CAPACITY: usize = 64;
const RELAY_FRAME_MAX_AGE: Duration = Duration::from_millis(250);

/// Heartbeat cadence. Must be < the relay's 8 s staleness window so an idle
/// (not actively talking) desktop peer is never swept.
const HEARTBEAT_INTERVAL_SECS: u64 = 2;

/// Connection state, surfaced to the UI/status.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum CellularState {
    Disconnected = 0,
    Connecting = 1,
    Connected = 2,
    Error = 3,
}

impl CellularState {
    fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Connecting,
            2 => Self::Connected,
            3 => Self::Error,
            _ => Self::Disconnected,
        }
    }
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Disconnected => "disconnected",
            Self::Connecting => "connecting",
            Self::Connected => "connected",
            Self::Error => "error",
        }
    }
}

/// Static configuration for a cellular session.
#[derive(Debug, Clone)]
pub struct CellularConfig {
    /// Relay room id = the QR session_id (8..=64 chars, validated by the relay).
    pub room_id: String,
    /// Human-readable device name (shown to peers; appended as `device=`).
    pub device_name: String,
    /// Stable per-install peer id (appended as `peer=`; lets the relay map this
    /// WS to a /presence row so it can skip FCM wake pushes while we're online).
    pub peer_id: String,
}

/// Native WebSocket relay client.
pub struct CellularTransport {
    config: CellularConfig,

    /// Shared session cipher (PSK from the QR). One instance serves both
    /// directions: `encrypt` advances our nonce counter; `decrypt` reads the
    /// nonce from the incoming frame and never touches our counter.
    crypto: Arc<Mutex<CryptoSession>>,

    /// Outbound: `send_audio()` pushes ready-to-send wire frames here; the
    /// write pump forwards them to the socket.
    outbound_tx: RealtimeSender<Vec<u8>>,
    outbound_rx: Mutex<Option<RealtimeReceiver<Vec<u8>>>>,

    /// Inbound: the read loop pushes DECRYPTED Opus frames here; the caller
    /// drains them via `take_audio_receiver()` (mirrors UDP transport).
    inbound_tx: RealtimeSender<super::AudioFrame>,
    inbound_rx: Mutex<Option<RealtimeReceiver<super::AudioFrame>>>,

    /// Lifecycle flag. `false` tears down the supervisor + pumps.
    running: AtomicBool,
    state: AtomicU8,

    /// Current channel, stamped into every outbound core::wire frame so the relay
    /// payload matches the Android phone byte-for-byte. Synced via `set_channel`.
    current_channel: AtomicU8,

    /// Heartbeat identity — epoch fixed per session, seq monotonic.
    session_epoch: u64,
    heartbeat_seq: AtomicU32,

    /// Stats (best-effort, relaxed).
    packets_sent: AtomicU32,
    packets_received: AtomicU32,

    /// After the first successful dial, reconnects ask the relay to replay the
    /// gap they missed (`since=`, see `core::protocol::catchup_since_ms`).
    has_completed_handshake: AtomicBool,
    /// Wall-clock ms the socket was last known alive (dial or inbound frame).
    last_alive_ms: AtomicU64,

    /// Floor occupancy shared with the UI (`core::floor`, same as iOS).
    floor: Arc<FloorState>,
    /// We hold an open floor claim (PTT_START_V2 sent, STOP not yet sent).
    local_tx: AtomicBool,
    /// Set when another radio wins arbitration mid-transmission; the TX loop
    /// takes it and stops. Mirrors Android handlePttStartV2 → onPttReleased.
    preempted: AtomicBool,
    /// Audio frames sent this session: PTT_START/STOP sequence numbers, which
    /// Android's "Delivered" tick matches against our EOT_ACKs.
    tx_seq: AtomicU32,

    control: ControlPlane,
}

impl CellularTransport {
    /// Build a transport from config + the session cipher (PSK). Not connected
    /// until `connect()` is awaited.
    pub fn new(config: CellularConfig, crypto: CryptoSession, psk: [u8; 32]) -> Arc<Self> {
        let (outbound_tx, outbound_rx) =
            realtime_channel(RELAY_OUTBOUND_CAPACITY, RELAY_FRAME_MAX_AGE);
        let (inbound_tx, inbound_rx) =
            realtime_channel(RELAY_INBOUND_CAPACITY, RELAY_FRAME_MAX_AGE);
        let session_epoch = control::new_session_epoch();
        let control = ControlPlane::new();
        control.install_psk(psk, &config.room_id, &config.peer_id, session_epoch);
        Arc::new(Self {
            config,
            crypto: Arc::new(Mutex::new(crypto)),
            outbound_tx,
            outbound_rx: Mutex::new(Some(outbound_rx)),
            inbound_tx,
            inbound_rx: Mutex::new(Some(inbound_rx)),
            running: AtomicBool::new(false),
            state: AtomicU8::new(CellularState::Disconnected as u8),
            current_channel: AtomicU8::new(1),
            session_epoch,
            heartbeat_seq: AtomicU32::new(0),
            packets_sent: AtomicU32::new(0),
            packets_received: AtomicU32::new(0),
            has_completed_handshake: AtomicBool::new(false),
            last_alive_ms: AtomicU64::new(0),
            floor: Arc::new(FloorState::new()),
            local_tx: AtomicBool::new(false),
            preempted: AtomicBool::new(false),
            tx_seq: AtomicU32::new(0),
            control,
        })
    }

    // ── Floor control (OP_PTT_START_V2 / OP_PTT_STOP_V2) ──────────────────
    //
    // The desktop used to transmit without ever claiming or checking the
    // floor: it keyed over Android/iOS talkers (neither side yielded) and,
    // never sending PTT_STOP_V2, left every peer waiting out the 1.5 s stale
    // hold after each desktop transmission instead of the 300 ms drain.

    /// Shared floor state (owner, holds, last rejection reason).
    pub fn floor(&self) -> &Arc<FloorState> {
        &self.floor
    }

    /// Claim the floor before transmitting. Refuses while another radio holds
    /// it (unless `emergency`); otherwise sends an authenticated PTT_START_V2
    /// so every peer runs the same arbitration.
    pub fn floor_request(&self, emergency: bool) -> Result<(), &'static str> {
        let now = unix_now_ms();
        self.floor.set_self_emergency(emergency);
        if self.floor.should_block_local(now) {
            // Returned to the caller (shown as the PTT error); not also queued
            // as a notice, or the UI would show it twice.
            return Err(floor_policy::REJECT_CHANNEL_BUSY);
        }
        self.floor.clear_reject_reason();
        self.preempted.store(false, Ordering::SeqCst);
        let start_seq = self.tx_seq.load(Ordering::SeqCst).wrapping_add(1);
        let inner = sassytalkie_core::ptt_frames::encode_ptt_start_v2(
            self.session_epoch,
            start_seq,
            emergency,
        );
        self.send_control(&inner, now);
        self.local_tx.store(true, Ordering::SeqCst);
        Ok(())
    }

    /// Close our floor claim (PTT release, preemption, or teardown). No-op if
    /// we hold no claim.
    pub fn floor_release(&self) {
        if !self.local_tx.swap(false, Ordering::SeqCst) {
            return;
        }
        let inner = sassytalkie_core::ptt_frames::encode_ptt_stop_v2(
            self.session_epoch,
            self.tx_seq.load(Ordering::SeqCst),
        );
        self.send_control(&inner, unix_now_ms());
    }

    /// True once if another radio took the floor from us since the last call.
    pub fn take_preempted(&self) -> bool {
        self.preempted.swap(false, Ordering::SeqCst)
    }

    fn send_control(&self, inner: &[u8], now_ms: u64) {
        match self.control.seal(inner, now_ms) {
            Some(sealed) => {
                let _ = self.outbound_tx.try_send(sealed);
            }
            None => warn!("Cellular: floor frame not sent — no authenticated control context"),
        }
    }

    fn on_floor_start(&self, sender: &str, start: sassytalkie_core::ptt_frames::PttStart) {
        let now = unix_now_ms();
        if self.local_tx.load(Ordering::SeqCst) {
            let remote_wins = floor_policy::remote_wins(
                self.session_epoch,
                self.floor.self_emergency(),
                start.epoch,
                start.emergency,
                &self.config.peer_id,
                sender,
            );
            if !remote_wins {
                info!("Cellular: concurrent floor request from {sender} denied by arbitration");
                return;
            }
            info!(
                "Cellular: floor preempted by {sender} (emergency={})",
                start.emergency
            );
            self.floor.set_reject_reason(floor_policy::REJECT_PREEMPTED);
            self.preempted.store(true, Ordering::SeqCst);
            self.floor_release();
        }
        self.floor.hold(sender, floor_policy::STALE_HOLD_MS, now);
    }

    fn on_floor_stop(self: &Arc<Self>, sender: &str, stop: sassytalkie_core::ptt_frames::PttStop) {
        self.floor.release_after_drain(sender, unix_now_ms());
        // EOT_ACK after the jitter-buffer drain window, like Android
        // handlePttStopV2: drives the sender's "Delivered" tick.
        let this = Arc::clone(self);
        let ack = sassytalkie_core::ptt_frames::encode_eot_ack(stop.epoch, stop.end_seq);
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(floor_policy::DRAIN_HOLD_MS)).await;
            this.send_control(&ack, unix_now_ms());
        });
    }

    /// Connect to the relay. Awaits the FIRST dial so auth/connect failures are
    /// surfaced to the caller, then spawns a supervisor that runs the I/O pumps
    /// and reconnects with backoff until `stop()`.
    pub async fn connect(self: &Arc<Self>) -> Result<(), String> {
        if self.running.swap(true, Ordering::SeqCst) {
            return Ok(()); // already running
        }
        self.set_state(CellularState::Connecting);

        let stream = match self.dial().await {
            Ok(s) => s,
            Err(e) => {
                self.set_state(CellularState::Error);
                self.running.store(false, Ordering::SeqCst);
                return Err(e.to_string());
            }
        };
        self.set_state(CellularState::Connected);
        info!(
            "Cellular: connected to room ({} chars)",
            self.config.room_id.len()
        );

        // Take the outbound receiver once; the supervisor owns it across
        // reconnects so buffered frames survive a socket drop.
        let out_rx = self
            .outbound_rx
            .lock()
            .unwrap()
            .take()
            .ok_or_else(|| "outbound receiver already taken".to_string())?;

        let me = Arc::clone(self);
        tokio::spawn(async move { me.supervise(stream, out_rx).await });
        Ok(())
    }

    /// Run the first session, then reconnect with capped backoff while running.
    async fn supervise(self: Arc<Self>, first: WsStream, mut out_rx: RealtimeReceiver<Vec<u8>>) {
        self.clone().run_io(first, &mut out_rx).await;
        self.set_state(CellularState::Disconnected);

        let mut attempt: u32 = 0;
        while self.running.load(Ordering::Relaxed) {
            attempt = attempt.saturating_add(1);
            let delay = reconnect_delay_ms(attempt);
            debug!("Cellular: reconnect attempt {} in {} ms", attempt, delay);
            tokio::time::sleep(Duration::from_millis(delay)).await;
            if !self.running.load(Ordering::Relaxed) {
                break;
            }
            self.set_state(CellularState::Connecting);
            match self.dial().await {
                Ok(stream) => {
                    attempt = 0;
                    self.set_state(CellularState::Connected);
                    info!(
                        "Cellular: reconnected to room ({} chars)",
                        self.config.room_id.len()
                    );
                    self.clone().run_io(stream, &mut out_rx).await;
                    self.set_state(CellularState::Disconnected);
                }
                Err(e) => {
                    if e.is_terminal() {
                        self.set_state(CellularState::Error);
                        self.running.store(false, Ordering::SeqCst);
                        warn!("Cellular: terminal authentication failure: {}", e);
                        break;
                    }
                    self.set_state(CellularState::Disconnected);
                    warn!("Cellular: transient reconnect failure: {}", e);
                }
            }
        }
        self.set_state(CellularState::Disconnected);
        debug!("Cellular: supervisor exited");
    }

    /// Fetch a capability token, then open the authenticated WebSocket.
    /// Token travels in Authorization (not the query string) so it stays out
    /// of access logs; ?token= remains accepted by the worker for old clients.
    async fn dial(&self) -> Result<WsStream, DialError> {
        let token = self.fetch_token().await?;
        let mut url = format!(
            "{}/ws?room={}&device={}&peer={}&client_id={}",
            RELAY_WS_BASE,
            urlencode(&self.config.room_id),
            urlencode(&self.config.device_name),
            urlencode(&self.config.peer_id),
            uuid::Uuid::new_v4(),
        );
        if self.has_completed_handshake.load(Ordering::Relaxed) {
            // Only the gap we missed; catchup=1 replayed the whole ~30 s window
            // (already-heard audio + stale control) on every reconnect.
            if let Some(since) = sassytalkie_core::protocol::catchup_since_ms(
                self.last_alive_ms.load(Ordering::Relaxed),
                unix_now_ms(),
            ) {
                url.push_str(&format!("&since={since}"));
            }
        }
        let mut request = url
            .into_client_request()
            .map_err(|e| DialError::TerminalAuth(format!("ws request: {e}")))?;
        let bearer = format!("Bearer {token}");
        request.headers_mut().insert(
            AUTHORIZATION,
            HeaderValue::from_str(&bearer)
                .map_err(|e| DialError::TerminalAuth(format!("auth header: {e}")))?,
        );
        let tls = super::tls_pinning::client_config()
            .map_err(|e| DialError::TerminalAuth(format!("tls config: {e}")))?;
        let connector = Connector::Rustls(std::sync::Arc::new(tls));
        let (stream, _resp) = connect_async_tls_with_config(request, None, false, Some(connector))
            .await
            .map_err(|e| match &e {
                WsError::Http(response) if is_terminal_http_status(response.status().as_u16()) => {
                    DialError::TerminalAuth(format!("ws upgrade http {}", response.status()))
                }
                _ => DialError::Retryable(format!("ws connect failed: {}", e)),
            })?;
        self.has_completed_handshake.store(true, Ordering::Relaxed);
        self.last_alive_ms.store(unix_now_ms(), Ordering::Relaxed);
        Ok(stream)
    }

    /// GET the HMAC token from `/auth?room=&peer=` (required when the relay has
    /// AUTH_SECRET set, which production does). peer= is always sent when we
    /// have a peer id (this client always does).
    async fn fetch_token(&self) -> Result<String, DialError> {
        let auth_url = format!(
            "{}/auth?room={}&peer={}",
            https_base(),
            urlencode(&self.config.room_id),
            urlencode(&self.config.peer_id),
        );
        let tls = super::tls_pinning::client_config()
            .map_err(|e| DialError::Retryable(format!("tls config: {e}")))?;
        let client = reqwest::Client::builder()
            .use_preconfigured_tls(tls)
            .build()
            .map_err(|e| DialError::Retryable(format!("http client: {e}")))?;
        let resp = client
            .get(&auth_url)
            .send()
            .await
            .map_err(|e| DialError::Retryable(format!("auth request failed: {}", e)))?;
        if !resp.status().is_success() {
            let status = resp.status().as_u16();
            return Err(if is_terminal_http_status(status) {
                DialError::TerminalAuth(format!("auth http {}", status))
            } else {
                DialError::Retryable(format!("auth http {}", status))
            });
        }
        let body: serde_json::Value = resp
            .json()
            .await
            .map_err(|e| DialError::TerminalAuth(format!("auth body parse failed: {}", e)))?;
        body.get("token")
            .and_then(|t| t.as_str())
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .ok_or_else(|| DialError::TerminalAuth("auth token missing".to_string()))
    }

    /// Drive one connected socket: forward outbound frames, emit heartbeats,
    /// and decrypt inbound audio. Returns when the socket closes or errors.
    async fn run_io(self: Arc<Self>, stream: WsStream, out_rx: &mut RealtimeReceiver<Vec<u8>>) {
        let (mut ws_tx, mut ws_rx) = stream.split();

        // Drop any frames that queued while disconnected — stale audio replayed
        // on reconnect is worse than a gap for a walkie.
        out_rx.discard_pending();

        let mut heartbeat = tokio::time::interval(Duration::from_secs(HEARTBEAT_INTERVAL_SECS));
        heartbeat.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

        loop {
            if !self.running.load(Ordering::Relaxed) {
                let _ = ws_tx.send(Message::Close(None)).await;
                break;
            }
            tokio::select! {
                // Outbound audio (already encrypted wire frames).
                maybe_frame = out_rx.recv() => {
                    match maybe_frame {
                        Some(frame) => {
                            if ws_tx.send(Message::Binary(frame)).await.is_err() {
                                warn!("Cellular: send failed; socket dropping");
                                break;
                            }
                        }
                        None => break, // outbound channel closed — transport gone
                    }
                }
                // Heartbeat keeps us off the relay's staleness sweeper.
                _ = heartbeat.tick() => {
                    let Some(frame) = self.encode_heartbeat() else {
                        warn!("Cellular: heartbeat blocked — no authenticated control context");
                        continue;
                    };
                    if ws_tx.send(Message::Binary(frame)).await.is_err() {
                        warn!("Cellular: heartbeat send failed; socket dropping");
                        break;
                    }
                }
                // Inbound.
                maybe_msg = ws_rx.next() => {
                    match maybe_msg {
                        Some(Ok(Message::Binary(bytes))) => self.handle_inbound(bytes),
                        Some(Ok(Message::Text(t))) => debug!("Cellular control: {}", t),
                        Some(Ok(Message::Close(frame))) => {
                            info!("Cellular: relay closed connection: {:?}", frame);
                            break;
                        }
                        // Ping/Pong are auto-handled by the stream; ignore.
                        Some(Ok(_)) => {}
                        Some(Err(e)) => {
                            warn!("Cellular: read error: {}", e);
                            break;
                        }
                        None => break, // stream ended
                    }
                }
            }
        }
    }

    /// Route an inbound binary frame: relay catch-up unwrapped first, then
    /// authenticated control, else audio.
    fn handle_inbound(self: &Arc<Self>, bytes: Vec<u8>) {
        let now_ms = unix_now_ms();
        self.last_alive_ms.store(now_ms, Ordering::Relaxed);
        // OP_REPLAY_FRAME is not a TLV and must be unwrapped before the AEAD
        // sees it. Only audio is caught up; replayed control is dropped.
        if let Some(inner) = sassytalkie_core::protocol::replay_inner(&bytes) {
            if sassytalkie_core::protocol::is_control_frame_shape(inner) {
                return;
            }
            if self.handle_audio(inner.to_vec()) {
                return;
            }
            // Did not open as catch-up: a live frame whose per-session nonce
            // prefix merely looks like a replay header. Fall through.
        }
        match self.control.handle_inbound(&bytes, now_ms, |session| {
            *self.crypto.lock().unwrap() = session;
        }) {
            ControlAction::NotControl => {}
            ControlAction::Ignore => return,
            ControlAction::Rejected { reason, opcode } => {
                warn!(
                    "Cellular: rejected control reason={} opcode={:#04x}",
                    reason, opcode
                );
                return;
            }
            ControlAction::Heartbeat | ControlAction::InstalledPq => {
                return;
            }
            ControlAction::Emergency {
                sender,
                opcode,
                payload,
            } => {
                use sassytalkie_core::peer_emergency::PeerEmergencyEvent;
                let event = super::control_plane::peer_emergencies()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .on_frame(
                        &sender,
                        opcode,
                        &payload,
                        |p| self.crypto.lock().unwrap().decrypt(p).ok(),
                        now_ms,
                    );
                match event {
                    PeerEmergencyEvent::Raised(e) => {
                        warn!("Cellular: peer emergency raised kind={}", e.kind)
                    }
                    PeerEmergencyEvent::Cleared { .. } => info!("Cellular: peer emergency cleared"),
                    PeerEmergencyEvent::Rejected(why) => {
                        warn!("Cellular: peer emergency frame rejected reason={}", why)
                    }
                    PeerEmergencyEvent::Refreshed => {}
                }
                return;
            }
            ControlAction::FloorStart { sender, start } => {
                self.on_floor_start(&sender, start);
                return;
            }
            ControlAction::FloorStop { sender, stop } => {
                self.on_floor_stop(&sender, stop);
                return;
            }
            ControlAction::HybridOutbound(frame) => {
                let _ = self.outbound_tx.try_send(frame);
                return;
            }
        }
        self.handle_audio(bytes);
    }

    /// Decrypt a sealed audio frame (live or unwrapped catch-up) and queue it.
    /// Returns whether the frame authenticated under a session we hold.
    fn handle_audio(&self, bytes: Vec<u8>) -> bool {
        let plain = {
            let live = self.crypto.lock().unwrap().decrypt(&bytes);
            match live {
                Ok(pt) => pt,
                Err(_) => match self.control.try_decrypt_staged(&bytes) {
                    Some(pt) => {
                        if let Some(session) = self.control.promote_staged() {
                            *self.crypto.lock().unwrap() = session;
                        }
                        pt
                    }
                    None => {
                        debug!("Cellular: decrypt failed ({} bytes)", bytes.len());
                        return false;
                    }
                },
            }
        };
        match wire::unpack_wire_frame_detailed(&plain) {
            Ok(frame) => {
                if frame.sender_id == self.config.peer_id {
                    return true;
                }
                // An idle Android phone's presence beacon is audio too, but it
                // must not make the channel look busy.
                if floor_policy::audio_frame_takes_floor(frame.sequence) {
                    self.floor
                        .hold(&frame.sender_id, floor_policy::STALE_HOLD_MS, unix_now_ms());
                }
                self.packets_received.fetch_add(1, Ordering::Relaxed);
                let _ = self.inbound_tx.try_send(super::AudioFrame {
                    sender: frame.sender_id,
                    timestamp: frame.timestamp,
                    opus: frame.compressed,
                });
            }
            Err(e) => {
                debug!(
                    "Cellular: wire unpack failed ({} bytes): {}",
                    plain.len(),
                    e
                );
            }
        }
        true
    }

    /// Update the channel stamped into outbound wire frames (kept in sync with
    /// the UDP transport's channel by the caller).
    pub fn set_channel(&self, channel: u8) {
        self.current_channel.store(channel, Ordering::Relaxed);
    }

    fn encode_heartbeat(&self) -> Option<Vec<u8>> {
        let seq = self.heartbeat_seq.fetch_add(1, Ordering::Relaxed);
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        let presence = if self.local_tx.load(Ordering::Relaxed) {
            control::PresenceState::Speaking
        } else {
            control::PresenceState::Idle
        };
        self.control
            .encode_heartbeat_sealed(self.session_epoch, seq, now_ms, presence, 0)
    }

    /// Encrypt an Opus frame and queue it for the relay. Mirrors the UDP
    /// `TransportManager::send_audio` signature so the TX thread is transport-agnostic.
    pub fn send_audio(&self, opus: &[u8]) -> Result<(), String> {
        self.send_audio_at(opus, wire::now_ms())
    }

    /// Same as [send_audio] but stamps a caller-chosen timestamp so dual-path
    /// TX (relay + UDP) can share a key for cross-transport RX dedup.
    pub fn send_audio_at(&self, opus: &[u8], timestamp: u64) -> Result<(), String> {
        if self.state() != CellularState::Connected {
            return Err("cellular not connected".to_string());
        }
        let frame = wire::pack_wire_frame(
            self.current_channel.load(Ordering::Relaxed),
            wire::SUBCH_MAIN,
            &self.config.peer_id,
            &self.config.device_name,
            timestamp,
            opus,
        );
        let sealed = self
            .crypto
            .lock()
            .unwrap()
            .encrypt(&frame)
            .map_err(|e| format!("encrypt failed: {}", e))?;
        self.outbound_tx.try_send(sealed).map_err(str::to_string)?;
        self.packets_sent.fetch_add(1, Ordering::Relaxed);
        self.tx_seq.fetch_add(1, Ordering::Relaxed);
        Ok(())
    }

    /// Hand out the decrypted-Opus receiver (once). Mirrors UDP transport.
    pub fn take_audio_receiver(&self) -> Option<RealtimeReceiver<super::AudioFrame>> {
        self.inbound_rx.lock().unwrap().take()
    }

    /// Stop the transport: tears down the supervisor + pumps on next poll.
    pub fn stop(&self) {
        info!("Cellular: stopping");
        self.running.store(false, Ordering::SeqCst);
        self.set_state(CellularState::Disconnected);
        self.control.clear();
    }

    pub fn state(&self) -> CellularState {
        CellularState::from_u8(self.state.load(Ordering::Relaxed))
    }

    pub fn room_id(&self) -> &str {
        &self.config.room_id
    }

    /// Stats as JSON (for diagnostics / status command).
    pub fn stats_json(&self) -> String {
        serde_json::json!({
            "state": self.state().as_str(),
            // Prefix only: the full room id is the relay join capability and
            // stats end up in diagnostics that users paste into chats.
            "room": self.config.room_id.chars().take(8).collect::<String>(),
            "sent": self.packets_sent.load(Ordering::Relaxed),
            "received": self.packets_received.load(Ordering::Relaxed),
            "outbound_queue": self.outbound_tx.metrics(),
            "inbound_queue": self.inbound_tx.metrics(),
        })
        .to_string()
    }

    fn set_state(&self, s: CellularState) {
        self.state.store(s as u8, Ordering::Relaxed);
    }
}

type WsStream =
    tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

#[derive(Debug)]
enum DialError {
    TerminalAuth(String),
    Retryable(String),
}

impl DialError {
    fn is_terminal(&self) -> bool {
        matches!(self, Self::TerminalAuth(_))
    }
}

impl std::fmt::Display for DialError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TerminalAuth(message) | Self::Retryable(message) => f.write_str(message),
        }
    }
}

fn is_terminal_http_status(status: u16) -> bool {
    (400..500).contains(&status) && status != 408 && status != 429
}

fn reconnect_delay_ms(attempt: u32) -> u64 {
    let shift = attempt.saturating_sub(1).min(31);
    RECONNECT_BASE_MS
        .saturating_mul(1_u64 << shift)
        .min(RECONNECT_CAP_MS)
}

/// HTTPS base for the `/auth` fetch — same host as the WS, http(s) scheme.
fn https_base() -> String {
    RELAY_WS_BASE
        .replacen("wss://", "https://", 1)
        .replacen("ws://", "http://", 1)
}

/// Is this a non-audio control frame? Shared with every other client via
/// `core::protocol::is_control_frame_shape` (opcode in 0x10..=0x20 AND a TLV
/// length that exactly accounts for the frame).
fn is_control_frame(b: &[u8]) -> bool {
    sassytalkie_core::protocol::is_control_frame_shape(b)
}

fn unix_now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

/// Minimal percent-encoding for query values (RFC 3986 unreserved set passes
/// through; everything else is %XX). Matches the Android client's encoder.
fn urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for &byte in s.as_bytes() {
        match byte {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char)
            }
            _ => out.push_str(&format!("%{:02X}", byte)),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use sassytalkie_core::crypto::generate_psk;

    #[test]
    fn control_frames_are_detected() {
        // Real heartbeat is a TLV control frame.
        let hb = control::encode_heartbeat(0xDEADBEEF, 1, 123, control::PresenceState::Idle, 0);
        assert!(is_control_frame(&hb), "heartbeat must classify as control");

        // PTT_START_V2 TLV.
        let ptt = control::encode_ptt_start_v2(0xABCD, 7, false);
        assert!(is_control_frame(&ptt));
    }

    #[test]
    fn audio_frames_are_not_control() {
        // An encrypted audio frame: nonce(12) || ct || tag. Exercise the real
        // cipher so the first byte / length distribution is realistic.
        let key = generate_psk();
        let mut cs = CryptoSession::from_psk(&key);
        for _ in 0..1000 {
            let frame = cs.encrypt(b"twenty-ms-opus-ish-payload-bytes").unwrap();
            assert!(
                !is_control_frame(&frame),
                "encrypted audio frame misclassified as control: first byte {:#04x}, len {}",
                frame[0],
                frame.len()
            );
        }
    }

    #[test]
    fn short_frames_are_not_control() {
        assert!(!is_control_frame(&[]));
        assert!(!is_control_frame(&[0x10]));
        assert!(!is_control_frame(&[0x10, 0x00]));
    }

    #[test]
    fn psk_frame_round_trips_through_two_sessions() {
        // Proves the wire frame one peer encrypts is decryptable by another
        // peer holding the same PSK — the interop contract with Android.
        let key = generate_psk();
        let mut tx = CryptoSession::from_psk(&key);
        let rx = CryptoSession::from_psk(&key);

        let opus = b"\x01\x02\x03 pretend opus frame";
        let frame = tx.encrypt(opus).unwrap();
        assert!(!is_control_frame(&frame));
        let recovered = rx.decrypt(&frame).unwrap();
        assert_eq!(&recovered, opus);
    }

    fn replay_wrap(original: &[u8]) -> Vec<u8> {
        let mut out = vec![sassytalkie_core::protocol::OP_REPLAY_FRAME, 0, 0];
        out.extend_from_slice(original);
        out
    }

    fn test_transport(key: [u8; 32]) -> Arc<CellularTransport> {
        CellularTransport::new(
            CellularConfig {
                room_id: "room-test-0001".into(),
                device_name: "desk".into(),
                peer_id: "desk-peer".into(),
            },
            CryptoSession::from_psk(&key),
            key,
        )
    }

    /// The 3.2.6 regression: reconnects asked for catch-up but the replay
    /// header went straight into the AEAD, so nothing replayed ever played.
    #[tokio::test]
    async fn replayed_audio_from_a_peer_decrypts_and_plays_once() {
        let key = generate_psk();
        let t = test_transport(key);
        let mut rx = t.take_audio_receiver().unwrap();

        let mut phone = CryptoSession::from_psk(&key);
        let wire = wire::pack_wire_frame(1, wire::SUBCH_MAIN, "phone", "Phone", 42, b"opus-bytes");
        let sealed = phone.encrypt(&wire).unwrap();

        t.handle_inbound(replay_wrap(&sealed));
        let frame = tokio::time::timeout(Duration::from_millis(200), rx.recv())
            .await
            .expect("replayed frame must reach the decoder")
            .unwrap();
        assert_eq!(frame.sender, "phone");
        assert_eq!(frame.opus, b"opus-bytes");

        // Heard live already → the same sealed frame replayed is rejected by
        // the AEAD replay window, not played twice.
        t.handle_inbound(replay_wrap(&sealed));
        assert!(tokio::time::timeout(Duration::from_millis(50), rx.recv())
            .await
            .is_err());
    }

    #[tokio::test]
    async fn replayed_control_and_own_audio_never_play() {
        let key = generate_psk();
        let t = test_transport(key);
        let mut rx = t.take_audio_receiver().unwrap();

        let ctrl = sassytalkie_core::protocol::encode_tlv(
            sassytalkie_core::protocol::OP_AUTHENTICATED,
            &[5u8; 40],
        );
        t.handle_inbound(replay_wrap(&ctrl));

        let mut me = CryptoSession::from_psk(&key);
        let own = wire::pack_wire_frame(1, wire::SUBCH_MAIN, "desk-peer", "desk", 7, b"mine");
        t.handle_inbound(replay_wrap(&me.encrypt(&own).unwrap()));

        assert!(tokio::time::timeout(Duration::from_millis(50), rx.recv())
            .await
            .is_err());
    }

    fn phone_control(key: [u8; 32], inner: &[u8]) -> Vec<u8> {
        sassytalkie_core::control_auth::ControlAuthCodec::new(key, "room-test-0001", "phone", 0x10)
            .unwrap()
            .seal(inner, unix_now_ms())
            .unwrap()
    }

    /// Opcodes of the sealed control frames the desktop queued for the relay.
    async fn sent_opcodes(key: [u8; 32], rx: &mut RealtimeReceiver<Vec<u8>>) -> Vec<u8> {
        let peer = sassytalkie_core::control_auth::ControlAuthCodec::new(
            key,
            "room-test-0001",
            "observer",
            0x20,
        )
        .unwrap();
        let mut ops = Vec::new();
        while let Ok(Some(frame)) = tokio::time::timeout(Duration::from_millis(20), rx.recv()).await
        {
            if let Some(v) = peer.open(&frame, unix_now_ms()) {
                ops.push(v.inner_frame[0]);
            }
        }
        ops
    }

    #[tokio::test]
    async fn desktop_refuses_ptt_while_another_radio_holds_the_floor() {
        let key = generate_psk();
        let t = test_transport(key);
        t.handle_inbound(phone_control(
            key,
            &sassytalkie_core::ptt_frames::encode_ptt_start_v2(0x10, 1, false),
        ));
        assert_eq!(
            t.floor_request(false),
            Err(floor_policy::REJECT_CHANNEL_BUSY)
        );
        // A local emergency is never blocked.
        assert!(t.floor_request(true).is_ok());
    }

    #[tokio::test]
    async fn inbound_audio_alone_locks_the_floor() {
        let key = generate_psk();
        let t = test_transport(key);
        let _rx = t.take_audio_receiver().unwrap();
        let mut phone = CryptoSession::from_psk(&key);
        let wire = wire::pack_wire_frame(1, wire::SUBCH_MAIN, "phone", "Phone", 1, b"opus");
        t.handle_inbound(phone.encrypt(&wire).unwrap());
        assert!(
            t.floor().is_held(unix_now_ms()),
            "lost PTT_START must not mean a free channel"
        );
    }

    /// Regression: an idle Android phone sends a one-frame silent presence
    /// beacon every ~10 s. Holding the floor on it refused about one desktop
    /// press in six with "Channel busy" while nobody was talking.
    #[tokio::test]
    async fn android_presence_beacon_does_not_lock_the_floor() {
        let key = generate_psk();
        let t = test_transport(key);
        let _rx = t.take_audio_receiver().unwrap();
        let mut phone = CryptoSession::from_psk(&key);
        let beacon =
            wire::pack_wire_frame_v2(1, wire::SUBCH_MAIN, "phone", "Phone", 9, 0, 1_000, b"opus");
        t.handle_inbound(phone.encrypt(&beacon).unwrap());
        assert!(!t.floor().is_held(unix_now_ms()));
        assert!(
            t.floor_request(false).is_ok(),
            "a beacon must not make the channel busy"
        );
        t.floor_release();

        let speech =
            wire::pack_wire_frame_v2(1, wire::SUBCH_MAIN, "phone", "Phone", 9, 1, 1_020, b"opus");
        t.handle_inbound(phone.encrypt(&speech).unwrap());
        assert!(t.floor().is_held(unix_now_ms()));
    }

    #[tokio::test]
    async fn emergency_start_preempts_and_desktop_sends_stop() {
        let key = generate_psk();
        let t = test_transport(key);
        let mut out = t.outbound_rx.lock().unwrap().take().unwrap();

        t.floor_request(false).unwrap();
        assert_eq!(
            sent_opcodes(key, &mut out).await,
            vec![sassytalkie_core::protocol::OP_PTT_START_V2]
        );

        t.handle_inbound(phone_control(
            key,
            &sassytalkie_core::ptt_frames::encode_ptt_start_v2(u64::MAX, 1, true),
        ));
        assert!(t.take_preempted(), "emergency always wins the floor");
        assert!(!t.take_preempted(), "one-shot");
        assert_eq!(
            sent_opcodes(key, &mut out).await,
            vec![sassytalkie_core::protocol::OP_PTT_STOP_V2]
        );
        assert_eq!(
            t.floor().take_reject_reason().as_deref(),
            Some(floor_policy::REJECT_PREEMPTED)
        );
        // Releasing again (the UI's PTT-up) sends nothing more.
        t.floor_release();
        assert!(sent_opcodes(key, &mut out).await.is_empty());
    }

    #[test]
    fn https_base_is_derived_from_ws_base() {
        assert_eq!(https_base(), "https://relay.sassyconsultingllc.com");
    }

    #[test]
    fn urlencode_passes_unreserved_and_escapes_space() {
        assert_eq!(urlencode("Brick 2.0"), "Brick%202.0");
        assert_eq!(urlencode("abc-_.~"), "abc-_.~");
    }

    #[test]
    fn reconnect_backoff_is_exponential_capped_and_indefinite() {
        assert_eq!(reconnect_delay_ms(1), 3_000);
        assert_eq!(reconnect_delay_ms(2), 6_000);
        assert_eq!(reconnect_delay_ms(5), 48_000);
        assert_eq!(reconnect_delay_ms(6), 60_000);
        assert_eq!(reconnect_delay_ms(10_000), 60_000);
    }

    #[test]
    fn terminal_auth_statuses_do_not_retry() {
        assert!(is_terminal_http_status(400));
        assert!(is_terminal_http_status(401));
        assert!(is_terminal_http_status(403));
        assert!(!is_terminal_http_status(408));
        assert!(!is_terminal_http_status(429));
        assert!(!is_terminal_http_status(500));
    }

    /// End-to-end functional check against the LIVE production relay: two
    /// clients sharing a PSK join the same room; a frame sent by A must arrive
    /// decrypted at B. Proves the whole path — /auth token, wss handshake,
    /// relay broadcast, control-frame skipping, PSK decrypt. Ignored by default
    /// (needs network + the live relay); run with:
    ///   cargo test -p sassy-talk --lib cellular::tests::live -- --ignored --nocapture
    #[tokio::test]
    #[ignore = "hits the live production relay; run explicitly with --ignored"]
    async fn live_two_client_loopback_through_relay() {
        use sassytalkie_core::session::SessionManager;

        // Host mints a session; joiner imports it — the real QR pairing flow.
        // Both end with the same PSK and the same room id (= session_id).
        let mut host = SessionManager::new("DesktopHost");
        let qr = host.generate_session_qr(1, 24, "LoopbackTest").unwrap();
        let host_crypto = host.get_crypto_for_channel(1).unwrap();
        let room_id = host.get_session_id(1).unwrap();

        let mut joiner = SessionManager::new("DesktopJoiner");
        let (_ch, joiner_crypto, _cohort) = joiner.import_session(&qr).unwrap();

        let host_psk: [u8; 32] = *host.get_psk_for_channel(1).unwrap();
        let joiner_psk: [u8; 32] = *joiner.get_psk_for_channel(_ch).unwrap();

        let a = CellularTransport::new(
            CellularConfig {
                room_id: room_id.clone(),
                device_name: "ClientA".into(),
                peer_id: "AAAA0001".into(),
            },
            host_crypto,
            host_psk,
        );
        let b = CellularTransport::new(
            CellularConfig {
                room_id: room_id.clone(),
                device_name: "ClientB".into(),
                peer_id: "BBBB0002".into(),
            },
            joiner_crypto,
            joiner_psk,
        );

        a.connect().await.expect("client A connect");
        b.connect().await.expect("client B connect");
        assert_eq!(a.state(), CellularState::Connected);
        assert_eq!(b.state(), CellularState::Connected);

        let mut b_rx = b.take_audio_receiver().expect("b receiver");

        // Let both sockets fully join the room before sending.
        tokio::time::sleep(Duration::from_millis(1500)).await;

        let payload = b"hello-from-A-opus-frame";
        a.send_audio(payload).expect("A send");

        let received = tokio::time::timeout(Duration::from_secs(5), b_rx.recv())
            .await
            .expect("timed out waiting for relayed frame")
            .expect("b receiver closed");

        assert_eq!(
            &received.opus, payload,
            "decrypted frame must match what A sent"
        );
        println!(
            "LIVE OK: room={} A→B {} bytes round-tripped through relay",
            room_id,
            received.opus.len()
        );

        a.stop();
        b.stop();
    }
}
