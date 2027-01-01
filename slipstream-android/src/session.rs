//! One CarPlay connection, the app's side behind [`Platform`].

use std::collections::VecDeque;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use backon::{ConstantBuilder, Retryable};
use catplay_carplay::video::AvccConfig;
use eyre::{Result, eyre};
use iap2_proto::error::Iap2Error;
use iap2_proto::iap2::Iap2;
use libslipstream::access_unit::{NAL_SIZE_LEN, PendingConfig, split_access_unit};
use libslipstream::airplay::{AirPlayConnection, EncodedFrame, MediaAudioConfig, VideoCodec};
use libslipstream::carplay_ctrl::wait_for_carplay_ctrl_probe;
use libslipstream::carplay_init::{
    Accessory, CarplayInit, DeviceIdentity, TouchEvent, WifiCredentials,
};
use libslipstream::media_audio::{MediaPlayer, MediaSource, Output};
use tokio::net::UnixStream;
use tokio::sync::{mpsc, oneshot, watch};
use tokio_util::sync::CancellationToken;
use tokio_util::task::AbortOnDropHandle;

/// An ordinary end: stopped, or the accessory went away. Not reported as an error.
#[derive(Debug)]
pub struct Ended(pub String);

impl std::fmt::Display for Ended {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Ended {}

/// The accessory couldn't sign our challenge, already reported as an error.
#[derive(Debug)]
pub struct Unauthenticated;

impl std::fmt::Display for Unauthenticated {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Accessory failed authentication")
    }
}

impl std::error::Error for Unauthenticated {}

/// What the app does for a session. Called from runtime threads; none of these may block.
pub trait Platform: Send + Sync + 'static {
    fn identified(&self, accessory: &Accessory);
    /// Join the accessory's AP, answering through [`SessionCtl::wifi_joined`].
    fn join_wifi(&self, creds: &WifiCredentials);
    /// The Android key codes the accessory's controls can send. Called before `start_video`.
    fn controls(&self, codes: &[u32]);
    /// Whether the accessory offers a format for the phone's sound.
    fn takes_sound(&self, takes: bool);
    /// Ask the platform to capture media playback, if it isn't already, and feed samples to
    /// [`SessionCtl::push_audio`].
    fn start_audio(&self, audio: &MediaAudioConfig);
    fn stop_audio(&self);
    /// Press play or pause for whatever has the phone's media keys.
    fn play_media(&self, play: bool);
    /// Start encoding at the accessory's size, feeding [`SessionCtl::encoder_frame`].
    fn start_video(&self, video: &VideoConfig);
    fn relay_progress(&self, stable: bool);
    fn screen_reopened(&self, id: i64, outcome: libslipstream::airplay::ScreenReopenOutcome);
    fn rotary_controller(&self, detected: bool, pad: Option<(u32, u32)>);
    fn night_mode(&self, night: bool);
    fn request_keyframe(&self);
    fn touch(&self, event: &TouchEvent);
    /// Accessory key or internal dial/swipe code going down or up.
    fn key(&self, event: libslipstream::hid::KeyEvent);
}

/// The stream the accessory wants, and where on it the app's picture goes.
#[derive(Debug, Clone)]
pub struct VideoConfig {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    /// The part of the panel left to us; the whole of it when the accessory reserves nothing.
    pub view: (u32, u32, u32, u32),
    pub codec: VideoCodec,
    /// The panel's pixels per inch; 0 where the accessory doesn't say.
    pub dpi: f32,
}

/// Where the app's WiFi join landed.
pub struct JoinedWifi {
    pub iface: String,
    pub mac: String,
}

struct FrameSink {
    generation: i64,
    /// Latest relay input on this encoder. A newer producer invalidates all older readiness.
    content_source: i64,
    need_sync: bool,
    request: mpsc::Sender<()>,
    tx: mpsc::Sender<EncodedFrame>,
    codec: VideoCodec,
    /// Set by a keyframe request: the next keyframe carries the parameter sets.
    answer_with_config: watch::Sender<bool>,
    /// The encoder's last parameter sets, for a keyframe that arrives without its own.
    parameter_sets: Vec<u8>,
    pending: PendingConfig,
}

/// The app's handle on a running session.
#[derive(Default)]
pub struct SessionCtl {
    wifi: Mutex<Option<oneshot::Sender<Result<JoinedWifi, String>>>>,
    video: Mutex<Option<FrameSink>>,
    audio: Mutex<CapturedAudio>,
    dropped_audio_chunks: AtomicU64,
    playing: watch::Sender<bool>,
    output: watch::Sender<Output>,
    pub microphone: libslipstream::vehicle_mic::VehicleMic,
    pub resync: Arc<tokio::sync::Notify>,
    pub aa_content: watch::Sender<Option<(i64, i64)>>,
    pub reopen_screen: watch::Sender<Option<libslipstream::airplay::ManualScreenRequest>>,
    pub now_playing: watch::Sender<Option<libslipstream::now_playing::NowPlaying>>,
    pub settings: watch::Sender<libslipstream::airplay::BridgeSettings>,
    pub cancel: CancellationToken,
    pub streaming: AtomicBool,
}

struct PhonePlayer {
    platform: Arc<dyn Platform>,
    ctl: Arc<SessionCtl>,
}

impl MediaPlayer for PhonePlayer {
    fn hold(&self, config: &MediaAudioConfig) {
        self.platform.start_audio(config);
    }

    fn release(&self) {
        self.platform.stop_audio();
    }

    fn start(&self) -> mpsc::Receiver<Vec<i16>> {
        self.ctl.queue_audio()
    }

    fn stop(&self) {
        self.ctl.discard_audio();
    }

    fn pause(&self) {
        self.platform.play_media(false);
    }

    fn resume(&self) {
        self.platform.play_media(true);
    }
}

/// 10 ms each. catplay buffers little more than this.
const QUEUED_AUDIO_CHUNKS: usize = 100;

/// Covers noticing playback and taking the speakers; the rest of the queue covers SETUP.
const KEPT_AUDIO_CHUNKS: usize = 64;

/// Where the phone's captured sound goes.
enum CapturedAudio {
    /// No stream yet: the latest sound, from where silence last ended.
    Kept(VecDeque<Vec<i16>>),
    Streaming(mpsc::Sender<Vec<i16>>),
}

impl Default for CapturedAudio {
    fn default() -> Self {
        Self::Kept(VecDeque::new())
    }
}

fn keep(kept: &mut VecDeque<Vec<i16>>, samples: &[i16]) {
    kept.push_back(samples.to_vec());
    while kept.len() > KEPT_AUDIO_CHUNKS
        || kept.front().is_some_and(|chunk| chunk.iter().all(|sample| *sample == 0))
    {
        kept.pop_front();
    }
}

impl SessionCtl {
    pub fn wifi_joined(&self, result: Result<JoinedWifi, String>) {
        if let Some(tx) = self.wifi.lock().unwrap().take() {
            let _ = tx.send(result);
        }
    }

    fn queue_audio(&self) -> mpsc::Receiver<Vec<i16>> {
        let (audio_tx, audio_rx) = mpsc::channel(QUEUED_AUDIO_CHUNKS);
        let mut audio = self.audio.lock().unwrap();
        if let CapturedAudio::Kept(kept) = &mut *audio {
            for samples in kept.drain(..) {
                let _ = audio_tx.try_send(samples);
            }
        }
        *audio = CapturedAudio::Streaming(audio_tx);
        audio_rx
    }

    pub fn media_playing(&self, playing: bool) {
        self.playing.send_if_modified(|was| std::mem::replace(was, playing) != playing);
    }

    pub fn output_to(&self, output: Output) {
        self.output.send_if_modified(|was| std::mem::replace(was, output) != output);
        if output == Output::Phone {
            self.microphone.interrupt("audio routed to phone");
        }
    }

    pub(crate) fn open_vehicle_mic(&self, id: i32, strict: bool) -> bool {
        // Publish before a concurrent route or mode change can finish interrupting the reader.
        let settings = self.settings.borrow();
        let output = self.output.borrow();
        if !settings.phone_idle || *output != Output::Accessory || self.cancel.is_cancelled() {
            tracing::info!(id, idle = settings.phone_idle, route = ?*output, "Vehicle mic blocked");
            return false;
        }
        if !self.microphone.open(id, strict) {
            return false;
        }
        if self.cancel.is_cancelled() {
            self.microphone.close(id);
            return false;
        }
        true
    }

    pub fn audio_capture_status(&self, result: Result<(), String>) {
        match result {
            Ok(()) => tracing::info!("Android media playback capture started"),
            Err(e) => {
                tracing::warn!("Android media playback capture unavailable: {e}");
                // The accessory gets its speakers back.
                self.media_playing(false);
            }
        }
    }

    pub fn push_audio(&self, samples: &[i16]) {
        let mut audio = self.audio.lock().unwrap();
        let tx = match &mut *audio {
            CapturedAudio::Kept(kept) => return keep(kept, samples),
            CapturedAudio::Streaming(tx) => tx,
        };
        match tx.try_send(samples.to_vec()) {
            Ok(()) => {}
            Err(mpsc::error::TrySendError::Full(_)) => {
                let dropped = self.dropped_audio_chunks.fetch_add(1, Ordering::Relaxed) + 1;
                if dropped == 1 || dropped.is_multiple_of(100) {
                    tracing::warn!(
                        dropped,
                        "Dropping captured audio chunks to keep stream latency bounded"
                    );
                }
            }
            Err(mpsc::error::TrySendError::Closed(_)) => {
                tracing::debug!("Audio capture stopped: receiver closed");
            }
        }
    }

    fn discard_audio(&self) {
        *self.audio.lock().unwrap() = CapturedAudio::default();
    }

    pub fn start_encoder(&self, generation: i64) {
        if let Some(sink) = self.video.lock().unwrap().as_mut()
            && generation > sink.generation
        {
            sink.generation = generation;
            sink.content_source = 0;
            self.aa_content.send_replace(None);
            sink.need_sync = true;
            sink.parameter_sets.clear();
            sink.pending = PendingConfig::default();
            sink.answer_with_config.send_replace(true);
        }
    }

    /// Publish readiness only for the exact live encoder/input. A stop retires
    /// the source with i64::MAX, against races with a final GL swap callback.
    pub fn aa_content_state(&self, generation: i64, producer: i64, ready: bool) {
        let mut video = self.video.lock().unwrap();
        let Some(sink) = video.as_mut() else { return };
        if generation != sink.generation || self.cancel.is_cancelled() {
            return;
        }
        if !ready && producer > sink.content_source {
            sink.content_source = producer;
            self.aa_content.send_replace(None);
        } else if ready && producer == sink.content_source && producer > 0 && producer < i64::MAX {
            let tag = Some((generation, producer));
            self.aa_content.send_if_modified(|current| {
                if *current == tag { false } else {
                    *current = tag;
                    true
                }
            });
        }
    }

    #[cfg(test)]
    fn push_frame(&self, data: &[u8], keyframe: bool, codec_config: bool) {
        self.encoder_frame(0, data, keyframe, codec_config);
    }

    pub fn encoder_frame(&self, generation: i64, data: &[u8], keyframe: bool, codec_config: bool) {
        let mut video = self.video.lock().unwrap();
        let Some(sink) = video.as_mut() else { return };
        if generation != sink.generation {
            return;
        }
        let au = split_access_unit(data, sink.codec);
        if !au.parameter_sets.is_empty() {
            let sets = sink.pending.collect(&au.parameter_sets, sink.codec).unwrap_or_default();
            if sets != sink.parameter_sets {
                tracing::info!(generation, complete = !sets.is_empty(), "Encoder configuration changed");
                sink.need_sync = true;
                sink.parameter_sets = sets;
                sink.answer_with_config.send_replace(true);
            }
        }
        if codec_config || au.data.is_empty() {
            return;
        }
        if sink.need_sync && (!keyframe || sink.parameter_sets.is_empty()) {
            let _ = sink.request.try_send(());
            return;
        }
        let config = (keyframe && !sink.parameter_sets.is_empty()
            && sink.answer_with_config.send_if_modified(std::mem::take))
        .then(|| AvccConfig {
            nal_size_len: NAL_SIZE_LEN,
            sps_pps: sink.parameter_sets.clone(),
        });
        let frame = EncodedFrame { data: au.data, nals: au.nals, keyframe, config };
        // A blocking JNI callback can hold MediaCodec.stop behind a wedged receiver.
        sink.need_sync = sink.tx.try_send(frame).is_err();
        if sink.need_sync {
            sink.answer_with_config.send_replace(true);
            let _ = sink.request.try_send(());
        }
    }
}

/// How hard to try the AirPlay endpoint before giving up on the session.
const AIRPLAY_CONNECT_ATTEMPTS: usize = 4;
const AIRPLAY_CONNECT_DELAY: Duration = Duration::from_millis(500);

/// How long a keyframe request waits for its answer before the next is passed on.
const KEYFRAME_ANSWER_WAIT: Duration = Duration::from_secs(1);

/// How long to wait for the accessory's invite before giving up on it.
const INVITE_WAIT: Duration = Duration::from_secs(15);

/// Link-local addresses need the interface's scope id; without one, connecting fails.
fn with_scope_id(addr: SocketAddr, iface: &str) -> SocketAddr {
    let SocketAddr::V6(mut v6) = addr else {
        return addr;
    };
    if !v6.ip().is_unicast_link_local() || v6.scope_id() != 0 {
        return addr;
    }
    let Ok(name) = std::ffi::CString::new(iface) else {
        return addr;
    };
    // SAFETY: `name` is NUL-terminated and outlives the call.
    let index = unsafe { libc::if_nametoindex(name.as_ptr()) };
    if index == 0 {
        tracing::warn!("Couldn't resolve interface index for {iface}; no scope id");
        return addr;
    }
    v6.set_scope_id(index);
    SocketAddr::V6(v6)
}

async fn connect_airplay_endpoint(
    addr: SocketAddr,
    remote_homekit_id: Option<uuid::Uuid>,
    device_id: String,
    mac_address: String,
) -> Result<AirPlayConnection> {
    tracing::info!("Connecting to AirPlay endpoint {addr}");
    (move || {
        libslipstream::airplay::connect_airplay(
            addr,
            remote_homekit_id,
            device_id.clone(),
            mac_address.clone(),
        )
    })
    .retry(
        ConstantBuilder::new()
            .with_delay(AIRPLAY_CONNECT_DELAY)
            .with_max_times(AIRPLAY_CONNECT_ATTEMPTS),
    )
    .when(|e| !libslipstream::airplay::authentication_refused(e))
    .notify(|e, delay| tracing::warn!("AirPlay connect to {addr} failed ({e}); retry in {delay:?}"))
    .await
    .map_err(|e| {
        if libslipstream::airplay::authentication_refused(&e) {
            Unauthenticated.into()
        } else {
            eyre!("AirPlay endpoint {addr} never came up: {e}")
        }
    })
}

/// The endpoint the accessory named over iAP2, or the one it invites us to on its network.
async fn discover_airplay_endpoint(
    airplay_hint: Option<(SocketAddr, Option<uuid::Uuid>)>,
    iface: &str,
    bluetooth_id: &str,
) -> Result<(SocketAddr, Option<uuid::Uuid>)> {
    if let Some(hint) = airplay_hint {
        tracing::info!("Accessory named its AirPlay receiver over iAP2 at {}", hint.0);
        return Ok(hint);
    }
    tracing::info!("Accessory WiFi connected, waiting for the accessory's CarPlay invite...");
    wait_for_carplay_ctrl_probe(iface, bluetooth_id, INVITE_WAIT)
        .await
        .map_err(|e| eyre!("Accessory neither invited us nor named an AirPlay receiver: {e}"))
}

/// Until the WiFi credentials arrive, any end of the CarPlay task ends the session.
fn carplay_ended(result: Result<Result<(), Iap2Error>, tokio::task::JoinError>) -> eyre::Report {
    match result {
        Ok(Ok(())) => Ended("CarPlay session ended before it was ready".into()).into(),
        Ok(Err(Iap2Error::AuthenticationFailed)) => Unauthenticated.into(),
        Ok(Err(e)) => Ended(format!("CarPlay session error: {e:?}")).into(),
        Err(e) => eyre!("CarPlay task panicked: {e}"),
    }
}

pub struct SessionParams {
    pub identity: DeviceIdentity,
    /// Upper-case colon form, the AirPlay device id and Bonjour id.
    pub bluetooth_id: String,
    /// Overrides what the accessory's declaration implies.
    pub codec: Option<VideoCodec>,
}

async fn stage<T>(name: &'static str, seconds: u64, work: impl Future<Output = T>) -> Result<T> {
    tracing::info!(stage = name, seconds, "Projection negotiation");
    tokio::time::timeout(Duration::from_secs(seconds), work)
        .await.map_err(|_| Ended(format!("{name} timed out")).into())
}

/// Run a session to its end. `iap` is the app's end of the RFCOMM relay.
pub async fn run(
    platform: Arc<dyn Platform>,
    ctl: Arc<SessionCtl>,
    iap: UnixStream,
    params: SessionParams,
) -> Result<()> {
    let (accessory_tx, mut accessory_rx) = mpsc::channel::<Accessory>(4);
    let (creds_tx, mut creds_rx) = mpsc::channel::<WifiCredentials>(4);
    let (ready_tx, mut ready_rx) = oneshot::channel::<()>();
    let handover = CancellationToken::new();

    let iap2 = stage("iap2", 15, Iap2::start(iap)).await?
        .map_err(|e| Ended(format!("iAP2 link did not come up: {e:?}")))?;
    tracing::info!("iAP2 link established");

    let mut carplay = AbortOnDropHandle::new(tokio::spawn({
        let identity = params.identity.clone();
        let handover = handover.clone();
        async move {
            CarplayInit::new(iap2, accessory_tx, creds_tx, ready_tx, identity, handover)
                .run()
                .await
        }
    }));

    // Join as soon as credentials arrive; move on once the EA session is up.
    let mut join: Option<oneshot::Receiver<Result<JoinedWifi, String>>> = None;
    let mut airplay_hint = None;
    let mut offer = |creds: WifiCredentials, join: &mut Option<_>| {
        airplay_hint = airplay_hint.or(creds.airplay.map(|a| (a, creds.pairing_id)));
        if join.is_none() {
            tracing::info!(ssid = %creds.ssid, "Got WiFi creds, joining");
            let (tx, rx) = oneshot::channel();
            *ctl.wifi.lock().unwrap() = Some(tx);
            platform.join_wifi(&creds);
            *join = Some(rx);
        }
    };
    let negotiation = tokio::time::sleep(Duration::from_secs(45));
    tokio::pin!(negotiation);
    let mut now_playing_supported = false;
    loop {
        tokio::select! {
            biased;
            () = &mut negotiation => return Err(Ended("iAP2 negotiation timed out".into()).into()),
            // Ahead of the end, whose report carries it.
            Some(accessory) = accessory_rx.recv() => {
                now_playing_supported = accessory.now_playing_supported;
                platform.identified(&accessory);
            },
            result = &mut carplay => return Err(carplay_ended(result)),
            Some(creds) = creds_rx.recv() => offer(creds, &mut join),
            ready = &mut ready_rx => {
                if ready.is_err() {
                    return Err(carplay_ended(stage("iap2_end", 2, &mut carplay).await?));
                }
                tracing::info!("EA session ready");
                break;
            }
        }
    }
    if join.is_none() {
        let creds = tokio::select! {
            biased;
            () = &mut negotiation => return Err(Ended("WiFi credentials timed out".into()).into()),
            result = &mut carplay => return Err(carplay_ended(result)),
            creds = creds_rx.recv() => {
                creds.ok_or_else(|| eyre!("No WiFi credentials received from accessory"))?
            }
        };
        offer(creds, &mut join);
    }
    // With the credentials in hand the join outlives the iAP link, which some devices reset here.
    let join = join.take().ok_or_else(|| eyre!("No WiFi join started"))?;
    let wifi = stage("wifi", 45, join).await?
        .map_err(|_| Ended("WiFi join abandoned".into()))?
        .map_err(|e| Ended(format!("WiFi join failed: {e}")))?;
    tracing::info!(iface = %wifi.iface, mac = %wifi.mac, "On the accessory's WiFi");
    handover.cancel();

    let (endpoint, remote_homekit_id) =
        discover_airplay_endpoint(airplay_hint, &wifi.iface, &params.bluetooth_id).await?;
    let endpoint = with_scope_id(endpoint, &wifi.iface);
    let mut conn = stage("airplay", 35, connect_airplay_endpoint(
        endpoint,
        remote_homekit_id,
        params.bluetooth_id.clone(),
        wifi.mac.clone(),
    )).await??;

    let reporter = platform.clone();
    conn.relay_progress = Some(Box::new(move |stable| reporter.relay_progress(stable)));
    conn.settings = ctl.settings.subscribe();
    conn.resync = ctl.resync.clone();
    conn.aa_content = ctl.aa_content.subscribe();
    conn.reopen_screen = ctl.reopen_screen.subscribe();
    let screen_reporter = platform.clone();
    conn.screen_reopened = Some(Arc::new(move |id, ready| screen_reporter.screen_reopened(id, ready)));
    conn.stop = ctl.cancel.clone();
    if ctl.settings.borrow().auto_kit {
        conn.now_playing = ctl.now_playing.subscribe();
        conn.now_playing_fallback = now_playing_supported;
    }
    conn.microphone = ctl.microphone.clone();
    let codec = params.codec.unwrap_or(if conn.hevc_expected {
        VideoCodec::Hevc
    } else {
        VideoCodec::H264
    });
    let view = conn.view.as_ref().map_or((0, 0, conn.width, conn.height), |v| {
        (v.origin_x as u32, v.origin_y as u32, v.width as u32, v.height as u32)
    });
    let video = VideoConfig {
        width: conn.width,
        height: conn.height,
        fps: if conn.max_fps == 0 { 30 } else { conn.max_fps },
        view,
        codec,
        dpi: conn.dpi.unwrap_or(0.0),
    };
    tracing::info!(?video, "Streaming to the accessory");
    platform.takes_sound(conn.media_audio.is_some());

    let media = MediaSource {
        player: Arc::new(PhonePlayer {
            platform: platform.clone(),
            ctl: ctl.clone(),
        }),
        playing: ctl.playing.subscribe(),
        output: ctl.output.subscribe(),
    };

    let (video_tx, video_rx) = mpsc::channel::<EncodedFrame>(4);
    let (keyframe_tx, mut keyframe_rx) = mpsc::channel::<()>(1);
    let (touch_tx, mut touch_rx) = mpsc::channel::<TouchEvent>(64);
    let (key_tx, mut key_rx) = mpsc::channel::<libslipstream::hid::KeyEvent>(64);
    let answer_with_config = watch::Sender::new(true);
    *ctl.video.lock().unwrap() = Some(FrameSink {
        generation: 0,
        content_source: 0,
        need_sync: true,
        request: keyframe_tx.clone(),
        tx: video_tx,
        codec,
        answer_with_config: answer_with_config.clone(),
        parameter_sets: Vec::new(),
        pending: PendingConfig::default(),
    });
    // Deliver /info before Android Auto can subscribe to its NIGHT sensor.
    let mut night = conn.night_mode();
    let initial = *night.borrow_and_update();
    tracing::info!(night = ?initial, "Accessory /info nightMode");
    if let Some(value) = initial {
        platform.night_mode(value);
    }
    platform.rotary_controller(conn.has_rotary(), conn.navigation_pad());
    platform.controls(&conn.key_codes());
    platform.start_video(&video);

    let _keyframes = AbortOnDropHandle::new(tokio::spawn({
        let platform = platform.clone();
        async move {
            while keyframe_rx.recv().await.is_some() {
                answer_with_config.send_replace(true);
                platform.request_keyframe();
                // MediaCodec folds requests close together into one keyframe, and a device that
                // asked twice waits for two; so the next request waits for this one's answer.
                let mut wanted = answer_with_config.subscribe();
                let answered = wanted.wait_for(|wanted| !wanted);
                let _ = tokio::time::timeout(KEYFRAME_ANSWER_WAIT, answered).await;
            }
        }
    }));
    let _touches = AbortOnDropHandle::new(tokio::spawn({
        let platform = platform.clone();
        async move {
            while let Some(event) = touch_rx.recv().await {
                platform.touch(&event);
            }
        }
    }));
    let _keys = AbortOnDropHandle::new(tokio::spawn({
        let platform = platform.clone();
        async move {
            while let Some(event) = key_rx.recv().await {
                platform.key(event);
            }
        }
    }));

    ctl.streaming.store(true, Ordering::Release);
    let stream = libslipstream::airplay::run_video_stream(
        conn,
        codec,
        video_rx,
        Some(media),
        touch_tx,
        Some(key_tx),
        keyframe_tx,
        handover,
    );
    tokio::pin!(stream);
    let mut carplay_done = false;
    let result = loop {
        tokio::select! {
            result = &mut carplay, if !carplay_done => {
                carplay_done = true;
                match result {
                    Ok(Ok(())) => tracing::info!("CarPlay (Bluetooth) session ended"),
                    Ok(Err(e)) => tracing::info!("CarPlay (Bluetooth) session ended: {e}"),
                    Err(e) => tracing::warn!("CarPlay task panicked: {e}"),
                }
            }
            Ok(()) = night.changed() => {
                let latest = *night.borrow_and_update();
                if let Some(value) = latest {
                    platform.night_mode(value);
                }
            }
            result = &mut stream => break result,
        }
    };
    ctl.video.lock().unwrap().take();
    // The platform still holds the sound, to pause what's playing before it lets go.
    ctl.discard_audio();
    // Once streaming, an end is the accessory's.
    result.map_err(|e| {
        if libslipstream::airplay::authentication_refused(&e) {
            Unauthenticated.into()
        } else {
            Ended(e.to_string()).into()
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEYFRAME: &[u8] = &[
        0, 0, 0, 1, 0x40, 0x01, 0x0c, // VPS
        0, 0, 0, 1, 0x42, 0x01, 0x01, // SPS
        0, 0, 0, 1, 0x44, 0x01, 0xc0, // PPS
        0, 0, 0, 1, 0x26, 0x01, 0xaf, // IDR
    ];
    const BARE_KEYFRAME: &[u8] = &[0, 0, 0, 1, 0x26, 0x01, 0xaf];

    fn ctl_with_sink() -> (SessionCtl, mpsc::Receiver<EncodedFrame>, watch::Sender<bool>) {
        let (tx, rx) = mpsc::channel(8);
        let answer = watch::Sender::new(true);
        let ctl = SessionCtl::default();
        *ctl.video.lock().unwrap() = Some(FrameSink {
            generation: 0,
            content_source: 0,
            need_sync: true,
            request: mpsc::channel(1).0,
            tx,
            codec: VideoCodec::Hevc,
            answer_with_config: answer.clone(),
            parameter_sets: Vec::new(),
            pending: PendingConfig::default(),
        });
        (ctl, rx, answer)
    }

    #[test]
    fn aa_content_ignores_retired_encoder_and_input_callbacks() {
        let (ctl, _rx, _answer) = ctl_with_sink();
        let mut ready = ctl.aa_content.subscribe();
        ctl.start_encoder(1);
        ctl.aa_content_state(1, 1, false);
        ctl.aa_content_state(1, 1, true);
        assert_eq!(*ready.borrow_and_update(), Some((1, 1)));
        ctl.aa_content_state(1, 1, true);
        assert!(!ready.has_changed().unwrap());

        ctl.aa_content_state(1, 2, false);
        ctl.aa_content_state(1, 1, true);
        assert_eq!(*ready.borrow_and_update(), None);
        ctl.aa_content_state(1, 2, true);
        assert_eq!(*ready.borrow_and_update(), Some((1, 2)));

        ctl.aa_content_state(1, i64::MAX, false);
        ctl.aa_content_state(1, 2, true);
        assert_eq!(*ready.borrow_and_update(), None);
        ctl.start_encoder(2);
        ctl.aa_content_state(2, 1, false);
        ctl.aa_content_state(1, 2, true);
        assert_eq!(*ready.borrow_and_update(), None);
        ctl.aa_content_state(2, 1, true);
        assert_eq!(*ready.borrow_and_update(), Some((2, 1)));
    }

    /// MediaCodec hands over the parameter sets once, in a buffer of their own; a keyframe that
    /// comes without them must still open the stream with them.
    #[test]
    fn a_bare_keyframe_takes_the_codec_config_buffers_parameter_sets() {
        let (ctl, mut rx, _) = ctl_with_sink();
        ctl.push_frame(&KEYFRAME[..21], false, true);
        assert!(rx.try_recv().is_err(), "codec config is not a frame");
        ctl.push_frame(BARE_KEYFRAME, true, false);
        let frame = rx.try_recv().unwrap();
        assert_eq!(frame.config.unwrap().sps_pps, &KEYFRAME[..21]);
        assert_eq!(frame.data, BARE_KEYFRAME);
    }

    #[test]
    fn split_hevc_config_waits_for_all_three_parts() {
        let (ctl, mut rx, _) = ctl_with_sink();
        ctl.push_frame(&KEYFRAME[..7], false, true);
        ctl.push_frame(&KEYFRAME[7..14], false, true);
        ctl.push_frame(BARE_KEYFRAME, true, false);
        assert!(rx.try_recv().is_err());
        ctl.push_frame(&KEYFRAME[14..21], false, true);
        ctl.push_frame(BARE_KEYFRAME, true, false);
        assert_eq!(rx.try_recv().unwrap().config.unwrap().sps_pps, &KEYFRAME[..21]);
    }

    #[test]
    fn encoder_replacement_rejects_late_output_and_reconfigures_after_a_drop() {
        let (ctl, mut rx, _) = ctl_with_sink();
        ctl.start_encoder(1);
        ctl.encoder_frame(0, KEYFRAME, true, false);
        ctl.encoder_frame(1, BARE_KEYFRAME, true, false);
        assert!(rx.try_recv().is_err());
        ctl.encoder_frame(1, KEYFRAME, true, false);
        assert!(rx.try_recv().unwrap().config.is_some());
        let mut updated = KEYFRAME.to_vec();
        updated[6] ^= 1;
        ctl.encoder_frame(1, &updated[..21], false, true);
        ctl.encoder_frame(1, BARE_KEYFRAME, false, false);
        assert!(rx.try_recv().is_err());
        ctl.encoder_frame(1, BARE_KEYFRAME, true, false);
        assert_eq!(rx.try_recv().unwrap().config.unwrap().sps_pps, updated[..21]);
        for _ in 0..9 {
            ctl.encoder_frame(1, BARE_KEYFRAME, false, false);
        }
        assert_eq!(rx.len(), 8);
        while rx.try_recv().is_ok() {}
        ctl.encoder_frame(1, BARE_KEYFRAME, false, false);
        assert!(rx.try_recv().is_err());
        ctl.encoder_frame(1, BARE_KEYFRAME, true, false);
        assert!(rx.try_recv().unwrap().config.is_some());
    }

    #[test]
    fn wifi_completion_is_consumed_once() {
        let ctl = SessionCtl::default();
        let (tx, mut rx) = oneshot::channel();
        *ctl.wifi.lock().unwrap() = Some(tx);
        ctl.wifi_joined(Err("lost".into()));
        ctl.wifi_joined(Ok(JoinedWifi { iface: String::new(), mac: String::new() }));
        assert!(matches!(rx.try_recv(), Ok(Err(_))));
    }

    fn queued(rx: &mut mpsc::Receiver<Vec<i16>>) -> Vec<i16> {
        std::iter::from_fn(|| rx.try_recv().ok()).flatten().collect()
    }

    #[test]
    fn a_stream_opens_with_the_start_of_the_sound() {
        let ctl = SessionCtl::default();
        for sample in [0, 0, 1, 0, 2] {
            ctl.push_audio(&[sample]);
        }
        let mut rx = ctl.queue_audio();
        ctl.push_audio(&[3]);
        assert_eq!(queued(&mut rx), [1, 0, 2, 3]);
    }

    #[test]
    fn a_stream_opens_without_what_ended_before() {
        let ctl = SessionCtl::default();
        ctl.push_audio(&[1]);
        for _ in 0..KEPT_AUDIO_CHUNKS {
            ctl.push_audio(&[0]);
        }
        assert!(queued(&mut ctl.queue_audio()).is_empty());

        ctl.push_audio(&[2]);
        ctl.discard_audio();
        assert!(queued(&mut ctl.queue_audio()).is_empty());
    }

    #[test]
    fn kept_sound_leaves_room_for_setup() {
        let ctl = SessionCtl::default();
        for _ in 0..QUEUED_AUDIO_CHUNKS * 2 {
            ctl.push_audio(&[1]);
        }
        assert_eq!(queued(&mut ctl.queue_audio()).len(), KEPT_AUDIO_CHUNKS);
    }

    /// Only a keyframe request earns the next keyframe a config.
    #[test]
    fn the_config_rides_only_on_requested_keyframes() {
        let (ctl, mut rx, answer) = ctl_with_sink();
        ctl.push_frame(KEYFRAME, true, false);
        assert!(rx.try_recv().unwrap().config.is_some());
        ctl.push_frame(KEYFRAME, true, false);
        assert!(rx.try_recv().unwrap().config.is_none());
        answer.send_replace(true);
        let answered = answer.subscribe();
        ctl.push_frame(KEYFRAME, true, false);
        assert!(rx.try_recv().unwrap().config.is_some());
        assert!(answered.has_changed().unwrap(), "the next request waits on this");
    }
}
