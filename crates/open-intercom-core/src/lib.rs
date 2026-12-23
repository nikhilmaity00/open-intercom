//! Open Intercom core library and Android JNI bindings.

pub mod audio;
pub mod engine;
pub mod jitter;
pub mod transport;

use std::net::SocketAddr;
use std::sync::{Mutex, OnceLock};

use engine::IntercomEngine;
use jni::objects::{JByteArray, JClass, JShortArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use open_intercom_proto::DEFAULT_PORT;

static ENGINE: OnceLock<Mutex<Option<IntercomEngine>>> = OnceLock::new();

fn engine_mutex() -> &'static Mutex<Option<IntercomEngine>> {
    ENGINE.get_or_init(|| Mutex::new(None))
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_initLogger(
    _env: JNIEnv,
    _class: JClass,
) {
    #[cfg(target_os = "android")]
    android_logger::init_once(
        android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info)
            .with_tag("OpenIntercomRust"),
    );
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_startEngine(
    mut env: JNIEnv,
    _class: JClass,
    callsign: JString,
    pin: JString,
) -> jboolean {
    let callsign: String = env
        .get_string(&callsign)
        .map(|s| s.into())
        .unwrap_or_else(|_| "Rider".to_string());
    let pin: String = env.get_string(&pin).map(|s| s.into()).unwrap_or_default();

    let mut guard = match engine_mutex().lock() {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };

    if let Some(existing) = guard.as_mut() {
        existing.set_room(callsign, &pin);
        return JNI_TRUE;
    }

    match IntercomEngine::new(callsign, &pin, DEFAULT_PORT) {
        Ok(eng) => {
            *guard = Some(eng);
            JNI_TRUE
        }
        Err(err) => {
            log::error!("Failed to start IntercomEngine: {err}");
            JNI_FALSE
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_stopEngine(
    _env: JNIEnv,
    _class: JClass,
    now_ms: jlong,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(mut eng) = guard.take() {
            eng.send_leave(now_ms.max(0) as u64);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_setMuted(
    _env: JNIEnv,
    _class: JClass,
    muted: jboolean,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.set_muted(muted != JNI_FALSE);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_setVadEnabled(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.set_vad_enabled(enabled != JNI_FALSE);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_setWindPreset(
    _env: JNIEnv,
    _class: JClass,
    preset: jint,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.set_wind_preset(preset);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_setLoopback(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.set_loopback(enabled != JNI_FALSE);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_rebindTransport(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            return if eng.rebind_udp().is_ok() {
                JNI_TRUE
            } else {
                JNI_FALSE
            };
        }
    }
    JNI_FALSE
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_addManualPeer(
    mut env: JNIEnv,
    _class: JClass,
    ip: JString,
    port: jint,
) -> jboolean {
    let ip_str: String = match env.get_string(&ip) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    let port_u16 = u16::try_from(port).unwrap_or(DEFAULT_PORT);
    let Ok(addr) = format!("{ip_str}:{port_u16}").parse::<SocketAddr>() else {
        return JNI_FALSE;
    };
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.add_manual_peer(addr);
            return JNI_TRUE;
        }
    }
    JNI_FALSE
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_tick(
    _env: JNIEnv,
    _class: JClass,
    now_ms: jlong,
) {
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.tick(now_ms.max(0) as u64);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_pushMicPcm(
    env: JNIEnv,
    _class: JClass,
    pcm: JShortArray,
    now_ms: jlong,
) {
    let len = env.get_array_length(&pcm).unwrap_or(0) as usize;
    if len == 0 {
        return;
    }
    let mut buf = vec![0i16; len];
    if env.get_short_array_region(&pcm, 0, &mut buf).is_err() {
        return;
    }
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.push_mic_pcm(&buf, now_ms.max(0) as u64);
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_popPlaybackPcm(
    env: JNIEnv,
    _class: JClass,
    out_pcm: JShortArray,
) -> jint {
    let len = env.get_array_length(&out_pcm).unwrap_or(0) as usize;
    if len == 0 {
        return 0;
    }
    let samples = if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.pop_playback_pcm()
        } else {
            return 0;
        }
    } else {
        return 0;
    };

    let write_len = samples.len().min(len);
    if env
        .set_short_array_region(&out_pcm, 0, &samples[..write_len])
        .is_err()
    {
        return 0;
    }
    write_len as jint
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_feedExternalPacket(
    env: JNIEnv,
    _class: JClass,
    packet: JByteArray,
    now_ms: jlong,
) {
    let Ok(bytes) = env.convert_byte_array(&packet) else {
        return;
    };
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            eng.feed_external_packet(&bytes, now_ms.max(0) as u64);
        }
    }
}

/// Returns outbound packets for Bluetooth RFCOMM as `[u16 len_be][bytes]...`.
#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_drainOutboundBt(
    env: JNIEnv,
    _class: JClass,
) -> jbyteArray {
    let mut packed = Vec::new();
    if let Ok(mut guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_mut() {
            for pkt in eng.drain_outbound_bt() {
                if let Ok(len) = u16::try_from(pkt.len()) {
                    packed.extend_from_slice(&len.to_be_bytes());
                    packed.extend_from_slice(&pkt);
                }
            }
        }
    }
    env.byte_array_from_slice(&packed)
        .map(|a| a.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_org_openintercom_app_nativebridge_NativeIntercom_getStatusJson(
    env: JNIEnv,
    _class: JClass,
    now_ms: jlong,
) -> jstring {
    let json = if let Ok(guard) = engine_mutex().lock() {
        if let Some(eng) = guard.as_ref() {
            eng.status_json(now_ms.max(0) as u64)
        } else {
            "{\"self_id\":0,\"muted\":false,\"vad\":true,\"peers\":[]}".to_string()
        }
    } else {
        "{\"self_id\":0,\"muted\":false,\"vad\":true,\"peers\":[]}".to_string()
    };

    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
