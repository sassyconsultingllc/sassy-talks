// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-SCNETVIZP24V
/// State Machine for iOS
///
/// Coordinates audio, codec, and transport
/// Similar to Android version but adapted for iOS
use crate::audio::{AudioEngine, AudioFrame, PlayoutHandle};
use crate::codec::{OpusDecoder, OpusEncoder};
use crate::floor::{
    FloorState, REJECT_CHANNEL_BUSY, REJECT_MAX_TX, REJECT_NOT_ENCRYPTED, REJECT_PREEMPTED,
};
use crate::transport::TransportManager;
use log::{error, info, warn};
use sassytalkie_core::floor as floor_policy;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;
use thiserror::Error;

#[derive(Error, Debug)]
pub enum StateError {
    #[error("Audio error: {0}")]
    AudioError(String),

    #[error("Codec error: {0}")]
    CodecError(String),

    #[error("Transport error: {0}")]
    TransportError(String),

    #[error("Invalid state transition")]
    InvalidStateTransition,

    #[error("Not connected")]
    NotConnected,

    #[error("Already transmitting")]
    AlreadyTransmitting,

    #[error("Channel busy")]
    ChannelBusy,

    #[error("Authenticate via QR first")]
    NotEncrypted,
}

/// Channels a session QR can carry (core `session::MAX_CHANNELS`). iOS used to
/// let the UI dial up to 99; frames on 9+ were dropped by every Android peer.
pub const MAX_CHANNEL: u8 = sassytalkie_core::session::MAX_CHANNELS as u8;

/// Most relay senders we keep an Opus decoder for at once. Opus decoders are
/// stateful per stream; sharing one across talkers garbled both.
const MAX_RELAY_DECODERS: usize = 16;

/// How often the RX thread retries the LAN multicast socket while it is down.
const LAN_RETRY_MS: u64 = 5_000;

/// Wire-frame sender id derived from the stable per-install id. Capped at the
/// wire limit (`wire::MAX_SENDER_ID_LEN`, 32): `pack_wire_frame` truncates a
/// longer id, and a truncated id no longer equals ours, so our own relay echo
/// would sail past the loopback check and play back to us.
pub fn sender_id_for_install(install_id: &str) -> String {
    let cleaned: String = install_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(sassytalkie_core::wire::MAX_SENDER_ID_LEN - 4)
        .collect::<String>()
        .to_ascii_lowercase();
    if cleaned.is_empty() {
        format!("ios-{:08x}", rand::random::<u32>())
    } else {
        format!("ios-{cleaned}")
    }
}

/// Display name for wire frames: trimmed, non-empty, within the wire limit on a
/// UTF-8 boundary.
fn clamp_device_name(name: &str) -> String {
    let name = name.trim();
    if name.is_empty() {
        return "iPhone".to_string();
    }
    let mut end = name.len().min(sassytalkie_core::wire::MAX_DEVICE_NAME_LEN);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    name[..end].to_string()
}

/// Application state
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum AppState {
    Idle,
    Connecting,
    Connected,
    Transmitting,
    Receiving,
    Error,
}

struct StagedHybridResponder {
    session: Option<crate::crypto::CryptoSession>,
    token: [u8; 32],
    staged_at_ms: u64,
}

/// State machine
pub struct StateMachine {
    // Current state
    state: Arc<Mutex<AppState>>,

    // Device info
    device_name: String,
    // Stable per-install sender id placed in every wire frame (<= 32 bytes).
    // Matches the role of android-native's sender_id; only needs to be a stable
    // UTF-8 string for receiver-side attribution/mixing.
    sender_id: String,

    // Current channel
    current_channel: Arc<AtomicU8>,

    // Core components
    audio: Arc<Mutex<AudioEngine>>,
    playout: PlayoutHandle,
    encoder: Arc<Mutex<OpusEncoder>>,
    /// One Opus decoder per relay sender (the LAN RX thread keeps its own map).
    relay_decoders: Arc<Mutex<HashMap<String, OpusDecoder>>>,
    transport: Arc<Mutex<TransportManager>>,

    // Control flags
    is_transmitting: Arc<AtomicBool>,
    should_stop_tx: Arc<AtomicBool>,
    should_stop_rx: Arc<AtomicBool>,

    // ── Crypto (shared core — parity with Android) ──
    // The LIVE AEAD session lives in the TransportManager — the single layer that
    // seals/opens every frame (whole-packet AES-256-GCM, mandatory: no session =>
    // TX refuses, RX drops). StateMachine only holds the handshake bootstrap state
    // below and installs agreed sessions into the transport via `install_session`.
    // The QR pre-shared key, kept so the hybrid PQC handshake can mix it in.
    psk: Arc<Mutex<Option<[u8; 32]>>>,
    // Pending path-(a) hybrid handshake (initiator side), between init & complete.
    pending_hybrid: Arc<Mutex<Option<crate::pqc::PskHybridInitiator>>>,
    // Responder session staged until authenticated OP_HYBRID_CONFIRM.
    staged_hybrid: Arc<Mutex<Option<StagedHybridResponder>>>,
    // Initiator session staged until authenticated OP_HYBRID_CONFIRM_ACK.
    staged_initiator: Arc<Mutex<Option<StagedHybridResponder>>>,
    // Pending classical X25519 key exchange, between init & complete.
    pending_key_exchange: Arc<Mutex<Option<crate::crypto::KeyExchange>>>,
    control: Arc<Mutex<Option<sassytalkie_core::control_auth::ControlAuthCodec>>>,
    /// Control sequence + replay window for this process. `session_epoch` never
    /// changes, so every codec `set_psk` builds must continue the same counter.
    control_state: Arc<sassytalkie_core::control_auth::ControlAuthState>,
    audit: Arc<Mutex<sassytalkie_core::audit::AuditChain>>,
    /// Active peer SOS / man-down incidents (DESKTOP-IOS-043). Swift polls
    /// `sassytalkie_peer_emergencies_json` and alerts on new entries.
    peer_emergencies: Arc<Mutex<sassytalkie_core::peer_emergency::PeerEmergencies>>,
    /// Replay guard for old authentic audio (CRYPTO-001), relay and LAN.
    audio_freshness: Arc<Mutex<sassytalkie_core::wire::AudioFreshness>>,
    enrollment_token: Arc<Mutex<Option<String>>>,

    // ── Relay (Cloudflare WebSocket) ──
    // The relay room id = the QR session_id, retained on import so the Swift
    // RelayClient can connect (`wss://…/ws?room=<id>…`). Heartbeat identity:
    // epoch fixed per process, seq monotonic — same shape as desktop/Android.
    room_id: Arc<Mutex<Option<String>>>,
    session_epoch: u64,
    heartbeat_seq: Arc<AtomicU32>,
    tx_seq: Arc<AtomicU32>,
    /// 3.2 floor occupancy — NOT the 400 ms UI LED. Shared policy with Android.
    floor: Arc<FloorState>,
    /// Wall-clock ms when the current local TX started; 0 if idle. Enforces
    /// `DEFAULT_MAX_TX_MS` (60 s) so a stuck PTT cannot talk forever.
    tx_started_ms: Arc<std::sync::atomic::AtomicU64>,
}

impl StateMachine {
    /// Create a state machine with a throwaway identity (tests, legacy init).
    pub fn new() -> Result<Self, StateError> {
        let device_id: u32 = rand::random();
        Self::with_identity(
            &format!("{device_id:08x}"),
            &format!("iPhone-{}", device_id % 10000),
        )
    }

    /// Create a state machine for this install. `install_id` is the stable
    /// per-install id Swift also sends as the relay/presence `peer=`; it used
    /// to be a fresh random value every launch, so Android saw a new radio
    /// after each relaunch and floor tie-breaks used a moving id.
    pub fn with_identity(install_id: &str, device_name: &str) -> Result<Self, StateError> {
        let device_name = clamp_device_name(device_name);
        let sender_id = sender_id_for_install(install_id);

        let audio = AudioEngine::new();
        let playout = audio.playout_handle();
        let encoder = OpusEncoder::new().map_err(|e| StateError::CodecError(e.to_string()))?;
        let transport =
            TransportManager::new().map_err(|e| StateError::TransportError(e.to_string()))?;

        // LAN multicast is optional. With no Wi-Fi, no Local Network permission
        // yet, or no multicast entitlement, the join fails — and that used to
        // fail init outright, leaving a relay-capable phone stuck on "Error".
        // The RX thread retries the socket every LAN_RETRY_MS.
        if let Err(e) = transport.start() {
            warn!("LAN multicast unavailable ({e}); relay-only until it comes up");
        }

        Ok(Self {
            state: Arc::new(Mutex::new(AppState::Idle)),
            device_name,
            sender_id,
            current_channel: Arc::new(AtomicU8::new(1)),
            audio: Arc::new(Mutex::new(audio)),
            playout,
            encoder: Arc::new(Mutex::new(encoder)),
            relay_decoders: Arc::new(Mutex::new(HashMap::new())),
            transport: Arc::new(Mutex::new(transport)),
            is_transmitting: Arc::new(AtomicBool::new(false)),
            should_stop_tx: Arc::new(AtomicBool::new(false)),
            should_stop_rx: Arc::new(AtomicBool::new(false)),
            psk: Arc::new(Mutex::new(None)),
            pending_hybrid: Arc::new(Mutex::new(None)),
            staged_hybrid: Arc::new(Mutex::new(None)),
            staged_initiator: Arc::new(Mutex::new(None)),
            pending_key_exchange: Arc::new(Mutex::new(None)),
            control: Arc::new(Mutex::new(None)),
            control_state: sassytalkie_core::control_auth::ControlAuthState::new(),
            audit: Arc::new(Mutex::new(sassytalkie_core::audit::AuditChain::default())),
            peer_emergencies: Arc::new(Mutex::new(
                sassytalkie_core::peer_emergency::PeerEmergencies::new(),
            )),
            audio_freshness: Arc::new(Mutex::new(sassytalkie_core::wire::AudioFreshness::new())),
            enrollment_token: Arc::new(Mutex::new(None)),
            room_id: Arc::new(Mutex::new(None)),
            session_epoch: {
                // Non-zero random epoch for this process (heartbeat identity).
                let v: u64 = rand::random();
                if v == 0 {
                    1
                } else {
                    v
                }
            },
            heartbeat_seq: Arc::new(AtomicU32::new(0)),
            tx_seq: Arc::new(AtomicU32::new(0)),
            floor: Arc::new(FloorState::new()),
            tx_started_ms: Arc::new(std::sync::atomic::AtomicU64::new(0)),
        })
    }

    /// Begin a classical X25519 key exchange. Returns our public key bytes to
    /// send to the peer; finish with `key_exchange_complete`.
    pub fn key_exchange_init(&self) -> Vec<u8> {
        let kx = crate::crypto::KeyExchange::new();
        let pubkey = kx.public_key_bytes().to_vec();
        *self.pending_key_exchange.lock().unwrap() = Some(kx);
        pubkey
    }

    /// Complete the classical key exchange with the peer's public key, installing
    /// the AEAD session. Returns false if there's no pending exchange.
    pub fn key_exchange_complete(&self, remote_pub: &[u8; 32]) -> bool {
        let kx = match self.pending_key_exchange.lock().unwrap().take() {
            Some(k) => k,
            None => return false,
        };
        match kx.complete(remote_pub) {
            Ok(session) => {
                self.install_session(session);
                info!("Crypto: X25519 session installed");
                true
            }
            Err(_) => false,
        }
    }

    // ── Crypto / key agreement (mirrors android-native's JNI crypto seam) ──

    /// Install a pre-shared key (the QR session key). Installs the active AEAD
    /// session into the transport (the single sealing owner) and remembers the
    /// PSK so a later hybrid handshake can mix it in.
    pub fn set_psk(&self, key: &[u8; 32]) {
        *self.psk.lock().unwrap() = Some(*key);
        self.transport.lock().unwrap().set_psk(key);
        let room = self
            .room_id
            .lock()
            .unwrap()
            .clone()
            .unwrap_or_else(|| "unpaired".into());
        // with_state, not new: this runs again on every re-pair and after a
        // wipe, always under the same session_epoch. A fresh counter there made
        // peers reject this phone's heartbeat, floor and SOS frames as replays.
        *self.control.lock().unwrap() =
            sassytalkie_core::control_auth::ControlAuthCodec::with_state(
                *key,
                &room,
                &self.sender_id,
                self.session_epoch,
                self.control_state.clone(),
            )
            .ok();
        info!("Crypto: PSK session installed");
    }

    pub fn set_enrollment_token(&self, token: Option<String>) {
        *self.enrollment_token.lock().unwrap() = token.filter(|s| !s.is_empty());
    }

    /// Clear keys, control plane, staged hybrid, and room. In-app wipe hook.
    pub fn wipe_session(&self) {
        self.audit
            .lock()
            .unwrap()
            .append(crate::control::now_ms(), "wipe", "source=in_app");
        *self.psk.lock().unwrap() = None;
        *self.pending_hybrid.lock().unwrap() = None;
        *self.staged_hybrid.lock().unwrap() = None;
        *self.staged_initiator.lock().unwrap() = None;
        *self.pending_key_exchange.lock().unwrap() = None;
        *self.control.lock().unwrap() = None;
        *self.room_id.lock().unwrap() = None;
        self.transport.lock().unwrap().clear_crypto();
        self.transport.lock().unwrap().set_relay_active(false);
        self.floor.clear();
        self.tx_started_ms.store(0, Ordering::SeqCst);
        info!("Session wiped");
    }

    pub fn is_paired(&self) -> bool {
        self.transport.lock().unwrap().is_encrypted()
    }

    pub fn floor(&self) -> &FloorState {
        &self.floor
    }

    /// Render-thread handle for the speaker ring (never blocks).
    pub fn playout_handle(&self) -> PlayoutHandle {
        self.playout.clone()
    }

    /// Wire sender id (stable per install).
    pub fn sender_id(&self) -> &str {
        &self.sender_id
    }

    /// Seal `inner` with the authenticated control plane and send it on both
    /// LAN multicast (raw datagram) and the relay queue.
    fn send_control_inner(&self, inner: Vec<u8>) {
        let now = crate::control::now_ms();
        let sealed = match self
            .control
            .lock()
            .unwrap()
            .as_ref()
            .and_then(|c| c.seal(&inner, now).ok())
        {
            Some(s) => s,
            None => {
                warn!("Control send blocked: no authenticated room context");
                return;
            }
        };
        if let Err(e) = self
            .transport
            .lock()
            .unwrap()
            .send_control_datagram(&sealed)
        {
            warn!("Control multicast send failed: {}", e);
        }
        self.transport.lock().unwrap().enqueue_relay_control(sealed);
    }

    fn yield_local_tx(&self, reason: &str) {
        info!("Yielding local TX ({reason})");
        self.should_stop_tx.store(true, Ordering::SeqCst);
        self.is_transmitting.store(false, Ordering::SeqCst);
        self.tx_started_ms.store(0, Ordering::SeqCst);
        let _ = self.audio.lock().unwrap().stop_recording();
        self.floor.set_reject_reason(REJECT_PREEMPTED);
        // Close our floor claim the way a release does (Android calls
        // onPttReleased here), so peers EOT cleanly instead of waiting out the
        // stale hold.
        send_ptt_stop(
            &self.control,
            &self.transport,
            self.session_epoch,
            self.tx_seq.load(Ordering::SeqCst),
        );
    }

    /// Replace the active AEAD session (e.g. with a key-exchange / hybrid result).
    pub fn set_crypto_session(&self, session: crate::crypto::CryptoSession) {
        self.install_session(session);
    }

    /// Install a freshly-agreed AEAD session into the TransportManager — the one
    /// layer that seals/opens every frame (whole-packet AES-256-GCM, mandatory).
    /// The live session lives ONLY there, so there is exactly one nonce counter +
    /// replay window per channel (a second copy would desync the replay window).
    fn install_session(&self, session: crate::crypto::CryptoSession) {
        self.transport.lock().unwrap().set_crypto(session);
    }

    /// Import a scanned QR session (the JSON an Android/desktop host generates),
    /// switching to its channel and installing its key. Reuses the SHARED core
    /// `SessionManager::import_session`, so iOS accepts/rejects exactly the QRs
    /// Android does (same expiry/length/channel validation) and lands on the same
    /// 32-byte PSK — that PSK is what both ends seal audio with, so the pairing is
    /// genuinely cross-platform. Returns the channel (1-8) on success, None on a
    /// malformed/expired QR.
    pub fn import_session_qr(&self, qr_json: &str) -> Option<u8> {
        self.import_session_qr_inner(qr_json, false)
    }

    /// Re-install a session this device already accepted (Keychain restore on
    /// relaunch). The MDM enrollment tag is not re-checked: the session passed
    /// it when first imported or was generated here, and the Keychain item is
    /// device-local. Matches Android's `isPersistedSessionJson` exemption.
    pub fn restore_session_qr(&self, qr_json: &str) -> Option<u8> {
        self.import_session_qr_inner(qr_json, true)
    }

    fn import_session_qr_inner(&self, qr_json: &str, restored: bool) -> Option<u8> {
        // A transient manager runs the canonical validation; we then pull the raw
        // PSK back out so the hybrid-PQC handshake can still mix it in later.
        let mut mgr = crate::session::SessionManager::new(&self.device_name);
        let (channel, _crypto, _cohort) = mgr.import_session(qr_json).ok()?;
        let psk = mgr.get_psk_for_channel(channel)?;
        let room = mgr.get_session_id(channel)?;
        let required = self.enrollment_token.lock().unwrap().clone();
        // With an MDM token configured the QR must carry the enrollment tag a
        // device holding that token adds (see generate_session_qr). The old
        // check compared the required token with itself and always passed.
        let presented_tag = serde_json::from_str::<serde_json::Value>(qr_json)
            .ok()
            .and_then(|v| v.get("enroll").and_then(|t| t.as_str()).map(str::to_owned));
        if !(restored
            || sassytalkie_core::enrollment::enrollment_tag_acceptable(
                required.as_deref(),
                &room,
                presented_tag.as_deref(),
            ))
            || !sassytalkie_core::enrollment::join_authorized(&room, Some(&psk[..]), None, None)
        {
            warn!("Enrollment rejected: room id is not authorization");
            return None;
        }
        *self.room_id.lock().unwrap() = Some(room);
        self.set_channel(channel);
        self.set_psk(&*psk);
        self.audit
            .lock()
            .unwrap()
            .append(crate::control::now_ms(), "enrollment", "ok");
        info!("Crypto: session imported from QR on channel {}", channel);
        Some(channel)
    }

    // ── Relay (Cloudflare WebSocket) bridge — the socket is owned by Swift
    // (URLSessionWebSocketTask); Rust supplies the room id, seals/opens frames,
    // and builds heartbeats. Mirrors the android-native queue-bridge model. ──

    /// The relay room id (= QR session_id) for the active session, if paired.
    pub fn relay_room_id(&self) -> Option<String> {
        self.room_id.lock().unwrap().clone()
    }

    /// Mark the relay connected/disconnected. While active, TX frames are teed
    /// into the relay outbound queue for the Swift RelayClient to forward.
    pub fn set_relay_active(&self, active: bool) {
        self.transport.lock().unwrap().set_relay_active(active);
    }

    /// Drain one sealed frame for the Swift RelayClient to send over the WS.
    pub fn poll_relay_outbound(&self) -> Option<Vec<u8>> {
        self.transport.lock().unwrap().poll_relay_outbound()
    }

    /// Build the next OP_HEARTBEAT frame for the RelayClient to send every ~2 s
    /// (keeps us off the relay's idle-staleness sweeper + surfaces us in peer
    /// liveness). 23-byte TLV payload, caps=0 (no PQC handshake on iOS yet).
    pub fn relay_heartbeat_frame(&self) -> Vec<u8> {
        let seq = self
            .heartbeat_seq
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let state = if self.is_transmitting.load(Ordering::SeqCst) {
            crate::control::PRESENCE_SPEAKING
        } else {
            crate::control::PRESENCE_IDLE
        };
        let inner = crate::control::encode_heartbeat(
            self.session_epoch,
            seq,
            crate::control::now_ms(),
            state,
            0,
        );
        let now = crate::control::now_ms();
        match self
            .control
            .lock()
            .unwrap()
            .as_ref()
            .and_then(|c| c.seal(&inner, now).ok())
        {
            Some(sealed) => sealed,
            None => {
                warn!("Control send blocked: no authenticated room context");
                Vec::new()
            }
        }
    }

    /// Process a binary frame from the relay. Catch-up frames are unwrapped,
    /// authenticated control is handled fail-closed, the rest is sealed audio.
    pub fn process_relay_frame(&self, sealed: &[u8]) -> bool {
        let now = crate::control::now_ms();
        // OP_REPLAY_FRAME (relay catch-up) is not a TLV; unwrap before the AEAD.
        // Replayed control is dropped: a stale PTT_START must not take the floor.
        if let Some(inner) = sassytalkie_core::protocol::replay_inner(sealed) {
            if sassytalkie_core::protocol::is_control_frame_shape(inner) {
                return false;
            }
            if self.process_relay_audio(inner, now) {
                return true;
            }
            // Not playable as catch-up: may be a live frame whose per-session
            // nonce prefix merely looks like a replay header. Fall through.
        }
        let classified = {
            let codec = self.control.lock().unwrap();
            sassytalkie_core::control_auth::classify_inbound(codec.as_ref(), sealed, now)
        };
        match classified {
            sassytalkie_core::control_auth::InboundControl::NotControl => {}
            sassytalkie_core::control_auth::InboundControl::LegacyHint { .. } => return false,
            sassytalkie_core::control_auth::InboundControl::RejectedUnauthenticated { opcode } => {
                self.audit.lock().unwrap().append(
                    now,
                    "control_rejected",
                    &format!("reason=unauthenticated opcode={opcode}"),
                );
                return false;
            }
            sassytalkie_core::control_auth::InboundControl::AuthFailed => {
                self.audit
                    .lock()
                    .unwrap()
                    .append(now, "control_rejected", "reason=auth_or_replay");
                return false;
            }
            sassytalkie_core::control_auth::InboundControl::Verified(verified) => {
                self.dispatch_verified_control(verified, now);
                return false;
            }
        }
        self.process_relay_audio(sealed, now)
    }

    /// Open, attribute and play one sealed relay audio frame.
    fn process_relay_audio(&self, sealed: &[u8], now: u64) -> bool {
        let plain = match self.transport.lock().unwrap().open_sealed(sealed) {
            Some(p) => p,
            None => return false,
        };
        let frame = match sassytalkie_core::wire::unpack_wire_frame_detailed(&plain) {
            Ok(frame) => frame,
            Err(_) => return false,
        };
        if frame.timestamp != 0
            && !self
                .audio_freshness
                .lock()
                .unwrap()
                .accept(&frame.sender_id, frame.timestamp, now)
        {
            return false;
        }
        let takes_floor = floor_policy::audio_frame_takes_floor(frame.sequence);
        let (frame_channel, sender, compressed) =
            (frame.channel, frame.sender_id, frame.compressed);
        // The relay echoes frames to everyone in the room including us — skip our
        // own loopback (matches desktop cellular `sender == peer_id`).
        if sender == self.sender_id {
            return false;
        }
        if frame_channel != self.current_channel.load(Ordering::SeqCst) {
            return false;
        }
        // Never play over our own transmission (half-duplex, like Android/desktop).
        if self.is_transmitting.load(Ordering::SeqCst) {
            return false;
        }
        // An Android presence beacon is a lone silent frame; it is not speech
        // and must not make the channel look busy.
        if takes_floor {
            self.floor.hold(&sender, floor_policy::STALE_HOLD_MS, now);
        }
        let samples = {
            let mut decoders = self.relay_decoders.lock().unwrap();
            if !decoders.contains_key(&sender) && decoders.len() >= MAX_RELAY_DECODERS {
                decoders.clear();
            }
            let decoder = match decoders.entry(sender.clone()) {
                std::collections::hash_map::Entry::Occupied(e) => e.into_mut(),
                std::collections::hash_map::Entry::Vacant(v) => match OpusDecoder::new() {
                    Ok(d) => v.insert(d),
                    Err(e) => {
                        error!("Opus decoder for {sender}: {e}");
                        return false;
                    }
                },
            };
            match decoder.decode(&compressed) {
                Ok(s) => s,
                Err(_) => return false,
            }
        };
        let frame = AudioFrame::new(samples);
        let _ = self.audio.lock().unwrap().write_output_frame(&frame);
        // "Receiving" is derived from floor/LED state in current_state(); storing
        // it here left the UI on "Receiving" forever after the first frame.
        true
    }

    /// Host a channel: mint a fresh session QR (the JSON another device scans) and
    /// install its key locally so the host is paired too. `duration_hours` clamps
    /// to the core's 1..=72 window; `group_name` may be empty ("Channel N"). The
    /// returned JSON is rendered as a QR for an Android/iOS joiner. Same shared
    /// `SessionManager` Android uses, so the QR is cross-platform by construction.
    pub fn generate_session_qr(
        &self,
        channel: u8,
        duration_hours: u32,
        group_name: &str,
    ) -> Option<String> {
        let mut mgr = crate::session::SessionManager::new(&self.device_name);
        let mut json = mgr
            .generate_session_qr(channel, duration_hours, group_name)
            .ok()?;
        // Managed device: stamp the enrollment tag so fleet peers accept it.
        let token = self.enrollment_token.lock().unwrap().clone();
        if let Some(token) = token.filter(|t| !t.trim().is_empty()) {
            if let Ok(mut v) = serde_json::from_str::<serde_json::Value>(&json) {
                let room = v
                    .get("session_id")
                    .and_then(|r| r.as_str())
                    .unwrap_or_default()
                    .to_owned();
                if let (Some(tag), Some(obj)) = (
                    sassytalkie_core::enrollment::enrollment_tag(&token, &room),
                    v.as_object_mut(),
                ) {
                    obj.insert("enroll".into(), serde_json::Value::String(tag));
                    json = v.to_string();
                }
            }
        }
        // Install our own key so the host can also TX/RX on this channel.
        self.import_session_qr(&json);
        Some(json)
    }

    fn dispatch_verified_control(
        &self,
        verified: sassytalkie_core::control_auth::VerifiedControl,
        now: u64,
    ) {
        let Some(decoded) =
            sassytalkie_core::control_auth::decode_control_frame(&verified.inner_frame)
        else {
            return;
        };
        use sassytalkie_core::protocol::*;
        match decoded.opcode {
            OP_HYBRID_INIT => {
                if let Some(frame) = self.hybrid_on_init(decoded.payload, now) {
                    self.transport.lock().unwrap().enqueue_relay_control(frame);
                }
            }
            OP_HYBRID_RESP => {
                if let Some((channel, msg)) =
                    sassytalkie_core::hybrid_rekey::parse_hybrid_frame(decoded.payload)
                {
                    if self.hybrid_complete(msg) {
                        let token = sassytalkie_core::hybrid_rekey::token_for(msg);
                        let inner = sassytalkie_core::hybrid_rekey::encode_hybrid_frame(
                            OP_HYBRID_CONFIRM,
                            channel,
                            &token,
                        );
                        if let Some(sealed) = self
                            .control
                            .lock()
                            .unwrap()
                            .as_ref()
                            .and_then(|c| c.seal(&inner, now).ok())
                        {
                            self.transport.lock().unwrap().enqueue_relay_control(sealed);
                        }
                    }
                }
            }
            OP_HYBRID_CONFIRM => {
                if let Some((channel, token)) =
                    sassytalkie_core::hybrid_rekey::parse_hybrid_frame(decoded.payload)
                {
                    if self.hybrid_on_confirm(decoded.payload, now) {
                        let inner = sassytalkie_core::hybrid_rekey::encode_hybrid_frame(
                            OP_HYBRID_CONFIRM_ACK,
                            channel,
                            token,
                        );
                        if let Some(sealed) = self
                            .control
                            .lock()
                            .unwrap()
                            .as_ref()
                            .and_then(|c| c.seal(&inner, now).ok())
                        {
                            self.transport.lock().unwrap().enqueue_relay_control(sealed);
                        }
                    }
                }
            }
            OP_HYBRID_CONFIRM_ACK => {
                let _ = self.hybrid_on_ack(decoded.payload, now);
            }
            OP_PTT_START_V2 => {
                self.on_remote_ptt_start(&verified.sender_id, decoded.payload, now);
            }
            OP_PTT_STOP_V2 => {
                self.on_remote_ptt_stop(&verified.sender_id, decoded.payload, now);
            }
            OP_EMERGENCY | OP_MANDOWN | OP_EMERGENCY_CLEAR => {
                let raised = apply_peer_emergency(
                    &verified,
                    now,
                    &self.peer_emergencies,
                    &self.transport,
                    &self.audit,
                );
                if raised
                    && self.is_transmitting.load(Ordering::SeqCst)
                    && !self.floor.self_emergency()
                {
                    self.yield_local_tx("peer emergency");
                }
            }
            _ => {}
        }
    }

    fn on_remote_ptt_start(&self, peer_id: &str, payload: &[u8], now: u64) {
        let Some(start) = sassytalkie_core::ptt_frames::parse_ptt_start_v2(payload) else {
            warn!("PTT_START_V2 from {peer_id}: malformed payload");
            return;
        };
        if self.is_transmitting.load(Ordering::SeqCst) {
            let remote_wins = floor_policy::remote_wins(
                self.session_epoch,
                self.floor.self_emergency(),
                start.epoch,
                start.emergency,
                &self.sender_id,
                peer_id,
            );
            if remote_wins {
                self.yield_local_tx("floor preempted");
            } else {
                info!(
                    "Concurrent floor request from {peer_id} denied by deterministic arbitration"
                );
                return;
            }
        }
        self.floor.hold(peer_id, floor_policy::STALE_HOLD_MS, now);
    }

    fn on_remote_ptt_stop(&self, peer_id: &str, payload: &[u8], now: u64) {
        let Some(stop) = sassytalkie_core::ptt_frames::parse_ptt_stop_v2(payload) else {
            warn!("PTT_STOP_V2 from {peer_id}: malformed payload");
            return;
        };
        self.floor.release_after_drain(peer_id, now);
        // EOT_ACK after the drain window — same 300 ms as Android handlePttStopV2.
        let ack_inner = sassytalkie_core::ptt_frames::encode_eot_ack(stop.epoch, stop.end_seq);
        let transport = Arc::clone(&self.transport);
        let control = Arc::clone(&self.control);
        thread::spawn(move || {
            thread::sleep(Duration::from_millis(floor_policy::DRAIN_HOLD_MS));
            let t = crate::control::now_ms();
            if let Some(sealed) = control
                .lock()
                .unwrap()
                .as_ref()
                .and_then(|c| c.seal(&ack_inner, t).ok())
            {
                let _ = transport.lock().unwrap().send_control_datagram(&sealed);
                transport.lock().unwrap().enqueue_relay_control(sealed);
            }
        });
    }

    fn hybrid_on_init(&self, payload: &[u8], now: u64) -> Option<Vec<u8>> {
        let psk = (*self.psk.lock().unwrap())?;
        let (channel, init_bytes) = sassytalkie_core::hybrid_rekey::parse_hybrid_frame(payload)?;
        let init_msg = crate::pqc::HybridInitiatorMessage::from_bytes(init_bytes).ok()?;
        let (resp, session) = crate::pqc::psk_hybrid_respond(&psk, &init_msg).ok()?;
        let resp_bytes = resp.to_bytes();
        let token = sassytalkie_core::hybrid_rekey::token_for(&resp_bytes);
        *self.staged_hybrid.lock().unwrap() = Some(StagedHybridResponder {
            session: Some(session),
            token,
            staged_at_ms: now,
        });
        let inner = sassytalkie_core::hybrid_rekey::encode_hybrid_frame(
            sassytalkie_core::protocol::OP_HYBRID_RESP,
            channel,
            &resp_bytes,
        );
        self.control
            .lock()
            .unwrap()
            .as_ref()?
            .seal(&inner, now)
            .ok()
    }

    fn hybrid_on_confirm(&self, payload: &[u8], now: u64) -> bool {
        let token = sassytalkie_core::hybrid_rekey::parse_hybrid_frame(payload).map(|(_, m)| m);
        let staged_guard = self.staged_hybrid.lock().unwrap();
        let Some(staged) = staged_guard.as_ref() else {
            return false;
        };
        if !sassytalkie_core::hybrid_rekey::confirm_acceptable(
            Some(&staged.token),
            token,
            now,
            staged.staged_at_ms,
        ) {
            drop(staged_guard);
            self.audit
                .lock()
                .unwrap()
                .append(now, "control_rejected", "reason=hybrid_confirm");
            return false;
        }
        drop(staged_guard);
        if let Some(session) = self
            .staged_hybrid
            .lock()
            .unwrap()
            .as_mut()
            .and_then(|s| s.session.take())
        {
            self.transport.lock().unwrap().arm_pending_rx(session);
        }
        // ACK only — TX stays on the live key until peer ciphertext promotes.
        self.audit
            .lock()
            .unwrap()
            .append(now, "rekey", "kind=hybrid_confirm_ack_sent");
        info!("Crypto: hybrid PQC RX staged after confirm (TX still old key)");
        true
    }

    fn hybrid_on_ack(&self, payload: &[u8], now: u64) -> bool {
        let token = sassytalkie_core::hybrid_rekey::parse_hybrid_frame(payload).map(|(_, m)| m);
        let staged = self.staged_initiator.lock().unwrap().take();
        let Some(staged) = staged else { return false };
        if !sassytalkie_core::hybrid_rekey::confirm_acceptable(
            Some(&staged.token),
            token,
            now,
            staged.staged_at_ms,
        ) {
            self.audit
                .lock()
                .unwrap()
                .append(now, "control_rejected", "reason=hybrid_confirm_ack");
            return false;
        }
        let Some(session) = staged.session else {
            return false;
        };
        self.install_session(session);
        self.audit
            .lock()
            .unwrap()
            .append(now, "rekey", "kind=hybrid_confirm_ack");
        info!("Crypto: hybrid PQC session installed after confirm-ack");
        true
    }

    pub fn export_audit(&self) -> String {
        self.audit.lock().unwrap().export_package(
            "com.sassyconsulting.sassytalkie",
            env!("CARGO_PKG_VERSION"),
            &self.sender_id,
        )
    }

    /// This build's capability bitmap (hybrid-PQC support) — same value Android
    /// advertises in its heartbeat.
    pub fn local_capabilities(&self) -> u8 {
        crate::pqc::local_capabilities()
    }

    /// Initiator: begin a path-(a) PSK-authenticated hybrid handshake. Returns the
    /// initiator message bytes to send, or None if no PSK is installed.
    pub fn hybrid_init(&self) -> Option<Vec<u8>> {
        let psk = (*self.psk.lock().unwrap())?;
        let initiator = crate::pqc::PskHybridInitiator::new(&psk);
        let msg = initiator.initiator_message().to_bytes();
        *self.pending_hybrid.lock().unwrap() = Some(initiator);
        Some(msg)
    }

    /// Responder: stage the proposed session; install only after OP_HYBRID_CONFIRM.
    pub fn hybrid_respond(&self, init_bytes: &[u8]) -> Option<Vec<u8>> {
        let psk = (*self.psk.lock().unwrap())?;
        let init_msg = crate::pqc::HybridInitiatorMessage::from_bytes(init_bytes).ok()?;
        let (resp, session) = crate::pqc::psk_hybrid_respond(&psk, &init_msg).ok()?;
        let resp_bytes = resp.to_bytes();
        let token = sassytalkie_core::hybrid_rekey::token_for(&resp_bytes);
        *self.staged_hybrid.lock().unwrap() = Some(StagedHybridResponder {
            session: Some(session),
            token,
            staged_at_ms: crate::control::now_ms(),
        });
        info!("Crypto: hybrid PQC session staged pending confirm (responder)");
        Some(resp_bytes)
    }

    /// Initiator: complete with the peer's responder message, staging the
    /// session until CONFIRM_ACK. Must follow a `hybrid_init` on this device.
    pub fn hybrid_complete(&self, resp_bytes: &[u8]) -> bool {
        let initiator = match self.pending_hybrid.lock().unwrap().take() {
            Some(i) => i,
            None => return false,
        };
        let resp_msg = match crate::pqc::HybridResponderMessage::from_bytes(resp_bytes) {
            Ok(m) => m,
            Err(_) => return false,
        };
        match initiator.complete(&resp_msg) {
            Ok(session) => {
                let token = sassytalkie_core::hybrid_rekey::token_for(resp_bytes);
                *self.staged_initiator.lock().unwrap() = Some(StagedHybridResponder {
                    session: Some(session),
                    token,
                    staged_at_ms: crate::control::now_ms(),
                });
                info!("Crypto: hybrid PQC session staged pending ack (initiator)");
                true
            }
            Err(_) => false,
        }
    }

    pub fn hybrid_confirm(&self) -> bool {
        let payload = {
            let staged = self.staged_hybrid.lock().unwrap();
            let Some(staged) = staged.as_ref() else {
                return false;
            };
            let mut p = vec![1u8];
            p.extend_from_slice(&staged.token);
            p
        };
        self.hybrid_on_confirm(&payload, crate::control::now_ms())
    }

    /// Set channel
    pub fn set_channel(&self, channel: u8) {
        let channel = channel.clamp(1, MAX_CHANNEL);
        self.current_channel.store(channel, Ordering::SeqCst);
        info!("Channel set to {}", channel);
    }

    /// Get channel
    pub fn get_channel(&self) -> u8 {
        self.current_channel.load(Ordering::SeqCst)
    }

    /// Get current state. Floor occupancy (not the 400 ms LED) drives Receiving
    /// so the UI stays honest after the LED blinks off during a cellular gap.
    pub fn current_state(&self) -> AppState {
        let now = crate::control::now_ms();
        if self.is_transmitting.load(Ordering::SeqCst) {
            return AppState::Transmitting;
        }
        if self.floor.peer_speaking(now) || self.floor.is_held(now) {
            return AppState::Receiving;
        }
        // TX can end without a release: the 60 s ceiling and a preemption
        // both clear is_transmitting from another thread. The stored state
        // must not keep reporting Transmitting after that, or Swift's
        // auto-release never fires and the mic tap stays on
        // (DESKTOP-IOS-044). is_transmitting is the source of truth.
        let mut state = self.state.lock().unwrap();
        if *state == AppState::Transmitting {
            *state = AppState::Connected;
        }
        *state
    }

    /// JSON array of active peer emergencies (see `PeerEmergency`).
    pub fn peer_emergencies_json(&self) -> String {
        self.peer_emergencies.lock().unwrap().to_json()
    }

    /// PTT press - start transmission. Refuses when unpaired or the floor is
    /// held (unless a local emergency overrides). Emits authenticated
    /// `OP_PTT_START_V2` so Android/iOS/desktop run the same arbitration.
    pub fn on_ptt_press(&mut self) -> Result<(), StateError> {
        if self.is_transmitting.load(Ordering::SeqCst) {
            return Err(StateError::AlreadyTransmitting);
        }
        if !self.is_paired() {
            self.floor.set_reject_reason(REJECT_NOT_ENCRYPTED);
            return Err(StateError::NotEncrypted);
        }
        let now = crate::control::now_ms();
        if self.floor.should_block_local(now) {
            self.floor.set_reject_reason(REJECT_CHANNEL_BUSY);
            return Err(StateError::ChannelBusy);
        }
        self.floor.clear_reject_reason();

        info!("PTT pressed - starting transmission");

        let start_seq = self.tx_seq.load(Ordering::SeqCst).saturating_add(1);
        let inner = sassytalkie_core::ptt_frames::encode_ptt_start_v2(
            self.session_epoch,
            start_seq,
            self.floor.self_emergency(),
        );
        self.send_control_inner(inner);

        {
            let mut audio = self.audio.lock().unwrap();
            audio.clear_input();
            audio
                .start_recording()
                .map_err(|e| StateError::AudioError(e.to_string()))?;
        }

        *self.state.lock().unwrap() = AppState::Transmitting;
        self.is_transmitting.store(true, Ordering::SeqCst);
        self.should_stop_tx.store(false, Ordering::SeqCst);
        self.tx_started_ms.store(now, Ordering::SeqCst);

        self.start_tx_thread();

        Ok(())
    }

    /// PTT release - stop transmission and emit `OP_PTT_STOP_V2`.
    pub fn on_ptt_release(&mut self) -> Result<(), StateError> {
        if !self.is_transmitting.load(Ordering::SeqCst) {
            // TX already ended (ceiling or preemption). Still release the
            // mic and clear a stale Transmitting state.
            let _ = self.audio.lock().unwrap().stop_recording();
            let mut state = self.state.lock().unwrap();
            if *state == AppState::Transmitting {
                *state = AppState::Connected;
            }
            return Ok(());
        }

        info!("PTT released - stopping transmission");

        self.should_stop_tx.store(true, Ordering::SeqCst);

        self.audio
            .lock()
            .unwrap()
            .stop_recording()
            .map_err(|e| StateError::AudioError(e.to_string()))?;

        let end_seq = self.tx_seq.load(Ordering::SeqCst);
        let inner = sassytalkie_core::ptt_frames::encode_ptt_stop_v2(self.session_epoch, end_seq);
        self.send_control_inner(inner);

        *self.state.lock().unwrap() = AppState::Connected;
        self.is_transmitting.store(false, Ordering::SeqCst);
        self.tx_started_ms.store(0, Ordering::SeqCst);

        Ok(())
    }

    /// Start TX thread
    fn start_tx_thread(&self) {
        let audio = Arc::clone(&self.audio);
        let encoder = Arc::clone(&self.encoder);
        let transport = Arc::clone(&self.transport);
        let should_stop = Arc::clone(&self.should_stop_tx);
        let is_transmitting = Arc::clone(&self.is_transmitting);
        let tx_started_ms = Arc::clone(&self.tx_started_ms);
        let tx_seq = Arc::clone(&self.tx_seq);
        let floor = Arc::clone(&self.floor);
        let channel = self.current_channel.load(Ordering::SeqCst);
        let device_name = self.device_name.clone();
        let sender_id = self.sender_id.clone();
        let control = Arc::clone(&self.control);
        let session_epoch = self.session_epoch;

        thread::spawn(move || {
            info!("TX thread started");

            while !should_stop.load(Ordering::SeqCst) {
                let now = crate::control::now_ms();
                let started = tx_started_ms.load(Ordering::SeqCst);
                if started > 0 && now.saturating_sub(started) >= floor_policy::DEFAULT_MAX_TX_MS {
                    floor.set_reject_reason(REJECT_MAX_TX);
                    should_stop.store(true, Ordering::SeqCst);
                    is_transmitting.store(false, Ordering::SeqCst);
                    tx_started_ms.store(0, Ordering::SeqCst);
                    let _ = audio.lock().unwrap().stop_recording();
                    send_ptt_stop(
                        &control,
                        &transport,
                        session_epoch,
                        tx_seq.load(Ordering::SeqCst),
                    );
                    info!(
                        "TX safety ceiling reached ({} ms)",
                        floor_policy::DEFAULT_MAX_TX_MS
                    );
                    break;
                }

                let frame = match audio.lock().unwrap().read_input_frame() {
                    Ok(f) => f,
                    Err(_) => {
                        thread::sleep(Duration::from_millis(5));
                        continue;
                    }
                };

                let encoded = match encoder.lock().unwrap().encode(&frame.samples) {
                    Ok(e) => e,
                    Err(e) => {
                        error!("Encode error: {}", e);
                        continue;
                    }
                };

                tx_seq.fetch_add(1, Ordering::SeqCst);

                let wire = sassytalkie_core::wire::pack_wire_frame(
                    channel,
                    sassytalkie_core::wire::SUBCH_MAIN,
                    &sender_id,
                    &device_name,
                    sassytalkie_core::wire::now_ms(),
                    &encoded,
                );

                match transport.lock().unwrap().send(&wire) {
                    Ok(()) => {}
                    Err(crate::transport::TransportError::NotEncrypted) => {}
                    Err(e) => warn!("TX send failed: {}", e),
                }
            }

            info!("TX thread stopped");
        });
    }

    /// Start listening for audio
    pub fn start_listening(&mut self) -> Result<(), StateError> {
        info!("Starting RX listener");

        self.audio
            .lock()
            .unwrap()
            .start_playing()
            .map_err(|e| StateError::AudioError(e.to_string()))?;

        self.should_stop_rx.store(false, Ordering::SeqCst);
        *self.state.lock().unwrap() = AppState::Connected;
        self.start_rx_thread();

        Ok(())
    }

    /// Start RX thread
    fn start_rx_thread(&self) {
        let audio = Arc::clone(&self.audio);
        let transport = Arc::clone(&self.transport);
        let should_stop = Arc::clone(&self.should_stop_rx);
        let current_channel = Arc::clone(&self.current_channel);
        let self_sender_id = self.sender_id.clone();
        let floor = Arc::clone(&self.floor);
        let control = Arc::clone(&self.control);
        let audit = Arc::clone(&self.audit);
        let is_transmitting = Arc::clone(&self.is_transmitting);
        let should_stop_tx = Arc::clone(&self.should_stop_tx);
        let tx_started_ms = Arc::clone(&self.tx_started_ms);
        let session_epoch = self.session_epoch;
        let local_peer = self.sender_id.clone();
        let tx_seq = Arc::clone(&self.tx_seq);
        let peer_emergencies = Arc::clone(&self.peer_emergencies);
        let audio_freshness = Arc::clone(&self.audio_freshness);

        thread::spawn(move || {
            info!("RX thread started");
            let mut decoders: std::collections::HashMap<String, OpusDecoder> =
                std::collections::HashMap::new();
            let mut last_lan_retry = 0u64;

            while !should_stop.load(Ordering::SeqCst) {
                let received = transport.lock().unwrap().recv_datagram();
                let raw = match received {
                    Ok(r) => r,
                    Err(crate::transport::TransportError::IoError(e))
                        if e.kind() == std::io::ErrorKind::NotConnected =>
                    {
                        // No LAN socket (init found no Wi-Fi / permission). Retry
                        // periodically so LAN comes back without a relaunch.
                        let now = crate::control::now_ms();
                        if now.saturating_sub(last_lan_retry) >= LAN_RETRY_MS {
                            last_lan_retry = now;
                            if transport.lock().unwrap().start().is_ok() {
                                info!("LAN multicast socket is up");
                            }
                        }
                        thread::sleep(Duration::from_millis(50));
                        continue;
                    }
                    Err(_) => {
                        thread::sleep(Duration::from_millis(5));
                        continue;
                    }
                };
                let now = crate::control::now_ms();
                let classified = {
                    let codec = control.lock().unwrap();
                    sassytalkie_core::control_auth::classify_inbound(codec.as_ref(), &raw, now)
                };
                match classified {
                    sassytalkie_core::control_auth::InboundControl::NotControl => {}
                    sassytalkie_core::control_auth::InboundControl::LegacyHint { .. } => continue,
                    sassytalkie_core::control_auth::InboundControl::RejectedUnauthenticated {
                        opcode,
                    } => {
                        audit.lock().unwrap().append(
                            now,
                            "control_rejected",
                            &format!("reason=unauthenticated opcode={opcode}"),
                        );
                        continue;
                    }
                    sassytalkie_core::control_auth::InboundControl::AuthFailed => {
                        audit.lock().unwrap().append(
                            now,
                            "control_rejected",
                            "reason=auth_or_replay",
                        );
                        continue;
                    }
                    sassytalkie_core::control_auth::InboundControl::Verified(verified) => {
                        if is_emergency_control(&verified)
                            && apply_peer_emergency(
                                &verified,
                                now,
                                &peer_emergencies,
                                &transport,
                                &audit,
                            )
                            && is_transmitting.load(Ordering::SeqCst)
                            && !floor.self_emergency()
                        {
                            should_stop_tx.store(true, Ordering::SeqCst);
                            is_transmitting.store(false, Ordering::SeqCst);
                            tx_started_ms.store(0, Ordering::SeqCst);
                            let _ = audio.lock().unwrap().stop_recording();
                            floor.set_reject_reason(REJECT_PREEMPTED);
                            send_ptt_stop(
                                &control,
                                &transport,
                                session_epoch,
                                tx_seq.load(Ordering::SeqCst),
                            );
                        }
                        lan_handle_ptt_control(
                            &verified,
                            now,
                            &floor,
                            &is_transmitting,
                            &should_stop_tx,
                            &tx_started_ms,
                            &audio,
                            session_epoch,
                            &tx_seq,
                            &local_peer,
                            &transport,
                            &control,
                        );
                        continue;
                    }
                }

                let plain = match transport.lock().unwrap().open_sealed(&raw) {
                    Some(p) => p,
                    None => continue,
                };
                let (frame_channel, sender, compressed, takes_floor) =
                    match sassytalkie_core::wire::unpack_wire_frame_detailed(&plain) {
                        Ok(f)
                            if f.timestamp != 0
                                && !audio_freshness.lock().unwrap().accept(
                                    &f.sender_id,
                                    f.timestamp,
                                    crate::control::now_ms(),
                                ) =>
                        {
                            continue;
                        }
                        Ok(f) => (
                            f.channel,
                            f.sender_id,
                            f.compressed,
                            floor_policy::audio_frame_takes_floor(f.sequence),
                        ),
                        Err(e) => {
                            warn!("Failed to parse wire frame: {}", e);
                            continue;
                        }
                    };

                if sender == self_sender_id {
                    continue;
                }

                if frame_channel == current_channel.load(Ordering::SeqCst)
                    && !is_transmitting.load(Ordering::SeqCst)
                {
                    // Inbound audio re-asserts the floor even if the 400 ms LED
                    // already blinked off (changelog 3.2). A presence beacon
                    // does not: it is one silent frame, not speech.
                    if takes_floor {
                        floor.hold(&sender, floor_policy::STALE_HOLD_MS, now);
                    }

                    if !decoders.contains_key(&sender) && decoders.len() >= MAX_RELAY_DECODERS {
                        decoders.clear();
                    }
                    let decoder = match decoders.entry(sender.clone()) {
                        std::collections::hash_map::Entry::Occupied(e) => e.into_mut(),
                        std::collections::hash_map::Entry::Vacant(v) => match OpusDecoder::new() {
                            Ok(d) => v.insert(d),
                            Err(e) => {
                                error!("Opus decoder for {}: {}", sender, e);
                                continue;
                            }
                        },
                    };
                    let samples = match decoder.decode(&compressed) {
                        Ok(s) => s,
                        Err(e) => {
                            error!("Decode error from {}: {}", sender, e);
                            continue;
                        }
                    };

                    let frame = AudioFrame::new(samples);
                    let _ = audio.lock().unwrap().write_output_frame(&frame);
                }
            }

            info!("RX thread stopped");
        });
    }

    /// Connect to device
    pub fn connect_to_device(&mut self, _device_id: u32) -> Result<(), StateError> {
        info!("Connecting to device...");
        *self.state.lock().unwrap() = AppState::Connected;
        self.start_listening()?;
        Ok(())
    }

    /// Disconnect
    pub fn disconnect(&mut self) -> Result<(), StateError> {
        info!("Disconnecting...");
        self.peer_emergencies.lock().unwrap().clear_all();
        self.should_stop_rx.store(true, Ordering::SeqCst);
        self.audio
            .lock()
            .unwrap()
            .stop_playing()
            .map_err(|e| StateError::AudioError(e.to_string()))?;
        *self.state.lock().unwrap() = AppState::Idle;
        Ok(())
    }

    /// Process audio input (called from Swift)
    pub fn process_audio_input(&mut self, samples: &[i16]) -> Result<(), StateError> {
        self.audio
            .lock()
            .unwrap()
            .write_input(samples)
            .map_err(|e| StateError::AudioError(e.to_string()))
    }

    /// Get audio output (called from Swift)
    pub fn get_audio_output(&mut self, buffer: &mut [i16]) -> Result<usize, StateError> {
        self.audio
            .lock()
            .unwrap()
            .read_output(buffer)
            .map_err(|e| StateError::AudioError(e.to_string()))
    }

    /// Shutdown
    pub fn shutdown(&mut self) -> Result<(), StateError> {
        info!("Shutting down state machine");
        self.should_stop_tx.store(true, Ordering::SeqCst);
        self.should_stop_rx.store(true, Ordering::SeqCst);
        self.transport.lock().unwrap().stop();
        Ok(())
    }
}

fn is_emergency_control(verified: &sassytalkie_core::control_auth::VerifiedControl) -> bool {
    use sassytalkie_core::protocol::{OP_EMERGENCY, OP_EMERGENCY_CLEAR, OP_MANDOWN};
    sassytalkie_core::control_auth::decode_control_frame(&verified.inner_frame)
        .is_some_and(|d| matches!(d.opcode, OP_EMERGENCY | OP_MANDOWN | OP_EMERGENCY_CLEAR))
}

/// Record an authenticated peer SOS / man-down / clear (relay and LAN).
/// Returns true for a NEW incident, so the caller can preempt local TX once.
fn apply_peer_emergency(
    verified: &sassytalkie_core::control_auth::VerifiedControl,
    now: u64,
    emergencies: &Mutex<sassytalkie_core::peer_emergency::PeerEmergencies>,
    transport: &Arc<Mutex<TransportManager>>,
    audit: &Mutex<sassytalkie_core::audit::AuditChain>,
) -> bool {
    use sassytalkie_core::peer_emergency::PeerEmergencyEvent;
    let Some(decoded) = sassytalkie_core::control_auth::decode_control_frame(&verified.inner_frame)
    else {
        return false;
    };
    let event = emergencies.lock().unwrap().on_frame(
        &verified.sender_id,
        decoded.opcode,
        decoded.payload,
        |p| transport.lock().unwrap().open_sealed(p),
        now,
    );
    let (kind, detail, raised) = match &event {
        PeerEmergencyEvent::Raised(e) => ("peer_raised", format!("kind={}", e.kind), true),
        PeerEmergencyEvent::Refreshed => return false,
        PeerEmergencyEvent::Cleared { .. } => ("peer_cleared", String::new(), false),
        PeerEmergencyEvent::Rejected(why) => ("peer_rejected", format!("reason={why}"), false),
    };
    warn!("Emergency control: {kind} {detail}");
    audit.lock().unwrap().append(now, kind, &detail);
    raised
}

/// Seal and send `OP_PTT_STOP_V2` on both LAN and relay. Shared by release,
/// floor preemption and the max-TX ceiling so every way a transmission ends
/// looks the same to peers.
fn send_ptt_stop(
    control: &Arc<Mutex<Option<sassytalkie_core::control_auth::ControlAuthCodec>>>,
    transport: &Arc<Mutex<TransportManager>>,
    session_epoch: u64,
    end_seq: u32,
) {
    let inner = sassytalkie_core::ptt_frames::encode_ptt_stop_v2(session_epoch, end_seq);
    let now = crate::control::now_ms();
    let Some(sealed) = control
        .lock()
        .unwrap()
        .as_ref()
        .and_then(|c| c.seal(&inner, now).ok())
    else {
        warn!("PTT_STOP not sent: no authenticated room context");
        return;
    };
    let transport = transport.lock().unwrap();
    let _ = transport.send_control_datagram(&sealed);
    transport.enqueue_relay_control(sealed);
}

/// LAN multicast control: PTT floor only. Hybrid rekey stays on the relay
/// path (`process_relay_frame` → `dispatch_verified_control`) because that is
/// where Android and iOS already exchange OP_HYBRID_*.
fn lan_handle_ptt_control(
    verified: &sassytalkie_core::control_auth::VerifiedControl,
    now: u64,
    floor: &FloorState,
    is_transmitting: &AtomicBool,
    should_stop_tx: &AtomicBool,
    tx_started_ms: &std::sync::atomic::AtomicU64,
    audio: &Mutex<AudioEngine>,
    session_epoch: u64,
    tx_seq: &AtomicU32,
    local_peer: &str,
    transport: &Arc<Mutex<TransportManager>>,
    control: &Arc<Mutex<Option<sassytalkie_core::control_auth::ControlAuthCodec>>>,
) {
    let Some(decoded) = sassytalkie_core::control_auth::decode_control_frame(&verified.inner_frame)
    else {
        return;
    };
    use sassytalkie_core::protocol::*;
    match decoded.opcode {
        OP_PTT_START_V2 => {
            let Some(start) = sassytalkie_core::ptt_frames::parse_ptt_start_v2(decoded.payload)
            else {
                return;
            };
            if is_transmitting.load(Ordering::SeqCst) {
                let remote_wins = floor_policy::remote_wins(
                    session_epoch,
                    floor.self_emergency(),
                    start.epoch,
                    start.emergency,
                    local_peer,
                    &verified.sender_id,
                );
                if remote_wins {
                    should_stop_tx.store(true, Ordering::SeqCst);
                    is_transmitting.store(false, Ordering::SeqCst);
                    tx_started_ms.store(0, Ordering::SeqCst);
                    let _ = audio.lock().unwrap().stop_recording();
                    floor.set_reject_reason(REJECT_PREEMPTED);
                    send_ptt_stop(
                        control,
                        transport,
                        session_epoch,
                        tx_seq.load(Ordering::SeqCst),
                    );
                } else {
                    return;
                }
            }
            floor.hold(&verified.sender_id, floor_policy::STALE_HOLD_MS, now);
        }
        OP_PTT_STOP_V2 => {
            let Some(stop) = sassytalkie_core::ptt_frames::parse_ptt_stop_v2(decoded.payload)
            else {
                return;
            };
            floor.release_after_drain(&verified.sender_id, now);
            let ack_inner = sassytalkie_core::ptt_frames::encode_eot_ack(stop.epoch, stop.end_seq);
            let transport = Arc::clone(transport);
            let control = Arc::clone(control);
            thread::spawn(move || {
                thread::sleep(Duration::from_millis(floor_policy::DRAIN_HOLD_MS));
                let t = crate::control::now_ms();
                if let Some(sealed) = control
                    .lock()
                    .unwrap()
                    .as_ref()
                    .and_then(|c| c.seal(&ack_inner, t).ok())
                {
                    let _ = transport.lock().unwrap().send_control_datagram(&sealed);
                    transport.lock().unwrap().enqueue_relay_control(sealed);
                }
            });
        }
        _ => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sassytalkie_core::crypto::CryptoSession;

    const KEY: [u8; 32] = [0x5a; 32];

    fn paired() -> StateMachine {
        let sm = StateMachine::with_identity("6F1C2A5E-0D3B-4C7A-9E21-ABCDEF012345", "Test iPhone")
            .expect("state machine");
        sm.set_psk(&KEY);
        sm
    }

    /// A sealed relay audio frame from `sender`, as Android would send it.
    fn sealed_from(sender: &str, channel: u8) -> Vec<u8> {
        let mut enc = OpusEncoder::new().unwrap();
        let opus = enc.encode(&vec![0i16; crate::audio::FRAME_SIZE]).unwrap();
        let wire = sassytalkie_core::wire::pack_wire_frame(
            channel,
            sassytalkie_core::wire::SUBCH_MAIN,
            sender,
            "Pixel",
            sassytalkie_core::wire::now_ms(),
            &opus,
        );
        CryptoSession::from_psk(&KEY).encrypt(&wire).unwrap()
    }

    fn replay_wrap(frame: &[u8]) -> Vec<u8> {
        let mut out = vec![sassytalkie_core::protocol::OP_REPLAY_FRAME, 0, 0];
        out.extend_from_slice(frame);
        out
    }

    /// Regression: `set_psk` runs again on a re-pair and after a wipe, always
    /// under the same process epoch. It used to restart the control sequence,
    /// so peers dropped this phone's heartbeat, floor and SOS frames as
    /// replays until the counter passed its old high-water mark.
    #[test]
    fn control_sequence_survives_a_key_reinstall() {
        let sm = paired();
        let now = sassytalkie_core::wire::now_ms();
        let peer =
            sassytalkie_core::control_auth::ControlAuthCodec::new(KEY, "unpaired", "peer", 77)
                .unwrap();

        let mut last = 0;
        for _ in 0..80 {
            last = peer
                .open(&sm.relay_heartbeat_frame(), now)
                .expect("heartbeat before the reinstall")
                .sequence;
        }

        sm.wipe_session();
        sm.set_psk(&KEY);
        let after = peer
            .open(&sm.relay_heartbeat_frame(), now)
            .expect("first heartbeat after the reinstall must not look like a replay");
        assert!(after.sequence > last);
    }

    #[test]
    fn tx_ended_by_ceiling_or_preemption_does_not_stick_in_transmitting() {
        let mut sm = paired();
        // Simulate a TX that the ceiling/preemption path ended: the stored
        // state still says Transmitting, is_transmitting is already false.
        *sm.state.lock().unwrap() = AppState::Transmitting;
        sm.is_transmitting.store(false, Ordering::SeqCst);
        assert_ne!(sm.current_state(), AppState::Transmitting);

        *sm.state.lock().unwrap() = AppState::Transmitting;
        sm.on_ptt_release().unwrap();
        assert_eq!(*sm.state.lock().unwrap(), AppState::Connected);
    }

    #[test]
    fn relay_sos_is_surfaced_and_cleared_only_by_its_raiser() {
        use sassytalkie_core::emergency::{EmergencyClear, EmergencyKind, EmergencySignal};
        let sm = paired();
        let now = sassytalkie_core::wire::now_ms();
        let peer =
            sassytalkie_core::control_auth::ControlAuthCodec::new(KEY, "unpaired", "peer-a", 77)
                .unwrap();
        let other =
            sassytalkie_core::control_auth::ControlAuthCodec::new(KEY, "unpaired", "peer-b", 78)
                .unwrap();
        let sos = EmergencySignal::new("alice", EmergencyKind::Sos, now, None, None).encode();
        sm.process_relay_frame(&peer.seal(&sos, now).unwrap());
        assert!(sm.peer_emergencies_json().contains("\"alice\""));

        let clear = EmergencyClear::new("alice", now + 1).encode();
        sm.process_relay_frame(&other.seal(&clear, now).unwrap());
        assert!(sm.peer_emergencies_json().contains("\"alice\""));
        sm.process_relay_frame(&peer.seal(&clear, now).unwrap());
        assert_eq!(sm.peer_emergencies_json(), "[]");
    }

    #[test]
    fn mdm_token_blocks_untagged_qr_but_not_a_keychain_restore() {
        let host = StateMachine::with_identity("11111111-0D3B-4C7A-9E21-ABCDEF012345", "Host")
            .expect("host");
        let qr = host.generate_session_qr(1, 24, "Team").expect("qr");
        let sm = paired();
        sm.set_enrollment_token(Some("fleet-token-123".into()));
        assert_eq!(sm.import_session_qr(&qr), None);
        assert_eq!(sm.restore_session_qr(&qr), Some(1));
    }

    #[test]
    fn sender_id_fits_the_wire_so_loopback_check_holds() {
        let id = sender_id_for_install("6F1C2A5E-0D3B-4C7A-9E21-ABCDEF012345");
        assert!(id.len() <= sassytalkie_core::wire::MAX_SENDER_ID_LEN);
        assert!(id.starts_with("ios-6f1c2a5e"));
        // Stable: the same install id always maps to the same sender id.
        assert_eq!(
            id,
            sender_id_for_install("6F1C2A5E-0D3B-4C7A-9E21-ABCDEF012345")
        );
        assert!(sender_id_for_install("").starts_with("ios-"));
    }

    #[test]
    fn device_name_is_clamped_on_a_char_boundary() {
        assert_eq!(clamp_device_name("   "), "iPhone");
        let long = "é".repeat(60); // 120 bytes
        let clamped = clamp_device_name(&long);
        assert!(clamped.len() <= sassytalkie_core::wire::MAX_DEVICE_NAME_LEN);
        assert!(clamped.chars().all(|c| c == 'é'));
    }

    #[test]
    fn channel_is_clamped_to_what_sessions_support() {
        let sm = paired();
        sm.set_channel(42);
        assert_eq!(sm.get_channel(), MAX_CHANNEL);
        sm.set_channel(0);
        assert_eq!(sm.get_channel(), 1);
    }

    #[test]
    fn relay_audio_plays_and_does_not_latch_receiving() {
        let sm = paired();
        assert!(sm.process_relay_frame(&sealed_from("android-peer", 1)));
        assert!(sm.floor().is_held(crate::control::now_ms()));
        // The stored state used to be set to Receiving here and never cleared,
        // so the UI said "Receiving" for the rest of the session.
        assert_ne!(*sm.state.lock().unwrap(), AppState::Receiving);
    }

    /// Regression: an idle Android phone's presence beacon (one silent v2 frame,
    /// sequence 0, every ~10 s) held the floor, so presses were refused with
    /// "Channel busy" while nobody was talking.
    #[test]
    fn android_presence_beacon_does_not_hold_the_floor() {
        let sm = paired();
        let mut enc = OpusEncoder::new().unwrap();
        let opus = enc.encode(&vec![0i16; crate::audio::FRAME_SIZE]).unwrap();
        let now = sassytalkie_core::wire::now_ms();
        let beacon = sassytalkie_core::wire::pack_wire_frame_v2(
            1,
            sassytalkie_core::wire::SUBCH_MAIN,
            "android-peer",
            "Pixel",
            42,
            0,
            now,
            &opus,
        );
        let sealed = CryptoSession::from_psk(&KEY).encrypt(&beacon).unwrap();
        sm.process_relay_frame(&sealed);
        assert!(!sm.floor().is_held(crate::control::now_ms()));
    }

    #[test]
    fn catch_up_frames_are_unwrapped_and_deduplicated() {
        let sm = paired();
        let frame = sealed_from("android-peer", 1);
        assert!(
            sm.process_relay_frame(&replay_wrap(&frame)),
            "missed frame plays"
        );
        assert!(
            !sm.process_relay_frame(&frame),
            "same frame live again is a replay"
        );
        assert!(!sm.process_relay_frame(&replay_wrap(&frame)));
    }

    #[test]
    fn own_echo_wrong_channel_and_replayed_control_never_play() {
        let sm = paired();
        let own = sealed_from(&sm.sender_id().to_string(), 1);
        assert!(!sm.process_relay_frame(&own));
        assert!(!sm.process_relay_frame(&sealed_from("android-peer", 2)));
        let ctrl = sassytalkie_core::protocol::encode_tlv(
            sassytalkie_core::protocol::OP_AUTHENTICATED,
            &[1u8; 40],
        );
        assert!(!sm.process_relay_frame(&replay_wrap(&ctrl)));
        assert!(!sm.floor().is_held(crate::control::now_ms()));
    }
}
