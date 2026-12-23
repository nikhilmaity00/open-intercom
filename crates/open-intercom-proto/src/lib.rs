//! Wire protocol and shared types for Open Intercom.

use serde::{Deserialize, Serialize};
use thiserror::Error;

/// Magic header identifying Open Intercom packets.
pub const MAGIC: [u8; 4] = *b"OICM";

/// Current wire protocol version.
pub const PROTOCOL_VERSION: u8 = 1;

/// Default UDP port for LAN/Hotspot discovery and voice transport.
pub const DEFAULT_PORT: u16 = 47890;

/// Sample rate used by the audio pipeline (16 kHz wideband voice).
pub const SAMPLE_RATE_HZ: u32 = 16_000;

/// Samples per 20ms audio frame at 16 kHz.
pub const FRAME_SAMPLES: usize = 320;

/// Errors returned during packet encoding or decoding.
#[derive(Debug, Error)]
pub enum ProtoError {
    #[error("invalid packet magic")]
    InvalidMagic,
    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),
    #[error("serialization error: {0}")]
    Codec(#[from] postcard::Error),
}

/// Top-level wire packet sent over UDP or Bluetooth RFCOMM.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct IntercomPacket {
    pub magic: [u8; 4],
    pub version: u8,
    pub room_hash: u32,
    pub sender_id: u64,
    pub seq: u32,
    pub timestamp_ms: u32,
    pub payload: PacketPayload,
}

/// Payload variants for an [`IntercomPacket`].
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum PacketPayload {
    /// Compressed 20ms IMA-ADPCM voice frame.
    Audio {
        predictor: i16,
        step_index: u8,
        sample_count: u16,
        data: Vec<u8>,
    },
    /// Peer announcement containing display callsign and mute state.
    Announce { callsign: String, muted: bool },
    /// Periodic keepalive heartbeat.
    Heartbeat { muted: bool },
    /// Graceful departure notification.
    Leave,
}

impl IntercomPacket {
    /// Creates a new packet with the standard magic and protocol version.
    pub fn new(
        room_hash: u32,
        sender_id: u64,
        seq: u32,
        timestamp_ms: u32,
        payload: PacketPayload,
    ) -> Self {
        Self {
            magic: MAGIC,
            version: PROTOCOL_VERSION,
            room_hash,
            sender_id,
            seq,
            timestamp_ms,
            payload,
        }
    }

    /// Serializes this packet into a compact byte vector.
    pub fn encode(&self) -> Result<Vec<u8>, ProtoError> {
        Ok(postcard::to_allocvec(self)?)
    }

    /// Deserializes and validates a packet from raw bytes.
    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        let pkt: Self = postcard::from_bytes(bytes)?;
        if pkt.magic != MAGIC {
            return Err(ProtoError::InvalidMagic);
        }
        if pkt.version != PROTOCOL_VERSION {
            return Err(ProtoError::UnsupportedVersion(pkt.version));
        }
        Ok(pkt)
    }
}

/// Computes a deterministic 32-bit room hash from an optional room PIN.
/// Empty or whitespace-only PINs map to `0` (open public local room).
pub fn room_hash_from_pin(pin: &str) -> u32 {
    let trimmed = pin.trim();
    if trimmed.is_empty() {
        return 0;
    }
    // FNV-1a 32-bit
    let mut hash: u32 = 0x811c_9dc5;
    for byte in trimmed.as_bytes() {
        hash ^= u32::from(*byte);
        hash = hash.wrapping_mul(0x0100_0193);
    }
    if hash == 0 {
        1
    } else {
        hash
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_audio_packet() {
        let pkt = IntercomPacket::new(
            room_hash_from_pin("1234"),
            42,
            7,
            1000,
            PacketPayload::Audio {
                predictor: -120,
                step_index: 12,
                sample_count: 320,
                data: vec![0xAA; 160],
            },
        );
        let bytes = pkt.encode().expect("encode");
        assert!(bytes.len() < 200);
        let decoded = IntercomPacket::decode(&bytes).expect("decode");
        assert_eq!(pkt, decoded);
    }

    #[test]
    fn invalid_magic_rejected() {
        let mut pkt = IntercomPacket::new(0, 1, 1, 0, PacketPayload::Leave);
        pkt.magic = *b"BAD!";
        let bytes = postcard::to_allocvec(&pkt).expect("raw encode");
        assert!(matches!(
            IntercomPacket::decode(&bytes),
            Err(ProtoError::InvalidMagic)
        ));
    }

    #[test]
    fn room_hash_behavior() {
        assert_eq!(room_hash_from_pin(""), 0);
        assert_eq!(room_hash_from_pin("   "), 0);
        assert_ne!(room_hash_from_pin("1234"), 0);
        assert_eq!(room_hash_from_pin("1234"), room_hash_from_pin("1234"));
        assert_ne!(room_hash_from_pin("1234"), room_hash_from_pin("4321"));
    }
}
