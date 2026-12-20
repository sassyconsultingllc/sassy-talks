// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-A6XSZ4VDBSXO
use super::control;
use super::liveness::LivenessTracker;
/// Transport Manager - UDP Multicast Communication with Encryption
///
/// Features:
/// - Random port selection per session
/// - X25519 key exchange with peers
/// - AES-256-GCM encrypted audio packets
/// - Automatic peer discovery
///
/// Copyright 2025 Sassy Consulting LLC. All rights reserved.
use super::{
    realtime_channel, AudioFrame, RealtimeReceiver, RealtimeSender, TransportError,
    MAX_PACKET_SIZE, PEER_TIMEOUT_SECS,
};
use crate::constants::{
    DEFAULT_MULTICAST_ADDR, DEFAULT_MULTICAST_PORT, KEEPALIVE_INTERVAL_SECS, PORT_RANGE_END,
    PORT_RANGE_START,
};
use crate::protocol::{Packet, PacketType};
use crate::security::CryptoEngine;
// Shared cross-platform crypto + audio wire frame. The desktop audio plane now
// matches Android/iOS: the WHOLE core::wire frame is sealed with the QR-PSK
// CryptoSession (AES-256-GCM, nonce||ct||tag) and multicast on the shared group,
// instead of the legacy per-peer X25519 ECDH + bincode Packet path (kept only as
// a desktop↔desktop fallback when no QR session is installed).
use rand::Rng;
use sassytalkie_core::crypto::CryptoSession;
use sassytalkie_core::wire;
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::time;
use tracing::{debug, error, info, warn};

const UDP_AUDIO_CAPACITY: usize = 64;
const UDP_AUDIO_MAX_AGE: Duration = Duration::from_millis(250);

/// Transport configuration
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct TransportConfig {
    /// Multicast address
    pub multicast_addr: String,
    /// Use random port each session
    pub use_random_port: bool,
    /// Fixed port (used if use_random_port is false)
    pub fixed_port: u16,
    /// Enable encryption
    pub encryption_enabled: bool,
}

impl Default for TransportConfig {
    fn default() -> Self {
        Self {
            multicast_addr: DEFAULT_MULTICAST_ADDR.to_string(),
            // MUST be the shared fixed port (5555) to interoperate with the
            // Android/iOS phones — UDP multicast delivery is port-specific, so a
            // random port silently isolates the desktop from the phone group.
            // App-layer AES-256-GCM is the security boundary, not port obscurity.
            use_random_port: false,
            fixed_port: DEFAULT_MULTICAST_PORT,
            encryption_enabled: true, // Default to encrypted
        }
    }
}

/// Peer information with encryption state
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct PeerInfo {
    pub device_id: u32,
    pub device_name: String,
    pub address: SocketAddr,
    pub last_seen: u64,
    pub channel: u8,
    /// Peer's public key for encryption (32 bytes, hex encoded for serialization)
    #[serde(skip_serializing_if = "Option::is_none")]
    pub public_key: Option<String>,
    /// Whether we have completed key exchange with this peer
    #[serde(default)]
    pub key_exchanged: bool,
}

impl PeerInfo {
    pub fn is_active(&self) -> bool {
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        now - self.last_seen < PEER_TIMEOUT_SECS
    }

    /// Get public key as bytes
    pub fn get_public_key_bytes(&self) -> Option<[u8; 32]> {
        self.public_key.as_ref().and_then(|hex| {
            let bytes = hex::decode(hex).ok()?;
            if bytes.len() == 32 {
                let mut arr = [0u8; 32];
                arr.copy_from_slice(&bytes);
                Some(arr)
            } else {
                None
            }
        })
    }
}

/// Transport manager for UDP multicast with encryption
pub struct TransportManager {
    // Socket for sending/receiving
    socket: Arc<Socket>,
    multicast_addr: SocketAddr,

    // Actual bound port (may be random)
    bound_port: Arc<AtomicU16>,

    // Local device info
    device_id: u32,
    device_name: String,
    current_channel: Arc<RwLock<u8>>,

    // Configuration
    config: Arc<RwLock<TransportConfig>>,

    // Peer tracking
    peers: Arc<RwLock<HashMap<u32, PeerInfo>>>,

    // Encryption engines per peer (legacy desktop↔desktop X25519 ECDH path).
    crypto_engines: Arc<RwLock<HashMap<u32, CryptoEngine>>>,

    // Shared GROUP session installed from the QR PSK (core::crypto). When present
    // this is the canonical audio cipher: the whole core::wire frame is sealed
    // with it and multicast to the group, byte-identical to Android/iOS. `None`
    // until a QR session is imported (then the legacy per-peer path is bypassed).
    group_crypto: Arc<RwLock<Option<CryptoSession>>>,

    // Stable per-install sender id placed in every core::wire frame (<= 32 bytes).
    sender_id: String,

    // Our public key for sharing
    our_public_key: Arc<RwLock<Option<[u8; 32]>>>,

    // Our session identity engine — holds the static secret behind our_public_key.
    // Reused to derive EVERY per-peer session key (derive_peer_session), so both
    // sides agree on the shared key. Immutable for the session (no lock needed).
    identity: Arc<CryptoEngine>,

    // Control
    running: Arc<AtomicBool>,

    // Channels for audio data
    audio_tx: RealtimeSender<AudioFrame>,
    audio_rx: Arc<RwLock<Option<RealtimeReceiver<AudioFrame>>>>,

    // Liveness tracking
    liveness: Arc<Mutex<LivenessTracker>>,

    // Session epoch (generated once at start, used in heartbeats)
    session_epoch: u64,

    // Heartbeat sequence counter
    heartbeat_seq: Arc<AtomicU32>,
}

impl TransportManager {
    /// Create new transport manager with configuration
    pub fn new(device_id: u32, device_name: String) -> Result<Self, TransportError> {
        Self::with_config(device_id, device_name, TransportConfig::default())
    }

    /// Create with custom configuration
    pub fn with_config(
        device_id: u32,
        device_name: String,
        config: TransportConfig,
    ) -> Result<Self, TransportError> {
        info!("Initializing transport manager");
        info!("Device ID: {:08X}", device_id);
        info!("Device Name: {}", device_name);
        info!("Config: {:?}", config);

        // Determine port and create bound socket.
        // For random ports, bind_random_udp() atomically selects and binds to avoid
        // the TOCTOU race that existed in the old probe-drop-rebind pattern.
        let (socket, port) = if config.use_random_port {
            Self::bind_random_udp()?
        } else {
            let port = config.fixed_port;
            let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))
                .map_err(|e| TransportError::BindError(e.to_string()))?;
            sock.set_reuse_address(true)
                .map_err(|e| TransportError::BindError(e.to_string()))?;
            #[cfg(not(target_os = "windows"))]
            sock.set_reuse_port(true)
                .map_err(|e| TransportError::BindError(e.to_string()))?;
            let bind_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port);
            sock.bind(&bind_addr.into())
                .map_err(|e| TransportError::BindError(format!("Port {}: {}", port, e)))?;
            (sock, port)
        };

        info!("Using port: {}", port);
        let bind_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port);

        // Parse and join multicast group
        let multicast_ip: Ipv4Addr = config.multicast_addr.parse().map_err(|e| {
            TransportError::MulticastError(format!("Invalid multicast address: {}", e))
        })?;

        socket
            .join_multicast_v4(&multicast_ip, &Ipv4Addr::UNSPECIFIED)
            .map_err(|e| TransportError::MulticastError(e.to_string()))?;

        // Set multicast TTL
        socket
            .set_multicast_ttl_v4(32)
            .map_err(|e| TransportError::MulticastError(e.to_string()))?;

        // Set non-blocking
        socket
            .set_nonblocking(true)
            .map_err(|e| TransportError::BindError(e.to_string()))?;

        // Multicast sends go to this address
        let multicast_addr = SocketAddr::new(IpAddr::V4(multicast_ip), port);

        info!("✓ UDP socket bound to {}", bind_addr);
        info!("✓ Joined multicast group {}", multicast_addr);

        // Create audio channel
        let (audio_tx, audio_rx) = realtime_channel(UDP_AUDIO_CAPACITY, UDP_AUDIO_MAX_AGE);

        // Generate our session keypair for encryption. We KEEP this engine (as
        // `identity`) — it holds the static secret behind `our_public` and is reused
        // to derive every per-peer session key.
        let mut crypto = CryptoEngine::new();
        let our_public = crypto.generate_keypair();

        // Generate session epoch once for this run
        let session_epoch = control::new_session_epoch();

        Ok(Self {
            socket: Arc::new(socket),
            multicast_addr,
            bound_port: Arc::new(AtomicU16::new(port)),
            device_id,
            device_name,
            current_channel: Arc::new(RwLock::new(1)),
            config: Arc::new(RwLock::new(config)),
            peers: Arc::new(RwLock::new(HashMap::new())),
            crypto_engines: Arc::new(RwLock::new(HashMap::new())),
            group_crypto: Arc::new(RwLock::new(None)),
            sender_id: format!("desk-{:08x}", device_id),
            our_public_key: Arc::new(RwLock::new(Some(our_public))),
            identity: Arc::new(crypto),
            running: Arc::new(AtomicBool::new(false)),
            audio_tx,
            audio_rx: Arc::new(RwLock::new(Some(audio_rx))),
            liveness: Arc::new(Mutex::new(LivenessTracker::new())),
            session_epoch,
            heartbeat_seq: Arc::new(AtomicU32::new(0)),
        })
    }

    /// Bind a UDP socket to a random available port in the dynamic range.
    ///
    /// SECURITY FIX (CRITICAL-4): Previously this function used a probe-drop-rebind
    /// pattern (bind a test socket, drop it to release the port, return the port number,
    /// then bind the real socket). That pattern has a TOCTOU race: another process can
    /// claim the port between the drop and the real bind. The fix binds the real socket
    /// directly in the loop and returns it, eliminating the race entirely.
    fn bind_random_udp() -> Result<(Socket, u16), TransportError> {
        let mut rng = rand::thread_rng();

        for _ in 0..100 {
            let port = rng.gen_range(PORT_RANGE_START..=PORT_RANGE_END);
            let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port);

            match Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP)) {
                Ok(sock) => {
                    // Allow multiple processes to bind to same port (set before bind)
                    let _ = sock.set_reuse_address(true);
                    #[cfg(not(target_os = "windows"))]
                    let _ = sock.set_reuse_port(true);

                    match sock.bind(&addr.into()) {
                        Ok(()) => {
                            info!("Selected random port: {}", port);
                            return Ok((sock, port));
                        }
                        Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => continue,
                        Err(e) => {
                            return Err(TransportError::BindError(format!("Port {}: {}", port, e)));
                        }
                    }
                }
                Err(e) => return Err(TransportError::BindError(e.to_string())),
            }
        }

        Err(TransportError::NoPortAvailable)
    }

    /// Start transport (discovery + receive loop)
    pub async fn start(&self) -> Result<(), TransportError> {
        info!("Starting transport manager");

        self.running.store(true, Ordering::Relaxed);

        // Start discovery beacon with our public key
        let device_id = self.device_id;
        let device_name = self.device_name.clone();
        let socket = Arc::clone(&self.socket);
        let multicast_addr = self.multicast_addr;
        let channel = Arc::clone(&self.current_channel);
        let running = Arc::clone(&self.running);
        let our_public_key = Arc::clone(&self.our_public_key);
        let config = Arc::clone(&self.config);

        tokio::spawn(async move {
            let mut interval = time::interval(Duration::from_secs(super::BEACON_INTERVAL_SECS));

            while running.load(Ordering::Relaxed) {
                interval.tick().await;

                let current_channel = *channel.read().unwrap();
                let public_key = our_public_key.read().unwrap().clone();
                let encryption_enabled = config.read().unwrap().encryption_enabled;

                // Include our public key in discovery for key exchange
                let packet = if encryption_enabled {
                    Packet::discovery_with_key(
                        device_id,
                        device_name.clone(),
                        current_channel,
                        public_key,
                    )
                } else {
                    Packet::discovery(device_id, device_name.clone(), current_channel)
                };

                if let Ok(data) = packet.serialize() {
                    if let Err(e) = socket.send_to(&data, &multicast_addr.into()) {
                        error!("Failed to send discovery: {}", e);
                    }
                }
            }
        });

        // Start keepalive loop (sends between discovery beacons to maintain peer connections)
        let device_id_ka = self.device_id;
        let socket_ka = Arc::clone(&self.socket);
        let multicast_addr_ka = self.multicast_addr;
        let running_ka = Arc::clone(&self.running);
        let peers_ka = Arc::clone(&self.peers);

        tokio::spawn(async move {
            let mut interval = time::interval(Duration::from_secs(KEEPALIVE_INTERVAL_SECS));

            while running_ka.load(Ordering::Relaxed) {
                interval.tick().await;

                // Only send keepalive if we have active peers
                let has_peers = !peers_ka.read().unwrap().is_empty();
                if has_peers {
                    let packet = Packet::keep_alive(device_id_ka);

                    if let Ok(data) = packet.serialize() {
                        if let Err(e) = socket_ka.send_to(&data, &multicast_addr_ka.into()) {
                            warn!("Failed to send keepalive: {}", e);
                        } else {
                            debug!("Sent keepalive to multicast group");
                        }
                    }
                }
            }
        });

        // Start heartbeat emit loop (every 2 seconds)
        let socket_hb = Arc::clone(&self.socket);
        let multicast_addr_hb = self.multicast_addr;
        let running_hb = Arc::clone(&self.running);
        let liveness_hb = Arc::clone(&self.liveness);
        let hb_seq = Arc::clone(&self.heartbeat_seq);
        let hb_epoch = self.session_epoch;
        let device_id_hb = self.device_id;

        tokio::spawn(async move {
            let mut interval = time::interval(Duration::from_secs(2));
            let peer_key = format!("{:08X}", device_id_hb);

            while running_hb.load(Ordering::Relaxed) {
                interval.tick().await;

                let seq = hb_seq.fetch_add(1, Ordering::Relaxed);
                let now_ms = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_millis() as u64;

                // Record that we sent this heartbeat (for RTT calculation when echoed back)
                liveness_hb
                    .lock()
                    .unwrap()
                    .on_heartbeat_sent(&peer_key, hb_epoch, seq, now_ms);

                let frame = control::encode_heartbeat(
                    hb_epoch,
                    seq,
                    now_ms,
                    control::PresenceState::Idle,
                    0,
                );

                if let Err(e) = socket_hb.send_to(&frame, &multicast_addr_hb.into()) {
                    warn!("Failed to send heartbeat: {}", e);
                } else {
                    debug!("Sent heartbeat seq={} epoch={:#x}", seq, hb_epoch);
                }
            }
        });

        // Start receive loop
        let socket_rx = Arc::clone(&self.socket);
        let peers = Arc::clone(&self.peers);
        let crypto_engines = Arc::clone(&self.crypto_engines);
        let our_public_key = Arc::clone(&self.our_public_key);
        let audio_tx = self.audio_tx.clone();
        let running_rx = Arc::clone(&self.running);
        let device_id_rx = self.device_id;
        let config = Arc::clone(&self.config);
        let liveness_rx = Arc::clone(&self.liveness);
        let identity_rx = Arc::clone(&self.identity);
        let group_crypto_rx = Arc::clone(&self.group_crypto);
        let sender_id_rx = self.sender_id.clone();

        // Dedicated OS thread, NOT a tokio task: recv_from on the socket2 socket
        // is a blocking syscall (the socket is non-blocking, so it returns
        // WouldBlock and we poll). Running that poll on a tokio worker monopolized
        // a runtime thread and forced a busy-sleep. On its own thread it can block
        // freely without starving the async runtime. Everything it touches
        // (RwLocks, the unbounded mpsc sender) is sync, so no runtime is needed.
        std::thread::Builder::new()
            .name("transport-rx".into())
            .spawn(move || {
            let mut buf = vec![std::mem::MaybeUninit::<u8>::uninit(); MAX_PACKET_SIZE];

            while running_rx.load(Ordering::Relaxed) {
                match socket_rx.recv_from(&mut buf) {
                    Ok((size, src_addr)) => {
                        // SAFETY: recv_from initializes the buffer up to `size` bytes
                        let received = unsafe {
                            std::slice::from_raw_parts(buf.as_ptr() as *const u8, size)
                        };

                        // ── Cross-platform GROUP audio plane (Android/iOS) ──
                        // With a QR session PSK installed, a datagram that decrypts
                        // under it (valid GCM tag) IS a shared core::wire frame.
                        // Try this FIRST: sealed audio has a random first byte and
                        // would otherwise be misclassified as a control frame. The
                        // 128-bit GCM tag makes false positives (a legacy/control
                        // frame "decrypting") astronomically unlikely.
                        let group_plain = {
                            let guard = group_crypto_rx.read().unwrap();
                            match guard.as_ref() {
                                Some(crypto) => crypto.decrypt(received).ok(),
                                None => None,
                            }
                        };
                        if let Some(plain) = group_plain {
                            if let Ok((_ch, _sub, sender, _name, ts, opus)) =
                                wire::unpack_wire_frame(&plain)
                            {
                                // Skip our own multicast loopback.
                                if sender != sender_id_rx {
                                    let _ = audio_tx.try_send(AudioFrame {
                                        sender,
                                        timestamp: ts,
                                        opus,
                                    });
                                }
                            }
                            continue;
                        }

                        // Control frames have first byte >= 0x10; handle before Packet deserialize
                        if received.first().copied().unwrap_or(0) >= 0x10 {
                            if let Some(decoded) = control::decode(received) {
                                if decoded.opcode == control::OP_HEARTBEAT {
                                    if let Some(hb) = control::parse_heartbeat(&decoded.payload) {
                                        let now_ms = SystemTime::now()
                                            .duration_since(UNIX_EPOCH)
                                            .unwrap_or_default()
                                            .as_millis() as u64;
                                        let peer_key = src_addr
                                            .as_socket()
                                            .map(|a| a.to_string())
                                            .unwrap_or_else(|| "unknown".to_string());
                                        liveness_rx.lock().unwrap().on_heartbeat(
                                            &peer_key,
                                            hb.epoch,
                                            hb.seq,
                                            hb.ts_ms,
                                            now_ms,
                                            hb.state.as_byte(),
                                        );
                                        debug!("Received heartbeat from {} seq={} epoch={:#x}",
                                               peer_key, hb.seq, hb.epoch);
                                    }
                                }
                            }
                            continue;
                        }

                        if let Ok(packet) = Packet::deserialize(received) {
                            // Ignore own packets
                            if packet.device_id == device_id_rx {
                                continue;
                            }

                            match packet.packet_type {
                                PacketType::Discovery { device_name, channel } => {
                                    // Skip (don't panic) if the source isn't an IP
                                    // socket — recv_from on our UDP socket always
                                    // yields one, but as_socket() returns Option.
                                    let src = match src_addr.as_socket() {
                                        Some(a) => a,
                                        None => continue,
                                    };
                                    // Update peer info
                                    let peer = PeerInfo {
                                        device_id: packet.device_id,
                                        device_name,
                                        address: src,
                                        last_seen: SystemTime::now()
                                            .duration_since(UNIX_EPOCH)
                                            .unwrap_or_default()
                                            .as_secs(),
                                        channel,
                                        public_key: None,
                                        key_exchanged: false,
                                    };

                                    peers.write().unwrap().insert(packet.device_id, peer);
                                }
                                PacketType::DiscoveryWithKey { device_name, channel, public_key } => {
                                    let src = match src_addr.as_socket() {
                                        Some(a) => a,
                                        None => continue,
                                    };
                                    // Handle discovery with public key
                                    let mut peer = PeerInfo {
                                        device_id: packet.device_id,
                                        device_name,
                                        address: src,
                                        last_seen: SystemTime::now()
                                            .duration_since(UNIX_EPOCH)
                                            .unwrap_or_default()
                                            .as_secs(),
                                        channel,
                                        public_key: public_key.map(|k| hex::encode(k)),
                                        key_exchanged: false,
                                    };

                                    // Perform key exchange if we have their public key
                                    if let Some(peer_public) = peer.get_public_key_bytes() {
                                        let encryption_enabled = config.read().unwrap().encryption_enabled;

                                        if encryption_enabled {
                                            // Lock ordering: always acquire crypto_engines BEFORE peers.
                                            // Complete all crypto_engines mutations first, then drop the
                                            // guard, and only then acquire peers — this prevents a
                                            // lock-ordering inversion if any future path ever holds
                                            // peers while trying to acquire crypto_engines.
                                            let key_exchange_succeeded = {
                                                let mut engines = crypto_engines.write().unwrap();
                                                if !engines.contains_key(&packet.device_id) {
                                                    // Derive the per-peer key from OUR advertised identity
                                                    // secret + the peer's public key (symmetric ECDH).
                                                    match identity_rx.derive_peer_session(&peer_public) {
                                                        Ok(engine) => {
                                                            info!("Key exchange completed with peer {:08X}", packet.device_id);
                                                            engines.insert(packet.device_id, engine);
                                                            true
                                                        }
                                                        Err(e) => {
                                                            warn!("Key derivation failed for peer {:08X}: {:?}", packet.device_id, e);
                                                            false
                                                        }
                                                    }
                                                } else {
                                                    false
                                                }
                                                // `engines` (crypto_engines write guard) is dropped here
                                            };

                                            // Mark the peer as encrypted iff we now hold a ready
                                            // engine for it. The OLD code did get_mut() BEFORE the
                                            // peer was inserted below (always a no-op on first
                                            // contact), and the unconditional insert at the end of
                                            // this arm then overwrote key_exchanged with false — so
                                            // it was never actually true. Set it on the `peer` we're
                                            // about to insert instead. (engines write guard already
                                            // dropped above, so this read can't self-deadlock.)
                                            peer.key_exchanged = key_exchange_succeeded
                                                || crypto_engines.read().unwrap().contains_key(&packet.device_id);
                                        }
                                    }

                                    peers.write().unwrap().insert(packet.device_id, peer);
                                }
                                PacketType::Audio { .. } | PacketType::EncryptedAudio { .. } => {
                                    // Legacy per-peer / plaintext audio plane is
                                    // disabled: its keys were never authenticated
                                    // and it bypassed floor control. Only frames
                                    // sealed under the QR group key (handled above)
                                    // are played.
                                    debug!("Dropping legacy audio packet from {:08X}", packet.device_id);
                                }
                                PacketType::KeepAlive => {
                                    // Update last seen
                                    if let Some(peer) = peers.write().unwrap().get_mut(&packet.device_id) {
                                        peer.last_seen = SystemTime::now()
                                            .duration_since(UNIX_EPOCH)
                                            .unwrap_or_default()
                                            .as_secs();
                                    }
                                }
                                PacketType::KeyExchange { public_key } => {
                                    // Handle explicit key exchange request
                                    debug!("Received key exchange from {:08X}", packet.device_id);
                                    let encryption_enabled = config.read().unwrap().encryption_enabled;

                                    if encryption_enabled {
                                        let mut engines = crypto_engines.write().unwrap();
                                        if !engines.contains_key(&packet.device_id) {
                                            match identity_rx.derive_peer_session(&public_key) {
                                                Ok(engine) => {
                                                    info!("Key exchange completed with peer {:08X}", packet.device_id);
                                                    engines.insert(packet.device_id, engine);
                                                }
                                                Err(e) => warn!("Key derivation failed for peer {:08X}: {:?}", packet.device_id, e),
                                            }
                                        }
                                    }
                                }
                                PacketType::KeyExchangeResponse { public_key, success } => {
                                    // Handle key exchange response
                                    if success {
                                        debug!("Key exchange response (success) from {:08X}", packet.device_id);
                                        let encryption_enabled = config.read().unwrap().encryption_enabled;

                                        if encryption_enabled {
                                            let mut engines = crypto_engines.write().unwrap();
                                            if !engines.contains_key(&packet.device_id) {
                                                if let Ok(engine) = identity_rx.derive_peer_session(&public_key) {
                                                    engines.insert(packet.device_id, engine);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        // No data available — blocking sleep on this dedicated
                        // thread (does not occupy a tokio worker). 2ms keeps
                        // inbound latency low without spinning the CPU.
                        std::thread::sleep(Duration::from_millis(2));
                    }
                    Err(e) => {
                        error!("Receive error: {}", e);
                    }
                }
            }
        })
        .map_err(|e| TransportError::IoError(std::io::Error::new(std::io::ErrorKind::Other, e)))?;

        info!("✓ Transport manager started");
        Ok(())
    }

    /// Stop transport
    pub fn stop(&self) {
        info!("Stopping transport manager");
        self.running.store(false, Ordering::Relaxed);
    }

    /// Install the shared GROUP session key (the QR PSK), switching the audio
    /// plane to the cross-platform `core::wire` + `core::crypto` path. After this,
    /// `send_audio` seals whole wire frames with this key and multicasts them, and
    /// the RX loop decrypts inbound group frames — byte-identical to Android/iOS.
    pub fn set_session_psk(&self, key: &[u8; 32]) {
        *self.group_crypto.write().unwrap() = Some(CryptoSession::from_psk(key));
        info!("Transport: group session installed (core::wire audio plane active)");
    }

    pub fn clear_session_psk(&self) {
        *self.group_crypto.write().unwrap() = None;
        info!("Transport: group session cleared");
    }

    /// Send audio data (with encryption if enabled)
    pub fn send_audio(&self, audio_data: &[u8]) -> Result<(), TransportError> {
        self.send_audio_at(audio_data, None)
    }

    /// Stamp a shared timestamp so relay+UDP fan-out dedups as one frame on RX.
    pub fn send_audio_at(
        &self,
        audio_data: &[u8],
        timestamp: Option<u64>,
    ) -> Result<(), TransportError> {
        let channel = *self.current_channel.read().unwrap();
        let ts = timestamp.unwrap_or_else(wire::now_ms);

        // ── Cross-platform GROUP path (matches Android/iOS) ──
        // With a QR session PSK installed, seal the WHOLE core::wire frame with the
        // group CryptoSession and multicast ONE copy to the group — byte-identical
        // to the Android/iOS multicast audio plane. Bypasses the legacy per-peer
        // X25519 path entirely.
        let group_sealed = {
            let mut guard = self.group_crypto.write().unwrap();
            match guard.as_mut() {
                Some(crypto) => {
                    let frame = wire::pack_wire_frame(
                        channel,
                        wire::SUBCH_MAIN,
                        &self.sender_id,
                        &self.device_name,
                        ts,
                        audio_data,
                    );
                    Some(
                        crypto
                            .encrypt(&frame)
                            .map_err(TransportError::EncryptionError)?,
                    )
                }
                None => None,
            }
        };
        if let Some(sealed) = group_sealed {
            self.socket
                .send_to(&sealed, &self.multicast_addr.into())
                .map_err(TransportError::IoError)?;
            return Ok(());
        }

        // No group session: refuse. The legacy per-peer path did unauthenticated
        // X25519 against whatever key a LAN host advertised (any host on the
        // Wi-Fi received the audio), and the plaintext branch multicast raw
        // Opus. Audio leaves this device only under the QR session PSK, the
        // same rule Android and iOS enforce.
        warn!("send_audio: no QR session key installed — refusing to transmit");
        Err(TransportError::EncryptionError(
            "join or create a session (QR) before transmitting on the LAN".into(),
        ))
    }

    /// Get received audio receiver
    pub fn take_audio_receiver(&self) -> Option<RealtimeReceiver<AudioFrame>> {
        self.audio_rx.write().unwrap().take()
    }

    /// Bounded UDP ingress queue counters for diagnostics.
    pub fn queue_metrics(&self) -> super::QueueMetricsSnapshot {
        self.audio_tx.metrics()
    }

    /// Get list of active peers
    pub fn get_peers(&self) -> Vec<PeerInfo> {
        let peers = self.peers.read().unwrap();
        peers.values().filter(|p| p.is_active()).cloned().collect()
    }

    /// Get peer count
    pub fn peer_count(&self) -> usize {
        self.get_peers().len()
    }

    /// Set channel
    pub fn set_channel(&self, channel: u8) {
        use crate::constants::{MAX_CHANNEL, MIN_CHANNEL};
        let clamped = channel.clamp(MIN_CHANNEL, MAX_CHANNEL);
        *self.current_channel.write().unwrap() = clamped;
        info!("Channel changed to {}", clamped);
    }

    /// Get current channel
    pub fn get_channel(&self) -> u8 {
        *self.current_channel.read().unwrap()
    }

    /// Get bound port
    pub fn get_port(&self) -> u16 {
        self.bound_port.load(Ordering::Relaxed)
    }

    /// Update configuration
    pub fn update_config(&self, new_config: TransportConfig) {
        *self.config.write().unwrap() = new_config;
    }

    /// Get current configuration
    pub fn get_config(&self) -> TransportConfig {
        self.config.read().unwrap().clone()
    }

    /// Check if running
    pub fn is_running(&self) -> bool {
        self.running.load(Ordering::Relaxed)
    }

    /// Check if encryption is active with any peer
    pub fn is_encrypted(&self) -> bool {
        let engines = self.crypto_engines.read().unwrap();
        engines.values().any(|e| e.is_ready())
    }

    /// Get our public key (hex encoded)
    pub fn get_public_key(&self) -> Option<String> {
        self.our_public_key.read().unwrap().map(|k| hex::encode(k))
    }

    /// Get connection quality for each known peer.
    /// Returns a vec of (peer_id_hex, health_str, rtt_ms_option, transport_str).
    pub fn get_connection_quality(&self) -> Vec<(String, String, Option<u32>, String)> {
        let peers = self.peers.read().unwrap();
        let liveness = self.liveness.lock().unwrap();

        let now_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;

        peers
            .values()
            .filter(|p| p.is_active())
            .map(|p| {
                // Liveness is keyed by socket address string
                let addr_key = p.address.to_string();
                let health = match liveness.health(&addr_key, now_ms) {
                    super::liveness::PeerHealth::Healthy => "healthy",
                    super::liveness::PeerHealth::Degraded => "degraded",
                    super::liveness::PeerHealth::Stale => "stale",
                };
                let rtt = liveness.rtt_ms(&addr_key);
                let peer_id_hex = format!("{:08X}", p.device_id);
                // All peers on desktop are reached via UDP multicast
                let transport = "UDP".to_string();
                (peer_id_hex, health.to_string(), rtt, transport)
            })
            .collect()
    }
}

impl Drop for TransportManager {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn test_transport_creation() {
        let transport = TransportManager::new(0x12345678, "Test Device".to_string());
        assert!(transport.is_ok());
    }

    #[tokio::test]
    async fn test_channel_change() {
        let transport = TransportManager::new(0x12345678, "Test Device".to_string()).unwrap();

        assert_eq!(transport.get_channel(), 1);
        transport.set_channel(42);
        // Should be clamped to MAX_CHANNEL (16)
        assert_eq!(transport.get_channel(), 16);

        transport.set_channel(8);
        assert_eq!(transport.get_channel(), 8);
    }

    #[tokio::test]
    async fn test_random_port() {
        let config = TransportConfig {
            use_random_port: true,
            ..Default::default()
        };

        let transport =
            TransportManager::with_config(0x12345678, "Test".to_string(), config).unwrap();
        let port = transport.get_port();

        assert!(port >= PORT_RANGE_START);
        assert!(port <= PORT_RANGE_END);
    }

    #[tokio::test]
    async fn test_encryption_disabled() {
        let config = TransportConfig {
            encryption_enabled: false,
            ..Default::default()
        };

        let transport =
            TransportManager::with_config(0x12345678, "Test".to_string(), config).unwrap();
        assert!(!transport.is_encrypted());
    }
}
