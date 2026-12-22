// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
// CodeMark: SCLLC1-sassytalkie-UBW4VJOMLXIG
// types.ts - Shared TypeScript interfaces matching Rust backend
// Copyright 2025 Sassy Consulting LLC. All rights reserved.

export interface PeerInfo {
  device_id: number;
  device_name: string;
  address: string;
  last_seen: number;
  channel: number;
  public_key?: string;
  key_exchanged?: boolean;
}

export type ConnectionStatusType =
  | 'Disconnected'
  | 'Discovering'
  | 'Connected'
  | 'Transmitting'
  | 'Receiving';

export interface AppStatus {
  connection_status: ConnectionStatusType;
  channel: number;
  peer_count: number;
  is_transmitting: boolean;
  is_receiving: boolean;
  /** Another radio holds the floor; PTT would be refused. */
  channel_busy: boolean;
  /** Why our transmission ended on its own (preempted / time limit). */
  tx_notice: string | null;
  /** Teammates in SOS / man-down until their raiser clears it. */
  peer_emergencies: PeerEmergency[];
}

export interface PeerEmergency {
  sender: string;
  raised_by: string;
  kind: string;
  timestamp_ms: number;
  lat: number | null;
  lon: number | null;
  note: string | null;
  /** False when the beacon arrived unsealed (sender identity not verified). */
  sealed: boolean;
  last_beacon_ms: number;
}

export interface DeviceInfo {
  device_id: string;
  device_name: string;
  version: string;
}

export interface Volume {
  input: number;
  output: number;
}

export interface AudioDeviceInfo {
  name: string;
  is_default: boolean;
  device_type: string;
}

export interface AudioDevices {
  inputs: AudioDeviceInfo[];
  outputs: AudioDeviceInfo[];
}

export interface NetworkInfo {
  port: number;
  multicast_addr: string;
  use_random_port: boolean;
  encryption_enabled: boolean;
  is_encrypted: boolean;
  public_key: string | null;
}

// Mirrors CellularTransport::stats_json() in transport/cellular.rs.
// state: "disconnected" | "connecting" | "connected" | "error".
export interface CellularStatus {
  state: string;
  room: string;
  sent: number;
  received: number;
  peers?: number;
}

// Recent-sessions (cohort) history record. Mirrors
// sassytalkie_core::cohort_history::CohortRecord. Holds NO key material.
export interface CohortRecord {
  cohort_id: string;
  channel: number;
  group_name: string;
  role: string;
  host_device?: string | null;
  last_session_id: string;
  created_at: number;
  last_joined_at: number;
}

export type View = 'lobby' | 'walkie' | 'settings';
