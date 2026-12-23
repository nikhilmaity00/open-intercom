//! Host-side CLI test peer for verifying discovery and packet exchange
//! against a connected Android device without needing a second phone.

use std::time::{Duration, Instant};

use open_intercom_core::engine::IntercomEngine;
use open_intercom_proto::{DEFAULT_PORT, FRAME_SAMPLES};

fn main() {
    let pin = std::env::args().nth(1).unwrap_or_default();
    let mut engine =
        IntercomEngine::new("HostTestPeer".to_string(), &pin, DEFAULT_PORT).expect("bind UDP");
    engine.set_vad_enabled(false);
    println!(
        "HostTestPeer listening on UDP port {} (pin='{}')",
        DEFAULT_PORT, pin
    );

    let start = Instant::now();
    let mut last_status = 0u64;
    let tone: Vec<i16> = (0..FRAME_SAMPLES)
        .map(|i| ((i as f32 * 0.2).sin() * 2000.0) as i16)
        .collect();

    loop {
        let now_ms = start.elapsed().as_millis() as u64;
        engine.tick(now_ms);
        if engine.peer_count() > 0 {
            engine.push_mic_pcm(&tone, now_ms);
        }
        if now_ms.saturating_sub(last_status) >= 2000 {
            last_status = now_ms;
            println!("status: {}", engine.status_json(now_ms));
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}
