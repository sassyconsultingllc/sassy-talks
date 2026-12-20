// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-XY5S3HJSKJBC
//! wire — the audio DATA-plane frame shared by every SassyTalkie endpoint.
//!
//! This is the multicast/relay audio frame (distinct from the control-plane
//! opcodes in [`crate::protocol`]). It carries one Opus frame plus the minimal
//! routing/identity header every receiver needs to attribute and mix audio.
//!
//! It lives here, in `sassytalkie-core`, for the SAME reason `protocol` does:
//! the format was previously defined only in `android-native`
//! (`audio_pipeline::pack_wire_frame`), so the iOS and desktop consumers had no
//! shared definition to build against and could silently drift out of byte
//! compatibility. Every platform now packs/unpacks through this one function,
//! so an iOS frame and an Android frame are byte-identical on the wire.
//!
//! # Frame layout
//!
//! ```text
//! [channel:u8]
//! [subchannel:u8]                 0=Main, 1=A, 2=B
//! [marker=0xff:u8][version=2:u8]  absent in legacy frames
//! [stream_epoch:u64 LE]           random/new for each PTT capture stream
//! [sequence:u32 LE]               monotonic within stream_epoch
//! [sender_id_len:u8]              <= MAX_SENDER_ID_LEN
//! [sender_id: sender_id_len]      UTF-8, the stable per-install id
//! [device_name_len:u8]           <= MAX_DEVICE_NAME_LEN
//! [device_name: device_name_len] UTF-8, human-readable
//! [timestamp:u64 LE]             ms since unix epoch (capture time)
//! [compressed_audio: rest]       one Opus frame
//! ```
//!
//! The WHOLE frame is then sealed by the transport's `CryptoSession`
//! (`nonce||ct||tag`, AES-256-GCM) before it touches the socket — identity and
//! routing header included, so the relay/observer sees only ciphertext. Keep
//! this in lock-step across platforms: changing a field is a breaking wire
//! change (see the `protocol` module preamble).

/// Maximum sender id length on the wire (bytes). Longer ids are truncated by
/// [`pack_wire_frame`]; [`unpack_wire_frame`] rejects frames claiming more.
pub const MAX_SENDER_ID_LEN: usize = 32;

/// Maximum device-name length on the wire (bytes). Same truncate-on-pack /
/// reject-on-unpack contract as [`MAX_SENDER_ID_LEN`].
pub const MAX_DEVICE_NAME_LEN: usize = 64;

/// Minimum decodable legacy frame: channel + subchannel + id_len + name_len +
/// timestamp, with zero-length id and name = 12 bytes.
const MIN_FRAME_LEN: usize = 12;
const V2_MARKER: u8 = 0xff;
const V2_VERSION: u8 = 2;
const V2_PREFIX_LEN: usize = 2 + 1 + 1 + 8 + 4;

/// Parsed logical audio frame. `stream_epoch == 0` identifies a legacy frame;
/// for legacy input `sequence` is derived from the low 32 bits of timestamp.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WireAudioFrame {
    pub channel: u8,
    pub subchannel: u8,
    pub sender_id: String,
    pub device_name: String,
    pub stream_epoch: u64,
    pub sequence: u32,
    pub timestamp: u64,
    pub compressed: Vec<u8>,
}

/// Subchannel: main/default.
pub const SUBCH_MAIN: u8 = 0;
/// Subchannel A.
pub const SUBCH_A: u8 = 1;
/// Subchannel B.
pub const SUBCH_B: u8 = 2;

/// Current time in milliseconds since the unix epoch (the `timestamp` field).
pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// Longest prefix of `s` that fits in `max` bytes without splitting a UTF-8
/// character, so a clipped name never decodes to U+FFFD on the receiver.
fn utf8_prefix_len(s: &str, max: usize) -> usize {
    let mut n = s.len().min(max);
    while n > 0 && !s.is_char_boundary(n) {
        n -= 1;
    }
    n
}

/// Encapsulate one Opus frame for transport over the wire.
///
/// `sender_id` / `device_name` are truncated to their max lengths on a UTF-8
/// character boundary. The returned buffer is the
/// cleartext frame — the transport seals it before sending.
pub fn pack_wire_frame(
    channel: u8,
    subchannel: u8,
    sender_id: &str,
    device_name: &str,
    timestamp: u64,
    compressed: &[u8],
) -> Vec<u8> {
    let id_bytes = sender_id.as_bytes();
    let id_len = utf8_prefix_len(sender_id, MAX_SENDER_ID_LEN);
    let name_bytes = device_name.as_bytes();
    let name_len = utf8_prefix_len(device_name, MAX_DEVICE_NAME_LEN);

    let mut packet = Vec::with_capacity(2 + 1 + id_len + 1 + name_len + 8 + compressed.len());
    packet.push(channel);
    packet.push(subchannel);
    packet.push(id_len as u8);
    packet.extend_from_slice(&id_bytes[..id_len]);
    packet.push(name_len as u8);
    packet.extend_from_slice(&name_bytes[..name_len]);
    packet.extend_from_slice(&timestamp.to_le_bytes());
    packet.extend_from_slice(compressed);
    packet
}

/// Pack a v2 logical audio frame with an explicit stream epoch and sequence.
///
/// The `0xff` marker is impossible for a valid legacy sender-id length, so the
/// shared decoder can accept both layouts without guessing. Legacy frames
/// remain accepted indefinitely; transmitters can migrate independently.
pub fn pack_wire_frame_v2(
    channel: u8,
    subchannel: u8,
    sender_id: &str,
    device_name: &str,
    stream_epoch: u64,
    sequence: u32,
    timestamp: u64,
    compressed: &[u8],
) -> Vec<u8> {
    let id_bytes = sender_id.as_bytes();
    let id_len = utf8_prefix_len(sender_id, MAX_SENDER_ID_LEN);
    let name_bytes = device_name.as_bytes();
    let name_len = utf8_prefix_len(device_name, MAX_DEVICE_NAME_LEN);
    let mut packet =
        Vec::with_capacity(V2_PREFIX_LEN + 1 + id_len + 1 + name_len + 8 + compressed.len());
    packet.extend_from_slice(&[channel, subchannel, V2_MARKER, V2_VERSION]);
    packet.extend_from_slice(&stream_epoch.to_le_bytes());
    packet.extend_from_slice(&sequence.to_le_bytes());
    packet.push(id_len as u8);
    packet.extend_from_slice(&id_bytes[..id_len]);
    packet.push(name_len as u8);
    packet.extend_from_slice(&name_bytes[..name_len]);
    packet.extend_from_slice(&timestamp.to_le_bytes());
    packet.extend_from_slice(compressed);
    packet
}

/// Parse either a legacy or v2 logical audio frame.
pub fn unpack_wire_frame_detailed(data: &[u8]) -> Result<WireAudioFrame, String> {
    if data.len() < MIN_FRAME_LEN {
        return Err(format!("Wire frame too short: {} bytes", data.len()));
    }
    let channel = data[0];
    let subchannel = data[1];
    let is_v2 = data.get(2) == Some(&V2_MARKER);
    let (stream_epoch, sequence, id_len_offset) = if is_v2 {
        if data.len() < V2_PREFIX_LEN + 1 || data[3] != V2_VERSION {
            return Err("Unsupported or truncated v2 wire frame".to_string());
        }
        (
            u64::from_le_bytes(data[4..12].try_into().unwrap()),
            u32::from_le_bytes(data[12..16].try_into().unwrap()),
            16,
        )
    } else {
        (0, 0, 2)
    };
    let id_len = data[id_len_offset] as usize;
    if id_len > MAX_SENDER_ID_LEN || data.len() < id_len_offset + 1 + id_len + 1 {
        return Err(format!("Invalid sender_id length: {}", id_len));
    }
    let id_start = id_len_offset + 1;
    let sender_id = String::from_utf8_lossy(&data[id_start..id_start + id_len]).to_string();
    let name_len_offset = id_start + id_len;
    let name_len = data[name_len_offset] as usize;
    if name_len > MAX_DEVICE_NAME_LEN || data.len() < name_len_offset + 1 + name_len + 8 {
        return Err(format!("Invalid device_name length: {}", name_len));
    }
    let name_start = name_len_offset + 1;
    let device_name = String::from_utf8_lossy(&data[name_start..name_start + name_len]).to_string();
    let ts_offset = name_start + name_len;
    let timestamp = u64::from_le_bytes(data[ts_offset..ts_offset + 8].try_into().unwrap());
    Ok(WireAudioFrame {
        channel,
        subchannel,
        sender_id,
        device_name,
        stream_epoch,
        sequence: if is_v2 { sequence } else { timestamp as u32 },
        timestamp,
        compressed: data[ts_offset + 8..].to_vec(),
    })
}

/// Parse a wire frame back into its components.
///
/// Returns `(channel, subchannel, sender_id, device_name, timestamp,
/// compressed_audio)` or an error string describing the malformation. Hostile
/// length fields are bounds-checked against `MAX_*` and the buffer length, so a
/// crafted frame cannot index out of bounds.
pub fn unpack_wire_frame(data: &[u8]) -> Result<(u8, u8, String, String, u64, Vec<u8>), String> {
    let frame = unpack_wire_frame_detailed(data)?;
    Ok((
        frame.channel,
        frame.subchannel,
        frame.sender_id,
        frame.device_name,
        frame.timestamp,
        frame.compressed,
    ))
}

/// Audio freshness gate against replayed old audio (CRYPTO-001).
///
/// The AEAD replay window is a bounded FIFO held in RAM: once it rolls over,
/// or after the receiver restarts, an authentic frame captured hours ago opens
/// again and would play as live ("shots fired at X"). The wire timestamp is
/// the sender's wall clock, which can be off by minutes on a field phone, so
/// an absolute "now +/- N s" check would mute a skewed sender entirely.
/// Instead each sender's clock offset is learned from its freshest frame and
/// a frame is played only when it is no more than [`FRESHNESS_TOLERANCE_MS`]
/// older than that sender's freshest offset. Frames more than
/// [`FRESHNESS_HARD_MAX_MS`] old by our clock are refused outright, which also
/// covers the first frames after a restart before an offset is learned.
pub struct AudioFreshness {
    /// sender -> (current baseline offset; receiver time of the last
    /// accepted frame; the smallest offset ever seen, which re-learning can
    /// never move more than an hour past, so replays cannot be chained back
    /// an hour at a time).
    offsets: std::collections::HashMap<String, (i64, u64, i64)>,
    order: std::collections::VecDeque<String>,
}

/// Longest legitimate lateness: Android buffer mode stamps frames at record
/// time and sends them after release, so a full 300 s native TX ceiling
/// arrives up to 300 s "late"; plus 15 s catch-up and relay queueing.
pub const FRESHNESS_TOLERANCE_MS: i64 = 360_000;
/// After this much silence from a sender its offset is re-learned, so an NTP
/// or NITZ clock correction on either phone cannot mute a teammate for good.
pub const FRESHNESS_RELEARN_GAP_MS: u64 = 60_000;
/// A re-learn may move the offset later by at most this much, so audio older
/// than about an hour still cannot be replayed after a pause.
pub const FRESHNESS_RELEARN_MAX_SHIFT_MS: i64 = 60 * 60 * 1000;
/// Absolute bound on how old a frame may be by the receiver's clock.
pub const FRESHNESS_HARD_MAX_MS: i64 = 24 * 60 * 60 * 1000;
/// Frames stamped further ahead of the receiver than this are refused.
pub const FRESHNESS_MAX_FUTURE_MS: i64 = 60 * 60 * 1000;
const FRESHNESS_MAX_SENDERS: usize = 256;

impl Default for AudioFreshness {
    fn default() -> Self {
        Self::new()
    }
}

impl AudioFreshness {
    pub fn new() -> Self {
        Self {
            offsets: std::collections::HashMap::new(),
            order: std::collections::VecDeque::new(),
        }
    }

    /// True when the frame may be played. Updates the sender's learned offset.
    pub fn accept(&mut self, sender_id: &str, timestamp_ms: u64, now_ms: u64) -> bool {
        let offset = now_ms as i64 - timestamp_ms as i64;
        // Far-future frames would become the sender's baseline and mute its
        // real audio; no sane clock is an hour ahead.
        if offset > FRESHNESS_HARD_MAX_MS || offset < -FRESHNESS_MAX_FUTURE_MS {
            return false;
        }
        match self.offsets.get_mut(sender_id) {
            Some((best, last_ms, floor)) => {
                if offset < *best {
                    *best = offset;
                    *last_ms = now_ms;
                    *floor = (*floor).min(offset);
                    true
                } else if offset - *best <= FRESHNESS_TOLERANCE_MS {
                    *last_ms = now_ms;
                    true
                } else if now_ms.saturating_sub(*last_ms) >= FRESHNESS_RELEARN_GAP_MS
                    && offset - *floor <= FRESHNESS_RELEARN_MAX_SHIFT_MS
                {
                    *best = offset;
                    *last_ms = now_ms;
                    true
                } else {
                    false
                }
            }
            None => {
                if self.offsets.len() >= FRESHNESS_MAX_SENDERS {
                    if let Some(old) = self.order.pop_front() {
                        self.offsets.remove(&old);
                    }
                }
                self.offsets
                    .insert(sender_id.to_string(), (offset, now_ms, offset));
                self.order.push_back(sender_id.to_string());
                true
            }
        }
    }
}

#[cfg(test)]
mod freshness_tests {
    use super::*;

    const NOW: u64 = 1_700_000_000_000;

    #[test]
    fn skewed_sender_is_heard_but_its_old_audio_is_not_replayed() {
        let mut f = AudioFreshness::new();
        // Sender clock 10 minutes behind: still plays.
        let skew = 600_000;
        assert!(f.accept("a", NOW - skew, NOW));
        assert!(f.accept("a", NOW + 20 - skew, NOW + 20));
        // Catch-up of a frame 10 s old still plays, and so does a buffer-mode
        // burst recorded up to 5 minutes before it is sent.
        assert!(f.accept("a", NOW + 1_000 - skew - 10_000, NOW + 1_000));
        assert!(f.accept("a", NOW + 1_500 - skew - 300_000, NOW + 1_500));
        // The same sender's audio from two hours earlier does not, even
        // after a pause.
        assert!(!f.accept("a", NOW - skew - 7_200_000, NOW + 2_000));
        assert!(!f.accept("a", NOW - skew - 7_200_000, NOW + 200_000));
    }

    #[test]
    fn replays_cannot_be_chained_back_an_hour_at_a_time() {
        let mut f = AudioFreshness::new();
        assert!(f.accept("a", NOW, NOW));
        let hour = 3_600_000u64;
        // 50 min back after a pause: allowed once (clock-correction path).
        let t1 = NOW + 61_000;
        assert!(f.accept("a", t1 - 61_000 - 50 * 60_000, t1));
        // Another 50 min back after another pause would total 100 min.
        let t2 = t1 + 61_000;
        assert!(!f.accept("a", t2 - 122_000 - 100 * 60_000, t2));
        assert!(!f.accept("a", NOW - 2 * hour, t2 + 61_000));
    }

    #[test]
    fn a_clock_correction_does_not_mute_a_sender_for_good() {
        let mut f = AudioFreshness::new();
        assert!(f.accept("a", NOW, NOW));
        // The sender's clock is corrected 10 minutes backwards mid-stream.
        let t = NOW + 1_000;
        assert!(!f.accept("a", t - 600_000, t));
        // After a minute of silence its new offset is learned.
        let t = NOW + 70_000;
        assert!(f.accept("a", t - 600_000, t));
        assert!(f.accept("a", t + 20 - 600_000, t + 20));
    }

    #[test]
    fn day_old_audio_is_refused_even_from_a_new_sender() {
        let mut f = AudioFreshness::new();
        assert!(!f.accept("b", NOW - 25 * 3_600_000, NOW));
        assert!(f.accept("c", NOW + 5_000, NOW), "future skew is allowed");
        assert!(
            !f.accept("d", NOW + 2 * 3_600_000, NOW),
            "but not hours ahead"
        );
    }

    #[test]
    fn sender_table_is_bounded() {
        let mut f = AudioFreshness::new();
        for i in 0..1_000 {
            f.accept(&format!("s{i}"), NOW, NOW);
        }
        assert!(f.offsets.len() <= 256);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_preserves_all_fields() {
        let audio = vec![1u8, 2, 3, 4, 5, 6, 7, 8];
        let frame = pack_wire_frame(
            3,
            SUBCH_A,
            "ios-deadbeef",
            "iPhone 99",
            1_700_000_000_123,
            &audio,
        );
        let (ch, sub, id, name, ts, got) = unpack_wire_frame(&frame).unwrap();
        assert_eq!(ch, 3);
        assert_eq!(sub, SUBCH_A);
        assert_eq!(id, "ios-deadbeef");
        assert_eq!(name, "iPhone 99");
        assert_eq!(ts, 1_700_000_000_123);
        assert_eq!(got, audio);
    }

    #[test]
    fn empty_id_and_name_still_round_trip() {
        let audio = vec![9u8; 40];
        let frame = pack_wire_frame(1, SUBCH_MAIN, "", "", 0, &audio);
        let (ch, sub, id, name, ts, got) = unpack_wire_frame(&frame).unwrap();
        assert_eq!((ch, sub), (1, 0));
        assert!(id.is_empty() && name.is_empty());
        assert_eq!(ts, 0);
        assert_eq!(got, audio);
    }

    #[test]
    fn byte_layout_is_exact() {
        // Locks the on-wire byte order so a refactor can't silently shift it and
        // break iOS<->Android interop. ch=2, sub=0, id="ab", name="c", ts=1.
        let frame = pack_wire_frame(2, 0, "ab", "c", 1, &[0xEE]);
        assert_eq!(
            frame,
            vec![
                2, // channel
                0, // subchannel
                2, // id_len
                b'a', b'b', // sender_id
                1,    // name_len
                b'c', // device_name
                1, 0, 0, 0, 0, 0, 0, 0,    // timestamp u64 LE
                0xEE, // audio
            ]
        );
    }

    #[test]
    fn rejects_oversized_sender_id_len() {
        let mut data = vec![0u8; 20];
        data[2] = 200; // sender_id_len > MAX_SENDER_ID_LEN
        assert!(unpack_wire_frame(&data).is_err());
    }

    #[test]
    fn rejects_oversized_device_name_len() {
        let mut data = vec![0u8; 20];
        data[2] = 0; // sender_id_len = 0
        data[3] = 200; // name_len > MAX_DEVICE_NAME_LEN
        assert!(unpack_wire_frame(&data).is_err());
    }

    #[test]
    fn rejects_too_short() {
        assert!(unpack_wire_frame(&[0u8; 4]).is_err());
    }

    #[test]
    fn v2_round_trip_preserves_epoch_and_sequence() {
        let packed = pack_wire_frame_v2(7, SUBCH_B, "sender", "Radio", 55, 42, 1_000, &[9, 8]);
        let frame = unpack_wire_frame_detailed(&packed).unwrap();
        assert_eq!((frame.stream_epoch, frame.sequence), (55, 42));
        assert_eq!((frame.channel, frame.subchannel), (7, SUBCH_B));
        assert_eq!(frame.compressed, vec![9, 8]);
    }

    #[test]
    fn detailed_parser_maps_legacy_identity_without_breaking_tuple_api() {
        let packed = pack_wire_frame(1, 0, "old", "Legacy", 1_234, &[3]);
        let frame = unpack_wire_frame_detailed(&packed).unwrap();
        assert_eq!(frame.stream_epoch, 0);
        assert_eq!(frame.sequence, 1_234);
        assert_eq!(unpack_wire_frame(&packed).unwrap().2, "old");
    }
}
