//! Adaptive jitter buffer with sequence reordering and packet loss concealment.

use std::collections::BTreeMap;

use open_intercom_proto::FRAME_SAMPLES;

use crate::audio::conceal_lost_frame;

/// Per-peer jitter buffer that reorders out-of-order frames and conceals drops.
#[derive(Debug)]
pub struct JitterBuffer {
    frames: BTreeMap<u32, Vec<i16>>,
    next_seq: Option<u32>,
    target_depth: usize,
    max_depth: usize,
    last_frame: Vec<i16>,
    consecutive_losses: u8,
    primed: bool,
}

impl Default for JitterBuffer {
    fn default() -> Self {
        Self::new(2, 12) // 40ms target buffering, 240ms max
    }
}

impl JitterBuffer {
    pub fn new(target_depth: usize, max_depth: usize) -> Self {
        Self {
            frames: BTreeMap::new(),
            next_seq: None,
            target_depth: target_depth.max(1),
            max_depth: max_depth.max(2),
            last_frame: vec![0; FRAME_SAMPLES],
            consecutive_losses: 0,
            primed: false,
        }
    }

    /// Inserts a decoded PCM frame by its sequence number.
    pub fn push(&mut self, seq: u32, pcm: Vec<i16>) {
        if self.primed {
            if let Some(expected) = self.next_seq {
                // Reset if sender restarted with a much lower sequence number.
                if expected.saturating_sub(seq) > 50 {
                    self.frames.clear();
                    self.next_seq = Some(seq);
                    self.primed = false;
                } else if seq < expected {
                    return;
                }
            }
        }

        self.frames.insert(seq, pcm);
        while self.frames.len() > self.max_depth {
            if let Some((&oldest, _)) = self.frames.iter().next() {
                self.frames.remove(&oldest);
                self.next_seq = Some(oldest.wrapping_add(1));
            }
        }
    }

    /// Pops the next 20ms PCM frame for playback, or returns `None` if nothing
    /// has arrived yet / buffer is still priming.
    pub fn pop(&mut self) -> Option<Vec<i16>> {
        if !self.primed {
            if self.frames.len() < self.target_depth {
                return None;
            }
            self.primed = true;
            if let Some((&first_seq, _)) = self.frames.iter().next() {
                self.next_seq = Some(first_seq);
            }
        }

        let seq = self.next_seq?;
        self.next_seq = Some(seq.wrapping_add(1));

        if let Some(pcm) = self.frames.remove(&seq) {
            self.consecutive_losses = 0;
            self.last_frame = pcm.clone();
            Some(pcm)
        } else if self.frames.is_empty() && self.consecutive_losses >= 5 {
            // Peer stopped speaking (VAD silence or disconnected); reset priming.
            self.primed = false;
            self.next_seq = None;
            None
        } else {
            self.consecutive_losses = self.consecutive_losses.saturating_add(1);
            Some(conceal_lost_frame(
                &self.last_frame,
                self.consecutive_losses,
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reorders_out_of_order_packets() {
        let mut jb = JitterBuffer::new(2, 8);
        jb.push(2, vec![2; 4]);
        jb.push(1, vec![1; 4]);
        assert_eq!(jb.pop(), Some(vec![1; 4]));
        assert_eq!(jb.pop(), Some(vec![2; 4]));
    }

    #[test]
    fn conceals_single_missing_packet() {
        let mut jb = JitterBuffer::new(2, 8);
        jb.push(1, vec![1000; 4]);
        jb.push(3, vec![3000; 4]);
        assert_eq!(jb.pop(), Some(vec![1000; 4]));
        let concealed = jb.pop().expect("plc frame");
        assert!(concealed[0] > 0 && concealed[0] < 1000);
        assert_eq!(jb.pop(), Some(vec![3000; 4]));
    }
}
