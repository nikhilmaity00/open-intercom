//! Core intercom session engine: peer discovery, heartbeat, mixing, and BT bridge.

use std::collections::{HashMap, VecDeque};
use std::net::SocketAddr;

use open_intercom_proto::{
    room_hash_from_pin, IntercomPacket, PacketPayload, DEFAULT_PORT, FRAME_SAMPLES,
};

use crate::audio::{mix_frames, ImaAdpcmCodec, VadGate, WindHighPassFilter, WindPreset};
use crate::jitter::JitterBuffer;
use crate::transport::UdpTransport;

const ANNOUNCE_INTERVAL_MS: u64 = 1_000;
const PEER_RECONNECTING_MS: u64 = 3_500;
const PEER_EXPIRE_MS: u64 = 10_000;

/// Live state for a connected or reconnecting peer.
#[derive(Debug)]
pub struct PeerEntry {
    pub sender_id: u64,
    pub callsign: String,
    pub addr: Option<SocketAddr>,
    pub muted: bool,
    pub last_seen_ms: u64,
    pub jitter: JitterBuffer,
    pub packets_received: u64,
}

/// Core full-duplex intercom engine.
pub struct IntercomEngine {
    pub sender_id: u64,
    pub callsign: String,
    pub room_hash: u32,
    pub muted: bool,
    pub loopback: bool,
    pub vad: VadGate,
    wind_filter: WindHighPassFilter,
    codec: ImaAdpcmCodec,
    loopback_jitter: JitterBuffer,
    seq: u32,
    last_announce_ms: u64,
    udp: Option<UdpTransport>,
    discovery_port: u16,
    peers: HashMap<u64, PeerEntry>,
    outbound_bt: VecDeque<Vec<u8>>,
}

impl IntercomEngine {
    /// Creates a new engine bound to `port` (use `DEFAULT_PORT` in production, `0` in tests).
    pub fn new(callsign: String, pin: &str, port: u16) -> std::io::Result<Self> {
        let udp = UdpTransport::bind(port)?;
        let discovery_port = if port == 0 { DEFAULT_PORT } else { port };
        Ok(Self {
            sender_id: generate_sender_id(),
            callsign,
            room_hash: room_hash_from_pin(pin),
            muted: false,
            loopback: false,
            vad: VadGate::default(),
            wind_filter: WindHighPassFilter::default(),
            codec: ImaAdpcmCodec::new(),
            loopback_jitter: JitterBuffer::default(),
            seq: 0,
            last_announce_ms: 0,
            udp: Some(udp),
            discovery_port,
            peers: HashMap::new(),
            outbound_bt: VecDeque::with_capacity(32),
        })
    }

    pub fn local_port(&self) -> Option<u16> {
        self.udp.as_ref().and_then(|u| u.local_port().ok())
    }

    pub fn set_discovery_port(&mut self, port: u16) {
        self.discovery_port = port;
    }

    pub fn add_manual_peer(&mut self, addr: SocketAddr) {
        if let Some(udp) = &mut self.udp {
            udp.add_manual_target(addr);
        }
    }

    /// Rebinds the UDP socket after Android switches networks (e.g., QR Hotspot join).
    pub fn rebind_udp(&mut self) -> std::io::Result<()> {
        let existing_targets: Vec<SocketAddr> =
            self.peers.values().filter_map(|p| p.addr).collect();
        let mut new_udp = UdpTransport::bind(self.discovery_port)?;
        for addr in existing_targets {
            new_udp.add_manual_target(addr);
        }
        self.udp = Some(new_udp);
        self.last_announce_ms = 0;
        Ok(())
    }

    pub fn set_muted(&mut self, muted: bool) {
        self.muted = muted;
    }

    pub fn set_vad_enabled(&mut self, enabled: bool) {
        self.vad.enabled = enabled;
    }

    pub fn set_wind_preset(&mut self, preset: i32) {
        self.vad.preset = WindPreset::from_i32(preset);
    }

    pub fn set_loopback(&mut self, enabled: bool) {
        self.loopback = enabled;
    }

    pub fn set_room(&mut self, callsign: String, pin: &str) {
        self.callsign = callsign;
        self.room_hash = room_hash_from_pin(pin);
        self.peers.clear();
    }

    /// Polls incoming UDP packets, sends periodic discovery/heartbeats, and prunes stale peers.
    pub fn tick(&mut self, now_ms: u64) {
        if let Some(udp) = &self.udp {
            for (bytes, src) in udp.recv_all() {
                self.handle_raw_packet(&bytes, Some(src), now_ms);
            }
        }

        if now_ms.saturating_sub(self.last_announce_ms) >= ANNOUNCE_INTERVAL_MS {
            self.last_announce_ms = now_ms;
            self.send_announce(now_ms);
        }

        self.peers
            .retain(|_, p| now_ms.saturating_sub(p.last_seen_ms) < PEER_EXPIRE_MS);
    }

    /// Feeds a packet received over an external transport (e.g., Bluetooth RFCOMM/BLE).
    pub fn feed_external_packet(&mut self, bytes: &[u8], now_ms: u64) {
        self.handle_raw_packet(bytes, None, now_ms);
    }

    /// Drains encoded packets queued for external Bluetooth transport.
    pub fn drain_outbound_bt(&mut self) -> Vec<Vec<u8>> {
        self.outbound_bt.drain(..).collect()
    }

    /// Encodes and transmits a 20ms microphone PCM frame if unmuted and VAD passes.
    pub fn push_mic_pcm(&mut self, pcm: &[i16], now_ms: u64) {
        if self.muted {
            self.vad.is_transmitting = false;
            return;
        }
        let filtered = self.wind_filter.process(pcm);
        if !self.vad.should_transmit(&filtered) {
            return;
        }
        let encoded = self.codec.encode(&filtered);
        self.seq = self.seq.wrapping_add(1);
        if self.loopback {
            let decoded = ImaAdpcmCodec::decode_frame(
                encoded.predictor,
                encoded.step_index,
                encoded.sample_count,
                &encoded.data,
            );
            self.loopback_jitter.push(self.seq, decoded);
        }
        let pkt = IntercomPacket::new(
            self.room_hash,
            self.sender_id,
            self.seq,
            now_ms as u32,
            PacketPayload::Audio {
                predictor: encoded.predictor,
                step_index: encoded.step_index,
                sample_count: encoded.sample_count,
                data: encoded.data,
            },
        );
        if let Ok(bytes) = pkt.encode() {
            self.broadcast_to_peers(&bytes);
        }
    }

    /// Mixes and returns the next 20ms PCM playback frame across all active peers.
    pub fn pop_playback_pcm(&mut self) -> Vec<i16> {
        let mut active_frames = Vec::new();
        if self.loopback {
            if let Some(frame) = self.loopback_jitter.pop() {
                active_frames.push(frame);
            }
        }
        for peer in self.peers.values_mut() {
            if let Some(frame) = peer.jitter.pop() {
                active_frames.push(frame);
            }
        }
        mix_frames(&active_frames, FRAME_SAMPLES)
    }

    /// Gracefully notifies peers before shutting down.
    pub fn send_leave(&mut self, now_ms: u64) {
        self.seq = self.seq.wrapping_add(1);
        let pkt = IntercomPacket::new(
            self.room_hash,
            self.sender_id,
            self.seq,
            now_ms as u32,
            PacketPayload::Leave,
        );
        if let Ok(bytes) = pkt.encode() {
            self.broadcast_to_peers(&bytes);
        }
    }

    pub fn peer_count(&self) -> usize {
        self.peers.len()
    }

    /// Returns a compact JSON status snapshot for the Android UI.
    pub fn status_json(&self, now_ms: u64) -> String {
        let mut peers_json = String::from("[");
        for (idx, peer) in self.peers.values().enumerate() {
            if idx > 0 {
                peers_json.push(',');
            }
            let age = now_ms.saturating_sub(peer.last_seen_ms);
            let reconnecting = age >= PEER_RECONNECTING_MS;
            let transport = if peer.addr.is_some() { "WIFI" } else { "BT" };
            let escaped_name = peer.callsign.replace('"', "\\\"");
            peers_json.push_str(&format!(
                "{{\"id\":{},\"callsign\":\"{}\",\"muted\":{},\"reconnecting\":{},\"transport\":\"{}\"}}",
                peer.sender_id, escaped_name, peer.muted, reconnecting, transport
            ));
        }
        peers_json.push(']');
        format!(
            "{{\"self_id\":{},\"muted\":{},\"vad\":{},\"vad_transmitting\":{},\"peers\":{}}}",
            self.sender_id, self.muted, self.vad.enabled, self.vad.is_transmitting, peers_json
        )
    }

    fn send_announce(&mut self, now_ms: u64) {
        self.seq = self.seq.wrapping_add(1);
        let pkt = IntercomPacket::new(
            self.room_hash,
            self.sender_id,
            self.seq,
            now_ms as u32,
            PacketPayload::Announce {
                callsign: self.callsign.clone(),
                muted: self.muted,
            },
        );
        if let Ok(bytes) = pkt.encode() {
            if let Some(udp) = &self.udp {
                udp.send_discovery(&bytes, self.discovery_port);
                let addrs: Vec<SocketAddr> = self.peers.values().filter_map(|p| p.addr).collect();
                udp.send_unicast(&bytes, &addrs);
            }
            self.queue_bt(&bytes);
        }
    }

    fn broadcast_to_peers(&mut self, bytes: &[u8]) {
        if let Some(udp) = &self.udp {
            let addrs: Vec<SocketAddr> = self.peers.values().filter_map(|p| p.addr).collect();
            if addrs.is_empty() {
                udp.send_discovery(bytes, self.discovery_port);
            } else {
                udp.send_unicast(bytes, &addrs);
            }
        }
        self.queue_bt(bytes);
    }

    fn queue_bt(&mut self, bytes: &[u8]) {
        if self.outbound_bt.len() >= 32 {
            self.outbound_bt.pop_front();
        }
        self.outbound_bt.push_back(bytes.to_vec());
    }

    fn handle_raw_packet(&mut self, bytes: &[u8], src: Option<SocketAddr>, now_ms: u64) {
        let Ok(pkt) = IntercomPacket::decode(bytes) else {
            return;
        };
        if pkt.sender_id == self.sender_id || pkt.room_hash != self.room_hash {
            return;
        }

        if matches!(pkt.payload, PacketPayload::Leave) {
            self.peers.remove(&pkt.sender_id);
            return;
        }

        let peer = self
            .peers
            .entry(pkt.sender_id)
            .or_insert_with(|| PeerEntry {
                sender_id: pkt.sender_id,
                callsign: format!("Rider-{:04X}", pkt.sender_id as u16),
                addr: src,
                muted: false,
                last_seen_ms: now_ms,
                jitter: JitterBuffer::default(),
                packets_received: 0,
            });

        peer.last_seen_ms = now_ms;
        peer.packets_received = peer.packets_received.saturating_add(1);
        if src.is_some() {
            peer.addr = src;
        }

        match pkt.payload {
            PacketPayload::Announce { callsign, muted } => {
                peer.callsign = callsign;
                peer.muted = muted;
            }
            PacketPayload::Heartbeat { muted } => {
                peer.muted = muted;
            }
            PacketPayload::Audio {
                predictor,
                step_index,
                sample_count,
                data,
            } => {
                let pcm = ImaAdpcmCodec::decode_frame(predictor, step_index, sample_count, &data);
                peer.jitter.push(pkt.seq, pcm);
            }
            PacketPayload::Leave => {}
        }
    }
}

fn generate_sender_id() -> u64 {
    let mut buf = [0u8; 8];
    if getrandom::getrandom(&mut buf).is_ok() {
        u64::from_le_bytes(buf)
    } else {
        0xDEAD_BEEF_CAFE_BABE
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn two_engines_discover_and_exchange_audio() {
        let mut a = IntercomEngine::new("RiderA".into(), "9999", 0).expect("engine a");
        let mut b = IntercomEngine::new("RiderB".into(), "9999", 0).expect("engine b");
        let port_a = a.local_port().unwrap();
        let port_b = b.local_port().unwrap();

        a.add_manual_peer(SocketAddr::from(([127, 0, 0, 1], port_b)));
        b.add_manual_peer(SocketAddr::from(([127, 0, 0, 1], port_a)));
        a.set_discovery_port(port_b);
        b.set_discovery_port(port_a);

        // Trigger initial announce
        a.tick(2000);
        b.tick(2000);
        a.tick(2020);
        b.tick(2020);

        assert_eq!(a.peer_count(), 1);
        assert_eq!(b.peer_count(), 1);

        // Send 3 loud frames from A -> B
        a.set_vad_enabled(false);
        let tone: Vec<i16> = (0..FRAME_SAMPLES)
            .map(|i| ((i as f32 * 0.2).sin() * 6000.0) as i16)
            .collect();
        for i in 0..3 {
            a.push_mic_pcm(&tone, 2040 + i * 20);
        }
        b.tick(2100);

        let played = b.pop_playback_pcm();
        assert_eq!(played.len(), FRAME_SAMPLES);
        assert!(played.iter().any(|&s| s.abs() > 100));
    }

    #[test]
    fn different_room_pins_are_isolated() {
        let mut a = IntercomEngine::new("A".into(), "1111", 0).unwrap();
        let mut b = IntercomEngine::new("B".into(), "2222", 0).unwrap();
        let port_b = b.local_port().unwrap();
        a.add_manual_peer(SocketAddr::from(([127, 0, 0, 1], port_b)));
        a.set_discovery_port(port_b);
        a.tick(2000);
        b.tick(2020);
        assert_eq!(b.peer_count(), 0);
    }
}
