# Open Intercom

Open-source, zero-signup, full-duplex Android intercom built for riders and field teams wearing gloves.

## Features
- **Zero Signup**: Pick a callsign, optionally set a 4-digit Room PIN, and start talking.
- **Glove-Friendly Dark UI**: High-contrast AMOLED/dark card layout inspired by PulsarNav with 50dp+ touch targets, 6 accent themes, and zero clutter.
- **Bluetooth Helmet & Hardware Buttons**: Intercepts `MEDIA_BUTTON` events from Bluetooth helmet intercoms and supports Volume-key mute/PTT toggles.
- **Resilient P2P Networking**: Rust-powered multi-path discovery (mDNS + UDP subnet broadcast + hotspot gateway probing + Bluetooth RFCOMM/BLE bridge) with sub-second heartbeat and auto-reconnect.
- **Full-Duplex Audio**: 20ms low-latency frames, adaptive jitter buffer with packet loss concealment, and optional VAD squelch.

## Architecture
- `crates/open-intercom-proto`: Wire protocol, frame serialization, and peer/room state machine.
- `crates/open-intercom-core`: Adaptive jitter buffer, VAD, LAN/Hotspot P2P transport, and JNI FFI bridge.
- `android/`: Thin Kotlin + ViewBinding + Material3 Android shell (`IntercomService` foreground service, Bluetooth SCO/BLE audio routing, MediaSession, and PulsarNav-styled UI).

## Build & Test
```bash
# Rust core tests & lints
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cargo test

# Build Android native libraries
cd android && ./gradlew assembleDebug
```
