// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
//! Receive-side registry of peer emergencies, shared by iOS and desktop.
//!
//! Android has kept this logic in `PttCoordinator.handleEmergencyFrame`; iOS
//! and desktop used to drop authenticated OP_EMERGENCY / OP_MANDOWN /
//! OP_EMERGENCY_CLEAR on the floor (DESKTOP-IOS-004/043). The rules here mirror
//! Android so every platform agrees on who is in distress:
//!
//! - The beacon arrives inside an authenticated control envelope, so incidents
//!   are keyed by the envelope's sender (`authenticated_peer`). The name inside
//!   the payload is only a display label: two phones both named "Pixel 8" are
//!   two incidents, and nobody can pre-register someone else's name.
//! - A clear is accepted only from the peer that raised the emergency and only
//!   when it is not older than the active beacon, so a room member cannot
//!   silence someone else's SOS.
//! - The timestamp window is wide (24 h past, 1 h future): field phones drift
//!   and a distress call rejected for clock skew is a silent loss.

use crate::emergency::{EmergencyClear, EmergencyKind, EmergencySignal};
use crate::protocol::{OP_EMERGENCY, OP_EMERGENCY_CLEAR, OP_MANDOWN};
use serde::Serialize;
use std::collections::BTreeMap;

pub const MAX_AGE_MS: u64 = 24 * 60 * 60 * 1000;
pub const MAX_FUTURE_MS: u64 = 60 * 60 * 1000;
/// Bound on tracked incidents so a hostile room member cannot grow memory.
pub const MAX_TRACKED: usize = 64;
/// When the table is full, an incident with no beacon for this long gives way
/// to a new one (beacons repeat every 5 s while an SOS is live).
pub const SILENT_EVICT_MS: u64 = 2 * 60 * 1000;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PeerEmergency {
    /// Display label from the beacon payload (falls back to `raised_by`).
    pub sender: String,
    /// The authenticated control-envelope sender: the incident's identity.
    pub raised_by: String,
    /// "sos", "mandown", "medical", ... as `EmergencyKind` names it.
    pub kind: String,
    pub timestamp_ms: u64,
    pub lat: Option<f64>,
    pub lon: Option<f64>,
    pub note: Option<String>,
    /// False when the payload arrived unsealed (no session key on the sender).
    pub sealed: bool,
    pub last_beacon_ms: u64,
}

#[derive(Debug, Clone, PartialEq)]
pub enum PeerEmergencyEvent {
    /// A new incident: alert loudly, notify, preempt local TX.
    Raised(PeerEmergency),
    /// A repeat beacon for an incident already shown.
    Refreshed,
    Cleared {
        sender: String,
    },
    Rejected(&'static str),
}

#[derive(Debug, Default)]
pub struct PeerEmergencies {
    active: BTreeMap<String, PeerEmergency>,
}

fn kind_name(kind: EmergencyKind) -> String {
    format!("{kind:?}").to_ascii_lowercase()
}

impl PeerEmergencies {
    pub fn new() -> Self {
        Self::default()
    }

    /// Handle one authenticated emergency control frame. `op` and `payload`
    /// come from the decoded inner TLV; `open` tries to unseal the payload with
    /// the session key (returns `None` when it was sent in the clear or no key
    /// is installed).
    pub fn on_frame(
        &mut self,
        authenticated_peer: &str,
        op: u8,
        payload: &[u8],
        open: impl FnOnce(&[u8]) -> Option<Vec<u8>>,
        now_ms: u64,
    ) -> PeerEmergencyEvent {
        if op != OP_EMERGENCY && op != OP_MANDOWN && op != OP_EMERGENCY_CLEAR {
            return PeerEmergencyEvent::Rejected("not_emergency");
        }
        let unsealed = open(payload);
        let sealed = unsealed.is_some();
        let body: &[u8] = unsealed.as_deref().unwrap_or(payload);

        if op == OP_EMERGENCY_CLEAR {
            let clear = match EmergencyClear::decode(body) {
                Ok(c) => c,
                // Unopenable body from the raiser's own authenticated
                // envelope: still a stand-down (see the raise path below).
                Err(_) if !sealed => EmergencyClear::new("", u64::MAX),
                Err(_) => return PeerEmergencyEvent::Rejected("malformed"),
            };
            // Only the raiser's own envelope can clear its incident.
            let Some(active) = self.active.get(authenticated_peer) else {
                return PeerEmergencyEvent::Rejected("not_active");
            };
            if clear.timestamp_ms < active.timestamp_ms {
                return PeerEmergencyEvent::Rejected("older_than_beacon");
            }
            let label = active.sender.clone();
            self.active.remove(authenticated_peer);
            return PeerEmergencyEvent::Cleared { sender: label };
        }

        let signal = match EmergencySignal::decode(body) {
            Ok(sig) => sig,
            // The envelope already proved room membership. If the sealed body
            // cannot be opened (receiver on a different audio key, e.g. mid
            // rekey) the distress call itself still counts: raise it without
            // the private details instead of dropping it.
            Err(_) if !sealed => EmergencySignal::new(
                "",
                if op == OP_MANDOWN {
                    EmergencyKind::ManDown
                } else {
                    EmergencyKind::Sos
                },
                now_ms,
                None,
                None,
            ),
            Err(_) => return PeerEmergencyEvent::Rejected("malformed"),
        };
        let ts = signal.timestamp_ms;
        if ts == 0
            || now_ms.saturating_sub(ts) > MAX_AGE_MS
            || ts.saturating_sub(now_ms) > MAX_FUTURE_MS
        {
            return PeerEmergencyEvent::Rejected("clock");
        }
        let sender = if signal.sender_id.is_empty() {
            authenticated_peer.to_string()
        } else {
            signal.sender_id.clone()
        };
        let (lat, lon) = match signal.coord {
            Some(c) => {
                let (la, lo) = c.to_degrees();
                (Some(la), Some(lo))
            }
            None => (None, None),
        };

        if let Some(existing) = self.active.get_mut(authenticated_peer) {
            existing.sender = sender;
            existing.timestamp_ms = existing.timestamp_ms.max(ts);
            existing.last_beacon_ms = now_ms;
            existing.kind = kind_name(signal.kind);
            existing.sealed = sealed;
            if lat.is_some() {
                existing.lat = lat;
                existing.lon = lon;
            }
            if signal.note.is_some() {
                existing.note = signal.note;
            }
            return PeerEmergencyEvent::Refreshed;
        }

        if self.active.len() >= MAX_TRACKED {
            let quietest = self
                .active
                .iter()
                .min_by_key(|(_, e)| e.last_beacon_ms)
                .filter(|(_, e)| now_ms.saturating_sub(e.last_beacon_ms) > SILENT_EVICT_MS)
                .map(|(k, _)| k.clone());
            match quietest {
                Some(k) => {
                    self.active.remove(&k);
                }
                None => return PeerEmergencyEvent::Rejected("full"),
            }
        }
        let e = PeerEmergency {
            sender: sender.clone(),
            raised_by: authenticated_peer.to_string(),
            kind: kind_name(signal.kind),
            timestamp_ms: ts,
            lat,
            lon,
            note: signal.note,
            sealed,
            last_beacon_ms: now_ms,
        };
        self.active
            .insert(authenticated_peer.to_string(), e.clone());
        PeerEmergencyEvent::Raised(e)
    }

    pub fn active(&self) -> impl Iterator<Item = &PeerEmergency> {
        self.active.values()
    }

    pub fn is_empty(&self) -> bool {
        self.active.is_empty()
    }

    /// JSON array of active incidents, for FFI / Tauri.
    pub fn to_json(&self) -> String {
        serde_json::to_string(&self.active.values().collect::<Vec<_>>())
            .unwrap_or_else(|_| "[]".to_string())
    }

    /// Leaving the room forgets its incidents.
    pub fn clear_all(&mut self) {
        self.active.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::emergency::FixedCoord;
    use crate::protocol::parse_tlv;

    const NOW: u64 = 1_700_000_000_000;

    fn payload(frame: &[u8]) -> (u8, Vec<u8>) {
        let t = parse_tlv(frame).unwrap();
        (t.opcode, t.payload.to_vec())
    }

    fn sos(sender: &str, ts: u64) -> (u8, Vec<u8>) {
        payload(
            &EmergencySignal::new(
                sender,
                EmergencyKind::Sos,
                ts,
                Some(FixedCoord::from_degrees(43.28, -89.72)),
                Some("trapped".into()),
            )
            .encode(),
        )
    }

    fn none(_: &[u8]) -> Option<Vec<u8>> {
        None
    }

    #[test]
    fn raise_refresh_and_clear_by_the_raiser() {
        let mut r = PeerEmergencies::new();
        let (op, p) = sos("alice", NOW);
        match r.on_frame("peer-a", op, &p, none, NOW) {
            PeerEmergencyEvent::Raised(e) => {
                assert_eq!(e.sender, "alice");
                assert_eq!(e.kind, "sos");
                assert!(e.lat.is_some());
                assert!(!e.sealed);
            }
            other => panic!("{other:?}"),
        }
        let (op, p) = sos("alice", NOW + 5_000);
        assert_eq!(
            r.on_frame("peer-a", op, &p, none, NOW + 5_000),
            PeerEmergencyEvent::Refreshed
        );
        assert!(r.to_json().contains("\"alice\""));

        let (op, p) = payload(&EmergencyClear::new("alice", NOW + 6_000).encode());
        assert_eq!(
            r.on_frame("peer-a", op, &p, none, NOW + 6_000),
            PeerEmergencyEvent::Cleared {
                sender: "alice".into()
            }
        );
        assert!(r.is_empty());
    }

    #[test]
    fn another_member_cannot_clear_and_same_names_are_separate_incidents() {
        let mut r = PeerEmergencies::new();
        let (op, p) = sos("Pixel 8", NOW);
        r.on_frame("peer-a", op, &p, none, NOW);
        let (op, p) = payload(&EmergencyClear::new("Pixel 8", NOW + 1).encode());
        assert_eq!(
            r.on_frame("peer-b", op, &p, none, NOW + 1),
            PeerEmergencyEvent::Rejected("not_active")
        );
        // A second phone with the same name raises its own incident.
        let (op, p) = sos("Pixel 8", NOW + 2);
        assert!(matches!(
            r.on_frame("peer-b", op, &p, none, NOW + 2),
            PeerEmergencyEvent::Raised(_)
        ));
        assert_eq!(r.active().count(), 2);
    }

    #[test]
    fn full_table_makes_room_from_silent_incidents_only() {
        let mut r = PeerEmergencies::new();
        for i in 0..MAX_TRACKED {
            let (op, p) = sos("x", NOW);
            r.on_frame(&format!("p{i}"), op, &p, none, NOW);
        }
        let (op, p) = sos("late", NOW + 1_000);
        assert_eq!(
            r.on_frame("new", op, &p, none, NOW + 1_000),
            PeerEmergencyEvent::Rejected("full")
        );
        let later = NOW + SILENT_EVICT_MS + 1_000;
        let (op, p) = sos("late", later);
        assert!(matches!(
            r.on_frame("new", op, &p, none, later),
            PeerEmergencyEvent::Raised(_)
        ));
    }

    #[test]
    fn stale_clear_and_clock_bounds() {
        let mut r = PeerEmergencies::new();
        let (op, p) = sos("alice", NOW);
        r.on_frame("peer-a", op, &p, none, NOW);
        let (op, p) = payload(&EmergencyClear::new("alice", NOW - 1).encode());
        assert_eq!(
            r.on_frame("peer-a", op, &p, none, NOW),
            PeerEmergencyEvent::Rejected("older_than_beacon")
        );

        // Six hours of drift is still delivered; two days is not.
        let (op, p) = sos("bob", NOW - 6 * 3_600_000);
        assert!(matches!(
            r.on_frame("peer-b", op, &p, none, NOW),
            PeerEmergencyEvent::Raised(_)
        ));
        let (op, p) = sos("carol", NOW - 48 * 3_600_000);
        assert_eq!(
            r.on_frame("peer-c", op, &p, none, NOW),
            PeerEmergencyEvent::Rejected("clock")
        );
        let (op, p) = sos("dave", NOW + 2 * 3_600_000);
        assert_eq!(
            r.on_frame("peer-d", op, &p, none, NOW),
            PeerEmergencyEvent::Rejected("clock")
        );
    }

    #[test]
    fn sealed_payload_is_opened_and_marked() {
        let mut r = PeerEmergencies::new();
        let (op, plain) = sos("alice", NOW);
        let wrapped: Vec<u8> = plain.iter().map(|b| b ^ 0x5a).collect();
        let open = |p: &[u8]| Some(p.iter().map(|b| b ^ 0x5a).collect());
        match r.on_frame("peer-a", op, &wrapped, open, NOW) {
            PeerEmergencyEvent::Raised(e) => assert!(e.sealed),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn malformed_and_flood_are_bounded() {
        let mut r = PeerEmergencies::new();
        // An undecodable body behind a valid envelope is still a distress call.
        match r.on_frame("p", OP_EMERGENCY, &[9, 9], none, NOW) {
            PeerEmergencyEvent::Raised(e) => {
                assert_eq!(e.sender, "p");
                assert!(e.lat.is_none() && e.note.is_none());
            }
            other => panic!("{other:?}"),
        }
        r.clear_all();
        for i in 0..MAX_TRACKED {
            let (op, p) = sos(&format!("s{i}"), NOW);
            r.on_frame(&format!("p{i}"), op, &p, none, NOW);
        }
        let (op, p) = sos("overflow", NOW);
        assert_eq!(
            r.on_frame("px", op, &p, none, NOW),
            PeerEmergencyEvent::Rejected("full")
        );
    }
}
