//! iAP2, CarPlay and AirPlay for the app, which owns Bluetooth, WiFi, the screen and input. JNI
//! surface: `io.github.cfraz89.slipstream.Native`.

mod adb;
mod logcat;
mod report;
pub mod session;

use std::collections::HashMap;
use std::os::fd::FromRawFd;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use jni::objects::{GlobalRef, JByteArray, JByteBuffer, JClass, JObject, JShortArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{JNIEnv, JavaVM};
use libslipstream::airplay::{MediaAudioConfig, VideoCodec};
use libslipstream::carplay_init::{
    Accessory, DeviceIdentity, TouchEvent, TouchEventType, WifiCredentials,
};
use libslipstream::media_audio::Output;

use crate::session::{JoinedWifi, Platform, SessionCtl, SessionParams, VideoConfig};

fn runtime() -> &'static tokio::runtime::Runtime {
    static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .thread_name("slipstream")
            .build()
            .expect("tokio runtime")
    })
}

fn sessions() -> &'static Mutex<HashMap<jlong, Arc<SessionCtl>>> {
    static SESSIONS: OnceLock<Mutex<HashMap<jlong, Arc<SessionCtl>>>> = OnceLock::new();
    SESSIONS.get_or_init(Default::default)
}

fn session(handle: jlong) -> Option<Arc<SessionCtl>> {
    sessions().lock().unwrap().get(&handle).cloned()
}

/// The app's `Native.Callbacks` for one session.
struct JavaPlatform {
    vm: JavaVM,
    callbacks: GlobalRef,
}

impl JavaPlatform {
    fn call(&self, name: &str, sig: &str, args: &[JValue]) {
        let result = self.vm.attach_current_thread_as_daemon().and_then(|mut env| {
            let result = env.call_method(&self.callbacks, name, sig, args);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
            }
            result
        });
        if let Err(e) = result {
            tracing::warn!("Callback {name} failed: {e}");
        }
    }

    fn call_strings(&self, name: &str, sig: &str, strings: &[Option<&str>]) {
        let Ok(env) = self.vm.attach_current_thread_as_daemon() else {
            return;
        };
        let objects: Vec<JObject> = strings
            .iter()
            .map(|s| match s {
                Some(s) => env.new_string(s).map(JObject::from).unwrap_or_default(),
                None => JObject::null(),
            })
            .collect();
        let args: Vec<JValue> = objects.iter().map(JValue::Object).collect();
        self.call(name, sig, &args);
    }
}

impl Platform for JavaPlatform {
    fn identified(&self, accessory: &Accessory) {
        self.call_strings(
            "identified",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
            &[
                Some(&accessory.name),
                accessory.model.as_deref(),
                accessory.manufacturer.as_deref(),
                accessory.vehicle.as_deref(),
                accessory.firmware.as_deref(),
                accessory.hardware.as_deref(),
            ],
        );
    }

    fn join_wifi(&self, creds: &WifiCredentials) {
        self.call_strings(
            "joinWifi",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V",
            &[
                Some(&creds.ssid),
                creds.passphrase.as_deref(),
                creds.bssid.as_deref(),
            ],
        );
    }

    fn controls(&self, codes: &[u32]) {
        let codes: Vec<jint> = codes.iter().map(|&c| c as jint).collect();
        let array = self.vm.attach_current_thread_as_daemon().and_then(|env| {
            let array = env.new_int_array(codes.len() as jint)?;
            env.set_int_array_region(&array, 0, &codes)?;
            Ok(JObject::from(array))
        });
        match array {
            Ok(array) => self.call("controls", "([I)V", &[JValue::Object(&array)]),
            Err(e) => tracing::warn!("Callback controls failed: {e}"),
        }
    }

    fn takes_sound(&self, takes: bool) {
        self.call("takesSound", "(Z)V", &[JValue::Bool(takes as jboolean)]);
    }

    fn start_audio(&self, audio: &MediaAudioConfig) {
        self.call(
            "startAudio",
            "(II)V",
            &[
                JValue::Int(audio.sample_rate as jint),
                JValue::Int(audio.channels as jint),
            ],
        );
    }

    fn stop_audio(&self) {
        self.call("stopAudio", "()V", &[]);
    }

    fn play_media(&self, play: bool) {
        self.call("playMedia", "(Z)V", &[JValue::Bool(play as jboolean)]);
    }

    fn relay_progress(&self, stable: bool) {
        self.call("relayProgress", "(Z)V", &[JValue::Bool(stable as jboolean)]);
    }

    fn screen_reopened(&self, id: i64, outcome: libslipstream::airplay::ScreenReopenOutcome) {
        use libslipstream::airplay::ScreenReopenOutcome;
        let code = match outcome {
            ScreenReopenOutcome::Declined => 0,
            ScreenReopenOutcome::LocalReady => 1,
            ScreenReopenOutcome::FullFallback => 2,
        };
        self.call("screenReopened", "(JI)V", &[JValue::Long(id), JValue::Int(code)]);
    }

    fn start_video(&self, video: &VideoConfig) {
        let (vx, vy, vw, vh) = video.view;
        self.call(
            "startVideo",
            "(IIIIIIIZF)V",
            &[
                JValue::Int(video.width as jint),
                JValue::Int(video.height as jint),
                JValue::Int(video.fps as jint),
                JValue::Int(vx as jint),
                JValue::Int(vy as jint),
                JValue::Int(vw as jint),
                JValue::Int(vh as jint),
                JValue::Bool(video.codec.is_hevc() as jboolean),
                JValue::Float(video.dpi),
            ],
        );
    }

    fn rotary_controller(&self, detected: bool, pad: Option<(u32, u32)>) {
        let (width, height) = pad.unwrap_or((0, 0));
        self.call("rotaryController", "(ZII)V", &[
            JValue::Bool(detected as jboolean), JValue::Int(width as jint), JValue::Int(height as jint),
        ]);
    }

    fn night_mode(&self, night: bool) {
        self.call("nightMode", "(Z)V", &[JValue::Bool(night as jboolean)]);
    }

    fn request_keyframe(&self) {
        self.call("requestKeyframe", "()V", &[]);
    }

    fn touch(&self, event: &TouchEvent) {
        let action = match event.event_type {
            TouchEventType::Down => 0,
            TouchEventType::Up => 1,
            TouchEventType::Motion => 2,
        };
        self.call(
            "touch",
            "(IIFF)V",
            &[
                JValue::Int(action),
                JValue::Int(event.slot as jint),
                JValue::Float(event.x as f32),
                JValue::Float(event.y as f32),
            ],
        );
    }

    fn key(&self, event: libslipstream::hid::KeyEvent) {
        self.call(
            "key",
            "(IZ)V",
            &[JValue::Int(event.code as jint), JValue::Bool(event.down as jboolean)],
        );
    }
}

fn string(env: &mut JNIEnv, s: &JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s).ok().map(Into::into)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_init(
    mut env: JNIEnv,
    _class: JClass,
    homekit_path: JString,
    reporter: JObject,
) {
    if let Ok(vm) = env.get_java_vm() {
        let reporter = (!reporter.is_null())
            .then(|| env.new_global_ref(&reporter).ok())
            .flatten();
        report::set(vm, reporter);
    }
    report::catch_panics();
    logcat::init();
    if let Some(path) = string(&mut env, &homekit_path)
        && let Err(e) = libslipstream::airplay::init_homekit_storage(std::path::Path::new(&path)) {
            tracing::warn!("HomeKit storage unavailable ({e}); retrying persistent storage on connection");
        }
}

/// Start a session on `iap_fd`, the app's end of its RFCOMM relay; ownership passes here.
/// `codec` is 0 for whatever the accessory implies, 1 for H264, 2 for HEVC.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_startSession(
    mut env: JNIEnv,
    _class: JClass,
    callbacks: JObject,
    iap_fd: jint,
    name: JString,
    bluetooth_address: JString,
    codec: jint,
) -> jlong {
    static NEXT: AtomicI64 = AtomicI64::new(1);
    // SAFETY: the app hands over a socket fd it no longer uses.
    let iap = unsafe { std::os::unix::net::UnixStream::from_raw_fd(iap_fd) };
    let (Ok(vm), Ok(callbacks)) = (env.get_java_vm(), env.new_global_ref(callbacks)) else {
        return 0;
    };
    let name = string(&mut env, &name).unwrap_or_else(|| String::from("slipstream"));
    let address = string(&mut env, &bluetooth_address).unwrap_or_default();
    let params = SessionParams {
        identity: DeviceIdentity {
            name,
            bluetooth_address: address.to_lowercase(),
        },
        bluetooth_id: address.to_uppercase(),
        codec: match codec {
            1 => Some(VideoCodec::H264),
            2 => Some(VideoCodec::Hevc),
            _ => None,
        },
    };

    let handle = NEXT.fetch_add(1, Ordering::Relaxed);
    let ctl = Arc::new(SessionCtl::default());
    sessions().lock().unwrap().insert(handle, ctl.clone());
    let platform = Arc::new(JavaPlatform { vm, callbacks });

    runtime().spawn(async move {
        let result = async {
            iap.set_nonblocking(true)?;
            let iap = tokio::net::UnixStream::from_std(iap)?;
            let run = session::run(platform.clone(), ctl.clone(), iap, params);
            tokio::pin!(run);
            tokio::select! {
                result = &mut run => result,
                _ = ctl.cancel.cancelled() => {
                    // Once the AirPlay control connection is in the stream loop, let
                    // it drain TEARDOWN before releasing Wi-Fi and beginning a rejoin.
                    if ctl.streaming.load(Ordering::Acquire) {
                        let _ = tokio::time::timeout(std::time::Duration::from_secs(6), &mut run).await;
                    }
                    Err(session::Ended("Stopped".into()).into())
                },
            }
        }
        .await;
        // A failure to connect is an error, reported; the accessory going away isn't.
        match &result {
            Err(e) if e.is::<session::Ended>() => tracing::warn!("Session ended: {e}"),
            Err(e) if e.is::<session::Unauthenticated>() => {
                tracing::warn!("Session ended: {e}");
                platform.call("authenticationFailed", "()V", &[]);
            }
            Err(e) => tracing::error!("Session ended: {e}"),
            Ok(()) => {}
        }
        ctl.microphone.interrupt("session ended");
        sessions().lock().unwrap().remove(&handle);
        let error = result.err().map(|e| e.to_string());
        platform.call_strings("ended", "(Ljava/lang/String;)V", &[error.as_deref()]);
    });
    handle
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_stopSession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(ctl) = session(handle) {
        ctl.cancel.cancel();
        ctl.microphone.interrupt("session stopping");
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_refreshProjection(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Some(ctl) = session(handle) {
        ctl.resync.notify_one();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_reopenScreen(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: jlong,
    full: jboolean,
) {
    if let Some(ctl) = session(handle) {
        ctl.reopen_screen.send_replace(Some(libslipstream::airplay::ManualScreenRequest { id: request, full: full != 0 }));
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_cancelScreenReopen(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: jlong,
) {
    if let Some(ctl) = session(handle) {
        ctl.reopen_screen.send_if_modified(|current| {
            if current.map(|r| r.id) == Some(request) {
                *current = None;
                true
            } else {
                false
            }
        });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_bridgeSettings(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    threshold: jint,
    auto_kit: jboolean,
    idle: jboolean,
) {
    if let Some(ctl) = session(handle) {
        ctl.settings.send_replace(libslipstream::airplay::BridgeSettings {
            pad_step: threshold.clamp(12, 40),
            auto_kit: auto_kit != 0,
            phone_idle: idle != 0,
        });
        if idle == 0 {
            ctl.microphone.interrupt("phone audio mode");
        }
    }
}

/// `iface` null means the join failed, with `detail` saying why; otherwise `detail` is the MAC
/// the interface joined with.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_wifiJoined(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    iface: JString,
    detail: JString,
) {
    let Some(ctl) = session(handle) else { return };
    let detail = string(&mut env, &detail).unwrap_or_default();
    let result = match string(&mut env, &iface) {
        Some(iface) => Ok(JoinedWifi { iface, mac: detail }),
        None => Err(detail),
    };
    ctl.wifi_joined(result);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_startEncoder(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    generation: jlong,
) {
    if let Some(ctl) = session(handle) {
        ctl.start_encoder(generation);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_aaContentState(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    generation: jlong,
    producer: jlong,
    ready: jboolean,
) {
    if let Some(ctl) = session(handle) {
        ctl.aa_content_state(generation, producer, ready != 0);
    }
}

/// One encoder output buffer.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_pushFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    generation: jlong,
    buffer: JByteBuffer,
    offset: jint,
    size: jint,
    keyframe: jboolean,
    codec_config: jboolean,
) {
    let Some(ctl) = session(handle) else { return };
    let (Ok(ptr), Ok(capacity)) = (
        env.get_direct_buffer_address(&buffer),
        env.get_direct_buffer_capacity(&buffer),
    ) else {
        return;
    };
    let (offset, size) = (offset as usize, size as usize);
    if offset + size > capacity {
        return;
    }
    // SAFETY: a direct buffer of `capacity` bytes that the encoder keeps until this returns.
    let data = unsafe { std::slice::from_raw_parts(ptr.add(offset), size) };
    ctl.encoder_frame(generation, data, keyframe != 0, codec_config != 0);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_openVehicleMic(
    _env: JNIEnv, _class: JClass, handle: jlong, id: jint, strict: jboolean,
) -> jboolean {
    session(handle).is_some_and(|ctl| ctl.open_vehicle_mic(id, strict != 0)) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_readVehicleMic(
    env: JNIEnv, _class: JClass, handle: jlong, id: jint, pcm: JShortArray,
) -> jint {
    let Some(ctl) = session(handle) else { return -1 };
    let mut samples = [0i16; 320];
    let count = ctl.microphone.read(id, &mut samples);
    if count > 0 && env.set_short_array_region(&pcm, 0, &samples).is_err() {
        tracing::warn!(id, "Vehicle PCM transfer failed");
        return -1;
    }
    count
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_closeVehicleMic(
    _env: JNIEnv, _class: JClass, handle: jlong, id: jint,
) {
    if let Some(ctl) = session(handle) {
        ctl.microphone.close(id);
    }
}

/// PCM16 samples captured by Android. Called from the audio capture thread.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_pushAudio(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JShortArray,
    length: jint,
) {
    let Some(ctl) = session(handle) else { return };
    if length <= 0 {
        return;
    }
    let length = length as usize;
    let Ok(capacity) = env.get_array_length(&samples) else {
        tracing::warn!("Could not read captured audio array length");
        return;
    };
    if length > capacity as usize {
        tracing::warn!("Captured audio length {length} exceeds array capacity {capacity}");
        return;
    }
    let mut pcm = vec![0i16; length];
    if let Err(e) = env.get_short_array_region(&samples, 0, &mut pcm) {
        tracing::warn!("Could not copy captured audio samples: {e}");
        return;
    }
    ctl.push_audio(&pcm);
}

/// Whether the phone is playing anything the device's speakers should carry.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_nowPlaying(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    title: JString,
    artist: JString,
    album: JString,
    app: JString,
    package: JString,
    duration: jlong,
    elapsed: jlong,
    status: jint,
    artwork: JByteArray,
) {
    let Some(ctl) = session(handle) else { return };
    if ctl.cancel.is_cancelled() || !ctl.settings.borrow().auto_kit {
        return;
    }
    let mut field = |s: &JString| string(&mut env, s).unwrap_or_default();
    let item = libslipstream::now_playing::NowPlaying {
        title: field(&title),
        artist: field(&artist),
        album: field(&album),
        app: field(&app),
        package: field(&package),
        duration_ms: duration.clamp(0, u32::MAX as i64) as u32,
        elapsed_ms: elapsed.clamp(0, u32::MAX as i64) as u32,
        status: status.clamp(0, 2) as u8,
        artwork: env.convert_byte_array(&artwork).ok().filter(|a| !a.is_empty() && a.len() <= 128 * 1024).unwrap_or_default(),
    };
    ctl.now_playing.send_replace(Some(item));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_mediaPlaying(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    playing: jboolean,
) {
    if let Some(ctl) = session(handle) {
        ctl.media_playing(playing != 0);
    }
}

/// Where the user wants the phone's sound.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_soundOnPhone(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    on_phone: jboolean,
) {
    if let Some(ctl) = session(handle) {
        ctl.output_to(if on_phone != 0 { Output::Phone } else { Output::Accessory });
    }
}

/// Records whether the audio capture started.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_cfraz89_slipstream_Native_audioCaptureReady(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    started: jboolean,
    reason: JString,
) {
    let Some(ctl) = session(handle) else { return };
    let result = if started != 0 {
        Ok(())
    } else {
        Err(string(&mut env, &reason).unwrap_or_else(|| String::from("Audio capture was not started")))
    };
    ctl.audio_capture_status(result);
}
