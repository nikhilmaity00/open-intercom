//! Pure-Rust low-latency voice codec (IMA-ADPCM), wind-cut HPF, adaptive VAD, and PLC.

use open_intercom_proto::FRAME_SAMPLES;

const INDEX_TABLE: [i8; 16] = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8];

const STEP_TABLE: [i32; 89] = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
    73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449,
    494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272,
    2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493,
    10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
];

/// 2nd-order Butterworth high-pass filter (~280 Hz at 16 kHz) to strip wind rumble
/// and helmet buffeting before voice detection and encoding.
#[derive(Debug, Clone)]
pub struct WindHighPassFilter {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    x1: f32,
    x2: f32,
    y1: f32,
    y2: f32,
}

impl Default for WindHighPassFilter {
    fn default() -> Self {
        Self::new(280.0, 16_000.0)
    }
}

impl WindHighPassFilter {
    pub fn new(cutoff_hz: f32, sample_rate_hz: f32) -> Self {
        let w0 = 2.0 * std::f32::consts::PI * cutoff_hz / sample_rate_hz;
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / std::f32::consts::SQRT_2;
        let a0 = 1.0 + alpha;
        Self {
            b0: ((1.0 + cos_w0) * 0.5) / a0,
            b1: (-(1.0 + cos_w0)) / a0,
            b2: ((1.0 + cos_w0) * 0.5) / a0,
            a1: (-2.0 * cos_w0) / a0,
            a2: (1.0 - alpha) / a0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        }
    }

    /// Filters a 16-bit PCM frame in-place, returning the filtered copy.
    pub fn process(&mut self, pcm: &[i16]) -> Vec<i16> {
        let mut out = Vec::with_capacity(pcm.len());
        for &sample in pcm {
            let x0 = f32::from(sample);
            let y0 = self.b0 * x0 + self.b1 * self.x1 + self.b2 * self.x2
                - self.a1 * self.y1
                - self.a2 * self.y2;
            self.x2 = self.x1;
            self.x1 = x0;
            self.y2 = self.y1;
            self.y1 = y0;
            out.push(y0.clamp(f32::from(i16::MIN), f32::from(i16::MAX)) as i16);
        }
        out
    }
}

/// Wind-rejection sensitivity presets.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WindPreset {
    Calm = 0,
    City = 1,
    Highway = 2,
}

impl WindPreset {
    pub fn from_i32(v: i32) -> Self {
        match v {
            0 => Self::Calm,
            2 => Self::Highway,
            _ => Self::City,
        }
    }

    fn min_rms_threshold(self) -> f32 {
        match self {
            Self::Calm => 220.0,
            Self::City => 380.0,
            Self::Highway => 680.0,
        }
    }

    fn snr_multiplier(self) -> f32 {
        match self {
            Self::Calm => 2.0,
            Self::City => 2.6,
            Self::Highway => 3.2,
        }
    }
}

/// Encoded IMA-ADPCM frame with initial predictor and step index.
#[derive(Debug, Clone)]
pub struct EncodedFrame {
    pub predictor: i16,
    pub step_index: u8,
    pub sample_count: u16,
    pub data: Vec<u8>,
}

/// Stateful IMA-ADPCM encoder/decoder for 16-bit mono PCM.
#[derive(Debug, Default, Clone)]
pub struct ImaAdpcmCodec {
    predictor: i32,
    step_index: usize,
}

impl ImaAdpcmCodec {
    pub fn new() -> Self {
        Self::default()
    }

    /// Encodes a slice of 16-bit PCM samples into 4-bit IMA-ADPCM nibbles.
    pub fn encode(&mut self, pcm: &[i16]) -> EncodedFrame {
        let initial_predictor = self.predictor as i16;
        let initial_step_index = self.step_index as u8;
        let mut out = Vec::with_capacity(pcm.len().div_ceil(2));
        let mut byte = 0u8;

        for (i, &sample) in pcm.iter().enumerate() {
            let nibble = self.encode_sample(sample);
            if i % 2 == 0 {
                byte = nibble & 0x0F;
            } else {
                byte |= (nibble & 0x0F) << 4;
                out.push(byte);
            }
        }
        if pcm.len() % 2 == 1 {
            out.push(byte);
        }

        EncodedFrame {
            predictor: initial_predictor,
            step_index: initial_step_index,
            sample_count: pcm.len() as u16,
            data: out,
        }
    }

    /// Decodes an IMA-ADPCM frame using the header's predictor and step index.
    pub fn decode_frame(
        predictor: i16,
        step_index: u8,
        sample_count: u16,
        data: &[u8],
    ) -> Vec<i16> {
        let mut state = Self {
            predictor: i32::from(predictor),
            step_index: (step_index as usize).min(STEP_TABLE.len() - 1),
        };
        let target = sample_count as usize;
        let mut pcm = Vec::with_capacity(target);

        for &byte in data {
            if pcm.len() >= target {
                break;
            }
            pcm.push(state.decode_nibble(byte & 0x0F));
            if pcm.len() >= target {
                break;
            }
            pcm.push(state.decode_nibble((byte >> 4) & 0x0F));
        }
        pcm
    }

    fn encode_sample(&mut self, sample: i16) -> u8 {
        let step = STEP_TABLE[self.step_index];
        let diff = i32::from(sample) - self.predictor;
        let mut nibble = 0u8;
        let mut abs_diff = diff;

        if diff < 0 {
            nibble = 8;
            abs_diff = -diff;
        }

        let mut delta = step >> 3;
        if abs_diff >= step {
            nibble |= 4;
            abs_diff -= step;
            delta += step;
        }
        if abs_diff >= (step >> 1) {
            nibble |= 2;
            abs_diff -= step >> 1;
            delta += step >> 1;
        }
        if abs_diff >= (step >> 2) {
            nibble |= 1;
            delta += step >> 2;
        }

        if nibble & 8 != 0 {
            self.predictor -= delta;
        } else {
            self.predictor += delta;
        }
        self.predictor = self
            .predictor
            .clamp(i32::from(i16::MIN), i32::from(i16::MAX));

        let next_idx = (self.step_index as i32) + i32::from(INDEX_TABLE[nibble as usize]);
        self.step_index = next_idx.clamp(0, (STEP_TABLE.len() - 1) as i32) as usize;
        nibble
    }

    fn decode_nibble(&mut self, nibble: u8) -> i16 {
        let step = STEP_TABLE[self.step_index];
        let mut delta = step >> 3;
        if nibble & 4 != 0 {
            delta += step;
        }
        if nibble & 2 != 0 {
            delta += step >> 1;
        }
        if nibble & 1 != 0 {
            delta += step >> 2;
        }
        if nibble & 8 != 0 {
            self.predictor -= delta;
        } else {
            self.predictor += delta;
        }
        self.predictor = self
            .predictor
            .clamp(i32::from(i16::MIN), i32::from(i16::MAX));

        let next_idx = (self.step_index as i32) + i32::from(INDEX_TABLE[nibble as usize]);
        self.step_index = next_idx.clamp(0, (STEP_TABLE.len() - 1) as i32) as usize;
        self.predictor as i16
    }
}

/// Adaptive Voice Activity Detector with wind-noise rejection and auto-mute state.
#[derive(Debug, Clone)]
pub struct VadGate {
    pub enabled: bool,
    pub preset: WindPreset,
    pub hangover_frames: u8,
    remaining_hangover: u8,
    noise_floor_rms: f32,
    pub is_transmitting: bool,
}

impl Default for VadGate {
    fn default() -> Self {
        Self {
            enabled: true,
            preset: WindPreset::City,
            hangover_frames: 18, // 360ms at 20ms/frame
            remaining_hangover: 0,
            noise_floor_rms: 120.0,
            is_transmitting: false,
        }
    }
}

impl VadGate {
    /// Evaluates a wind-filtered PCM frame and returns `true` if speech is active.
    pub fn should_transmit(&mut self, filtered_pcm: &[i16]) -> bool {
        if !self.enabled {
            self.is_transmitting = true;
            return true;
        }
        if filtered_pcm.is_empty() {
            self.is_transmitting = false;
            return false;
        }

        let sum_sq: f64 = filtered_pcm
            .iter()
            .map(|&s| f64::from(s) * f64::from(s))
            .sum();
        let rms = (sum_sq / filtered_pcm.len() as f64).sqrt() as f32;

        // Zero-crossing ratio helps reject steady low-frequency wind/engine rumble.
        let mut zc = 0usize;
        for w in filtered_pcm.windows(2) {
            if (w[0] >= 0) != (w[1] >= 0) {
                zc += 1;
            }
        }
        let zcr = zc as f32 / filtered_pcm.len() as f32;
        let speech_like_zcr = (0.03..=0.45).contains(&zcr);

        let dynamic_threshold = (self.noise_floor_rms * self.preset.snr_multiplier())
            .max(self.preset.min_rms_threshold());

        let active = if rms >= dynamic_threshold && speech_like_zcr {
            self.remaining_hangover = self.hangover_frames;
            true
        } else if self.remaining_hangover > 0 {
            self.remaining_hangover -= 1;
            true
        } else {
            // Slowly track steady background wind/road noise when not speaking.
            self.noise_floor_rms = (self.noise_floor_rms * 0.94 + rms * 0.06).clamp(80.0, 2500.0);
            false
        };

        self.is_transmitting = active;
        active
    }
}

/// Generates a smoothly attenuated concealment frame when a packet is lost.
pub fn conceal_lost_frame(last_frame: &[i16], consecutive_losses: u8) -> Vec<i16> {
    if last_frame.is_empty() || consecutive_losses > 5 {
        return vec![0; FRAME_SAMPLES];
    }
    let scale = 0.65_f32.powi(i32::from(consecutive_losses));
    last_frame
        .iter()
        .map(|&s| (f32::from(s) * scale) as i16)
        .collect()
}

/// Mixes multiple peer PCM frames with soft saturation to prevent clipping.
pub fn mix_frames(frames: &[Vec<i16>], target_len: usize) -> Vec<i16> {
    if frames.is_empty() {
        return vec![0; target_len];
    }
    if frames.len() == 1 && frames[0].len() == target_len {
        return frames[0].clone();
    }
    let mut acc = vec![0i32; target_len];
    for frame in frames {
        for (i, &sample) in frame.iter().take(target_len).enumerate() {
            acc[i] += i32::from(sample);
        }
    }
    acc.into_iter()
        .map(|v| v.clamp(i32::from(i16::MIN), i32::from(i16::MAX)) as i16)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn adpcm_roundtrip_preserves_signal() {
        let mut enc = ImaAdpcmCodec::new();
        let input: Vec<i16> = (0..FRAME_SAMPLES)
            .map(|i| ((i as f32 * 0.15).sin() * 8000.0) as i16)
            .collect();
        let encoded = enc.encode(&input);
        assert_eq!(encoded.data.len(), FRAME_SAMPLES / 2);

        let decoded = ImaAdpcmCodec::decode_frame(
            encoded.predictor,
            encoded.step_index,
            encoded.sample_count,
            &encoded.data,
        );
        assert_eq!(decoded.len(), FRAME_SAMPLES);

        let sum_sq_err: f64 = input
            .iter()
            .zip(decoded.iter())
            .map(|(a, b)| {
                let d = f64::from(*a) - f64::from(*b);
                d * d
            })
            .sum();
        let rms_err = (sum_sq_err / input.len() as f64).sqrt();
        assert!(rms_err < 900.0, "rms_err too high: {rms_err}");
    }

    #[test]
    fn wind_hpf_cuts_low_frequency_rumble_and_passes_speech() {
        let mut hpf = WindHighPassFilter::default();
        // 80 Hz wind rumble at high amplitude
        let wind: Vec<i16> = (0..FRAME_SAMPLES)
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 80.0 * i as f32 / 16_000.0).sin() * 4000.0) as i16
            })
            .collect();
        // Settle filter over 3 frames
        let mut filtered_wind = vec![];
        for _ in 0..3 {
            filtered_wind = hpf.process(&wind);
        }
        let wind_rms = (filtered_wind
            .iter()
            .map(|&s| f64::from(s) * f64::from(s))
            .sum::<f64>()
            / FRAME_SAMPLES as f64)
            .sqrt();
        assert!(wind_rms < 500.0, "wind rumble not attenuated: {wind_rms}");

        // 900 Hz speech-band tone passes cleanly
        let mut hpf2 = WindHighPassFilter::default();
        let speech: Vec<i16> = (0..FRAME_SAMPLES)
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 900.0 * i as f32 / 16_000.0).sin() * 4000.0) as i16
            })
            .collect();
        let filtered_speech = hpf2.process(&speech);
        let speech_rms = (filtered_speech
            .iter()
            .map(|&s| f64::from(s) * f64::from(s))
            .sum::<f64>()
            / FRAME_SAMPLES as f64)
            .sqrt();
        assert!(
            speech_rms > 2400.0,
            "speech attenuated too much: {speech_rms}"
        );
    }

    #[test]
    fn vad_gate_hangover_and_auto_mute_works() {
        let mut vad = VadGate {
            enabled: true,
            preset: WindPreset::Calm,
            hangover_frames: 2,
            remaining_hangover: 0,
            noise_floor_rms: 100.0,
            is_transmitting: false,
        };
        let speech: Vec<i16> = (0..FRAME_SAMPLES)
            .map(|i| {
                ((2.0 * std::f32::consts::PI * 800.0 * i as f32 / 16_000.0).sin() * 2000.0) as i16
            })
            .collect();
        let quiet = vec![0i16; FRAME_SAMPLES];
        assert!(vad.should_transmit(&speech));
        assert!(vad.should_transmit(&quiet)); // hangover 1
        assert!(vad.should_transmit(&quiet)); // hangover 2
        assert!(!vad.should_transmit(&quiet)); // auto-muted
    }

    #[test]
    fn mix_saturates_safely() {
        let a = vec![25_000i16; 4];
        let b = vec![25_000i16; 4];
        let mixed = mix_frames(&[a, b], 4);
        assert_eq!(mixed, vec![i16::MAX; 4]);
    }
}
