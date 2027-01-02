use std::net::SocketAddr;
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use bytes::BytesMut;
use deku::prelude::*;

use catplay_carplay::carplay_tx::{
    AirPlayTransmitter, AirPlayTransmitterBootstrap, AirPlayTransmitterProxy,
    AirPlayTransmitterProxyRef,
};
use catplay_carplay::audio::{AudioRecorder, AudioSinkBox};
use catplay_carplay::common::AirPlayFeature;
use catplay_carplay::modes::{
    ChangeModes, ChangeModesResponse, EntityEnum, Resource, ResourceConstraint, ResourceController,
    ResourceID, ResourceManager, ResourceState, ResourceTransferPriority, ResourceTransferType,
    SpeechMode, SpeechState,
};
use catplay_carplay::msg::{
    AudioFormat, AudioFormatStruct, AudioType, Command, CommandDisableBluetooth, CommandSetNightMode,
    SiriAction, StreamType,
};
use catplay_carplay::rtsp_frame::{HttpStatus, RtspResult};
use catplay_carplay::screen::tx::{ScreenTransmitError, ScreenTransmitSink, ScreenTransportProgress};
use catplay_carplay::video::{
    AvccConfig, AvccConfigExtended, EncodedVideoFrame, NalChunk, Pts, VideoView,
};
use crate::homekit_storage::HomekitSlot;
use eyre::{eyre, Result};
use tokio::sync::{mpsc, watch, Mutex as AsyncMutex};
use tokio::task::JoinHandle;
use tokio_util::{sync::CancellationToken, task::TaskTracker};
use uuid::Uuid;

use crate::carplay_init::{TouchEvent, TouchEventType};
use crate::media_audio::{Interruption, MainAudio, MediaSource};

pub struct EncodedFrame {
    /// Annex-B, coded slices only.
    pub data: Vec<u8>,
    /// Start code offsets into `data`, for catplay's NAL cache.
    pub nals: Vec<NalChunk>,
    /// Any IDR, with or without `config`: catplay only opens a stream on one.
    pub keyframe: bool,
    pub config: Option<AvccConfig>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoCodec {
    H264,
    Hevc,
}

impl VideoCodec {
    pub fn is_hevc(self) -> bool {
        matches!(self, Self::Hevc)
    }

    pub fn describe(self) -> &'static str {
        match self {
            Self::H264 => "H264",
            Self::Hevc => "HEVC",
        }
    }
}

/// Whether an iPhone would send HEVC. The version threshold is inferred, not documented.
pub fn expects_hevc(hevc_info: bool, multi_codec: bool, source_version: &str) -> bool {
    const HEVC_FROM_SOURCE_VERSION: u32 = 400;
    let major = source_version
        .split('.')
        .next()
        .and_then(|m| m.parse::<u32>().ok())
        .unwrap_or(0);
    hevc_info || multi_codec || major >= HEVC_FROM_SOURCE_VERSION
}

#[derive(Clone, Copy, Debug)]
pub struct BridgeSettings {
    pub pad_step: i32,
    pub auto_kit: bool,
    pub phone_idle: bool,
}

impl Default for BridgeSettings {
    fn default() -> Self {
        Self { pad_step: 24, auto_kit: false, phone_idle: false }
    }
}

/// Local stream recovery only; no receiver presentation acknowledgement exists.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ScreenReopenOutcome {
    Declined,
    LocalReady,
    FullFallback,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ManualScreenRequest {
    pub id: i64,
    pub full: bool,
}

pub type ScreenReopened = Arc<dyn Fn(i64, ScreenReopenOutcome) + Send + Sync>;

pub struct AirPlayConnection {
    /// Android's relay keeps encoding even a still picture. Other producers can be idle.
    pub relay_progress: Option<Box<dyn Fn(bool) + Send + Sync>>,
    pub stop: CancellationToken,
    pub microphone: crate::vehicle_mic::VehicleMic,
    pub settings: watch::Receiver<BridgeSettings>,
    pub resync: Arc<tokio::sync::Notify>,
    /// The first submitted real AA frame, identified by encoder and input generation.
    /// None on replacement/retirement or for a non-AA producer.
    pub aa_content: watch::Receiver<Option<(i64, i64)>>,
    pub reopen_screen: watch::Receiver<Option<ManualScreenRequest>>,
    pub screen_reopened: Option<ScreenReopened>,
    pub now_playing: watch::Receiver<Option<crate::now_playing::NowPlaying>>,
    /// AutoKit advertised reception over RFCOMM but may not repeat Start after handover.
    pub now_playing_fallback: bool,
    tx: AirPlayTransmitterProxyRef,
    night: watch::Sender<Option<bool>>,
    pub width: u32,
    pub height: u32,
    pub max_fps: u32,
    pub view: Option<VideoView>,
    pub hevc_expected: bool,
    pub media_audio: Option<MediaAudioConfig>,
    /// None when the panel declares no physical width.
    pub dpi: Option<f32>,
    /// Our Bluetooth address.
    bluetooth_id: String,
}

impl AirPlayConnection {
    pub fn has_rotary(&self) -> bool {
        self.tx.info_cached().hid_devices.iter()
            .any(|d| crate::hid::has_rotary(d.hid_descriptor.as_ref()))
    }

    pub fn navigation_pad(&self) -> Option<(u32, u32)> {
        self.tx.info_cached().hid_devices.iter()
            .find_map(|d| crate::hid::navigation_pad(d.hid_descriptor.as_ref()))
    }

    /// The accessory's /info value, then setNightMode commands. None leaves the choice to the phone.
    pub fn night_mode(&self) -> watch::Receiver<Option<bool>> {
        self.night.subscribe()
    }
}

fn accessory_night(info: &catplay_carplay::msg::InfoMessageResponse) -> watch::Sender<Option<bool>> {
    watch::Sender::new(info.night_mode.as_ref().map(|value| value.to_bool()))
}

fn update_night(night: &watch::Sender<Option<bool>>, mode: &CommandSetNightMode) -> bool {
    let value = mode.night_mode;
    let changed = night.send_if_modified(|current| current.replace(value) != Some(value));
    if changed {
        tracing::info!(night = value, "Accessory setNightMode");
    }
    changed
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MediaAudioConfig {
    pub stream_type: StreamType,
    pub audio_format: AudioFormat,
    pub audio_type: AudioType,
    pub sample_rate: u32,
    pub channels: u8,
}

fn media_audio_config(formats: &[AudioFormatStruct]) -> Option<MediaAudioConfig> {
    let stream_type = StreamType::MainHighAudio;
    let audio_type = AudioType::Media;
    let output_formats = formats
        .iter()
        .filter(|f| f.stream_type == stream_type && f.audio_type == Some(audio_type))
        .filter_map(|f| f.audio_output_formats)
        .fold(AudioFormat::empty(), |all, supported| all | supported);

    let (audio_format, sample_rate, channels) = [
        (AudioFormat::AAC_LC_44100_STEREO, 44_100, 2),
        (AudioFormat::AAC_LC_48000_STEREO, 48_000, 2),
        (AudioFormat::PCM_44100_STEREO, 44_100, 2),
        (AudioFormat::PCM_48000_STEREO, 48_000, 2),
    ]
    .into_iter()
    .find(|(format, _, _)| output_formats.contains(*format))?;

    Some(MediaAudioConfig {
        stream_type,
        audio_format,
        audio_type,
        sample_rate,
        channels,
    })
}

impl AirPlayConnection {
    /// The key codes the accessory's controls can send; empty for a touchscreen alone.
    pub fn key_codes(&self) -> Vec<u32> {
        let info = self.tx.info_cached();
        info.hid_devices
            .iter()
            .filter_map(|d| crate::hid::Device::new(&d.name, d.hid_descriptor.as_ref()))
            .flat_map(|d| d.codes().collect::<Vec<_>>())
            .collect()
    }
}

static HOMEKIT: HomekitSlot = HomekitSlot::new();

pub fn init_homekit_storage(path: &Path) -> Result<()> {
    let path = path
        .to_str()
        .ok_or_else(|| eyre!("HomeKit storage path {path:?} is not UTF-8"))?;
    HOMEKIT.init(path)
}

/// Pairing refusals require intervention. Timeouts and socket loss remain retryable.
pub fn authentication_refused(error: &eyre::Report) -> bool {
    use catplay_carplay::carplay_tx::AirPlayTransmitterBootstrapError as Bootstrap;
    use catplay_carplay::pairing::PairingErrorTx as Pair;
    use catplay_carplay::rtsp_frame::RtspError;
    use catplay_hap::tlv::Error as Tlv;

    let denied = |error: &RtspError| matches!(error, RtspError::Code(HttpStatus::Unauthorized | HttpStatus::Forbidden));
    if let Some(reason) = error.downcast_ref::<RtspError>() {
        return denied(reason);
    }
    use catplay_carplay::carplay_tx::{AirPlayTransmitterSessionError as Session, StreamStateError};
    if let Some(reason) = error.downcast_ref::<Session>() {
        return match reason {
            Session::Disconnected(e) | Session::EventsDisconnected(e) | Session::KeepAliveDisconnected(e)
            | Session::TimingDisconnected(e) | Session::Teardown(e)
            | Session::StreamDisconnected(_, StreamStateError::Socket(e) | StreamStateError::Teardown(e)) => denied(e),
            Session::StreamDisconnected(_, StreamStateError::Rtp(_)) => false,
        };
    }
    match error.downcast_ref::<Bootstrap>() {
        Some(Bootstrap::Pair(pair) | Bootstrap::AuthSetup(pair)) => match pair {
            Pair::PairVerifyRemote(code) | Pair::PairSetupRemote(code)
            | Pair::PairVerifyLocal(code) | Pair::PairSetupLocal(code) =>
                matches!(code, Tlv::Authentication | Tlv::Backoff | Tlv::MaxPeers | Tlv::MaxTries),
            Pair::PairVerifyRemoteHTTPStatus(error) | Pair::PairSetupRemoteHTTPStatus(error)
            | Pair::AuthSetupRemoteHTTPStatus(error) => denied(error),
            Pair::PairVerifyMismatchUuid { .. } | Pair::PairSetupMismatchUuid { .. } | Pair::AuthSetupLocal(_) => true,
            _ => false,
        },
        Some(Bootstrap::FailedInitialSetup(error) | Bootstrap::FailedInfo(error)) => denied(error),
        _ => false,
    }
}

pub async fn connect_airplay(
    peer_addr: SocketAddr,
    remote_homekit_id: Option<Uuid>,
    device_id: String,
    mac_address: String,
) -> Result<AirPlayConnection> {
    let homekit = HOMEKIT.storage()?;

    // Discovery identity and cached trust are different facts. Even a new
    // pairing must verify the UUID the accessory advertised.
    let pair_verify_first = remote_homekit_id.is_some_and(|id| homekit.find_paired_by_id(&id).is_some());
    if pair_verify_first {
        tracing::info!(?remote_homekit_id, "Known HomeKit accessory; expecting pair-verify");
    } else {
        tracing::info!(?remote_homekit_id, "Unknown HomeKit accessory; starting setup without cached pairing");
    }

    let bluetooth_id = device_id.clone();
    let bootstrap = AirPlayTransmitterBootstrap {
        homekit,
        peer_ip: peer_addr,
        controller_features: vec![],
        remote_homekit_id,
        device_id,
        mac_address,
        pair_verify_first,
    };

    let tx = AirPlayTransmitterProxy::connect(bootstrap).await?;
    tracing::info!("AirPlay bootstrap complete!");
    {
        let info = tx.info_cached();
        tracing::info!(
            extended_features = ?info.extended_features,
            bluetooth_ids = ?info.bluetooth_ids,
            "Accessory AirPlay features"
        );
        tracing::info!(
            manufacturer = %info.manufacturer,
            model = %info.model,
            oem_icon_label = ?info.oem_icon_label,
            "Accessory AirPlay identity"
        );
    }

    let info = tx.info_cached();
    let media_audio = media_audio_config(&info.audio_formats);
    match media_audio {
        Some(config) => tracing::info!(
            stream_type = ?config.stream_type,
            audio_format = ?config.audio_format,
            sample_rate = config.sample_rate,
            channels = config.channels,
            "Accessory media audio format"
        ),
        None => tracing::info!("Accessory declares no supported media audio output format"),
    }
    let disp = info
        .displays
        .first()
        .ok_or_else(|| eyre!("accessory declared no display in /info"))?;
    let max_fps = disp.max_fps.unwrap_or(0);
    let disp_uuid = disp.uuid.clone();
    let dpi = (disp.width_physical > 0 && disp.width_pixels > 0).then(|| disp.dpi());
    tracing::info!(
        "Accessory display: {}x{} ({}x{} mm) @ {max_fps} fps, uuid={disp_uuid}",
        disp.width_pixels,
        disp.height_pixels,
        disp.width_physical,
        disp.height_physical
    );
    tracing::info!(
        panels = ?info.display_panels,
        view_areas = ?disp.view_areas,
        initial_view_area = ?disp.initial_view_area,
        view_area_transition = ?disp.view_area_transition_control,
        "Accessory display layout"
    );

    // Whole, as the parsed fields drop keys catplay doesn't know; blobs (icons, EDID) as sizes only.
    if let Some(raw) = &info.raw {
        tracing::info!(
            "Accessory /info: {}",
            catplay_plist::pretty_plist_value_with_limit(raw, 0)
        );
    }

    // The accessory scales the stream to the whole panel; any reserved strip is left blank.
    let (width, height) = (disp.width_pixels, disp.height_pixels);
    let view = panel_view(info, &disp_uuid);
    match &view {
        Some(v) => tracing::info!(
            "Accessory panel reserves part of itself: video at ({}, {}) sized {}x{}",
            v.origin_x,
            v.origin_y,
            v.width,
            v.height
        ),
        None => tracing::debug!("Accessory gave no panel geometry; video covers the display"),
    }

    let multi_codec = info
        .features
        .contains(AirPlayFeature::SUPPORTS_SCREEN_MULTI_CODEC);
    let hevc_expected = expects_hevc(info.hevc_info.is_some(), multi_codec, &info.source_version);
    tracing::info!(
        hevc_expected,
        hevc_info = info.hevc_info.is_some(),
        multi_codec,
        source_version = %info.source_version,
        "Accessory codec declaration"
    );

    Ok(AirPlayConnection {
        relay_progress: None,
        stop: CancellationToken::new(),
        microphone: Default::default(),
        settings: watch::channel(BridgeSettings::default()).1,
        resync: Default::default(),
        aa_content: watch::channel(None).1,
        reopen_screen: watch::channel(None).1,
        screen_reopened: None,
        now_playing: watch::channel(None).1,
        now_playing_fallback: false,
        night: accessory_night(info),
        tx,
        width,
        height,
        max_fps,
        view,
        hevc_expected,
        media_audio,
        dpi,
        bluetooth_id,
    })
}

/// None when the stream covers the whole panel.
fn panel_view(
    info: &catplay_carplay::msg::InfoMessageResponse,
    display_uuid: &str,
) -> Option<VideoView> {
    let panel = info.display_panels.iter().find(|p| {
        p.initial_video_streams
            .iter()
            .any(|s| s.uuid == display_uuid)
    })?;
    let stream = panel
        .initial_video_streams
        .iter()
        .find(|s| s.uuid == display_uuid)?;
    let origin_x = stream.origin_x_pixels.unwrap_or(0);
    let origin_y = stream.origin_y_pixels.unwrap_or(0);
    if origin_x == 0 && origin_y == 0 {
        return None;
    }
    let width = panel.width_pixels?.saturating_sub(origin_x);
    let height = panel.height_pixels?.saturating_sub(origin_y);
    (width > 0 && height > 0).then_some(VideoView {
        origin_x: origin_x as f32,
        origin_y: origin_y as f32,
        width: width as f32,
        height: height as f32,
    })
}

/// Both local reference loss and remote requests use the same encoder budget.
#[derive(Default)]
struct Refresh {
    pending: bool,
    last: Option<Duration>,
}

impl Refresh {
    fn due(&mut self, now: Duration, queued: usize, requested: bool) -> bool {
        self.pending |= requested;
        if !self.pending || queued > 1
            || self.last.is_some_and(|last| now.saturating_sub(last) < Duration::from_millis(500))
        {
            return false;
        }
        self.pending = false;
        self.last = Some(now);
        true
    }
}

/// One request for each actual AA input generation, through the shared budget.
#[derive(Default)]
struct ContentRefresh {
    requested: Option<(i64, i64)>,
}

impl ContentRefresh {
    fn pending(&self, current: Option<(i64, i64)>, controller: bool) -> Option<(i64, i64)> {
        current.filter(|tag| controller && self.requested != Some(*tag))
    }

    fn sent(&mut self, tag: (i64, i64)) {
        self.requested = Some(tag);
    }
}

/// Opportunistic resync for AutoKit receivers that have lost decoder state
/// without asking for a keyframe. A nominal 10s GOP can exceed 15s at low
/// cadence. Keep this separate from demand-driven recovery: periodic expiry
/// alone never constitutes a receiver fault.
#[derive(Default)]
struct PeriodicRefresh {
    last_configured: Duration,
    attempted: Option<Duration>,
    attempts: u8,
}

impl PeriodicRefresh {
    const INTERVAL: Duration = Duration::from_secs(15);
    const RETRY: Duration = Duration::from_secs(3);
    const MAX_ATTEMPTS: u8 = 2;
    const REARM: Duration = Duration::from_secs(60);

    fn due(&self, now: Duration, active: bool, queued: usize) -> bool {
        active && queued <= 1
            && now.saturating_sub(self.last_configured) >= Self::INTERVAL
            && (self.attempts < Self::MAX_ATTEMPTS || self.attempted.is_some_and(|last| now.saturating_sub(last) >= Self::REARM))
            && self.attempted.is_none_or(|last| now.saturating_sub(last) >= Self::RETRY)
    }

    fn attempted(&mut self, now: Duration) {
        if self.attempts >= Self::MAX_ATTEMPTS { self.attempts = 0; }
        self.attempted = Some(now);
        self.attempts += 1;
    }

    fn configured(&mut self, now: Duration) {
        *self = Self { last_configured: now, ..Self::default() };
    }


}

/// Attribute only configured admissions requested by the receiver, not a
/// periodic/local refresh or an admission from an obsolete ownership epoch.
#[derive(Default)]
struct RemoteRefresh {
    pending: bool,
    inflight_since: Option<Duration>,
    last_configured: u64,
    candidates: std::collections::VecDeque<(u64, std::time::Instant)>,
    acknowledged_at: Option<std::time::Instant>,
}

impl RemoteRefresh {
    fn requested(&mut self) { self.pending = true; }

    // A request accepted by the encoder is not a guarantee of a configured IDR.
    // Do not hold opportunistic refreshes off forever while healthy deltas arrive.
    const RESPONSE_WINDOW: Duration = Duration::from_secs(3);

    fn sent(&mut self, now: Duration) {
        if self.pending {
            self.inflight_since = Some(now);
            self.pending = false;
        }
    }

    fn awaiting(&mut self, now: Duration) -> bool {
        if self.inflight_since.is_some_and(|since| now.saturating_sub(since) >= Self::RESPONSE_WINDOW) {
            self.inflight_since = None;
        }
        self.inflight_since.is_some()
    }

    fn configured(&mut self, frame: u64, pts: std::time::Instant, periodic: bool, synced: bool) {
        if self.inflight_since.is_some() && !periodic && synced {
            if self.candidates.len() == 32 { self.candidates.pop_front(); }
            self.candidates.push_back((frame, pts));
        }
        self.pending = false;
        self.inflight_since = None;
    }

    fn observe(&mut self, evidence: ScreenTransportProgress) {
        if evidence.terminal { return; }
        let Some(acked) = evidence.last_acked_idr_pts else { return };
        while self.candidates.front().is_some_and(|(_, pts)| *pts <= acked) {
            let (frame, _) = self.candidates.pop_front().unwrap();
            // Cumulative ACK of a later configured IDR covers all earlier
            // accepted frames in this FIFO and transport generation.
            self.last_configured = frame;
            self.acknowledged_at = evidence.sampled_at;
        }
    }
}

/// Distinguish requests for a new reference from a receiver repeatedly rejecting fresh IDRs.
#[derive(Default)]
struct ReceiverSync {
    window: Option<Duration>,
    last_configured: u64,
    rounds: u8,
}

impl ReceiverSync {
    fn requested(&mut self, now: Duration, configured: u64) -> bool {
        if configured == 0 || configured == self.last_configured {
            return false;
        }
        self.last_configured = configured;
        if self.window.is_none_or(|start| now.saturating_sub(start) >= Duration::from_secs(8)) {
            self.window = Some(now);
            self.rounds = 0;
        }
        self.rounds = self.rounds.saturating_add(1);
        self.rounds >= 8
    }
}

#[derive(Debug)]
enum ScreenFault {
    Stalled,
    Socket,
    ReceiverSync,
    Manual { id: i64 },
    ManualFallback { id: i64 },
}

impl std::fmt::Display for ScreenFault {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Stalled => "Screen transmit stalled",
            Self::Socket => "Screen TCP transport disconnected",
            Self::ReceiverSync => "Receiver repeatedly requests keyframes",
            Self::Manual { .. } | Self::ManualFallback { .. } => "Manual screen recovery failed",
        })
    }
}

impl std::error::Error for ScreenFault {}

impl ScreenFault {
    fn manual_id(&self) -> Option<i64> {
        match self {
            Self::Manual { id, .. } | Self::ManualFallback { id } => Some(*id),
            _ => None,
        }
    }

    fn manual_allowed(&self, modes: ResourceController, settings: BridgeSettings) -> bool {
        match self {
            Self::Manual { .. } => screen_recovery_allowed(modes, settings),
            Self::ManualFallback { .. } => projection_available(&modes, settings),
            _ => false,
        }
    }
}

const TEARDOWN_TIMEOUT: Duration = Duration::from_secs(4);

/// A recovery already missing its screen cannot be abandoned during an interruption.
async fn await_screen_resources(
    modes: &mut watch::Receiver<ResourceController>,
    settings: &mut watch::Receiver<BridgeSettings>,
    video: &mut mpsc::Receiver<EncodedFrame>,
) -> Result<bool> {
    let mut deferred = false;
    loop {
        if screen_recovery_allowed(*modes.borrow_and_update(), *settings.borrow_and_update()) {
            if deferred { tracing::info!("Screen recovery resuming after interruption"); }
            return Ok(deferred);
        }
        if !deferred {
            tracing::info!("Screen recovery suspended for active resources");
            deferred = true;
        }
        tokio::select! {
            biased;
            changed = modes.changed() => changed?,
            changed = settings.changed() => changed?,
            frame = video.recv() => {
                if frame.is_none() { return Err(eyre!("Video source closed during deferred screen recovery")); }
            }
        }
    }
}

/// Only the service handler can authorize stopping the projection for explicit fallback.
async fn request_full_fallback(
    id: i64,
    requests: &mut watch::Receiver<Option<ManualScreenRequest>>,
    report: &Option<ScreenReopened>,
    video: &mut mpsc::Receiver<EncodedFrame>,
) {
    if requests.borrow_and_update().map(|r| r.id) != Some(id) {
        return;
    }
    let Some(report) = report else { return };
    report(id, ScreenReopenOutcome::FullFallback);
    let answer = async {
        loop {
            if requests.borrow_and_update().map(|r| r.id) != Some(id) { break; }
            tokio::select! {
                biased;
                changed = requests.changed() => if changed.is_err() { break; },
                frame = video.recv() => if frame.is_none() { break; },
            }
        }
    };
    // Accepted fallback cancels the entire projection; a declined request is cleared.
    if tokio::time::timeout(STALL, answer).await.is_err() {
        tracing::warn!(id, "Screen recovery authorization timed out");
        if requests.borrow().map(|r| r.id) == Some(id) {
            report(id, ScreenReopenOutcome::Declined);
        }
    }
}

async fn drain_projection(tx: &AirPlayTransmitterProxyRef) -> Result<()> {
    tokio::time::timeout(TEARDOWN_TIMEOUT, tx.drain_teardown_queue())
        .await.map_err(|_| eyre!("Projection teardown timed out"))??;
    tracing::info!("Projection teardown queue drained");
    Ok(())
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ScreenDiscard {
    QueuePressure,
    AwaitingConfiguredIdr,
}

/// Classify the original admission predicate without conflating queue pressure
/// with discarding a delta while the screen's reference chain is lost.
fn screen_discard(queued: usize, synced: bool, configured: bool) -> Option<ScreenDiscard> {
    if queued >= 3 || (!synced && configured && queued > 1) {
        Some(ScreenDiscard::QueuePressure)
    } else if !synced && !configured {
        Some(ScreenDiscard::AwaitingConfiguredIdr)
    } else {
        None
    }
}

#[cfg(test)]
fn can_send(queued: usize, synced: bool, configured: bool) -> bool {
    screen_discard(queued, synced, configured).is_none()
}

/// Local producer-to-screen-queue telemetry. An admission is not a kernel write,
/// TCP ACK, or presentation acknowledgement. Counters live for one screen guard,
/// even if the projection's inner send loop pauses or restarts.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct ScreenCounters {
    admitted: u64,
    queue_pressure: u64,
    awaiting_idr: u64,
    resource_suppressed: u64,
    send_rejected: u64,
    send_errors: u64,
    push_cancelled: u64,
    budgeted_refresh_enqueued: u64,
}

impl ScreenCounters {
    fn delta(self, prior: Self) -> Self {
        Self {
            admitted: self.admitted - prior.admitted,
            queue_pressure: self.queue_pressure - prior.queue_pressure,
            awaiting_idr: self.awaiting_idr - prior.awaiting_idr,
            resource_suppressed: self.resource_suppressed - prior.resource_suppressed,
            send_rejected: self.send_rejected - prior.send_rejected,
            send_errors: self.send_errors - prior.send_errors,
            push_cancelled: self.push_cancelled - prior.push_cancelled,
            budgeted_refresh_enqueued: self.budgeted_refresh_enqueued - prior.budgeted_refresh_enqueued,
        }
    }
}

#[derive(Debug)]
struct ScreenHeartbeatSample {
    generation: u64,
    interval: Duration,
    delta: ScreenCounters,
    total: ScreenCounters,
    last_admitted_bytes: Option<usize>,
    min_pts_lead_ms: Option<i64>,
}

struct ScreenHeartbeat {
    generation: u64,
    target_fps: u32,
    auto_kit: bool,
    push_inflight: bool,
    last_report: std::time::Instant,
    total: ScreenCounters,
    reported: ScreenCounters,
    last_admitted_bytes: Option<usize>,
    min_pts_lead_ms: Option<i64>,
}

impl ScreenHeartbeat {
    const INTERVAL: Duration = Duration::from_secs(5);

    fn new(generation: u64, now: std::time::Instant, target_fps: u32, auto_kit: bool) -> Self {
        Self { generation, target_fps, auto_kit, push_inflight: false, last_report: now, total: ScreenCounters::default(), reported: ScreenCounters::default(), last_admitted_bytes: None, min_pts_lead_ms: None }
    }

    fn discarded(&mut self, reason: ScreenDiscard) {
        match reason {
            ScreenDiscard::QueuePressure => self.total.queue_pressure += 1,
            ScreenDiscard::AwaitingConfiguredIdr => self.total.awaiting_idr += 1,
        }
    }

    fn admitted(&mut self, bytes: usize, pts: std::time::Instant, at: std::time::Instant) {
        self.total.admitted += 1;
        self.last_admitted_bytes = Some(bytes);
        let millis = |duration: Duration| i64::try_from(duration.as_millis()).unwrap_or(i64::MAX);
        let lead = if pts >= at { millis(pts - at) } else { -millis(at - pts) };
        self.min_pts_lead_ms = Some(self.min_pts_lead_ms.map_or(lead, |min| min.min(lead)));
    }

    fn rejected(&mut self, error: &ScreenTransmitError) {
        match error {
            ScreenTransmitError::Closed | ScreenTransmitError::FailedToConnect(_) => self.total.send_errors += 1,
            _ => self.total.send_rejected += 1,
        }
    }

    fn sample(&mut self, now: std::time::Instant, partial: bool) -> Option<ScreenHeartbeatSample> {
        let interval = now.saturating_duration_since(self.last_report);
        let delta = self.total.delta(self.reported);
        if interval.is_zero() || (interval < Self::INTERVAL && (!partial || delta == ScreenCounters::default())) {
            return None;
        }
        let result = ScreenHeartbeatSample {
            generation: self.generation,
            interval,
            delta,
            total: self.total,
            last_admitted_bytes: self.last_admitted_bytes.take(),
            min_pts_lead_ms: self.min_pts_lead_ms.take(),
        };
        self.last_report = now;
        self.reported = self.total;
        Some(result)
    }

    fn log(&mut self, now: std::time::Instant, partial: bool) {
        if let Some(sample) = self.sample(now, partial) {
            let delta = sample.delta;
            let total = sample.total;
            let admitted_fps = delta.admitted as f64 / sample.interval.as_secs_f64();
            tracing::info!(
                screen_generation = sample.generation,
                interval_ms = sample.interval.as_millis() as u64,
                partial,
                target_fps = self.target_fps,
                auto_kit = self.auto_kit,
                admitted_frames_delta = delta.admitted,
                queue_pressure_frames_delta = delta.queue_pressure,
                awaiting_configured_idr_frames_delta = delta.awaiting_idr,
                resource_suppressed_frames_delta = delta.resource_suppressed,
                send_rejections_delta = delta.send_rejected,
                send_errors_delta = delta.send_errors,
                push_cancelled_delta = delta.push_cancelled,
                budgeted_refresh_enqueued_delta = delta.budgeted_refresh_enqueued,
                admitted_frames_total = total.admitted,
                queue_pressure_frames_total = total.queue_pressure,
                awaiting_configured_idr_frames_total = total.awaiting_idr,
                resource_suppressed_frames_total = total.resource_suppressed,
                send_rejections_total = total.send_rejected,
                send_errors_total = total.send_errors,
                push_cancelled_total = total.push_cancelled,
                budgeted_refresh_enqueued_total = total.budgeted_refresh_enqueued,
                last_admitted_bytes = ?sample.last_admitted_bytes,
                min_admission_pts_lead_ms = ?sample.min_pts_lead_ms,
                "Streaming heartbeat: {admitted_fps:.1} queue-admitted fps"
            );
        }
    }

    // Cancellation may drop the project future before its normal loop-exit
    // log. Flush only outstanding activity; don't add a duplicate report or
    // attribute time spent negotiating the next screen to the old guard.
    fn flush_pending(&mut self, now: std::time::Instant) {
        if self.total != self.reported {
            self.log(now, true);
        }
    }
}

impl Drop for ScreenHeartbeat {
    fn drop(&mut self) {
        // The project was cancelled while a push was still pending. This is
        // neither an admission nor a rejection/error returned by the sink.
        if self.push_inflight {
            self.total.push_cancelled += 1;
        }
        self.flush_pending(std::time::Instant::now());
    }
}

// A burst can put the next deadline ahead of the target. Re-anchoring directly
// to the target can reverse the media clock the receiver uses to present frames.
fn presentation_time(
    now: std::time::Instant,
    previous: Option<std::time::Instant>,
    period: Duration,
    latency: Duration,
    auto_kit: bool,
) -> std::time::Instant {
    let target = now + latency;
    let Some(last) = previous else { return target };
    let next = last + period;
    if !auto_kit {
        return if next > now && next <= target + Duration::from_millis(200) {
            next
        } else {
            target.max(last + Duration::from_micros(1))
        };
    }
    if next <= now {
        return target;
    }
    let tolerance = Duration::from_millis(20);
    next.clamp(now + latency.saturating_sub(tolerance), target + tolerance)
        .max(last + Duration::from_millis(1))
}

const STALL: Duration = Duration::from_secs(6);

/// Only a configured IDR repairs a lost reference chain. Keep the original stall
/// deadline across drops and requests, even if the encoder keeps producing deltas.
#[derive(Default)]
struct VideoHealth {
    synced: bool,
    since: Option<Duration>,
    stable: bool,
}

impl VideoHealth {
    fn lose_reference(&mut self) {
        self.synced = false;
        self.since = None;
    }

    fn accepted(&mut self, now: Duration) -> Option<bool> {
        self.synced = true;
        let since = *self.since.get_or_insert(now);
        if self.stable {
            return None;
        }
        if now - since >= Duration::from_secs(30) {
            self.stable = true;
            Some(true)
        } else {
            (since == now).then_some(false)
        }
    }
}

/// A fresh full-frame transport marker, not producer activity or queue admission.
/// Once ACK telemetry exists, kernel-only movement cannot reset the peer watchdog.
#[derive(Default)]
struct TransportHealth {
    kernel: u64,
    acked: Option<u64>,
}

impl TransportHealth {
    fn advanced(&mut self, sample: ScreenTransportProgress) -> bool {
        if sample.terminal { return false; }
        let kernel_advanced = sample.kernel_complete_frames > self.kernel;
        self.kernel = self.kernel.max(sample.kernel_complete_frames);
        match sample.acked_frames {
            Some(acked) => {
                let advanced = acked > self.acked.unwrap_or(0);
                self.acked = Some(self.acked.unwrap_or(0).max(acked));
                advanced
            }
            None => self.acked.is_none() && kernel_advanced,
        }
    }
}

#[derive(Default)]
struct ScreenRecoveryBudget {
    consumed: bool,
    healthy_since: Option<std::time::Instant>,
}

impl ScreenRecoveryBudget {
    fn observe(&mut self, now: std::time::Instant, healthy: bool) {
        if !healthy { self.healthy_since = None; return; }
        let since = *self.healthy_since.get_or_insert(now);
        if now.saturating_duration_since(since) >= Duration::from_secs(30) {
            self.consumed = false;
        }
    }
    fn consume(&mut self) { self.consumed = true; self.healthy_since = None; }
}

fn check_screen_watchdog(now: std::time::Instant, last_progress: std::time::Instant, active: bool, eligible: bool, probe_sent: &mut bool) -> Result<bool, ScreenFault> {
    if !active || !eligible { return Ok(false); }
    let elapsed = now.saturating_duration_since(last_progress);
    if elapsed >= STALL { return Err(ScreenFault::Stalled); }
    if eligible && elapsed >= Duration::from_secs(2) && !*probe_sent {
        *probe_sent = true;
        return Ok(true);
    }
    Ok(false)
}

/// Ownership transitions and ineligible intervals re-anchor the active
/// screen watchdog even without a new video frame.
fn rebase_screen_watchdog(now: std::time::Instant, last_progress: &mut std::time::Instant, probe_sent: &mut bool, changed: bool, eligible: bool) {
    if changed || !eligible {
        *last_progress = now;
        *probe_sent = false;
    }
}

fn manual_idr_ready(closed: bool, evidence: ScreenTransportProgress, ack_supported: bool, pts: std::time::Instant) -> bool {
    !closed && !evidence.terminal && (if ack_supported || evidence.acked_frames.is_some() { evidence.last_acked_idr_pts } else { evidence.last_kernel_idr_pts }).is_some_and(|written| written >= pts)
}

pub async fn run_video_stream(
    conn: AirPlayConnection,
    codec: VideoCodec,
    video_rx: mpsc::Receiver<EncodedFrame>,
    media: Option<MediaSource>,
    touch_tx: mpsc::Sender<TouchEvent>,
    key_tx: Option<mpsc::Sender<crate::hid::KeyEvent>>,
    keyframe_tx: mpsc::Sender<()>,
    handover: CancellationToken,
) -> Result<()> {
    let control = conn.tx.clone();
    let stop = conn.stop.clone();
    let tasks = TaskTracker::new();
    // Drop stream guards while retaining the control connection for their TEARDOWN requests.
    let (result, drain) = {
        let projection = project(conn, codec, video_rx, media, touch_tx, key_tx, keyframe_tx, handover, &tasks);
        tokio::select! {
            biased;
            reason = control.closed() => {
                use catplay_carplay::carplay_tx::AirPlayTransmitterSessionError::StreamDisconnected;
                let screen = matches!(reason, StreamDisconnected(StreamType::Screen, _));
                let error = eyre::Report::new(reason);
                (if screen && !authentication_refused(&error) {
                    Err(eyre!("Screen socket closed by accessory"))
                } else {
                    Err(error)
                }, false)
            }
            () = stop.cancelled() => (Err(eyre!("Stopped")), true),
            result = projection => (result, true),
        }
    };
    tasks.close();
    if drain {
        // Media guards are dropped by their aborted tasks, not by the stream loop.
        if tokio::time::timeout(Duration::from_secs(1), tasks.wait()).await.is_err() {
            tracing::warn!("Projection workers did not stop before teardown");
        }
        if let Err(error) = drain_projection(&control).await {
            tracing::warn!(?error, "Projection teardown incomplete");
        }
    }
    result
}

async fn project(
    conn: AirPlayConnection,
    codec: VideoCodec,
    mut video_rx: mpsc::Receiver<EncodedFrame>,
    media: Option<MediaSource>,
    touch_tx: mpsc::Sender<TouchEvent>,
    key_tx: Option<mpsc::Sender<crate::hid::KeyEvent>>,
    keyframe_tx: mpsc::Sender<()>,
    handover: CancellationToken,
    tasks: &TaskTracker,
) -> Result<()> {
    let AirPlayConnection {
        relay_progress,
        stop: _,
        microphone,
        settings,
        resync,
        aa_content,
        reopen_screen,
        screen_reopened,
        now_playing,
        now_playing_fallback,
        tx,
        night,
        width,
        height,
        max_fps,
        view,
        hevc_expected: _,
        media_audio,
        dpi: _,
        bluetooth_id,
    } = conn;

    // Before the screen stream, or the accessory tears the session down when video arrives.
    let mut modes = ResourceController::from_change_modes(&tx.info_cached().modes);
    if relay_progress.is_some() && !projection_available(&modes, *settings.borrow()) {
        return Err(eyre!("Projection resources busy"));
    }
    take_screen(&mut modes);
    if modes.screen.entity() != EntityEnum::Controller {
        return Err(eyre!("Projection screen unavailable"));
    }
    tokio::time::timeout(STALL, tx.assert_modes(modes.serialize_to_state())).await??;
    tracing::info!(main_audio = ?modes.main_audio.entity(), "Asserted screen modes (controller owns screen)");

    let (tunnel_stream, tunnel) = crate::iap2_tunnel::open(tx.clone());
    let tunnel_used = tunnel.when_used();
    let _tunnel_guard = abort_on_drop(tasks.spawn(async move {
        match crate::iap2_tunnel::start_session(tunnel_stream, tunnel_used).await {
            Ok(iap2) => crate::iap2_tunnel::run_with_metadata(iap2, now_playing, now_playing_fallback).await,
            Err(e) => tracing::warn!(?e, "iAP2 tunnel session did not come up"),
        }
    }));

    let requests = microphone.subscribe(&tx.info_cached().audio_formats);
    let (main_audio_tx, main_audio_rx) = mpsc::channel(1);
    let (interruption_tx, interruption_rx) = mpsc::unbounded_channel();
    let auto_kit = settings.borrow().auto_kit;
    let (refresh_tx, mut refresh_rx) = watch::channel(None);
    let (ownership_tx, ownership_rx) = watch::channel(ScreenOwnership::new(modes));
    let (force_tx, mut force_rx) = watch::channel(None);
    let (modes_tx, mut modes_rx) = watch::channel(modes);
    let (restart_tx, mut restart_rx) = mpsc::channel(1);
    let mut reopen_state = reopen_screen.clone();
    let mut recovery_settings = settings.clone();
    let _cmd_guard = abort_on_drop(tasks.spawn(handle_accessory_commands(
        tx.clone(),
        modes,
        main_audio_rx,
        interruption_tx,
        AccessoryInputs {
            touch_tx, key_tx, settings, microphone, resync, modes_tx, force_tx, ownership_tx,
            reopen_screen, restart_tx, screen_reopened: screen_reopened.clone(),
        },
        refresh_tx,
        night,
        tunnel,
        handover,
    )));

    let latency = Duration::from_millis(100);

    // Accessories give up if SETUP doesn't follow promptly.
    let mut screen_guard = tokio::time::timeout(STALL, tx.setup_screen(latency)).await??;

    let mut first_frame = Some(wait_for_first_keyframe(&mut video_rx, &keyframe_tx).await?);

    tokio::time::timeout(STALL, tx.record()).await??;
    tracing::info!("RECORD sent, streaming video");

    // Some accessories hang up 6 s after pairing without it.
    let disable_bluetooth = Command::DisableBluetooth(CommandDisableBluetooth {
        device_id: bluetooth_id,
    });
    match tx.send_command_noresp(&disable_bluetooth, Duration::from_secs(5)) {
        Ok(_) => tracing::info!("Asked the accessory to disable Bluetooth"),
        Err(e) => tracing::warn!("Couldn't ask the accessory to disable Bluetooth: {e}"),
    }

    // A CFMOTO only plays a stream set up after RECORD.
    let _media_guard = media_audio.zip(media).map(|(config, source)| {
        abort_on_drop(tasks.spawn(crate::media_audio::run(
            tx.clone(),
            config,
            source,
            main_audio_tx,
            interruption_rx,
            requests,
        )))
    });

    let mut recovery_budget = ScreenRecoveryBudget::default();
    let mut report_reopened: Option<(i64, tokio::time::Instant)> = None;
    let mut video_ownership = *ownership_rx.borrow();
    // A screen-only reopen has its own configured-IDR request. Retain the
    // most recent content-tag request across it, rather than reissuing forever.
    let mut content_refresh = ContentRefresh::default();
    let mut last_pts = None;
    let fps = if max_fps == 0 { 30 } else { max_fps };
    let mut heartbeat = ScreenHeartbeat::new(1, std::time::Instant::now(), fps, auto_kit);
    loop {
        let result = async {
            let mut health = VideoHealth::default();
            let clock = std::time::Instant::now();
            let mut last_progress = clock;
            let mut transport = TransportHealth::default();
            transport.advanced(screen_guard.transport_progress());
            let mut probe_sent = false;
            let mut manual_idr = None;
            let mut epoch_idr = None;
            let mut tick = tokio::time::interval(Duration::from_millis(200));
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let mut refresh = Refresh::default();
            let mut frames_sent: u64 = 0;

            // Evenly spaced PTS for smooth playback (`respect_timestamps`), re-anchored when it drifts
            // into the past, which accessories reject, or too far ahead.
            let frame_dur = Duration::from_nanos(1_000_000_000 / fps as u64);

            let mut pending = first_frame.take();
            let mut receiver_sync = ReceiverSync::default();
            let mut remote = RemoteRefresh::default();
            let mut periodic = PeriodicRefresh::default();
            let mut content_inflight = false;
            let mut periodic_inflight = false;
            let mut last_wire_idr = None;
            let mut was_eligible = video_ownership.controller
                && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow());
            loop {
                // The 200ms tick reaches this even while no frames arrive or
                // every frame is discarded before push_frame.
                heartbeat.log(std::time::Instant::now(), false);
                if report_reopened.is_some_and(|(id, _)| reopen_state.borrow().map(|r| r.id) != Some(id)) {
                    report_reopened = None;
                    manual_idr = None;
                }
                if screen_guard.is_closed() {
                    return Err(if screen_guard.recoverable_socket_failure() { ScreenFault::Socket.into() } else { eyre!("Screen socket closed by accessory") });
                }
                let now = std::time::Instant::now();
                let evidence = screen_guard.transport_progress();
                let current_owner = *ownership_rx.borrow();
                let eligible = current_owner.controller
                    && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow());
                let owner_changed = current_owner != video_ownership;
                let eligibility_changed = eligible != was_eligible;
                was_eligible = eligible;
                rebase_screen_watchdog(now, &mut last_progress, &mut probe_sent, owner_changed || eligibility_changed, eligible);
                if owner_changed {
                    video_ownership = current_owner;
                    refresh.pending = false;
                    receiver_sync = ReceiverSync::default();
                    remote = RemoteRefresh::default();
                    manual_idr = None;
                    epoch_idr = None;
                    health.lose_reference();
                    transport.advanced(evidence);
                    recovery_budget.observe(now, false);
                    content_inflight = false;
                    periodic_inflight = false;
                    last_wire_idr = if transport.acked.is_some() { evidence.last_acked_idr_pts } else { evidence.last_kernel_idr_pts };
                    periodic.configured(clock.elapsed());
                    if current_owner.controller {
                        pending = None;
                        for _ in 0..4 {
                            if video_rx.try_recv().is_err() { break; }
                        }
                        refresh.pending = true;
                        let _ = keyframe_tx.try_send(());
                    }
                }
                if let Some((id, _)) = report_reopened && (!eligible || owner_changed || eligibility_changed) {
                    report_reopened = Some((id, tokio::time::Instant::now() + STALL));
                    health.lose_reference();
                    manual_idr = None;
                    epoch_idr = None;
                    pending = None;
                    refresh.pending = true;
                }
                let advanced = transport.advanced(evidence);
                let wire_idr = if transport.acked.is_some() { evidence.last_acked_idr_pts } else { evidence.last_kernel_idr_pts };
                // Monotonic PTS fences old-epoch queued pictures; no old ACK can
                // establish the new epoch’s reference chain.
                let epoch_ready = epoch_idr.is_some_and(|pts| wire_idr.is_some_and(|written| written >= pts));
                if !evidence.terminal && eligible && epoch_ready && wire_idr > last_wire_idr {
                    periodic.configured(clock.elapsed());
                    last_wire_idr = wire_idr;
                }
                let gap = now.saturating_duration_since(last_progress) >= Duration::from_secs(2);
                if evidence.terminal || !eligible || gap || !health.synced || !epoch_ready {
                    recovery_budget.observe(now, false);
                    health.since = None;
                }
                if advanced {
                    last_progress = now;
                    probe_sent = false;
                    if eligible && health.synced && epoch_ready {
                        recovery_budget.observe(now, true);
                        if let Some(stable) = health.accepted(clock.elapsed()) && let Some(report) = &relay_progress {
                            report(stable);
                        }
                    }
                }
                if let Some((id, epoch, pts)) = manual_idr && eligible && current_owner.epoch == epoch
                    && report_reopened.is_some_and(|(pending, _)| pending == id)
                    && manual_idr_ready(screen_guard.is_closed(), screen_guard.transport_progress(), transport.acked.is_some(), pts)
                    && *ownership_rx.borrow() == current_owner
                    && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow())
                    && reopen_state.borrow().map(|r| r.id) == Some(id)
                {
                    if let Some(report) = &screen_reopened { report(id, ScreenReopenOutcome::LocalReady); }
                    report_reopened = None;
                    manual_idr = None;
                }
                if screen_guard.is_closed() {
                    return Err(if screen_guard.recoverable_socket_failure() { ScreenFault::Socket.into() } else { eyre!("Screen socket closed by accessory") });
                }
                if check_screen_watchdog(now, last_progress, relay_progress.is_some(), eligible, &mut probe_sent)? {
                    let _ = keyframe_tx.try_send(());
                }
                if let Some((id, limit)) = report_reopened && tokio::time::Instant::now() >= limit {
                    return Err(ScreenFault::ManualFallback { id }.into());
                }
                let deadline = tokio::time::Instant::from_std(if relay_progress.is_some() { last_progress } else { now } + STALL);
                let deadline = report_reopened.map_or(deadline, |(_, limit)| deadline.min(limit));
                let next = tokio::select! {
                    biased;
                    Some(request) = restart_rx.recv() => {
                        if request.manual_id() != reopen_state.borrow().map(|r| r.id) {
                            continue;
                        }
                        if !request.manual_allowed(*modes_rx.borrow(), *recovery_settings.borrow()) {
                            if let Some(id) = request.manual_id() && let Some(report) = &screen_reopened {
                                report(id, ScreenReopenOutcome::Declined);
                            }
                            continue;
                        }
                        return Err(request.into());
                    }
                    frame = async {
                        match pending.take() {
                            Some(frame) => Some(frame),
                            None => video_rx.recv().await,
                        }
                    } => frame,
                    _ = tick.tick() => continue,
                };
                let Some(encoded) = next else { break };
                let data_len = encoded.data.len();
                let is_keyframe = encoded.keyframe;
                let configured = is_keyframe && encoded.config.is_some();
                let now = std::time::Instant::now();
                if let Some((id, limit)) = report_reopened
                    && tokio::time::Instant::now() >= limit
                {
                    return Err(ScreenFault::ManualFallback { id }.into());
                }
                if screen_guard.is_closed() {
                    return Err(if screen_guard.recoverable_socket_failure() { ScreenFault::Socket.into() } else { eyre!("Screen socket closed by accessory") });
                }
                // If ownership changes while waiting for a frame, return to
                // the top-of-loop fence before consuming any refresh signals.
                // A dequeued frame withheld by a resource transition is not a
                // queue rejection. Bulk lifecycle/preroll drains elsewhere are
                // intentionally outside these per-frame admission counters.
                if *ownership_rx.borrow() != video_ownership {
                    heartbeat.total.resource_suppressed += 1;
                    continue;
                }
                if report_reopened.is_some() && !screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow()) {
                    heartbeat.total.resource_suppressed += 1;
                    continue;
                }
                let queued = screen_guard.queue_len();
                // Consume the latest signals before taking the ownership snapshot.
                // If ownership changes concurrently, a future-epoch signal must
                // not be consumed against an earlier snapshot.
                let local_epoch = take_refresh_epoch(&mut refresh_rx);
                let remote_signal = take_remote_refresh(&mut force_rx);
                let ownership = *ownership_rx.borrow();
                let remote_requested = remote_signal.is_some_and(|signal| signal.epoch == ownership.epoch);
                if ownership != video_ownership {
                    // A concurrent transition coalesced with refresh signals.
                    // The top-of-loop return path requests a fresh reference.
                    heartbeat.total.resource_suppressed += 1;
                    continue;
                }
                remote.observe(screen_guard.transport_progress());
                let requested = (ownership.controller && local_epoch == Some(ownership.epoch)) || remote_requested;
                if remote_requested {
                    if relay_progress.is_some() && ownership.controller
                        && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow())
                    {
                        remote.requested();
                        if remote_signal.is_some_and(|signal| remote.acknowledged_at.is_some_and(|at| signal.at >= at))
                            && receiver_sync.requested(clock.elapsed(), remote.last_configured) {
                            return Err(ScreenFault::ReceiverSync.into());
                        }
                    } else {
                        receiver_sync = ReceiverSync::default();
                        remote = RemoteRefresh::default();
                    }
                }
                let gap = relay_progress.is_some() && now.duration_since(last_progress) >= Duration::from_secs(2);
                if health.synced && (gap || queued >= 3) {
                    tracing::warn!(queued, gap, "Screen reference lost");
                    health.lose_reference();
                    epoch_idr = None;
                    manual_idr = None;
                }
                let discard = screen_discard(queued, health.synced, configured);
                let send = discard.is_none();
                refresh.pending |= requested || !send;
                let elapsed = clock.elapsed();
                let remote_awaiting = remote.awaiting(elapsed);
                // Read latest readiness every frame so an invalidated producer
                // cannot leave an extra, stale refresh queued through cooldown.
                let content_tag = content_refresh.pending(*aa_content.borrow(), ownership.controller);
                let explicit_pending = refresh.pending;
                let periodic_due = !explicit_pending && content_tag.is_none() && !remote_awaiting && health.synced
                    && periodic.due(elapsed, !gap && (epoch_ready || relay_progress.is_none()) && auto_kit && ownership.controller
                        && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow()), queued);
                if !(send && configured) && refresh.due(elapsed, queued, periodic_due || content_tag.is_some()) {
                    if periodic_due {
                        // Count even a failed enqueue against the bounded periodic budget,
                        // rather than repeatedly probing a busy encoder every frame.
                        periodic.attempted(elapsed);
                    }
                    // If the content producer changed while calculating the
                    // budget, only admit the still-current demand.
                    let current = aa_content.borrow();
                    let content_tag = content_tag.filter(|tag| *current == Some(*tag) && *ownership_rx.borrow() == ownership);
                    if (explicit_pending || periodic_due || content_tag.is_some()) && keyframe_tx.try_send(()).is_ok() {
                        heartbeat.total.budgeted_refresh_enqueued += 1;
                        if let Some(tag) = content_tag {
                            content_refresh.sent(tag);
                            content_inflight = true;
                            tracing::info!(?tag, epoch = ownership.epoch, "AA content configured IDR requested");
                        }
                        if periodic_due {
                            periodic_inflight = true;
                            tracing::info!(epoch = ownership.epoch, "Periodic configured IDR requested");
                        } else {
                            remote.sent(elapsed);
                        }
                    } else if explicit_pending {
                        refresh.pending = true;
                    }
                } else if !explicit_pending {
                    // A denied opportunistic request is recalculated from its
                    // own state, not persisted as an unrelated demand.
                    refresh.pending = false;
                }
                if let Some(reason) = discard {
                    heartbeat.discarded(reason);
                    continue;
                }

                let pts_instant = presentation_time(now, last_pts, frame_dur, latency, auto_kit);

                let frame = EncodedVideoFrame {
                    pts: Pts(pts_instant),
                    width,
                    height,
                    data: BytesMut::from(&encoded.data[..]),
                    config: encoded.config.map(|avcc| AvccConfigExtended {
                        hevc: codec.is_hevc(),
                        avcc,
                        video_latency: Duration::ZERO,
                        width,
                        height,
                        respect_timestamps: true,
                        view,
                    }),
                    nal_offsets: Some(encoded.nals),
                    is_keyframe: Some(is_keyframe),
                    header_buf: BytesMut::new(),
                    chacha_tag_buf: BytesMut::new(),
                };

                heartbeat.push_inflight = true;
                let pushed = tokio::time::timeout_at(deadline, screen_guard.push_frame(frame)).await;
                heartbeat.push_inflight = false;
                let pushed = pushed.map_err(|_| {
                    heartbeat.total.send_errors += 1;
                    ScreenFault::Stalled
                })?;
                if let Err((err, _)) = pushed {
                    heartbeat.rejected(&err);
                    if matches!(err, ScreenTransmitError::Closed) {
                        return Err(if screen_guard.recoverable_socket_failure() { ScreenFault::Socket.into() } else { eyre!("Screen socket closed by accessory") });
                    }
                    if health.synced {
                        tracing::warn!("Screen frame rejected: {err}");
                    }
                    refresh.pending = true;
                    health.lose_reference();
                    epoch_idr = None;
                    manual_idr = None;
                } else {
                    last_pts = Some(pts_instant);
                    heartbeat.admitted(data_len, pts_instant, std::time::Instant::now());
                    frames_sent += 1;
                    // push_frame can yield during an ownership flip. This is a
                    // local queue admission, not evidence about the next epoch.
                    let same_epoch = *ownership_rx.borrow() == ownership;
                    if configured && same_epoch {
                        epoch_idr.get_or_insert(pts_instant);
                        remote.awaiting(clock.elapsed());
                        remote.configured(frames_sent, pts_instant, periodic_inflight || content_inflight, health.synced);
                        periodic_inflight = false;
                        content_inflight = false;
                        refresh.pending = false;
                        tracing::info!(frames_sent, queued, "Configured keyframe queued");
                    }
                    if configured && same_epoch && let Some((id, _)) = report_reopened
                        && screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow())
                        && reopen_state.borrow().map(|r| r.id) == Some(id)
                    {
                        manual_idr.get_or_insert((id, ownership.epoch, pts_instant));
                    }
                    if same_epoch && configured { health.synced = true; }
                }

            }
            Ok::<(), eyre::Report>(())
        }.await;
        // Capture a short final/paused interval (including push errors) before
        // possibly dropping the guard. A pause keeps the same cumulative counts.
        heartbeat.flush_pending(std::time::Instant::now());
        let Err(error) = result else { break };
        let fault = error.downcast_ref::<ScreenFault>();
        let request_id = fault.and_then(ScreenFault::manual_id).or(report_reopened.map(|(id, _)| id));
        if fault.is_some() && request_id.is_some_and(|id| reopen_state.borrow().map(|r| r.id) != Some(id)) {
            report_reopened = None;
            let _ = keyframe_tx.try_send(());
            continue;
        }
        let manual = match fault {
            Some(ScreenFault::Manual { id }) => Some(*id),
            _ => None,
        };
        let permitted = screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow());
        if let Some((id, _)) = report_reopened {
            // A configured frame deadline can expire during a resource takeover. Keep the
            // live screen guard and restart its reference window when the resource returns.
            if fault.is_some() && !permitted {
                await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                report_reopened = Some((id, tokio::time::Instant::now() + STALL));
                let _ = keyframe_tx.try_send(());
                continue;
            }
            if fault.is_some() && permitted {
                request_full_fallback(id, &mut reopen_state, &screen_reopened, &mut video_rx).await;
                report_reopened = None;
                await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                let _ = keyframe_tx.try_send(());
                continue;
            }
        }
        if matches!(fault, Some(ScreenFault::ManualFallback { .. })) {
            if projection_available(&modes_rx.borrow(), *recovery_settings.borrow()) {
                if let Some(id) = request_id {
                    request_full_fallback(id, &mut reopen_state, &screen_reopened, &mut video_rx).await;
                }
                let _ = keyframe_tx.try_send(());
                continue;
            }
            if let Some(id) = request_id && let Some(report) = &screen_reopened {
                report(id, ScreenReopenOutcome::Declined);
            }
            let _ = keyframe_tx.try_send(());
            continue;
        }
        if let Some(id) = manual && !permitted {
            if let Some(report) = &screen_reopened {
                report(id, ScreenReopenOutcome::Declined);
            }
            let _ = keyframe_tx.try_send(());
            continue;
        }
        if fault.is_some() && relay_progress.is_some() && !permitted {
            await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
            let _ = keyframe_tx.try_send(());
            continue;
        }
        let recoverable = fault.is_some() && (manual.is_some() || !recovery_budget.consumed)
            && relay_progress.is_some() && permitted;
        if !recoverable {
            return Err(error);
        }
        recovery_budget.consume();
        tracing::warn!(?error, manual = manual.is_some(), "Restarting screen stream within the projection");
        drop(screen_guard);
        let mut retried_after_decline = false;
        let (guard, frame) = loop {
            let reopen = async {
                await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                drain_projection(&tx).await?;
                await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                let guard = tokio::time::timeout(STALL, tx.setup_screen(latency)).await??;
                // Keep the guard if the resource was borrowed while SETUP was outstanding.
                loop {
                    await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                    let _ = force_rx.borrow_and_update();
                    let _ = refresh_rx.borrow_and_update();
                    for _ in 0..4 {
                        if video_rx.try_recv().is_err() { break; }
                    }
                    let _ = keyframe_tx.try_send(());
                    let frame = tokio::time::timeout(STALL, wait_for_first_keyframe(&mut video_rx, &keyframe_tx)).await;
                    if !screen_recovery_allowed(*modes_rx.borrow(), *recovery_settings.borrow()) {
                        continue;
                    }
                    return Ok::<_, eyre::Report>((guard, frame??));
                }
            };
            match reopen.await {
                Ok(pair) => break pair,
                Err(error) => {
                    await_screen_resources(&mut modes_rx, &mut recovery_settings, &mut video_rx).await?;
                    if let Some(id) = manual
                        && !retried_after_decline
                        && reopen_state.borrow().map(|r| r.id) == Some(id)
                    {
                        request_full_fallback(id, &mut reopen_state, &screen_reopened, &mut video_rx).await;
                        // The old guard is gone. If fallback is declined, rebuild it once the
                        // interruption ends; don't tear down AA or audio while it is active.
                        retried_after_decline = true;
                        continue;
                    }
                    return Err(error);
                }
            }
        };
        if let Some(id) = manual && reopen_state.borrow().map(|r| r.id) == Some(id) {
            report_reopened = Some((id, tokio::time::Instant::now() + STALL));
        }
        screen_guard = guard;
        heartbeat = ScreenHeartbeat::new(heartbeat.generation + 1, std::time::Instant::now(), fps, auto_kit);
        last_pts = None;
        first_frame = Some(frame);
        tracing::info!("Screen stream re-established with fresh codec configuration");
    }

    tracing::info!("Video stream ended");
    Ok(())
}

pub(crate) struct MediaPcmRecorder {
    clock: Option<crate::media_audio::PcmClock>,
    rx: Arc<AsyncMutex<mpsc::Receiver<Vec<i16>>>>,
    sink: Arc<Mutex<Option<AudioSinkBox<i16>>>>,
    task: Option<JoinHandle<()>>,
    cancel: Option<CancellationToken>,
}

impl MediaPcmRecorder {
    pub(crate) fn new(rx: mpsc::Receiver<Vec<i16>>) -> Self {
        Self {
            clock: None,
            rx: Arc::new(AsyncMutex::new(rx)),
            sink: Arc::new(Mutex::new(None)),
            task: None,
            cancel: None,
        }
    }

    pub(crate) fn monitor(mut self, clock: crate::media_audio::PcmClock) -> Self {
        self.clock = Some(clock);
        self
    }
}

impl AudioRecorder for MediaPcmRecorder {
    type Sample = i16;

    fn init(&mut self, sink: AudioSinkBox<Self::Sample>) -> RtspResult<()> {
        *self.sink.lock().unwrap() = Some(sink);
        Ok(())
    }

    fn start(&mut self) {
        if self.task.as_ref().is_some_and(|task| !task.is_finished()) {
            return;
        }

        // A resumed recorder needs a fresh time origin and the same
        // generation-bound monitor. Do not consume the monitor on first start.
        let mut clock = self.clock.clone();
        let start = tokio::time::Instant::now();
        let rx = self.rx.clone();
        let sink = self.sink.clone();
        let cancel = CancellationToken::new();
        let task_cancel = cancel.clone();
        self.task = Some(tokio::spawn(async move {
            loop {
                let samples = tokio::select! {
                    biased;
                    () = task_cancel.cancelled() => break,
                    samples = async { rx.lock().await.recv().await } => samples,
                    () = tokio::time::sleep(Duration::from_secs(3)), if clock.is_some() => {
                        if let Some(clock) = &mut clock {
                            clock.silent();
                        }
                        continue;
                    }
                };
                let Some(samples) = samples else {
                    // Unexpected EOF differs from our own stop: report it once
                    // so a still-playing route can use its bounded recovery.
                    if !task_cancel.is_cancelled()
                        && let Some(clock) = &mut clock
                    {
                        clock.silent();
                    }
                    break;
                };
                if let Some(clock) = &mut clock {
                    clock.observe(start.elapsed(), samples.len());
                }
                if let Some(sink) = sink.lock().unwrap().as_mut() {
                    sink.write(&samples);
                }
            }
        }));
        self.cancel = Some(cancel);
    }

    fn stop(&mut self, _drain: bool) {
        if let Some(cancel) = self.cancel.take() {
            cancel.cancel();
        }
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

impl Drop for MediaPcmRecorder {
    fn drop(&mut self) {
        self.stop(false);
    }
}

const FIRST_KEYFRAME_TIMEOUT: Duration = Duration::from_secs(10);

/// RECORD starts the accessory's watchdog, so it waits for this.
async fn wait_for_first_keyframe(
    video_rx: &mut mpsc::Receiver<EncodedFrame>,
    keyframe_tx: &mpsc::Sender<()>,
) -> Result<EncodedFrame> {
    // Queued frames are stale, and dropping them can leave us mid-GOP.
    let mut dropped = 0;
    while video_rx.try_recv().is_ok() {
        dropped += 1;
    }
    if dropped > 0 {
        tracing::info!("Dropped {dropped} stale buffered frames; requesting a keyframe");
        let _ = keyframe_tx.try_send(());
    }

    let started = std::time::Instant::now();
    let mut deltas = 0u32;
    let first = async {
        loop {
            let next = tokio::time::timeout(Duration::from_secs(1), video_rx.recv()).await;
            match next {
                Ok(Some(frame)) if frame.keyframe && frame.config.is_some() => {
                    tracing::info!(
                        "First keyframe after {:?} ({deltas} delta frames skipped)",
                            started.elapsed()
                    );
                    return Ok(frame);
                }
                Ok(Some(_)) => {
                    deltas += 1;
                    if deltas == 1 {
                        let _ = keyframe_tx.try_send(());
                    }
                }
                Ok(None) => return Err(eyre!("encoder stopped before producing a keyframe")),
                Err(_) => {
                    let _ = keyframe_tx.try_send(());
                    tracing::warn!(
                        "Still waiting for the encoder's first keyframe after {:?} ({deltas} delta \
                     frames so far) - the accessory tears the session down ~2s from here",
                    started.elapsed()
                    );
                }
            }
        }
    };

    match tokio::time::timeout(FIRST_KEYFRAME_TIMEOUT, first).await {
        Ok(frame) => frame,
        Err(_) => Err(eyre!(
            "no keyframe from the encoder within {:?}; not sending RECORD. The video source \
             produced nothing - check that the compositor is rendering (source=app) or that the \
             portal/PipeWire stream is live (source=desktop)",
            FIRST_KEYFRAME_TIMEOUT
        )),
    }
}

fn reconcile_accessory_modes(modes: &mut ResourceController, change: &ChangeModes) -> ChangeModesResponse {
    // A repeated borrow from the permanent screen owner changes no resource. Return the
    // authoritative snapshot rather than inventing a borrow that could never be released.
    if modes.screen.state() == ResourceState::AccessoryHas
        && change.resources.len() == 1
        && change.resources[0].resource_id == ResourceID::MainScreen
        && change.resources[0].transfer_type == ResourceTransferType::Borrow
        && change.resources[0].transfer_priority.is_some()
        && change.resources[0].take_constraint.is_none()
        && change.resources[0].borrow_constraint.is_none()
        && change.resources[0].unborrow_constraint.is_some()
    {
        let mut without_duplicate = change.clone();
        without_duplicate.resources.clear();
        let response = modes.process_request_to_response(&without_duplicate);
        if !response.is_error() {
            tracing::info!("Reconciled redundant accessory screen borrow");
        }
        return response;
    }
    modes.process_request_to_response(change)
}

fn take_screen(modes: &mut ResourceController) {
    if modes.screen.entity() != EntityEnum::Controller {
        modes.screen.take_by_controller(&Resource::take(
            ResourceID::MainScreen,
            ResourceTransferPriority::UserInitiated,
            ResourceConstraint::Anytime,
            ResourceConstraint::Anytime,
        ));
    }
}

/// Every transition is published, including a transient loss and return that a
/// watch receiver might otherwise coalesce into the original ownership value.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct ScreenOwnership {
    epoch: u64,
    controller: bool,
    state: ResourceState,
}

impl ScreenOwnership {
    fn new(modes: ResourceController) -> Self {
        Self { epoch: 0, controller: modes.screen.entity() == EntityEnum::Controller, state: modes.screen.state() }
    }

    fn publish(tx: &watch::Sender<Self>, modes: ResourceController) {
        tx.send_if_modified(|current| {
            let next = Self::new(modes);
            if next.state == current.state { return false; }
            *current = Self { epoch: current.epoch.wrapping_add(1), ..next };
            true
        });
    }
}

fn take_refresh_epoch(rx: &mut watch::Receiver<Option<u64>>) -> Option<u64> {
    if rx.has_changed().unwrap_or(false) { *rx.borrow_and_update() } else { None }
}

#[derive(Clone, Copy, Debug)]
struct RemoteRefreshSignal { epoch: u64, at: std::time::Instant }

fn take_remote_refresh(rx: &mut watch::Receiver<Option<RemoteRefreshSignal>>) -> Option<RemoteRefreshSignal> {
    if rx.has_changed().unwrap_or(false) { *rx.borrow_and_update() } else { None }
}

fn request_remote_refresh(tx: &watch::Sender<Option<RemoteRefreshSignal>>, ownership: ScreenOwnership) {
    // Latest demand wins, even if the video consumer was paused during a takeover.
    tx.send_replace(Some(RemoteRefreshSignal { epoch: ownership.epoch, at: std::time::Instant::now() }));
}

fn refresh_projection(
    refresh: &watch::Sender<Option<u64>>,
    ownership: ScreenOwnership,
    settings: BridgeSettings,
    reason: &'static str,
) {
    if settings.auto_kit && ownership.controller {
        refresh.send_replace(Some(ownership.epoch));
        tracing::info!(reason, epoch = ownership.epoch, "Requested projection keyframe with codec configuration");
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ScreenIntent {
    RequestUi,
    Refresh,
    Reopen(i64),
    AutoVoice,
    Voice,
}

/// A screen assertion has a single immutable snapshot. Accessory events must
/// continue to be read and acknowledged while the outgoing RTSP response is
/// pending. A conflicting later transaction invalidates this snapshot even if
/// the resource returned to its original value before the response arrived.
struct ScreenAssertion {
    revision: u64,
    proposed: ResourceController,
    intent: ScreenIntent,
    polled: bool,
    reply: std::pin::Pin<Box<dyn std::future::Future<Output = bool> + Send>>,
}

impl ScreenAssertion {
    fn begin(tx: AirPlayTransmitterProxyRef, modes: ResourceController, revision: u64, intent: ScreenIntent) -> Option<Self> {
        let mut proposed = modes;
        take_screen(&mut proposed);
        if proposed.screen.entity() != EntityEnum::Controller {
            tracing::warn!("Screen unavailable for projection");
            return None;
        }
        let reply = Box::pin(async move {
            match tokio::time::timeout(Duration::from_secs(3), tx.assert_modes(proposed.serialize_to_state())).await {
                Ok(Ok(())) => true,
                result => {
                    tracing::warn!(?result, "Screen ownership assertion failed");
                    false
                }
            }
        });
        Some(Self { revision, proposed, intent, polled: false, reply })
    }
}

async fn poll_screen_assertion(assertion: &mut Option<ScreenAssertion>, revision: u64) -> bool {
    match assertion.as_mut() {
        Some(pending) => {
            // If a newer event arrived before the future was first polled, do
            // not serialize an already obsolete ModesChanged request at all.
            if !pending.polled && pending.revision != revision { return false; }
            pending.polled = true;
            pending.reply.as_mut().await
        }
        None => std::future::pending().await,
    }
}

/// Non-AutoKit peers historically request their own UI even when the Linux
/// producer has no phone-idle signal. The ResourceManager still enforces its
/// advertised priority/borrow constraints. AutoKit recovery also honors phone
/// and audio interruptions.
fn screen_assertion_allowed(modes: &ResourceController, settings: BridgeSettings) -> bool {
    !settings.auto_kit || projection_available(modes, settings)
}

fn commit_screen_assertion(
    modes: &mut ResourceController,
    proposed: ResourceController,
    started: u64,
    current: u64,
    accepted: bool,
    settings: BridgeSettings,
) -> bool {
    if !accepted || started != current || !screen_assertion_allowed(modes, settings) {
        return false;
    }
    // All resources in the snapshot are current; never overwrite a newer
    // accessory transaction with the state from a delayed acknowledgment.
    *modes = proposed;
    true
}

fn can_listen(modes: &ResourceController, settings: BridgeSettings) -> bool {
    settings.phone_idle && modes.screen.entity() == EntityEnum::Controller
        && modes.phone_call == EntityEnum::None
        && modes.speech.entity != EntityEnum::Accessory
        && modes.turn_by_turn != EntityEnum::Accessory
        && modes.main_audio.state() != catplay_carplay::modes::ResourceState::AccessoryBorrowed
}

fn manual_refresh_allowed(modes: &ResourceController, settings: BridgeSettings) -> bool {
    settings.auto_kit && projection_available(modes, settings)
}

fn projection_available(modes: &ResourceController, settings: BridgeSettings) -> bool {
    settings.phone_idle
        && modes.screen.state() != catplay_carplay::modes::ResourceState::AccessoryBorrowed
        && modes.phone_call == EntityEnum::None
        && modes.speech.entity == EntityEnum::None
        && modes.turn_by_turn != EntityEnum::Accessory
        && modes.main_audio.state() != catplay_carplay::modes::ResourceState::AccessoryBorrowed
}

fn screen_recovery_allowed(modes: ResourceController, settings: BridgeSettings) -> bool {
    projection_available(&modes, settings) && modes.screen.entity() == EntityEnum::Controller
}

fn recovery_allowed(modes: &ResourceController, settings: BridgeSettings) -> bool {
    manual_refresh_allowed(modes, settings) && modes.screen.entity() == EntityEnum::Controller
}

/// Whether we have main audio after it.
fn take_main_audio(modes: &mut ResourceController, priority: ResourceTransferPriority) -> bool {
    modes.main_audio.entity() == EntityEnum::Controller
        || modes.main_audio.take_by_controller(&Resource::take(
            ResourceID::MainAudio,
            priority,
            ResourceConstraint::Anytime,
            ResourceConstraint::Anytime,
        ))
}

/// `lent` is main audio as the accessory had it before we took it.
async fn change_main_audio(
    tx: &AirPlayTransmitterProxyRef,
    modes: &mut ResourceController,
    lent: &mut Option<ResourceManager>,
    request: MainAudio,
    settings: BridgeSettings,
) {
    let original = *modes;
    let original_lent = *lent;
    let before = modes.main_audio;
    let recover = matches!(request, MainAudio::Recover(_));
    let ending = matches!(request, MainAudio::EndVoice);
    let reply = match request {
        MainAudio::Restore(reply) => {
            let safe = can_listen(modes, settings)
                && modes.speech.entity == EntityEnum::None
                && modes.main_audio.entity() == EntityEnum::Controller;
            let _ = reply.send(safe);
            return;
        }
        MainAudio::BeginVoice(reply, stop) => {
            if stop.is_cancelled() || reply.is_closed() {
                let _ = reply.send(false);
                return;
            }
            if !can_listen(modes, settings) || !take_main_audio(modes, ResourceTransferPriority::UserInitiated) {
                tracing::info!(?settings, call = ?modes.phone_call, speech = ?modes.speech,
                    screen = ?modes.screen.entity(), "Vehicle mic denied by audio ownership");
                let _ = reply.send(false);
                return;
            }
            modes.speech = SpeechState { entity: EntityEnum::Controller, mode: SpeechMode::RecognizingSpeech };
            Some(reply)
        }
        MainAudio::EndVoice => {
            if modes.speech.entity == EntityEnum::Controller {
                modes.speech = SpeechState::default();
            }
            None
        }
        MainAudio::Take(reply) | MainAudio::Recover(reply) => {
            let priority = if recover {
                ResourceTransferPriority::NiceToHave
            } else {
                ResourceTransferPriority::UserInitiated
            };
            if (recover && !recovery_allowed(modes, settings)) || !take_main_audio(modes, priority) {
                let _ = reply.send(false);
                return;
            }
            Some(reply)
        }
        MainAudio::Release => {
            if modes.speech.entity == EntityEnum::Controller {
                modes.speech = SpeechState::default();
            }
            if before.entity() == EntityEnum::Controller && let Some(accessory) = lent.take() {
                modes.main_audio = accessory;
            }
            None
        }
    };
    let mut asserted = if modes.main_audio.state() == before.state() && modes.speech == original.speech {
        Ok(())
    } else {
        tx.assert_modes(modes.serialize_to_state()).await
    };
    if ending && asserted.is_err() {
        tracing::warn!("Retrying speech mode release");
        asserted = tx.assert_modes(modes.serialize_to_state()).await;
    }
    if let Err(e) = &asserted {
        tracing::warn!("Couldn't change who has main audio: {e}");
        *modes = original;
        *lent = original_lent;
    }
    if let Some(reply) = reply {
        if asserted.is_ok() && before.entity() != EntityEnum::Controller {
            *lent = Some(before);
        }
        let _ = reply.send(asserted.is_ok());
    }
}

/// Adapters may omit either the prewarm or the down edge.
#[derive(Default)]
enum VoiceButton {
    #[default]
    Idle,
    Armed,
    Pressed,
}

impl VoiceButton {
    fn trigger(&mut self, action: SiriAction) -> bool {
        match action {
            SiriAction::Prewarm => {
                if matches!(self, Self::Idle) {
                    *self = Self::Armed;
                }
                false
            }
            SiriAction::ButtonDown => {
                let fire = !matches!(self, Self::Pressed);
                *self = Self::Pressed;
                fire
            }
            SiriAction::ButtonUp => {
                let fire = matches!(self, Self::Armed);
                *self = Self::Idle;
                fire
            }
        }
    }
}

struct AccessoryInputs {
    microphone: crate::vehicle_mic::VehicleMic,
    touch_tx: mpsc::Sender<TouchEvent>,
    key_tx: Option<mpsc::Sender<crate::hid::KeyEvent>>,
    settings: watch::Receiver<BridgeSettings>,
    resync: Arc<tokio::sync::Notify>,
    modes_tx: watch::Sender<ResourceController>,
    force_tx: watch::Sender<Option<RemoteRefreshSignal>>,
    ownership_tx: watch::Sender<ScreenOwnership>,
    reopen_screen: watch::Receiver<Option<ManualScreenRequest>>,
    restart_tx: mpsc::Sender<ScreenFault>,
    screen_reopened: Option<ScreenReopened>,
}

fn send_voice_tap(key_tx: &Option<mpsc::Sender<crate::hid::KeyEvent>>, held: &crate::hid::HeldKeys) {
    if let Some(keys) = key_tx
        && !held.pulse(keys, vec![crate::hid::voice_assist(true), crate::hid::voice_assist(false)])
    {
        tracing::warn!("Voice tap dropped, input queue full");
    }
}

/// Answer the CarPlay control commands the accessory sends over the AirPlay event channel. With no
/// real iPhone to proxy to, each command just needs acknowledging: ChangeModes gets a mode-state
/// response, RequestUI the screen back, everything else an OK. Touch arrives here too, as `HidSendReport` reports.
async fn handle_accessory_commands(
    tx: AirPlayTransmitterProxyRef,
    mut modes: ResourceController,
    mut main_audio: mpsc::Receiver<MainAudio>,
    interruptions: mpsc::UnboundedSender<Interruption>,
    inputs: AccessoryInputs,
    refresh_tx: watch::Sender<Option<u64>>,
    night: watch::Sender<Option<bool>>,
    tunnel: crate::iap2_tunnel::Tunnel,
    handover: CancellationToken,
) {
    let AccessoryInputs {
        touch_tx, key_tx, settings, microphone, resync, modes_tx, force_tx, ownership_tx,
        mut reopen_screen, restart_tx, screen_reopened,
    } = inputs;
    let mut screens: std::collections::HashMap<_, _> = tx.info_cached().hid_devices.iter()
        .filter(|d| crate::hid::is_touchscreen(d.hid_descriptor.as_ref()))
        .map(|d| (d.uuid.to_ascii_lowercase(), [false; 2]))
        .collect();
    let mut navigation_logs = 24;
    let mut adapter_voice = VoiceButton::default();
    let mut voice_down = false;
    let mut held = crate::hid::HeldKeys::default();
    let mut voice_screen_taken = false;
    let mut switchgear = crate::hid::devices(
        tx.info_cached()
            .hid_devices
            .iter()
            .map(|d| (d.uuid.as_str(), d.name.as_str(), d.hid_descriptor.as_ref())),
    );
    // Descriptors logged so unmapped controls can be worked out.
    for d in &tx.info_cached().hid_devices {
        tracing::info!(
            uuid = %d.uuid,
            name = %d.name,
            switchgear = switchgear.contains_key(&d.uuid.to_ascii_lowercase()),
            descriptor = %hex(d.hid_descriptor.as_ref()),
            "Accessory HID device"
        );
    }
    let mut lent = None;
    let mut last_check: Option<std::time::Instant> = None;
    let mut audio_taken = false;
    let mut last_resync: Option<std::time::Instant> = None;
    let mut revision = 0u64;
    let mut assertion: Option<ScreenAssertion> = None;
    let mut queued_ui: Option<u64> = None;
    let mut queued_voice: Option<(u64, ScreenIntent)> = None;
    let mut voice_return_held = false;
    loop {
        modes_tx.send_if_modified(|current| {
            let changed = *current != modes;
            *current = modes;
            changed
        });
        ScreenOwnership::publish(&ownership_tx, modes);
        let assertion_idle = assertion.is_none();
        let mut cmd = tokio::select! {
            // Poll the outbound transaction independently of incoming event
            // commands, including iAP2 and subsequent ChangeModes requests.
            result = poll_screen_assertion(&mut assertion, revision) => {
                let pending = assertion.take().expect("polled assertion");
                let revision_before_commit = revision;
                let authorized = !matches!(pending.intent, ScreenIntent::Reopen(id) if reopen_screen.borrow().map(|r| r.id) != Some(id));
                let reclaimed = commit_screen_assertion(&mut modes, pending.proposed, pending.revision, revision, result && authorized, *settings.borrow());
                if reclaimed {
                    revision = revision.wrapping_add(1);
                    ScreenOwnership::publish(&ownership_tx, modes);
                    modes_tx.send_replace(modes);
                    tracing::info!(epoch = ownership_tx.borrow().epoch, "Screen ownership assertion acknowledged");
                } else {
                    tracing::info!(started = pending.revision, revision, "Screen ownership assertion not committed");
                }
                let current = *settings.borrow();
                if let ScreenIntent::Reopen(id) = pending.intent {
                    if reopen_screen.borrow().map(|r| r.id) == Some(id) {
                        if !projection_available(&modes, current) || pending.revision != revision && !reclaimed {
                            if let Some(report) = &screen_reopened { report(id, ScreenReopenOutcome::Declined); }
                        } else {
                            let request = if reclaimed { ScreenFault::Manual { id } } else { ScreenFault::ManualFallback { id } };
                            if restart_tx.try_send(request).is_err()
                                && let Some(report) = &screen_reopened { report(id, ScreenReopenOutcome::Declined); }
                        }
                    }
                } else if reclaimed {
                    refresh_tx.send_replace(Some(ownership_tx.borrow().epoch));
                    match pending.intent {
                        ScreenIntent::Refresh if recovery_allowed(&modes, current)
                            && modes.main_audio.entity() == EntityEnum::Controller => {
                            let _ = interruptions.send(Interruption::RefreshMedia);
                        }
                        ScreenIntent::RequestUi if audio_taken && recovery_allowed(&modes, current) => {
                            audio_taken = false;
                            let _ = interruptions.send(Interruption::ProjectionVisible);
                        }
                        ScreenIntent::AutoVoice => send_voice_tap(&key_tx, &held),
                        ScreenIntent::Voice => voice_screen_taken = voice_return_held,
                        _ => {}
                    }
                }
                // A newer explicit request can wait for the single in-flight
                // assertion, but never retry a stale assertion on its own.
                let next_ui = queued_ui.take().filter(|generation| *generation == revision_before_commit);
                let next_voice = queued_voice.take().filter(|(generation, _)| *generation == revision_before_commit).map(|(_, intent)| intent);
                if screen_assertion_allowed(&modes, current) {
                    if modes.screen.entity() == EntityEnum::Controller {
                        if next_ui.is_some() {
                            refresh_tx.send_replace(Some(ownership_tx.borrow().epoch));
                            if audio_taken && recovery_allowed(&modes, current) {
                                audio_taken = false;
                                let _ = interruptions.send(Interruption::ProjectionVisible);
                            }
                        }
                        match next_voice {
                            Some(ScreenIntent::AutoVoice) => send_voice_tap(&key_tx, &held),
                            Some(ScreenIntent::Voice) => voice_screen_taken = voice_return_held,
                            _ => {}
                        }
                    } else if let Some(intent) = next_voice.or_else(|| next_ui.map(|_| ScreenIntent::RequestUi)) {
                        if next_voice.is_some() && next_ui.is_some() { queued_ui = Some(revision); }
                        assertion = ScreenAssertion::begin(tx.clone(), modes, revision, intent);
                    }
                }
                continue;
            }
            // Wait on capacity independently of reports. This future is cancelled
            // when any other event wins; a new iteration computes the latest edge.
            () = async { held.retry(key_tx.as_ref().expect("guarded key channel")).await },
                if held.next().is_some() && key_tx.as_ref().is_some_and(|tx| !tx.is_closed()) => {
                continue;
            }
            cmd = tx.pop_command() => match cmd {
                Some(cmd) => cmd,
                None => break,
            },
            Ok(()) = reopen_screen.changed(), if assertion_idle => {
                let Some(request) = *reopen_screen.borrow_and_update() else { continue };
                let id = request.id;
                let current = *settings.borrow();
                if !manual_refresh_allowed(&modes, current) {
                    tracing::info!(id, "Manual screen recovery deferred for active resources");
                    if let Some(report) = &screen_reopened { report(id, ScreenReopenOutcome::Declined); }
                    continue;
                }
                if request.full {
                    if restart_tx.try_send(ScreenFault::ManualFallback { id }).is_err()
                        && let Some(report) = &screen_reopened
                    {
                        report(id, ScreenReopenOutcome::Declined);
                    }
                    continue;
                }
                assertion = ScreenAssertion::begin(tx.clone(), modes, revision, ScreenIntent::Reopen(id));
                if assertion.is_none() && restart_tx.try_send(ScreenFault::ManualFallback { id }).is_err()
                    && let Some(report) = &screen_reopened { report(id, ScreenReopenOutcome::Declined); }
                continue;
            }
            () = resync.notified(), if assertion_idle => {
                let current = *settings.borrow();
                if !manual_refresh_allowed(&modes, current)
                    || last_resync.is_some_and(|t| t.elapsed() < Duration::from_secs(5))
                {
                    tracing::info!("Manual refresh skipped (interruption or cooldown)");
                    continue;
                }
                last_resync = Some(std::time::Instant::now());
                // Explicit Refresh A/V can reclaim the UI just as RequestUI does.
                assertion = ScreenAssertion::begin(tx.clone(), modes, revision, ScreenIntent::Refresh);
                continue;
            }
            Some(request) = main_audio.recv(), if assertion_idle => {
                let current = *settings.borrow();
                let prior = modes;
                change_main_audio(&tx, &mut modes, &mut lent, request, current).await;
                if modes != prior { revision = revision.wrapping_add(1); }
                continue;
            }
        };
        if !matches!(cmd.command(), Command::HidSendReport(_) | Command::IApSendMessage(_)) {
            tracing::debug!("Accessory command: {:?}", cmd.command().get_type());
        }
        match cmd.command() {
            Command::ChangeModes(change) => {
                let before = modes.main_audio.state();
                let screen = modes.screen.entity();
                let priority = change.resources.iter().find(|r| r.resource_id == ResourceID::MainAudio)
                    .and_then(|r| r.transfer_priority);
                let resp = reconcile_accessory_modes(&mut modes, change);
                let accepted = !resp.is_error();
                if accepted { revision = revision.wrapping_add(1); }
                ScreenOwnership::publish(&ownership_tx, modes);
                tracing::info!(resources = ?change.resources, accepted, "Accessory resource transaction");
                modes_tx.send_replace(modes);
                if cmd.respond_plist(HttpStatus::Ok, resp).is_err() {
                    cmd.respond_err();
                }
                tracing::info!(from_screen = ?screen, to_screen = ?modes.screen.entity(),
                    from_audio = ?before, to_audio = ?modes.main_audio.state(), call = ?modes.phone_call,
                    speech = ?modes.speech, navigation = ?modes.turn_by_turn, "Accessory modes");
                if screen != EntityEnum::Controller && modes.screen.entity() == EntityEnum::Controller {
                    refresh_tx.send_replace(Some(ownership_tx.borrow().epoch));
                }
                if !can_listen(&modes, *settings.borrow()) || modes.main_audio.entity() != EntityEnum::Controller {
                    microphone.interrupt("accessory ownership");
                }
                if let Some(mut i) = Interruption::between(before, modes.main_audio.state()) {
                    audio_taken = i == Interruption::Taken;
                    if audio_taken {
                        lent = None;
                        let mut probe = modes;
                        if priority != Some(ResourceTransferPriority::UserInitiated)
                            && recovery_allowed(&modes, *settings.borrow())
                            && take_main_audio(&mut probe, ResourceTransferPriority::NiceToHave)
                            && last_check.is_none_or(|t| t.elapsed() >= Duration::from_secs(15))
                        {
                            last_check = Some(std::time::Instant::now());
                            i = Interruption::CheckPlayback;
                        }
                    }
                    tracing::info!(?i, ?priority, call = ?modes.phone_call, speech = ?modes.speech,
                        screen = ?modes.screen.entity(), "Main audio ownership");
                    let _ = interruptions.send(i);
                }
            }
            Command::SetNightMode(mode) => {
                let changed = update_night(&night, mode);
                cmd.respond_ok();
                if changed {
                    refresh_projection(&refresh_tx, *ownership_tx.borrow(), *settings.borrow(), "day/night");
                }
            }
            Command::ForceKeyFrame(_) => {
                request_remote_refresh(&force_tx, *ownership_tx.borrow());
                cmd.respond_ok();
            }
            Command::HidSendReport(r) => {
                let id = r.uuid.to_ascii_lowercase();
                let report = r.hid_report.as_ref();
                if let Some(device) = switchgear.get_mut(&id) {
                    let mut pulses = Vec::new();
                    let keys = device.decode_report(report, settings.borrow().pad_step, &mut pulses);
                    if keys.iter().any(|key| matches!(key.code, 4 | 231)) {
                        tracing::info!(?keys, "HID Back/Voice");
                    }
                    if navigation_logs > 0 && !keys.is_empty()
                        && let Some(source) = device.navigation_source()
                    {
                        navigation_logs -= 1;
                        tracing::info!(source, bytes = report.len(), ?keys, "HID navigation");
                    }
                    if let Some(key_tx) = &key_tx {
                        held.update(&switchgear, voice_down);
                        held.flush(key_tx);
                        if !held.pulse(key_tx, pulses) && navigation_logs > 0 {
                            navigation_logs -= 1;
                            tracing::warn!("Switchgear queue full, dropped ephemeral pulses");
                        }
                    }
                } else if let Some(touching) = screens.get_mut(&id) {
                    for event in parse_touch_report(report, touching) {
                        if touch_tx.try_send(event).is_err() && navigation_logs > 0 {
                            navigation_logs -= 1;
                            tracing::warn!("Touch queue full, dropped a report");
                        }
                    }
                }
                cmd.respond_ok();
            }
            Command::DisableBluetooth(_) => {
                // Only marks the handover; the accessory drops RFCOMM itself.
                tracing::info!("Accessory asked us to disable Bluetooth");
                cmd.respond_ok();
                handover.cancel();
            }
            Command::IApSendMessage(m) => {
                // Respond first: catplay's event server blocks on it.
                let data = m.data.as_ref().to_vec();
                cmd.respond_ok();
                tunnel.deliver(data);
                continue;
            }
            Command::RequestSiri(siri) => {
                // Some accessories send only prewarm and up, so prewarm counts as the press.
                let down = !matches!(siri.siri_action, SiriAction::ButtonUp);
                tracing::info!(action = ?siri.siri_action, "Accessory voice button");
                let auto_kit = settings.borrow().auto_kit;
                if auto_kit {
                    let trigger = adapter_voice.trigger(siri.siri_action);
                    cmd.respond_ok();
                    if trigger {
                        if modes.screen.entity() != EntityEnum::Controller {
                            if projection_available(&modes, *settings.borrow()) {
                                if assertion.is_none() {
                                    assertion = ScreenAssertion::begin(tx.clone(), modes, revision, ScreenIntent::AutoVoice);
                                } else { queued_voice = Some((revision, ScreenIntent::AutoVoice)); }
                            }
                        } else { send_voice_tap(&key_tx, &held); }
                    }
                    continue;
                }
                // From the accessory's UI: a press brings CarPlay back, holding also opens the assistant.
                if modes.screen.entity() != EntityEnum::Controller {
                    cmd.respond_ok();
                    if !down && voice_down {
                        voice_down = false;
                        if let Some(key_tx) = &key_tx {
                            held.update(&switchgear, voice_down);
                            held.flush(key_tx);
                        }
                    }
                    voice_return_held = down;
                    if down && screen_assertion_allowed(&modes, *settings.borrow()) {
                        if assertion.is_none() {
                            assertion = ScreenAssertion::begin(tx.clone(), modes, revision, ScreenIntent::Voice);
                        } else if assertion.as_ref().is_some_and(|pending| pending.intent != ScreenIntent::Voice || pending.revision != revision) {
                            queued_voice = Some((revision, ScreenIntent::Voice));
                        }
                    }
                    if !down && matches!(queued_voice, Some((_, ScreenIntent::Voice))) { queued_voice = None; }
                    continue;
                }
                if voice_screen_taken {
                    if matches!(siri.siri_action, SiriAction::ButtonDown)
                        && let Some(key_tx) = &key_tx {
                            let _ = held.pulse(key_tx, vec![crate::hid::assist(true), crate::hid::assist(false)]);
                        }
                    if matches!(siri.siri_action, SiriAction::ButtonUp) {
                        voice_screen_taken = false;
                    }
                    cmd.respond_ok();
                    continue;
                }
                if down != voice_down {
                    voice_down = down;
                    if let Some(key_tx) = &key_tx {
                        held.update(&switchgear, voice_down);
                        held.flush(key_tx);
                    }
                }
                cmd.respond_ok();
            }
            Command::RequestUI(_) => {
                tracing::info!(screen = ?modes.screen.entity(), "Accessory asked for CarPlay back");
                cmd.respond_ok();
                if screen_assertion_allowed(&modes, *settings.borrow()) {
                    if assertion.is_none() {
                        assertion = ScreenAssertion::begin(tx.clone(), modes, revision, ScreenIntent::RequestUi);
                    } else if assertion.as_ref().is_some_and(|pending| pending.revision != revision || pending.intent != ScreenIntent::RequestUi) {
                        queued_ui = Some(revision);
                    }
                }
            }
            _ => cmd.respond_ok(),
        }
    }
    tracing::debug!("Accessory command handler ended");
}

/// Status bit 0 is the tip switch.
#[derive(DekuRead, Debug, Clone, Copy, PartialEq)]
#[deku(endian = "little")]
struct ShortTouchReport {
    status: u8,
    x: u16,
    y: u16,
}

#[derive(DekuRead, Debug, Clone, Copy, PartialEq)]
#[deku(endian = "little")]
struct Contact {
    _index: u8,
    status: u8,
    x: u16,
    y: u16,
}

/// A contact's position is its slot.
#[derive(DekuRead, Debug, Clone, Copy, PartialEq)]
struct LongTouchReport {
    contacts: [Contact; 2],
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// The two report shapes are told apart by length.
fn parse_touch_report(bytes: &[u8], touching: &mut [bool; 2]) -> Vec<TouchEvent> {
    let contacts: Vec<(u8, u16, u16)> = match bytes.len() {
        5 => match ShortTouchReport::from_bytes((bytes, 0)) {
            Ok((_, r)) => vec![(r.status, r.x, r.y)],
            Err(_) => return Vec::new(),
        },
        12 => match LongTouchReport::from_bytes((bytes, 0)) {
            Ok((_, r)) => r.contacts.iter().map(|c| (c.status, c.x, c.y)).collect(),
            Err(_) => return Vec::new(),
        },
        _ => return Vec::new(),
    };
    let mut events = Vec::new();
    for (slot, (status, x, y)) in contacts.into_iter().enumerate() {
        let tip = status & 1 != 0;
        let event_type = match (touching[slot], tip) {
            (false, true) => TouchEventType::Down,
            (true, true) => TouchEventType::Motion,
            (true, false) => TouchEventType::Up,
            (false, false) => continue,
        };
        touching[slot] = tip;
        events.push(TouchEvent {
            event_type,
            slot: slot as u32,
            x: x as f64,
            y: y as f64,
        });
    }
    events
}

fn abort_on_drop(handle: tokio::task::JoinHandle<()>) -> impl Drop {
    struct Guard(tokio::task::JoinHandle<()>);
    impl Drop for Guard {
        fn drop(&mut self) {
            self.0.abort();
        }
    }
    Guard(handle)
}

#[cfg(test)]
mod tests {
    use super::*;
    use catplay_carplay::audio::AudioSink;

    #[test]
    fn voice_never_competes_with_a_call_or_accessory_speech() {
        let mut modes = ResourceController::default();
        let active = BridgeSettings { phone_idle: true, ..Default::default() };
        assert!(can_listen(&modes, active));
        assert!(!can_listen(&modes, BridgeSettings { phone_idle: false, ..active }));
        modes.speech.entity = EntityEnum::Accessory;
        assert!(!can_listen(&modes, active));
        modes.speech.entity = EntityEnum::Controller;
        assert!(can_listen(&modes, active));
        modes.phone_call = EntityEnum::Controller;
        assert!(!can_listen(&modes, active));
    }

    #[test]
    fn authentication_refusal_is_distinct_from_a_transport_timeout() {
        use catplay_carplay::carplay_tx::AirPlayTransmitterBootstrapError::Pair;
        use catplay_carplay::pairing::PairingErrorTx::{PairVerifyRemote, PairVerifyTimeout};
        use catplay_hap::tlv::Error;
        use catplay_carplay::rtsp_frame::RtspError;
        assert!(authentication_refused(&RtspError::Code(HttpStatus::Forbidden).into()));
        assert!(!authentication_refused(&RtspError::Closed.into()));
        for code in [Error::Authentication, Error::Backoff, Error::MaxTries] {
            assert!(authentication_refused(&Pair(PairVerifyRemote(code)).into()));
        }
        assert!(!authentication_refused(&Pair(PairVerifyTimeout(Duration::from_secs(1))).into()));
    }

    #[test]
    fn projection_start_waits_for_call_speech_and_navigation_on_any_device() {
        let idle = BridgeSettings { phone_idle: true, ..Default::default() };
        let mut modes = ResourceController::default();
        assert!(projection_available(&modes, idle));
        assert!(!projection_available(&modes, BridgeSettings::default()));
        modes.phone_call = EntityEnum::Accessory;
        assert!(!projection_available(&modes, idle));
        modes.phone_call = EntityEnum::None;
        modes.speech.entity = EntityEnum::Controller;
        assert!(!projection_available(&modes, idle));
        modes.speech.entity = EntityEnum::None;
        modes.turn_by_turn = EntityEnum::Accessory;
        assert!(!projection_available(&modes, idle));
        modes.turn_by_turn = EntityEnum::None;
        modes.screen = ResourceManager::new(catplay_carplay::modes::ResourceState::AccessoryBorrowed,
            ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        assert!(!projection_available(&modes, idle));
    }

    #[test]
    fn generic_bursts_do_not_reverse_the_clock() {
        let now = std::time::Instant::now();
        let mut last = now;
        for _ in 0..1000 {
            let next = presentation_time(now, Some(last), Duration::from_millis(33), Duration::from_millis(100), false);
            assert!(next > last);
            assert!(next - now < Duration::from_millis(305));
            last = next;
        }
    }

    #[test]
    fn first_content_refresh_coalesces_and_waits_for_current_ownership_and_budget() {
        let mut content = ContentRefresh::default();
        let mut budget = Refresh::default();
        let first = Some((1, 2));
        let next = Some((1, 3));
        assert_eq!(content.pending(None, true), None);
        assert_eq!(content.pending(first, false), None);
        assert!(budget.due(Duration::ZERO, 0, true)); // earlier local/remote request
        assert_eq!(content.pending(first, true), first);
        assert!(!budget.due(Duration::from_millis(100), 0, true));
        budget.pending = false; // recompute opportunistic demand from source, not persisted
        assert_eq!(content.pending(None, true), None); // replaced while in cooldown
        assert_eq!(content.pending(next, true), next);
        assert!(!budget.due(Duration::from_millis(500), 2, true)); // congested
        budget.pending = false;
        assert!(budget.due(Duration::from_millis(600), 0, true));
        content.sent((1, 3)); // actual queue acceptance, not a configured frame already buffered
        assert_eq!(content.pending(next, true), None);
        assert_eq!(content.pending(Some((2, 1)), true), Some((2, 1)));
    }

    #[test]
    fn resync_needs_configuration_and_stability_after_the_last_drop() {
        let mut video = VideoHealth::default();
        assert_eq!(video.accepted(Duration::ZERO), Some(false));
        video.lose_reference();
        assert!(!can_send(0, video.synced, false));
        assert!(!can_send(2, video.synced, true));
        assert!(can_send(1, video.synced, true));
        assert_eq!(video.accepted(Duration::from_secs(29)), Some(false));
        assert_eq!(video.accepted(Duration::from_secs(30)), None);
        assert_eq!(video.accepted(Duration::from_secs(59)), Some(true));
        assert_eq!(video.accepted(Duration::from_secs(60)), None);
    }

    #[test]
    fn silent_relay_probes_once_and_expires_without_another_frame() {
        let now = std::time::Instant::now();
        let mut probed = false;
        assert!(!check_screen_watchdog(now + Duration::from_secs(1), now, true, true, &mut probed).unwrap());
        assert!(check_screen_watchdog(now + Duration::from_secs(2), now, true, true, &mut probed).unwrap());
        assert!(!check_screen_watchdog(now + Duration::from_secs(3), now, true, true, &mut probed).unwrap());
        assert!(matches!(check_screen_watchdog(now + STALL, now, true, true, &mut probed), Err(ScreenFault::Stalled)));
        assert!(!check_screen_watchdog(now + STALL, now, false, true, &mut probed).unwrap());
    }

    #[test]
    fn autokit_preserves_playout_lead_below_the_advertised_rate() {
        let origin = std::time::Instant::now();
        let period = Duration::from_nanos(1_000_000_000 / 30);
        let latency = Duration::from_millis(100);
        let mut last = None;
        for i in 0..280 {
            let now = origin + Duration::from_nanos(i * 1_000_000_000 / 28);
            let pts = presentation_time(now, last, period, latency, true);
            assert!((Duration::from_millis(80)..=latency).contains(&(pts - now)));
            if let Some(previous) = last {
                assert!((pts - previous) <= Duration::from_millis(36));
            }
            last = Some(pts);
        }
    }

    #[test]
    fn autokit_keeps_bursts_monotonic_and_reanchors_after_pauses() {
        let mut now = std::time::Instant::now();
        let period = Duration::from_nanos(1_000_000_000 / 30);
        let latency = Duration::from_millis(100);
        let mut last = presentation_time(now, None, period, latency, true);
        for ms in [1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 80, 33, 34, 33, 400] {
            now += Duration::from_millis(ms);
            let pts = presentation_time(now, Some(last), period, latency, true);
            assert!(pts > last);
            assert!((80..=120).contains(&(pts - now).as_millis()));
            last = pts;
        }
        assert_eq!(last, now + latency);
    }

    #[test]
    fn projection_refresh_is_coalesced_and_requires_the_autokit_screen() {
        let mut modes = ResourceController::default();
        let active = BridgeSettings { auto_kit: true, ..Default::default() };
        let (tx, mut rx) = watch::channel(None);
        let (owner, observed) = watch::channel(ScreenOwnership::new(modes));
        let initial = *observed.borrow();
        refresh_projection(&tx, initial, BridgeSettings::default(), "other device");
        assert_ne!(take_refresh_epoch(&mut rx), Some(initial.epoch));
        refresh_projection(&tx, initial, active, "day/night");
        refresh_projection(&tx, initial, active, "RequestUI");
        assert_eq!(take_refresh_epoch(&mut rx), Some(initial.epoch));
        assert_ne!(take_refresh_epoch(&mut rx), Some(initial.epoch));
        refresh_projection(&tx, initial, active, "stale");
        modes.screen = ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        ScreenOwnership::publish(&owner, modes);
        take_screen(&mut modes);
        ScreenOwnership::publish(&owner, modes);
        let returned = *observed.borrow();
        assert!(returned.controller);
        assert_eq!(returned.epoch, initial.epoch + 2);
        assert_ne!(take_refresh_epoch(&mut rx), Some(returned.epoch));
        refresh_projection(&tx, returned, active, "return");
        assert_eq!(take_refresh_epoch(&mut rx), Some(returned.epoch));
    }

    #[tokio::test]
    async fn pending_assertion_does_not_block_accessory_events_and_late_ack_is_stale() {
        let mut modes = ResourceController {
            screen: ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime),
            ..Default::default()
        };
        let mut proposed = modes;
        take_screen(&mut proposed);
        let (ack, reply) = tokio::sync::oneshot::channel();
        let mut pending = Some(ScreenAssertion {
            revision: 7, proposed, intent: ScreenIntent::RequestUi, polled: true,
            reply: Box::pin(async move { reply.await.unwrap_or(false) }),
        });
        let (events, mut incoming) = mpsc::channel(2);
        events.send(8u64).await.unwrap();
        events.send(9u64).await.unwrap();
        let mut revision = 7;
        for _ in 0..2 {
            tokio::select! {
                _ = poll_screen_assertion(&mut pending, revision) => panic!("no response yet"),
                event = incoming.recv() => revision = event.unwrap(),
            }
        }
        assert_eq!(revision, 9);
        ack.send(true).unwrap();
        assert!(poll_screen_assertion(&mut pending, revision).await);
        let transaction = pending.take().unwrap();
        let settings = BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() };
        assert!(!commit_screen_assertion(&mut modes, transaction.proposed, transaction.revision, revision, true, settings));
        assert_eq!(modes.screen.entity(), EntityEnum::Accessory);
    }

    #[tokio::test]
    async fn obsolete_unpolled_assertion_never_reaches_transport() {
        let modes = ResourceController::default();
        let mut pending = Some(ScreenAssertion {
            revision: 7, proposed: modes, intent: ScreenIntent::RequestUi, polled: false,
            reply: Box::pin(async { panic!("obsolete request must not be serialized") }),
        });
        assert!(!poll_screen_assertion(&mut pending, 8).await);
        assert!(!pending.unwrap().polled);
        assert!(screen_assertion_allowed(&modes, BridgeSettings::default()), "desktop has no phone-idle signal");
    }

    #[test]
    fn stale_screen_assertion_does_not_erase_newer_ownership_or_call() {
        let mut modes = ResourceController {
            screen: ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime),
            ..Default::default()
        };
        let mut proposed = modes;
        take_screen(&mut proposed);
        let settings = BridgeSettings { phone_idle: true, auto_kit: true, ..Default::default() };
        assert!(!commit_screen_assertion(&mut modes, proposed, 0, 2, true, settings));
        assert_eq!(modes.screen.entity(), EntityEnum::Accessory);
        modes.phone_call = EntityEnum::Accessory;
        assert!(!commit_screen_assertion(&mut modes, proposed, 2, 2, true, settings));
        modes.phone_call = EntityEnum::None;
        assert!(commit_screen_assertion(&mut modes, proposed, 2, 2, true, settings));
        assert_eq!(modes.screen.entity(), EntityEnum::Controller);
    }

    #[test]
    fn manual_refresh_can_request_a_lost_screen_but_not_interrupt_calls() {
        let mut modes = ResourceController::default();
        let active = BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() };
        modes.screen = ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        assert!(manual_refresh_allowed(&modes, active));
        assert!(!recovery_allowed(&modes, active));
        assert!(!manual_refresh_allowed(&modes, BridgeSettings { phone_idle: false, ..active }));
        assert!(!manual_refresh_allowed(&modes, BridgeSettings { auto_kit: false, ..active }));
        modes.phone_call = EntityEnum::Controller;
        assert!(!manual_refresh_allowed(&modes, active));
        modes.phone_call = EntityEnum::None;
        modes.speech.entity = EntityEnum::Accessory;
        assert!(!manual_refresh_allowed(&modes, active));
    }

    #[test]
    fn recovery_respects_calls_speech_and_screen_ownership() {
        let mut modes = ResourceController::default();
        let active = BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() };
        assert!(recovery_allowed(&modes, active));
        assert!(!recovery_allowed(&modes, BridgeSettings { phone_idle: false, ..active }));
        assert!(!recovery_allowed(&modes, BridgeSettings { auto_kit: false, ..active }));
        modes.phone_call = EntityEnum::Accessory;
        assert!(!recovery_allowed(&modes, active));
        modes.phone_call = EntityEnum::None;
        modes.speech.entity = EntityEnum::Accessory;
        assert!(!recovery_allowed(&modes, active));
        modes.speech.entity = EntityEnum::None;
        modes.screen = ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        assert!(!recovery_allowed(&modes, active));
    }

    #[test]
    fn manual_reconnect_reclaims_before_screen_restart_and_respects_interruptions() {
        let request = ScreenFault::Manual { id: 7 };
        let fallback = ScreenFault::ManualFallback { id: 7 };
        let settings = BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() };
        let mut modes = ResourceController {
            screen: ResourceManager::accessory_owned(ResourceConstraint::UserInitiated, ResourceConstraint::Anytime),
            ..Default::default()
        };
        assert!(!request.manual_allowed(modes, settings));
        assert!(fallback.manual_allowed(modes, settings));
        take_screen(&mut modes);
        assert!(request.manual_allowed(modes, settings));
        modes.phone_call = EntityEnum::Accessory;
        assert!(!request.manual_allowed(modes, settings));
        assert!(!fallback.manual_allowed(modes, settings));
        assert_eq!(request.manual_id(), Some(7));
    }

    #[tokio::test]
    async fn interrupted_recovery_waits_for_both_screen_and_phone_availability() {
        let mut modes = ResourceController::default();
        take_screen(&mut modes);
        assert_eq!(modes.screen.entity(), EntityEnum::Controller);
        modes.phone_call = EntityEnum::Accessory;
        let (modes_tx, mut modes_rx) = watch::channel(modes);
        let mut settings = BridgeSettings { auto_kit: true, phone_idle: false, ..Default::default() };
        let (settings_tx, mut settings_rx) = watch::channel(settings);
        let (video_tx, mut video_rx) = mpsc::channel(1);
        let wait = tokio::spawn(async move {
            await_screen_resources(&mut modes_rx, &mut settings_rx, &mut video_rx).await
        });
        // The bounded queue remains drainable while the screen is unavailable.
        video_tx.send(delta()).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), video_tx.send(delta())).await.unwrap().unwrap();
        assert!(!wait.is_finished());
        modes.phone_call = EntityEnum::None;
        modes_tx.send_replace(modes);
        tokio::task::yield_now().await;
        assert!(!wait.is_finished(), "phone still busy");
        settings.phone_idle = true;
        settings_tx.send_replace(settings);
        assert!(tokio::time::timeout(Duration::from_secs(1), wait).await.unwrap().unwrap().unwrap());
    }

    #[tokio::test]
    async fn interrupted_recovery_does_not_reclaim_accessory_screen_and_is_cancellable() {
        let modes = ResourceController {
            screen: ResourceManager::accessory_owned(ResourceConstraint::UserInitiated, ResourceConstraint::Anytime),
            ..Default::default()
        };
        let (_modes_tx, mut modes_rx) = watch::channel(modes);
        let settings = BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() };
        let (_settings_tx, mut settings_rx) = watch::channel(settings);
        let (_video_tx, mut video_rx) = mpsc::channel(1);
        let cancel = CancellationToken::new();
        let stop = cancel.clone();
        let wait = tokio::spawn(async move {
            tokio::select! {
                () = stop.cancelled() => false,
                result = await_screen_resources(&mut modes_rx, &mut settings_rx, &mut video_rx) => {
                    panic!("accessory still owns screen: {result:?}");
                }
            }
        });
        tokio::task::yield_now().await;
        assert!(!wait.is_finished());
        cancel.cancel();
        assert!(!tokio::time::timeout(Duration::from_secs(1), wait).await.unwrap().unwrap());
    }

    #[tokio::test]
    async fn explicit_fallback_requests_authorization_and_waits_for_decline() {
        let request = ManualScreenRequest { id: 19, full: true };
        let (requests, mut current) = watch::channel(Some(request));
        let (_video, mut video_rx) = mpsc::channel(1);
        let (reports, mut reports_rx) = mpsc::unbounded_channel();
        let report: Option<ScreenReopened> = Some(Arc::new(move |id, outcome| {
            reports.send((id, outcome)).unwrap();
        }));
        let waiter = tokio::spawn(async move {
            request_full_fallback(19, &mut current, &report, &mut video_rx).await;
        });
        assert_eq!(reports_rx.recv().await, Some((19, ScreenReopenOutcome::FullFallback)));
        assert!(!waiter.is_finished(), "native must not terminate on requesting authorization");
        requests.send_replace(None);
        tokio::time::timeout(Duration::from_secs(1), waiter).await.unwrap().unwrap();
    }

    #[tokio::test(start_paused = true)]
    async fn unanswered_fallback_reports_decline_without_stopping_projection() {
        let (_requests, mut current) = watch::channel(Some(ManualScreenRequest { id: 21, full: true }));
        let (_video, mut video_rx) = mpsc::channel(1);
        let (reports, mut reports_rx) = mpsc::unbounded_channel();
        let report: Option<ScreenReopened> = Some(Arc::new(move |id, outcome| {
            reports.send((id, outcome)).unwrap();
        }));
        request_full_fallback(21, &mut current, &report, &mut video_rx).await;
        assert_eq!(reports_rx.try_recv().unwrap(), (21, ScreenReopenOutcome::FullFallback));
        assert_eq!(reports_rx.try_recv().unwrap(), (21, ScreenReopenOutcome::Declined));
        assert_eq!(current.borrow().map(|r| r.id), Some(21));
    }

    #[tokio::test]
    async fn stale_fallback_cannot_request_transport_stop() {
        let (_requests, mut current) = watch::channel(Some(ManualScreenRequest { id: 20, full: true }));
        let (_video, mut video_rx) = mpsc::channel(1);
        let report: Option<ScreenReopened> = Some(Arc::new(|_, _| panic!("stale request")));
        request_full_fallback(19, &mut current, &report, &mut video_rx).await;
        assert_eq!(current.borrow().map(|r| r.id), Some(20));
    }

    #[test]
    fn repeated_receiver_requests_require_distinct_configured_frames() {
        let mut sync = ReceiverSync::default();
        for t in 0..20 {
            assert!(!sync.requested(Duration::from_millis(t * 20), 1));
        }
        for n in 2..8 {
            assert!(!sync.requested(Duration::from_millis(n * 500), n));
        }
        assert!(sync.requested(Duration::from_secs(4), 8));
        assert!(!sync.requested(Duration::from_secs(12), 9));
    }

    #[test]
    fn redundant_owner_borrow_returns_authoritative_state_without_taking_screen() {
        let mut modes = ResourceController {
            screen: ResourceManager::accessory_owned(ResourceConstraint::UserInitiated, ResourceConstraint::Anytime),
            ..Default::default()
        };
        let prior = modes;
        let mut change = ChangeModes {
            resources: vec![Resource::borrow(ResourceID::MainScreen, ResourceTransferPriority::UserInitiated, ResourceConstraint::Never)],
            app_states: vec![],
            reason_str: String::new(),
            initial_permanent_entity: vec![],
        };
        assert!(!reconcile_accessory_modes(&mut modes, &change).is_error());
        assert_eq!(modes, prior);
        change.resources[0].transfer_priority = None;
        assert!(reconcile_accessory_modes(&mut modes, &change).is_error());
        assert_eq!(modes, prior);
        assert!(!screen_recovery_allowed(modes, BridgeSettings { auto_kit: true, phone_idle: true, ..Default::default() }));
    }

    #[test]
    fn voice_button_fires_once_from_either_command_sequence() {
        use SiriAction::{Prewarm, ButtonDown, ButtonUp};
        let mut button = VoiceButton::default();
        assert!(!button.trigger(Prewarm));
        assert!(button.trigger(ButtonDown));
        assert!(!button.trigger(ButtonDown));
        assert!(!button.trigger(ButtonUp));
        assert!(!button.trigger(Prewarm));
        assert!(button.trigger(ButtonUp));
        assert!(!button.trigger(ButtonUp));
        assert!(button.trigger(ButtonDown));
    }

    #[test]
    fn repeated_requests_share_one_budget_with_backpressure() {
        let mut refresh = Refresh::default();
        let mut count = 0;
        for i in 0..86 {
            if refresh.due(Duration::from_millis(i * 67), 0, true) {
                count += 1;
            }
        }
        assert_eq!(count, 11);
        assert!(!refresh.due(Duration::from_secs(6), 3, true));
        assert!(refresh.due(Duration::from_secs(7), 1, false));
        assert!(!refresh.due(Duration::from_secs(8), 0, false));
    }

    #[test]
    fn pending_refresh_survives_cooldown_and_waits_for_drain() {
        let mut refresh = Refresh::default();
        assert!(refresh.due(Duration::ZERO, 0, true));
        assert!(!refresh.due(Duration::from_millis(100), 0, true));
        assert!(!refresh.due(Duration::from_millis(500), 2, false));
        assert!(refresh.due(Duration::from_millis(501), 0, false));
    }

    #[test]
    fn receiver_cycles_exclude_periodic_and_stale_epoch_admissions() {
        let mut remote = RemoteRefresh::default();
        let mut sync = ReceiverSync::default();
        for frame in 1..=10 {
            remote.requested();
            remote.sent(Duration::ZERO);
            remote.configured(frame, std::time::Instant::now(), true, true);
            assert_eq!(remote.last_configured, 0);
            assert!(!sync.requested(Duration::from_millis(frame * 500), remote.last_configured));
        }
        remote.requested();
        remote.sent(Duration::ZERO);
        // The first fresh reference after a return may answer an old queued
        // request; don't infer a rejected remote response from it.
        remote.configured(11, std::time::Instant::now(), false, false);
        assert_eq!(remote.last_configured, 0);
        for frame in 12..=19 {
            remote.requested();
            remote.sent(Duration::ZERO);
            let pts = std::time::Instant::now();
            remote.configured(frame, pts, false, true);
            remote.observe(ScreenTransportProgress { last_acked_idr_pts: Some(pts), ..Default::default() });
            assert_eq!(sync.requested(Duration::from_millis(frame * 500), remote.last_configured), frame == 19);
        }
    }

    #[test]
    fn remote_demand_coalesces_across_paused_ownership_handoff() {
        let mut modes = ResourceController::default();
        let (owner, observed) = watch::channel(ScreenOwnership::new(modes));
        let (force, mut remote) = watch::channel(None);
        let (refresh, mut local) = watch::channel(None);
        let initial = *observed.borrow();
        request_remote_refresh(&force, initial);
        modes.screen = ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        ScreenOwnership::publish(&owner, modes);
        take_screen(&mut modes);
        ScreenOwnership::publish(&owner, modes);
        let returned = *observed.borrow();
        assert_eq!(returned.epoch, initial.epoch + 2);
        // A stale request is not demand in the returned epoch.
        assert_ne!(take_remote_refresh(&mut remote).map(|signal| signal.epoch), Some(returned.epoch));
        assert_eq!(take_remote_refresh(&mut remote).map(|signal| signal.epoch), None);

        // Pause the consumer again: the old request must not occupy the new
        // epoch's single slot. The separate ownership-return signal survives.
        request_remote_refresh(&force, returned);
        modes.screen = ResourceManager::accessory_owned(ResourceConstraint::Anytime, ResourceConstraint::Anytime);
        ScreenOwnership::publish(&owner, modes);
        take_screen(&mut modes);
        ScreenOwnership::publish(&owner, modes);
        let current = *observed.borrow();
        refresh.send_replace(Some(current.epoch));
        request_remote_refresh(&force, current);
        request_remote_refresh(&force, current);
        let local_epoch = take_refresh_epoch(&mut local);
        let remote_epoch = take_remote_refresh(&mut remote).map(|signal| signal.epoch);
        let ownership = *observed.borrow();
        assert_eq!(local_epoch, Some(ownership.epoch));
        assert_eq!(remote_epoch, Some(ownership.epoch));
        assert_eq!(take_remote_refresh(&mut remote).map(|signal| signal.epoch), None);
    }

    #[test]
    fn expired_remote_demand_unblocks_periodic_without_late_attribution() {
        let mut remote = RemoteRefresh::default();
        let mut periodic = PeriodicRefresh::default();
        let t = Duration::from_secs(14);
        remote.requested();
        remote.sent(t);
        assert!(remote.awaiting(t + Duration::from_secs(1)));
        // An unrelated local request cannot extend the remote lifetime.
        remote.sent(t + Duration::from_secs(2));
        let now = t + RemoteRefresh::RESPONSE_WINDOW;
        assert!(!remote.awaiting(now));
        assert!(periodic.due(now, true, 0));
        remote.configured(7, std::time::Instant::now(), false, true);
        assert_eq!(remote.last_configured, 0);
        periodic.attempted(now);
        assert!(!periodic.due(now + Duration::from_secs(1), true, 0));
        // A new explicit receiver request may still establish fresh demand.
        remote.requested();
        remote.sent(now);
        assert!(remote.awaiting(now));
        let pts = std::time::Instant::now();
        remote.configured(8, pts, false, true);
        assert_eq!(remote.last_configured, 0);
        remote.observe(ScreenTransportProgress { last_acked_idr_pts: Some(pts), ..Default::default() });
        assert_eq!(remote.last_configured, 8);
        assert!(!remote.awaiting(now));
    }

    #[test]
    fn actual_transport_progress_distinguishes_fast_recovery_from_stalled_admission() {
        let mut transport = TransportHealth::default();
        let start = std::time::Instant::now();
        let mut budget = ScreenRecoveryBudget::default();
        budget.consume();
        let baseline = ScreenTransportProgress { kernel_complete_frames: 10, acked_frames: Some(10), ..Default::default() };
        assert!(transport.advanced(baseline));
        // Fast 45ms configured recovery does not consume a reopen; sample records the real ACK.
        assert!(transport.advanced(ScreenTransportProgress { kernel_complete_frames: 11, acked_frames: Some(11), ..baseline }));
        budget.observe(start + Duration::from_millis(45), true);
        // Encoder / queue may stay busy, but no increasing full-frame ACK is not healthy.
        for frames in 12..50 {
            assert!(!transport.advanced(ScreenTransportProgress { serialized_frames: frames, kernel_complete_frames: frames, acked_frames: Some(11), ..baseline }));
        }
        assert!(!transport.advanced(ScreenTransportProgress { kernel_complete_frames: 50, acked_frames: None, ..baseline }));
        budget.observe(start + Duration::from_secs(6), false);
        assert!(budget.consumed);
        for second in 7..37 { budget.observe(start + Duration::from_secs(second), true); }
        assert!(budget.consumed);
        budget.observe(start + Duration::from_secs(37), true);
        assert!(!budget.consumed);
        // No ACK support is explicit unknown: kernel-completed frames are the available local evidence.
        let mut local = TransportHealth::default();
        assert!(local.advanced(ScreenTransportProgress { kernel_complete_frames: 1, ..Default::default() }));
        assert!(!local.advanced(ScreenTransportProgress { serialized_frames: 2, kernel_complete_frames: 1, ..Default::default() }));
    }

    #[test]
    fn receiver_rejection_needs_ack_of_exact_configured_candidate() {
        let pts = std::time::Instant::now();
        let mut remote = RemoteRefresh::default();
        let mut sync = ReceiverSync::default();
        for n in 1..=29 {
            let stamp = pts + Duration::from_millis(n * 45);
            remote.requested();
            remote.sent(Duration::from_millis(n * 45));
            remote.configured(n, stamp, false, true);
            remote.observe(ScreenTransportProgress { last_kernel_idr_pts: Some(stamp), last_acked_idr_pts: Some(pts), ..Default::default() });
            assert!(!sync.requested(Duration::from_millis(n * 45), remote.last_configured));
        }
        assert_eq!(remote.last_configured, 0);
    }

    #[test]
    fn cumulative_ack_of_later_idr_confirms_prior_remote_candidate() {
        let pts = std::time::Instant::now();
        let mut remote = RemoteRefresh::default();
        remote.requested();
        remote.sent(Duration::ZERO);
        remote.configured(1, pts, false, true);
        let later = pts + Duration::from_millis(20);
        remote.configured(2, later, true, true); // unrelated periodic IDR
        let sampled_at = later + Duration::from_millis(5);
        remote.observe(ScreenTransportProgress { last_acked_idr_pts: Some(later), sampled_at: Some(sampled_at), ..Default::default() });
        assert_eq!(remote.last_configured, 1);
        assert_eq!(remote.acknowledged_at, Some(sampled_at));
        assert!(remote.candidates.is_empty());
        // The timestamp gate excludes a request already sent before that ACK.
        assert!(!remote.acknowledged_at.is_some_and(|at| pts >= at));
        assert!(remote.acknowledged_at.is_some_and(|at| sampled_at >= at));
    }

    #[test]
    fn final_ack_and_closed_socket_never_report_manual_ready() {
        let pts = std::time::Instant::now();
        let evidence = ScreenTransportProgress { last_acked_idr_pts: Some(pts), last_kernel_idr_pts: Some(pts), acked_frames: Some(1), kernel_complete_frames: 1, ..Default::default() };
        assert!(manual_idr_ready(false, evidence, true, pts));
        assert!(!manual_idr_ready(true, evidence, true, pts));
        let final_evidence = ScreenTransportProgress { terminal: true, ..evidence };
        assert!(!manual_idr_ready(false, final_evidence, true, pts));
        assert!(!TransportHealth::default().advanced(final_evidence));
        assert!(!manual_idr_ready(false, final_evidence, false, pts));
    }

    #[test]
    fn no_frame_takeover_and_return_get_fresh_watchdog_window() {
        let start = std::time::Instant::now();
        let mut last = start;
        let mut probe = true;
        let borrowed = start + Duration::from_secs(5);
        rebase_screen_watchdog(borrowed, &mut last, &mut probe, true, false);
        assert!(!check_screen_watchdog(borrowed + STALL, last, true, false, &mut probe).unwrap());
        // A return after the old deadline gets a full new window without
        // requiring a frame to arrive or granting stable/progress credit.
        let returned = borrowed + Duration::from_secs(20);
        rebase_screen_watchdog(returned, &mut last, &mut probe, true, true);
        assert_eq!(last, returned);
        assert!(!check_screen_watchdog(returned, last, true, true, &mut probe).unwrap());
        assert!(check_screen_watchdog(returned + Duration::from_secs(2), last, true, true, &mut probe).unwrap());
        assert!(matches!(check_screen_watchdog(returned + STALL, last, true, true, &mut probe), Err(ScreenFault::Stalled)));
    }

    #[test]
    fn periodic_rearms_slowly_after_attempt_budget() {
        let mut refresh = PeriodicRefresh::default();
        refresh.attempted(Duration::from_secs(15));
        refresh.attempted(Duration::from_secs(18));
        assert!(!refresh.due(Duration::from_secs(77), true, 0));
        assert!(!refresh.due(Duration::from_secs(78), false, 0));
        assert!(refresh.due(Duration::from_secs(78), true, 0));
        refresh.attempted(Duration::from_secs(78));
        assert!(!refresh.due(Duration::from_secs(79), true, 0));
        assert!(refresh.due(Duration::from_secs(81), true, 0));
    }

    #[test]
    fn periodic_refresh_is_wall_clock_not_frame_count_and_is_bounded() {
        let mut periodic = PeriodicRefresh::default();
        let mut shared = Refresh::default();
        let mut requested = vec![];
        // Simulate steady 20 fps with no receiver response. After two requests,
        // periodic expiry alone cannot keep requesting indefinitely.
        for frame in 1..=1200 {
            let now = Duration::from_millis(frame * 50);
            if periodic.due(now, true, 0) && shared.due(now, 0, true) {
                periodic.attempted(now);
                requested.push(now);
            }
        }
        assert_eq!(requested, [Duration::from_secs(15), Duration::from_secs(18)]);
        periodic.configured(Duration::from_secs(60));
        assert!(!periodic.due(Duration::from_secs(74), true, 0));
        assert!(periodic.due(Duration::from_secs(75), true, 0));
    }

    #[test]
    fn periodic_refresh_waits_for_resources_capacity_and_shared_cooldown() {
        let mut periodic = PeriodicRefresh::default();
        let mut shared = Refresh::default();
        let t = Duration::from_secs(15);
        assert!(!periodic.due(t, false, 0));
        assert!(!periodic.due(t, true, 2));
        assert!(shared.due(t, 0, true)); // a remote demand just used the budget
        assert!(periodic.due(t, true, 0));
        assert!(!shared.due(t, 0, true));
        // Production resets an opportunistic denied request rather than
        // persisting it as demand; a borrow cannot leak a pending periodic bit.
        shared.pending = false;
        assert!(!shared.due(t + Duration::from_secs(1), 0, false));
        assert!(periodic.due(t + Duration::from_secs(1), true, 0));
        periodic.configured(t + Duration::from_secs(1)); // new ownership epoch
        assert!(!periodic.due(t + Duration::from_secs(2), true, 0));
    }

    #[test]
    fn screen_discard_classifies_pressure_and_reference_wait_without_changing_admission() {
        for queued in 0..=6 {
            for synced in [false, true] {
                for configured in [false, true] {
                    let old = if synced { queued < 3 } else { configured && queued <= 1 };
                    assert_eq!(screen_discard(queued, synced, configured).is_none(), old);
                }
            }
        }
        assert_eq!(screen_discard(0, false, false), Some(ScreenDiscard::AwaitingConfiguredIdr));
        assert_eq!(screen_discard(2, false, false), Some(ScreenDiscard::AwaitingConfiguredIdr));
        assert_eq!(screen_discard(2, false, true), Some(ScreenDiscard::QueuePressure));
        assert_eq!(screen_discard(3, false, false), Some(ScreenDiscard::QueuePressure));
    }

    #[test]
    fn heartbeat_reports_idle_and_drop_only_intervals_without_repeating_old_counts() {
        use std::time::Instant;
        let now = Instant::now();
        let mut heartbeat = ScreenHeartbeat::new(1, now, 30, true);
        assert!(heartbeat.sample(now + Duration::from_secs(4), false).is_none());
        let idle = heartbeat.sample(now + Duration::from_secs(5), false).unwrap();
        assert_eq!(idle.interval, Duration::from_secs(5));
        assert_eq!(idle.delta, ScreenCounters::default());
        assert_eq!(idle.total, ScreenCounters::default());
        assert_eq!(idle.min_pts_lead_ms, None);
        assert_eq!(idle.last_admitted_bytes, None);
        heartbeat.discarded(ScreenDiscard::QueuePressure);
        for _ in 0..3 { heartbeat.discarded(ScreenDiscard::AwaitingConfiguredIdr); }
        heartbeat.total.resource_suppressed += 1;
        let drop_only = heartbeat.sample(now + Duration::from_secs(10), false).unwrap();
        assert_eq!(drop_only.delta, ScreenCounters { queue_pressure: 1, awaiting_idr: 3, resource_suppressed: 1, ..Default::default() });
        assert_eq!(drop_only.total, drop_only.delta);
        assert_eq!(drop_only.min_pts_lead_ms, None);
        let next_idle = heartbeat.sample(now + Duration::from_secs(15), false).unwrap();
        assert_eq!(next_idle.delta, ScreenCounters::default());
        assert_eq!(next_idle.total, drop_only.total);
        assert_eq!(next_idle.min_pts_lead_ms, None);
    }

    #[test]
    fn heartbeat_counts_push_results_lead_and_partial_intervals_per_generation() {
        use std::time::Instant;
        let now = Instant::now();
        let mut heartbeat = ScreenHeartbeat::new(7, now, 30, true);
        heartbeat.admitted(1000, now + Duration::from_millis(20), now);
        heartbeat.admitted(2000, now, now + Duration::from_millis(30));
        heartbeat.rejected(&ScreenTransmitError::QueueOverflow);
        heartbeat.rejected(&ScreenTransmitError::NeedsKeyframe);
        heartbeat.rejected(&ScreenTransmitError::Closed);
        heartbeat.total.send_errors += 1; // push timeout
        heartbeat.total.budgeted_refresh_enqueued += 1;
        let partial = heartbeat.sample(now + Duration::from_secs(2), true).unwrap();
        assert_eq!(partial.generation, 7);
        assert_eq!(partial.interval, Duration::from_secs(2));
        assert_eq!(partial.delta, ScreenCounters { admitted: 2, send_rejected: 2, send_errors: 2, budgeted_refresh_enqueued: 1, ..Default::default() });
        assert_eq!(partial.total, partial.delta);
        assert_eq!(partial.min_pts_lead_ms, Some(-30));
        assert_eq!(partial.last_admitted_bytes, Some(2000));
        // An inner-loop pause does not reset the guard's generation totals.
        heartbeat.admitted(500, now + Duration::from_secs(4), now + Duration::from_secs(3));
        let resumed = heartbeat.sample(now + Duration::from_secs(7), false).unwrap();
        assert_eq!(resumed.generation, 7);
        assert_eq!(resumed.delta.admitted, 1);
        assert_eq!(resumed.total.admitted, 3);
        assert_eq!(resumed.delta.send_errors, 0);
        assert_eq!(resumed.min_pts_lead_ms, Some(1000));
        assert_eq!(resumed.last_admitted_bytes, Some(500));
        // A replacement guard has its own independent baseline and optionals.
        let mut reopened = ScreenHeartbeat::new(8, now + Duration::from_secs(8), 30, true);
        let sample = reopened.sample(now + Duration::from_secs(13), false).unwrap();
        assert_eq!(sample.generation, 8);
        assert_eq!(sample.total, ScreenCounters::default());
        assert_eq!(sample.min_pts_lead_ms, None);
    }

    #[test]
    fn heartbeat_final_flush_is_dirty_only_and_idempotent() {
        use std::time::Instant;
        let now = Instant::now();
        let mut heartbeat = ScreenHeartbeat::new(8, now, 30, true);
        heartbeat.flush_pending(now + Duration::from_secs(10));
        assert_eq!(heartbeat.last_report, now); // no empty final/partial report
        heartbeat.discarded(ScreenDiscard::AwaitingConfiguredIdr);
        heartbeat.flush_pending(now);
        assert_ne!(heartbeat.reported, heartbeat.total); // zero elapsed: defer, not divide by zero
        heartbeat.flush_pending(now + Duration::from_secs(1));
        assert_eq!(heartbeat.reported, heartbeat.total);
        assert_eq!(heartbeat.last_report, now + Duration::from_secs(1));
        heartbeat.flush_pending(now + Duration::from_secs(20));
        assert_eq!(heartbeat.last_report, now + Duration::from_secs(1)); // no duplicate after normal exit
        heartbeat.admitted(700, now + Duration::from_secs(22), now + Duration::from_secs(21));
        heartbeat.flush_pending(now + Duration::from_secs(22));
        assert_eq!(heartbeat.reported.admitted, 1);
        assert_eq!(heartbeat.reported.awaiting_idr, 1); // same guard after a pause
        assert_eq!(heartbeat.last_admitted_bytes, None);
        assert_eq!(heartbeat.min_pts_lead_ms, None);
    }

    #[test]
    fn heartbeat_dropped_future_emits_pending_partial_only_once() {
        use std::{future::Future, sync::atomic::{AtomicUsize, Ordering}, task::{Context, Waker}, time::Instant};
        use tracing::{Event, Metadata, Subscriber, span::{Attributes, Id, Record}};

        #[derive(Clone, Default)]
        struct Capture(Arc<AtomicUsize>, Arc<AtomicUsize>);
        struct Cancelled<'a>(&'a AtomicUsize);
        impl tracing::field::Visit for Cancelled<'_> {
            fn record_debug(&mut self, _: &tracing::field::Field, _: &dyn std::fmt::Debug) {}
            fn record_u64(&mut self, field: &tracing::field::Field, value: u64) {
                if field.name() == "push_cancelled_delta" {
                    self.0.fetch_add(value as usize, Ordering::Relaxed);
                }
            }
        }
        impl Subscriber for Capture {
            fn enabled(&self, _: &Metadata<'_>) -> bool { true }
            fn new_span(&self, _: &Attributes<'_>) -> Id { Id::from_u64(1) }
            fn record(&self, _: &Id, _: &Record<'_>) {}
            fn record_follows_from(&self, _: &Id, _: &Id) {}
            fn enter(&self, _: &Id) {}
            fn exit(&self, _: &Id) {}
            fn event(&self, event: &Event<'_>) {
                if event.metadata().fields().field("awaiting_configured_idr_frames_delta").is_some() {
                    self.0.fetch_add(1, Ordering::Relaxed);
                    event.record(&mut Cancelled(&self.1));
                }
            }
        }

        let capture = Capture::default();
        tracing::subscriber::with_default(capture.clone(), || {
            let mut future = Box::pin(async {
                let mut heartbeat = ScreenHeartbeat::new(9, Instant::now() - Duration::from_secs(1), 30, true);
                heartbeat.discarded(ScreenDiscard::AwaitingConfiguredIdr);
                heartbeat.push_inflight = true;
                std::future::pending::<()>().await;
                heartbeat.push_inflight = false;
                // A normal completion would flush here; cancellation skips it.
                heartbeat.flush_pending(Instant::now());
            });
            assert!(future.as_mut().poll(&mut Context::from_waker(Waker::noop())).is_pending());
            assert_eq!(capture.0.load(Ordering::Relaxed), 0);
            drop(future);
            assert_eq!(capture.0.load(Ordering::Relaxed), 1);
            assert_eq!(capture.1.load(Ordering::Relaxed), 1);
            // Stopping a guard that already reported must not repeat the log.
            let mut heartbeat = ScreenHeartbeat::new(10, Instant::now() - Duration::from_secs(1), 30, true);
            heartbeat.discarded(ScreenDiscard::AwaitingConfiguredIdr);
            heartbeat.flush_pending(Instant::now());
            assert_eq!(capture.0.load(Ordering::Relaxed), 2);
            drop(heartbeat);
            assert_eq!(capture.0.load(Ordering::Relaxed), 2);
            assert_eq!(capture.1.load(Ordering::Relaxed), 1);
        });
    }

    #[test]
    fn congestion_blocks_large_frames_and_deltas_until_a_fresh_idr() {
        assert!(!can_send(3, true, true));
        assert!(!can_send(3, true, false));
        assert!(!can_send(2, false, true));
        assert!(!can_send(0, false, false));
        assert!(can_send(1, false, true));
        assert!(can_send(2, true, false));
    }

    struct PcmSink(Option<tokio::sync::oneshot::Sender<Vec<i16>>>);

    impl AudioSink for PcmSink {
        type Sample = i16;

        fn writable(&mut self) -> usize {
            usize::MAX
        }

        fn write(&mut self, samples: &[i16]) {
            if let Some(tx) = self.0.take() {
                let _ = tx.send(samples.to_vec());
            }
        }
    }

    fn media_format(
        stream_type: StreamType,
        audio_type: AudioType,
        input: Option<AudioFormat>,
        output: Option<AudioFormat>,
    ) -> AudioFormatStruct {
        AudioFormatStruct {
            audio_input_formats: input,
            audio_output_formats: output,
            stream_type,
            audio_type: Some(audio_type),
        }
    }

    #[test]
    fn selects_advertised_media_output() {
        let selected = media_audio_config(&[
                media_format(
                    StreamType::MainHighAudio,
                    AudioType::Media,
                    None,
                    Some(AudioFormat::AAC_LC_44100_STEREO),
                ),
                media_format(
                    StreamType::MainAudio,
                    AudioType::Media,
                    None,
                    Some(AudioFormat::AAC_LC_48000_STEREO),
                ),
            ])
        .expect("media output");

        assert_eq!(selected.stream_type, StreamType::MainHighAudio);
        assert_eq!(selected.audio_format, AudioFormat::AAC_LC_44100_STEREO);
        assert_eq!(selected.sample_rate, 44_100);
        assert_eq!(selected.channels, 2);
    }

    #[test]
    fn ignores_input_only_media_formats() {
        assert!(
            media_audio_config(&[media_format(
                    StreamType::MainHighAudio,
                    AudioType::Media,
                    Some(AudioFormat::AAC_LC_44100_STEREO),
                    None,
                )])
            .is_none()
        );
    }

    #[test]
    fn falls_back_to_advertised_pcm() {
        let selected = media_audio_config(&[media_format(
                StreamType::MainHighAudio,
                AudioType::Media,
                None,
                Some(AudioFormat::PCM_48000_STEREO),
            )])
        .expect("PCM media output");

        assert_eq!(selected.audio_format, AudioFormat::PCM_48000_STEREO);
        assert_eq!(selected.sample_rate, 48_000);
    }

    #[tokio::test]
    async fn pcm_recorder_delivers_captured_samples_to_catplay() {
        let (input_tx, input_rx) = mpsc::channel(1);
        let (samples_tx, samples_rx) = tokio::sync::oneshot::channel();
        let mut recorder = MediaPcmRecorder::new(input_rx);
        recorder.init(Box::new(PcmSink(Some(samples_tx)))).unwrap();
        recorder.start();
        input_tx.send(vec![11, -7, 24]).await.unwrap();

        let samples = tokio::time::timeout(Duration::from_secs(1), samples_rx)
            .await
            .expect("PCM was forwarded")
            .expect("sink remained open");
        assert_eq!(samples, [11, -7, 24]);
        recorder.stop(false);
    }

    fn night_command(night: bool) -> CommandSetNightMode {
        use catplay_plist::{Dictionary, to_writer_binary};
        let mut params = Dictionary::new();
        params.insert("nightMode".into(), night.into());
        let mut command = Dictionary::new();
        command.insert("type".into(), "setNightMode".into());
        command.insert("params".into(), params.into());
        let mut payload = Vec::new();
        to_writer_binary(&mut payload, &command).unwrap();
        let Command::SetNightMode(mode) = Command::deserialize(&payload).unwrap() else {
            panic!("Expected setNightMode")
        };
        mode
    }

    #[test]
    fn night_mode_starts_with_info_and_follows_the_accessory() {
        let info = catplay_carplay::msg::InfoMessageResponse {
            night_mode: Some(catplay_plist::FlexBool::Str("1".into())),
            ..Default::default()
        };
        let night = accessory_night(&info);
        let mut observed = night.subscribe();
        assert_eq!(*observed.borrow_and_update(), Some(true));
        update_night(&night, &night_command(true));
        assert!(!observed.has_changed().unwrap());
        update_night(&night, &night_command(false));
        assert!(observed.has_changed().unwrap());
        assert_eq!(*observed.borrow_and_update(), Some(false));
        assert_eq!(*night.subscribe().borrow(), Some(false));
    }

    #[test]
    fn missing_night_mode_is_distinct_from_an_explicit_day() {
        let night = accessory_night(&Default::default());
        let mut observed = night.subscribe();
        assert_eq!(*observed.borrow_and_update(), None);
        update_night(&night, &night_command(false));
        assert!(observed.has_changed().unwrap());
        assert_eq!(*observed.borrow_and_update(), Some(false));
        assert_eq!(*accessory_night(&Default::default()).borrow(), None);
    }

    #[test]
    fn hevc_follows_the_accessory_not_the_default() {
        assert!(expects_hevc(false, false, "475.8.2"));
        assert!(!expects_hevc(false, false, "320.14"));

        assert!(expects_hevc(true, false, "320.14"));
        assert!(expects_hevc(false, true, "320.14"));
        assert!(!expects_hevc(false, false, ""));
    }

    fn delta() -> EncodedFrame {
        EncodedFrame {
            data: vec![0u8; 4],
            nals: Vec::new(),
            keyframe: false,
            config: None,
        }
    }

    fn keyframe() -> EncodedFrame {
        EncodedFrame {
            data: vec![1u8; 8],
            nals: Vec::new(),
            keyframe: true,
            config: Some(AvccConfig {
                nal_size_len: 4,
                sps_pps: vec![0x67, 0x42, 0x68, 0xce],
            }),
        }
    }

    #[tokio::test]
    async fn first_keyframe_skips_deltas() {
        let (tx, mut rx) = mpsc::channel(8);
        let (kf_tx, _kf_rx) = mpsc::channel(1);
        // Sent after the wait has drained the channel.
        let producer = tokio::spawn(async move {
            for _ in 0..3 {
                tx.send(delta()).await.unwrap();
            }
            tx.send(keyframe()).await.unwrap();
        });

        let frame = wait_for_first_keyframe(&mut rx, &kf_tx)
            .await
            .expect("keyframe");
        assert!(frame.config.is_some());
        assert_eq!(frame.data.len(), 8);
        producer.await.unwrap();
    }

    #[tokio::test]
    async fn stale_frames_dropped_and_keyframe_requested() {
        let (tx, mut rx) = mpsc::channel(8);
        let (kf_tx, mut kf_rx) = mpsc::channel(1);
        // A stale keyframe is dropped too.
        tx.send(keyframe()).await.unwrap();
        tx.send(delta()).await.unwrap();

        let fresh = tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(20)).await;
            tx.send(keyframe()).await.unwrap();
        });

        let frame = wait_for_first_keyframe(&mut rx, &kf_tx)
            .await
            .expect("keyframe");
        assert!(frame.config.is_some());
        assert!(
            kf_rx.try_recv().is_ok(),
            "a keyframe should have been requested"
        );
        fresh.await.unwrap();
    }

    #[tokio::test]
    async fn encoder_closing_without_a_keyframe_errors() {
        let (tx, mut rx) = mpsc::channel(8);
        let (kf_tx, _kf_rx) = mpsc::channel(1);
        tx.send(delta()).await.unwrap();
        drop(tx);

        assert!(wait_for_first_keyframe(&mut rx, &kf_tx).await.is_err());
    }

    fn only(events: Vec<TouchEvent>) -> (TouchEventType, u32, f64, f64) {
        assert_eq!(events.len(), 1, "{events:?}");
        let e = &events[0];
        (e.event_type, e.slot, e.x, e.y)
    }

    #[test]
    fn touch_report_gesture() {
        let mut touching = [false; 2];

        let down = parse_touch_report(&[0x01, 0xc7, 0x01, 0xeb, 0x02], &mut touching);
        assert_eq!(only(down), (TouchEventType::Down, 0, 455.0, 747.0));

        let mv = parse_touch_report(&[0x01, 0x47, 0x01, 0xfb, 0x02], &mut touching);
        assert_eq!(only(mv), (TouchEventType::Motion, 0, 327.0, 763.0));

        let up = parse_touch_report(&[0x00, 0x00, 0x00, 0x32, 0x03], &mut touching);
        assert_eq!(only(up).0, TouchEventType::Up);
        assert_eq!(touching, [false; 2]);

        assert!(parse_touch_report(&[0, 0, 0, 0, 0], &mut touching).is_empty());
        assert!(parse_touch_report(&[0x01], &mut touching).is_empty());
    }

    #[test]
    fn touch_report_gesture_long_format() {
        let mut touching = [false; 2];

        let down = parse_touch_report(
            &[0x00, 0x01, 0x04, 0x01, 0x72, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00],
            &mut touching,
        );
        assert_eq!(only(down), (TouchEventType::Down, 0, 260.0, 370.0));

        let mv = parse_touch_report(
            &[0x00, 0x01, 0x0b, 0x01, 0x6b, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00],
            &mut touching,
        );
        assert_eq!(only(mv), (TouchEventType::Motion, 0, 267.0, 363.0));

        let up = parse_touch_report(
            &[0x00, 0x00, 0x74, 0x00, 0x56, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00],
            &mut touching,
        );
        assert_eq!(only(up), (TouchEventType::Up, 0, 116.0, 342.0));
    }

    #[test]
    fn touch_report_two_fingers() {
        let mut touching = [false; 2];

        let first = parse_touch_report(
            &[0x00, 0x01, 0x08, 0x01, 0x5a, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00],
            &mut touching,
        );
        assert_eq!(only(first), (TouchEventType::Down, 0, 264.0, 90.0));

        let both = parse_touch_report(
            &[0x00, 0x01, 0x08, 0x01, 0x5a, 0x00, 0x01, 0x01, 0x7b, 0x03, 0xe2, 0x00],
            &mut touching,
        );
        let both: Vec<_> = both.iter().map(|e| (e.event_type, e.slot)).collect();
        assert_eq!(both, [(TouchEventType::Motion, 0), (TouchEventType::Down, 1)]);

        let first_up = parse_touch_report(
            &[0x00, 0x00, 0x08, 0x01, 0x5a, 0x00, 0x01, 0x01, 0x7b, 0x03, 0xe2, 0x00],
            &mut touching,
        );
        let first_up: Vec<_> = first_up.iter().map(|e| (e.event_type, e.slot)).collect();
        assert_eq!(first_up, [(TouchEventType::Up, 0), (TouchEventType::Motion, 1)]);

        let second_up = parse_touch_report(
            &[0x00, 0x00, 0x08, 0x01, 0x5a, 0x00, 0x01, 0x00, 0x7b, 0x03, 0xe2, 0x00],
            &mut touching,
        );
        assert_eq!(only(second_up), (TouchEventType::Up, 1, 891.0, 226.0));
        assert_eq!(touching, [false; 2]);
    }

    /// The CFMOTO's `/info`: both resources permanently the accessory's, take constraint 500.
    #[test]
    fn takes_main_audio_from_the_accessory() {
        let owned = ResourceManager::accessory_owned(
            ResourceConstraint::UserInitiated,
            ResourceConstraint::UserInitiated,
        );
        let mut modes = ResourceController::new(owned, owned);
        take_screen(&mut modes);
        assert_eq!(modes.main_audio.entity(), EntityEnum::Accessory);
        assert!(!take_main_audio(&mut modes, ResourceTransferPriority::NiceToHave));
        assert!(take_main_audio(&mut modes, ResourceTransferPriority::UserInitiated));
        assert_eq!(modes.main_audio.entity(), EntityEnum::Controller);
    }
}
