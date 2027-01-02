//! The phone's sound on the accessory's speakers. The stream and the speakers are held only while
//! something plays, and the accessory can take them back.

use std::sync::Arc;
use std::time::Duration;

use catplay_carplay::carplay_tx::{AirPlayTransmitter, AirPlayTransmitterProxyRef, TeardownGuard};
use catplay_carplay::modes::ResourceState;
use catplay_carplay::msg::StreamType;
use tokio::sync::{mpsc, oneshot, watch};
use tokio::time::Instant;
use tokio_util::sync::CancellationToken;

use crate::airplay::{MediaAudioConfig, MediaPcmRecorder};
use crate::vehicle_mic::{Request, VehiclePlayer, speech_output};

/// What an iPhone asks for on its media stream, far above the output latency in `/info`.
const LATENCY: Duration = Duration::from_millis(1000);

/// Covers the gap between tracks.
const LINGER: Duration = Duration::from_secs(5);

/// The phone's side. None of these may block.
pub trait MediaPlayer: Send + Sync + 'static {
    /// Keep the phone's sound off its speaker. Idempotent.
    fn hold(&self, config: &MediaAudioConfig);
    /// The phone plays its sound itself.
    fn release(&self);
    /// The held sound, until [`Self::stop`].
    fn start(&self) -> mpsc::Receiver<Vec<i16>>;
    fn stop(&self);
    /// Ask whatever is playing to pause.
    fn pause(&self);
    fn resume(&self);
}

/// Where the user wants the phone's sound.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Output {
    #[default]
    Accessory,
    Phone,
}

pub struct MediaSource {
    pub player: Arc<dyn MediaPlayer>,
    /// Whether the phone is playing anything worth the accessory's speakers.
    pub playing: watch::Receiver<bool>,
    pub output: watch::Receiver<Output>,
}

/// What the accessory did with main audio.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Interruption {
    Taken,
    CheckPlayback,
    ProjectionVisible,
    RefreshMedia,
    Borrowed,
    Returned,
}

impl Interruption {
    pub(crate) fn between(before: ResourceState, after: ResourceState) -> Option<Self> {
        match (before, after) {
            _ if before == after => None,
            (_, ResourceState::AccessoryHas) => Some(Self::Taken),
            (_, ResourceState::AccessoryBorrowed) => Some(Self::Borrowed),
            (ResourceState::AccessoryBorrowed, _) => Some(Self::Returned),
            _ => None,
        }
    }
}

/// Asked of whoever owns the session's modes.
pub(crate) enum MainAudio {
    /// Answers whether the accessory allows it.
    Take(oneshot::Sender<bool>),
    BeginVoice(oneshot::Sender<bool>, CancellationToken),
    EndVoice,
    Restore(oneshot::Sender<bool>),
    Recover(oneshot::Sender<bool>),
    /// Back to whoever had it.
    Release,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase {
    /// Until playback next starts, so also after the accessory takes over.
    Closed,
    Checking,
    Restoring,
    /// The accessory borrowed audio during speech. Wait for return without sending Play.
    VoiceBorrowed,
    Open,
    /// Open with nothing playing.
    Lingering,
    /// The accessory has the speakers for now.
    Borrowed { resume: bool },
    /// The user has the sound on the phone.
    OnPhone,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Event {
    Playing,
    Stopped,
    LingerOver,
    Recover,
    Accessory(Interruption),
    Output(Output),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Action {
    Open,
    Reopen,
    Restore,
    Drain,
    Close,
    Pause,
    Resume,
    Hold,
    LetGo,
}

fn step(phase: Phase, event: Event) -> (Phase, &'static [Action]) {
    use Action::{Close, Hold, LetGo, Open, Pause, Resume};
    use Interruption::{Borrowed, Returned, Taken};
    match (phase, event) {
        (Phase::OnPhone, Event::Output(Output::Accessory)) => (Phase::Closed, &[Hold]),
        // The return is to us, with nothing to play.
        (Phase::OnPhone, Event::Accessory(Returned)) => (Phase::OnPhone, &[Close]),
        (Phase::OnPhone, _) => (Phase::OnPhone, &[]),
        // The accessory plays out what it has first, so the two are never heard at once.
        (Phase::Open | Phase::Lingering | Phase::Restoring, Event::Output(Output::Phone)) => {
            (Phase::OnPhone, &[Close, LetGo])
        }
        (Phase::Borrowed { resume: true }, Event::Output(Output::Phone)) => {
            (Phase::OnPhone, &[LetGo, Resume])
        }
        (_, Event::Output(Output::Phone)) => (Phase::OnPhone, &[LetGo]),

        // Re-read playback after the switch. The player may have kept playing without any edge.
        (Phase::Restoring, Event::Recover) => (Phase::Open, &[Action::Restore]),
        (Phase::Restoring, Event::LingerOver) => (Phase::Closed, &[Close]),
        (Phase::Restoring, Event::Accessory(Borrowed)) => (Phase::VoiceBorrowed, &[]),
        (Phase::VoiceBorrowed, Event::Accessory(Returned)) => (Phase::Restoring, &[]),
        (Phase::Restoring | Phase::VoiceBorrowed, Event::Accessory(Taken)) => (Phase::Closed, &[Close]),
        (Phase::Restoring | Phase::VoiceBorrowed, Event::Accessory(Interruption::CheckPlayback)) => {
            (Phase::Checking, &[Close])
        }
        (Phase::Open, Event::Accessory(Interruption::RefreshMedia)) => (Phase::Restoring, &[Action::Drain]),
        (Phase::Open, Event::Accessory(Interruption::CheckPlayback)) => (Phase::Checking, &[Close]),
        (Phase::Lingering, Event::Accessory(Interruption::CheckPlayback)) => (Phase::Closed, &[Close]),
        (Phase::Closed, Event::Accessory(Interruption::ProjectionVisible)) => (Phase::Checking, &[]),
        (Phase::Checking, Event::Recover) => (Phase::Open, &[Action::Reopen]),
        (Phase::Checking, Event::Stopped | Event::Accessory(Taken)) => (Phase::Closed, &[]),
        (Phase::Checking, Event::Accessory(Borrowed)) => (Phase::Borrowed { resume: false }, &[]),
        (Phase::Closed, Event::Playing) => (Phase::Open, &[Open]),
        (Phase::Lingering, Event::Playing) => (Phase::Open, &[]),
        (Phase::Borrowed { .. }, Event::Playing) => (Phase::Borrowed { resume: true }, &[]),

        (Phase::Open, Event::Stopped) => (Phase::Lingering, &[]),
        (Phase::Lingering, Event::LingerOver) => (Phase::Closed, &[Close]),

        (Phase::Open, Event::Accessory(Taken)) => (Phase::Closed, &[Pause, Close]),
        (Phase::Lingering, Event::Accessory(Taken)) => (Phase::Closed, &[Close]),
        (Phase::Borrowed { .. }, Event::Accessory(Taken)) => (Phase::Closed, &[]),

        (Phase::Open, Event::Accessory(Borrowed)) => {
            (Phase::Borrowed { resume: true }, &[Pause, Close])
        }
        (Phase::Lingering, Event::Accessory(Borrowed)) => {
            (Phase::Borrowed { resume: false }, &[Close])
        }
        (Phase::Closed, Event::Accessory(Borrowed)) => (Phase::Borrowed { resume: false }, &[]),

        // Lingering, as the phone may not start again.
        (Phase::Borrowed { resume: true }, Event::Accessory(Returned)) => {
            (Phase::Lingering, &[Open, Resume])
        }
        // The return is to us, with nothing to play.
        (Phase::Borrowed { resume: false }, Event::Accessory(Returned)) => (Phase::Closed, &[Close]),

        _ => (phase, &[]),
    }
}

/// Arm a deadline only on entry, after any transition work has finished.
fn entered_deadline(previous: Phase, next: Phase) -> Option<Duration> {
    match next {
        _ if previous == next => None,
        Phase::Lingering => Some(LINGER),
        Phase::Restoring => Some(Duration::from_millis(150)),
        Phase::Checking => Some(Duration::from_millis(800)),
        _ => None,
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum ClockEvent {
    Drift,
    Stable,
}

/// Local PCM delivery vs monotonic time. RTP timing belongs to CatPlay.
#[derive(Clone)]
pub(crate) struct PcmClock {
    rate: u64,
    samples: u64,
    origin: Option<Duration>,
    strikes: u8,
    events: mpsc::Sender<ClockEvent>,
}

impl PcmClock {
    pub(crate) fn new(config: &MediaAudioConfig, events: mpsc::Sender<ClockEvent>) -> Self {
        Self {
            rate: u64::from(config.sample_rate) * u64::from(config.channels),
            samples: 0,
            origin: None,
            strikes: 0,
            events,
        }
    }

    pub(crate) fn silent(&mut self) {
        self.origin = None;
        self.samples = 0;
        self.strikes = 0;
        let _ = self.events.try_send(ClockEvent::Drift);
    }

    pub(crate) fn observe(&mut self, now: Duration, count: usize) {
        // The initial queue includes pre-roll and the time spent in SETUP.
        if now < Duration::from_secs(2) || self.rate == 0 {
            return;
        }
        let elapsed = now - *self.origin.get_or_insert(now);
        self.samples += count as u64;
        let pcm = Duration::from_micros(self.samples * 1_000_000 / self.rate);
        let skew = elapsed.abs_diff(pcm);
        // A burst of queued chunks can catch up after a scheduler pause.
        if skew >= Duration::from_millis(500) {
            self.strikes += 1;
            if self.strikes < 50 {
                return;
            }
            tracing::warn!(skew_ms = skew.as_millis() as u64, "PCM delivery drift");
            let _ = self.events.try_send(ClockEvent::Drift);
        } else {
            self.strikes = 0;
            if elapsed < Duration::from_secs(30) {
                return;
            }
            let _ = self.events.try_send(ClockEvent::Stable);
        }
        self.strikes = 0;
        self.samples = 0;
        self.origin = None;
    }
}

#[derive(Default)]
struct AudioRecovery(u8);

impl AudioRecovery {
    const MAX: u8 = 2;

    fn due(&mut self, event: ClockEvent, active: bool) -> bool {
        if !active {
            return false;
        }
        match event {
            ClockEvent::Stable => self.0 = 0,
            ClockEvent::Drift if self.0 < Self::MAX => {
                self.0 += 1;
                return true;
            }
            ClockEvent::Drift => {}
        }
        false
    }
}

fn voice_active(requests: &watch::Receiver<Option<Arc<Request>>>) -> bool {
    requests.borrow().as_ref().is_some_and(|req| !req.stop.is_cancelled())
}

pub(crate) async fn run(
    tx: AirPlayTransmitterProxyRef,
    config: MediaAudioConfig,
    source: MediaSource,
    main_audio: mpsc::Sender<MainAudio>,
    mut interruptions: mpsc::UnboundedReceiver<Interruption>,
    mut requests: watch::Receiver<Option<Arc<Request>>>,
) {
    let MediaSource { player, mut playing, mut output } = source;
    let mut phase = match *output.borrow_and_update() {
        Output::Accessory => {
            player.hold(&config);
            Phase::Closed
        }
        Output::Phone => Phase::OnPhone,
    };
    let mut stream: Option<TeardownGuard<StreamType>> = None;
    let mut clock = mpsc::channel(1).1;
    let mut recovery = AudioRecovery::default();
    let mut linger_until = Instant::now();
    let mut started = *playing.borrow_and_update();
    loop {
        let event = if std::mem::take(&mut started) {
            Event::Playing
        } else {
            tokio::select! {
                biased;
                interruption = interruptions.recv() => match interruption {
                    Some(Interruption::RefreshMedia) if !*playing.borrow()
                        || *output.borrow() != Output::Accessory || voice_active(&requests) => continue,
                    Some(Interruption::ProjectionVisible) if !*playing.borrow() => continue,
                    Some(interruption) => Event::Accessory(interruption),
                    None => return,
                },
                changed = requests.changed() => {
                    if changed.is_err() { return; }
                    let request = (*requests.borrow_and_update()).clone();
                    let Some(request) = request else { continue };
                    if matches!(phase, Phase::OnPhone | Phase::Borrowed { .. } | Phase::VoiceBorrowed)
                        || *output.borrow() != Output::Accessory
                    {
                        tracing::info!(id = request.id, ?phase, "Vehicle mic blocked by media route");
                        request.stop.cancel();
                        continue;
                    }
                    if switch_to_voice(&tx, config, &mut stream, &main_audio, player.as_ref(), request).await {
                        // A queued playing edge from Gemini must not take back a source the user selected.
                        let active = *playing.borrow_and_update();
                        phase = Phase::Restoring;
                        linger_until = Instant::now() + Duration::from_millis(150);
                        tracing::info!(active, "Vehicle mic ended, checking music route");
                    }
                    continue;
                }
                changed = playing.changed() => match changed {
                    Ok(()) if *playing.borrow_and_update() => Event::Playing,
                    Ok(()) => Event::Stopped,
                    Err(_) => return,
                },
                changed = output.changed() => match changed {
                    Ok(()) => {
                        let output = *output.borrow_and_update();
                        // What's playing already won't start again.
                        started = output == Output::Accessory && *playing.borrow_and_update();
                        Event::Output(output)
                    }
                    Err(_) => return,
                },
                Some(signal) = clock.recv(), if phase == Phase::Open => {
                    let active = *playing.borrow() && *output.borrow() == Output::Accessory && !voice_active(&requests);
                    if !active || signal == ClockEvent::Stable {
                        recovery.due(signal, active);
                        continue;
                    }
                    if recovery.0 >= AudioRecovery::MAX {
                        continue;
                    }
                    let (reply, owned) = oneshot::channel();
                    let allowed = async {
                        main_audio.send(MainAudio::Restore(reply)).await.is_ok() && owned.await.unwrap_or(false)
                    };
                    if !tokio::time::timeout(Duration::from_secs(1), allowed).await.unwrap_or(false)
                        || !recovery.due(signal, *playing.borrow() && *output.borrow() == Output::Accessory
                            && !voice_active(&requests))
                    {
                        continue;
                    }
                    tracing::info!(attempt = recovery.0, "Resyncing media audio");
                    Event::Accessory(Interruption::RefreshMedia)
                }
                () = tokio::time::sleep_until(linger_until), if phase == Phase::Restoring => {
                    if *playing.borrow() && *output.borrow() == Output::Accessory {
                        Event::Recover
                    } else {
                        Event::LingerOver
                    }
                }
                () = tokio::time::sleep_until(linger_until), if phase == Phase::Checking => {
                    if *playing.borrow() && *output.borrow() == Output::Accessory {
                        Event::Recover
                    } else {
                        Event::Stopped
                    }
                }
                () = tokio::time::sleep_until(linger_until), if phase == Phase::Lingering => {
                    // Playback the accessory interrupted may never have stopped.
                    if *playing.borrow() { Event::Playing } else { Event::LingerOver }
                }
            }
        };
        let previous = phase;
        let (next, actions) = step(phase, event);
        if next != phase {
            tracing::info!(?event, from = ?phase, to = ?next, "Media audio");
        }
        phase = next;
        for action in actions {
            match action {
                Action::Pause => player.pause(),
                Action::Resume => player.resume(),
                Action::Hold => {
                    // Drops what was captured before the phone had it.
                    player.stop();
                    player.hold(&config);
                }
                Action::LetGo => player.release(),
                Action::Open | Action::Reopen | Action::Restore => {
                    let opened = open(&tx, &config, player.as_ref(), &main_audio, *action, &playing, &output).await;
                    stream = opened.map(|(guard, events)| {
                        clock = events;
                        guard
                    });
                    if *action == Action::Restore {
                        tracing::info!(restored = stream.is_some(), "Music stream restored");
                    }
                    if stream.is_none() {
                        phase = Phase::Closed;
                    }
                }
                Action::Drain => {
                    player.stop();
                    drop(stream.take());
                    if !drain_audio(&tx, LATENCY).await && !drain_audio(&tx, Duration::ZERO).await {
                        tracing::warn!("Manual audio refresh stopped before SETUP. Pause and resume playback to retry.");
                        phase = Phase::Closed;
                        let _ = main_audio.send(MainAudio::Release).await;
                    }
                }
                Action::Close => {
                    player.stop();
                    if stream.take().is_some() {
                        // The guard enqueues TEARDOWN, not its completion. A fixed
                        // playout delay alone can overlap a queued SETUP (e.g.
                        // playback restarts during accessory ownership changes).
                        if !drain_audio(&tx, LATENCY).await && !drain_audio(&tx, Duration::ZERO).await {
                            tracing::warn!("Media audio close left TEARDOWN unconfirmed");
                        }
                    }
                    let _ = main_audio.send(MainAudio::Release).await;
                }
            }
        }
        if let Some(delay) = entered_deadline(previous, phase) {
            // Grace starts when teardown actually finishes, not when an
            // ownership notification arrived. No-op events cannot extend it.
            linger_until = Instant::now() + delay;
        }
    }
}

/// Give CatPlay its playout interval without blocking the command pump. Dropping a guard
/// only enqueues TEARDOWN, so also wait for its completion before reusing the main slot.
async fn drain_audio(tx: &AirPlayTransmitterProxyRef, latency: Duration) -> bool {
    if !latency.is_zero() {
        tokio::time::sleep(latency + Duration::from_millis(15)).await;
    }
    match tokio::time::timeout(Duration::from_secs(2), tx.drain_teardown_queue()).await {
        Ok(Ok(())) => return true,
        Ok(Err(e)) => tracing::warn!("Audio TEARDOWN failed: {e}"),
        Err(_) => tracing::warn!("Audio TEARDOWN timed out"),
    }
    false
}

/// CatPlay has one main slot. Keep Android's playback mix and focus intact while swapping streams.
async fn switch_to_voice(
    tx: &AirPlayTransmitterProxyRef,
    config: MediaAudioConfig,
    stream: &mut Option<TeardownGuard<StreamType>>,
    main: &mpsc::Sender<MainAudio>,
    player: &dyn MediaPlayer,
    request: Arc<Request>,
) -> bool {
    let _closed = request.stop.clone().drop_guard();
    if request.stop.is_cancelled() { return false; }
    let (reply, granted) = oneshot::channel();
    let begin = MainAudio::BeginVoice(reply, request.stop.clone());
    if main.send(begin).await.is_err() || !granted.await.unwrap_or(false) {
        return false;
    }
    if request.stop.is_cancelled() && stream.is_some() {
        let _ = main.send(MainAudio::EndVoice).await;
        return false;
    }
    let id = request.id;
    let started = Instant::now();
    let had_media = stream.is_some();
    tracing::info!(id, had_media, "Switching to duplex voice");
    let mut available = true;
    if stream.take().is_some() {
        player.stop();
        available = drain_audio(tx, LATENCY).await;
    }
    let latency = Duration::from_millis(80);
    let deadline = Instant::now() + Duration::from_secs(3);
    for voice in [Some(request.format), request.fallback].into_iter().flatten() {
        if !available || request.stop.is_cancelled() || Instant::now() >= deadline {
            break;
        }
        tracing::info!(id, ?voice, "Vehicle speech SETUP");
        player.hold(&config);
        let (ready, accepted) = watch::channel(false);
        let input = VehiclePlayer::new(request.clone(), voice.sample_rate, accepted);
        let output = speech_output(player.start(), config, voice.sample_rate, request.stop.clone());
        let setup = tx.setup_audio(
            latency, voice.stream_type, voice.audio_format, voice.audio_type,
            Some(Box::new(input)), Box::new(output),
        );
        match tokio::time::timeout_at(deadline, setup).await {
            Ok(Ok(guard)) => {
                tracing::info!(id, elapsed_ms = ?started.elapsed().as_millis(), "Vehicle speech SETUP accepted");
                ready.send_replace(true);
                tokio::select! {
                    () = request.stop.cancelled() => {}
                    () = tokio::time::sleep(Duration::from_secs(20)) => {
                        tracing::warn!(id, "Vehicle speech safety timeout");
                    }
                }
                request.stop.cancel();
                player.stop();
                drop(guard);
                drain_audio(tx, latency).await;
                break;
            }
            Ok(Err(e)) => {
                tracing::warn!(id, ?voice, "Vehicle speech SETUP failed: {e}");
                player.stop();
                available = drain_audio(tx, Duration::ZERO).await;
            }
            Err(_) => {
                // CatPlay still owns the scheduled SETUP until its response arrives.
                tracing::warn!(id, "Vehicle speech SETUP timed out");
                request.stop.cancel();
                player.stop();
                drain_audio(tx, Duration::ZERO).await;
                break;
            }
        }
    }
    request.stop.cancel();
    let _ = main.send(MainAudio::EndVoice).await;
    tracing::info!(id, elapsed_ms = ?started.elapsed().as_millis(), "Vehicle speech released");
    true
}

async fn open(
    tx: &AirPlayTransmitterProxyRef,
    config: &MediaAudioConfig,
    player: &dyn MediaPlayer,
    main_audio: &mpsc::Sender<MainAudio>,
    action: Action,
    playing: &watch::Receiver<bool>,
    output: &watch::Receiver<Output>,
) -> Option<(TeardownGuard<StreamType>, mpsc::Receiver<ClockEvent>)> {
    let mut retry = action == Action::Restore;
    loop {
        if action == Action::Restore && (!*playing.borrow() || *output.borrow() != Output::Accessory) {
            tracing::info!("Music restore cancelled: playback paused or output changed");
            let _ = main_audio.send(MainAudio::Release).await;
            return None;
        }
        let (reply, taken) = oneshot::channel();
        let request = match action {
            Action::Restore => MainAudio::Restore(reply),
            Action::Reopen => MainAudio::Recover(reply),
            _ => MainAudio::Take(reply),
        };
        main_audio.send(request).await.ok()?;
        if !taken.await.unwrap_or(false) {
            if action == Action::Restore {
                tracing::info!("Music restore deferred: route no longer owned");
                let _ = main_audio.send(MainAudio::Release).await;
                return None;
            }
            if action == Action::Reopen {
                tracing::info!("Automatic audio recovery deferred by device");
                player.pause();
                return None;
            }
            tracing::warn!("The accessory won't give up main audio; the phone plays its own sound");
            player.release();
            return None;
        }
        if action == Action::Restore && (!*playing.borrow() || *output.borrow() != Output::Accessory) {
            let _ = main_audio.send(MainAudio::Release).await;
            return None;
        }
        player.hold(config);
        // Ahead of SETUP, so less of the start is lost.
        let samples = player.start();
        // A late recorder can only signal its own stream.
        let (events, monitor) = mpsc::channel(1);
        let setup = tx.setup_audio(
            LATENCY,
            config.stream_type,
            config.audio_format,
            config.audio_type,
            None,
            Box::new(MediaPcmRecorder::new(samples).monitor(PcmClock::new(config, events))),
        );
        let result = if action == Action::Restore {
            match tokio::time::timeout(Duration::from_secs(3), setup).await {
                Ok(result) => result,
                Err(_) => {
                    tracing::warn!("Music restore SETUP timed out");
                    player.stop();
                    if drain_audio(tx, Duration::ZERO).await && retry {
                        retry = false;
                        continue;
                    }
                    let _ = main_audio.send(MainAudio::Release).await;
                    return None;
                }
            }
        } else {
            setup.await
        };
        match result {
            Ok(stream) => {
                tracing::info!(format = ?config.audio_format, "Media audio stream open");
                return Some((stream, monitor));
            }
            Err(e) => {
                player.stop();
                if retry && drain_audio(tx, Duration::ZERO).await {
                    retry = false;
                    tracing::warn!("Media restore SETUP failed, rechecking route in 500 ms: {e}");
                    tokio::time::sleep(Duration::from_millis(500)).await;
                    continue;
                }
                tracing::warn!(?action, "Media audio setup failed: {e}");
                if action != Action::Restore {
                    player.release();
                }
                let _ = main_audio.send(MainAudio::Release).await;
                return None;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn noop_events_do_not_extend_linger_or_check_deadline() {
        assert_eq!(entered_deadline(Phase::Open, Phase::Lingering), Some(LINGER));
        let (same, _) = step(Phase::Lingering, Event::Accessory(Interruption::ProjectionVisible));
        assert_eq!(same, Phase::Lingering);
        assert_eq!(entered_deadline(Phase::Lingering, same), None);
        assert_eq!(entered_deadline(Phase::Open, Phase::Checking), Some(Duration::from_millis(800)));
        assert_eq!(entered_deadline(Phase::Checking, Phase::Checking), None);
        let (restoring, actions) = step(Phase::Open, Event::Accessory(Interruption::RefreshMedia));
        assert_eq!(restoring, Phase::Restoring);
        assert_eq!(actions, &[Action::Drain]);
        assert_eq!(entered_deadline(Phase::Open, restoring), Some(Duration::from_millis(150)));
        assert_eq!(entered_deadline(restoring, restoring), None);
    }

    #[test]
    fn retired_voice_request_does_not_suppress_audio_recovery() {
        use catplay_carplay::msg::{AudioFormat, AudioFormatStruct, AudioType};
        let microphone = crate::vehicle_mic::VehicleMic::default();
        let requests = microphone.subscribe(&[AudioFormatStruct {
            stream_type: StreamType::MainAudio,
            audio_type: Some(AudioType::SpeechRecognition),
            audio_input_formats: Some(AudioFormat::PCM_16000_MONO),
            audio_output_formats: Some(AudioFormat::PCM_16000_MONO),
        }]);
        assert!(microphone.open(7, true));
        assert!(voice_active(&requests));
        requests.borrow().as_ref().unwrap().stop.cancel();
        assert!(!voice_active(&requests));
    }

    #[tokio::test]
    async fn unexpected_pcm_eof_reports_once_and_restarted_recorder_keeps_monitor() {
        use catplay_carplay::audio::AudioRecorder;
        use catplay_carplay::msg::{AudioFormat, AudioType};
        let config = MediaAudioConfig {
            stream_type: StreamType::MainHighAudio,
            audio_type: AudioType::Media,
            audio_format: AudioFormat::AAC_LC_48000_STEREO,
            channels: 2,
            sample_rate: 48000,
        };
        let (tx, rx) = mpsc::channel(1);
        let (events, mut signals) = mpsc::channel(2);
        let mut recorder = MediaPcmRecorder::new(rx).monitor(PcmClock::new(&config, events));
        recorder.start();
        recorder.stop(false);
        // An intentional stop is not a failed capture.
        tokio::task::yield_now().await;
        assert!(signals.try_recv().is_err());
        recorder.start();
        drop(tx);
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(1), signals.recv()).await.unwrap(),
            Some(ClockEvent::Drift)
        );
        tokio::task::yield_now().await;
        assert!(signals.try_recv().is_err());
    }

    #[test]
    fn stale_recorder_cannot_recover_a_replacement_stream() {
        let (events, old) = mpsc::channel(1);
        let mut clock = PcmClock { rate: 100, samples: 0, origin: None, strikes: 0, events };
        drop(old);
        let (events, mut new) = mpsc::channel(1);
        clock.silent();
        assert!(new.try_recv().is_err());
        clock.events = events;
        clock.silent();
        assert_eq!(new.try_recv(), Ok(ClockEvent::Drift));
    }

    #[test]
    fn clock_ignores_preroll_and_short_bursts_then_bounds_reopens() {
        let (events, mut rx) = mpsc::channel(2);
        let mut clock = PcmClock { rate: 100, samples: 0, origin: None, strikes: 0, events };
        clock.observe(Duration::ZERO, 1000);
        for i in 0..3100 {
            clock.observe(Duration::from_millis(2000 + i * 10), 1);
        }
        assert_eq!(rx.try_recv(), Ok(ClockEvent::Stable));
        for i in 0..60 {
            clock.observe(Duration::from_millis(35000 + i * 10), 1);
        }
        assert_eq!(rx.try_recv(), Ok(ClockEvent::Drift));
        let mut budget = AudioRecovery::default();
        assert!(!budget.due(ClockEvent::Drift, false));
        assert!(budget.due(ClockEvent::Drift, true));
        assert!(budget.due(ClockEvent::Drift, true));
        assert!(!budget.due(ClockEvent::Drift, true));
        assert!(!budget.due(ClockEvent::Stable, true));
        assert!(budget.due(ClockEvent::Drift, true));
    }

    #[test]
    fn voice_restore_checks_playback_without_sending_media_keys() {
        let (phase, actions) = step(Phase::Restoring, Event::Recover);
        assert_eq!(phase, Phase::Open);
        assert_eq!(actions, &[Action::Restore]);
        for event in [Event::LingerOver, Event::Accessory(Interruption::Taken)] {
            let (phase, actions) = step(Phase::Restoring, event);
            assert_eq!(phase, Phase::Closed);
            assert_eq!(actions, &[Action::Close]);
        }
        let (phase, actions) = step(Phase::Restoring, BORROWED);
        assert_eq!(phase, Phase::VoiceBorrowed);
        assert!(actions.is_empty());
        let (phase, actions) = step(phase, RETURNED);
        assert_eq!(phase, Phase::Restoring);
        assert!(actions.is_empty());
        let (phase, actions) = step(Phase::Restoring, Event::Output(Output::Phone));
        assert_eq!(phase, Phase::OnPhone);
        assert_eq!(actions, &[Action::Close, Action::LetGo]);
    }

    /// The phase and every action after `events`.
    fn after(events: &[Event]) -> (Phase, Vec<Action>) {
        events.iter().fold((Phase::Closed, Vec::new()), |(phase, mut done), event| {
            let (phase, actions) = step(phase, *event);
            done.extend(actions);
            (phase, done)
        })
    }

    #[test]
    fn manual_refresh_only_drains_open_media_and_never_sends_play() {
        let refresh = Event::Accessory(Interruption::RefreshMedia);
        assert_eq!(after(&[Event::Playing, refresh, refresh, Event::Recover]),
            (Phase::Open, vec![Action::Open, Action::Drain, Action::Restore]));
        assert_eq!(after(&[Event::Playing, refresh, TAKEN]),
            (Phase::Closed, vec![Action::Open, Action::Drain, Action::Close]));
        for phase in [Phase::Closed, Phase::OnPhone, Phase::Borrowed { resume: true },
            Phase::Checking, Phase::Restoring, Phase::VoiceBorrowed, Phase::Lingering]
        {
            let (next, actions) = step(phase, refresh);
            assert_eq!(next, phase);
            assert!(actions.is_empty());
        }
    }

    const TAKEN: Event = Event::Accessory(Interruption::Taken);
    const BORROWED: Event = Event::Accessory(Interruption::Borrowed);
    const RETURNED: Event = Event::Accessory(Interruption::Returned);

    #[test]
    fn open_only_while_playing() {
        use Action::{Close, Open};
        assert_eq!(after(&[]), (Phase::Closed, vec![]));
        assert_eq!(after(&[Event::Playing]), (Phase::Open, vec![Open]));
        assert_eq!(
            after(&[Event::Playing, Event::Stopped, Event::LingerOver]),
            (Phase::Closed, vec![Open, Close])
        );
    }

    #[test]
    fn stays_open_between_tracks() {
        assert_eq!(
            after(&[Event::Playing, Event::Stopped, Event::Playing]),
            (Phase::Open, vec![Action::Open])
        );
    }

    #[test]
    fn taking_the_speakers_pauses_the_phone_until_it_plays_again() {
        use Action::{Close, Open, Pause};
        let taken = [Event::Playing, TAKEN, Event::Stopped];
        assert_eq!(after(&taken), (Phase::Closed, vec![Open, Pause, Close]));
        assert_eq!(
            after(&[&taken[..], &[Event::Playing]].concat()),
            (Phase::Open, vec![Open, Pause, Close, Open])
        );
    }

    #[test]
    fn adapter_recovery_needs_no_playback_edge_and_never_sends_play() {
        let check = Event::Accessory(Interruption::CheckPlayback);
        let visible = Event::Accessory(Interruption::ProjectionVisible);
        let active = [Event::Playing, check, Event::Recover];
        assert_eq!(after(&active), (Phase::Open, vec![Action::Open, Action::Close, Action::Reopen]));
        assert_eq!(after(&[Event::Playing, check, Event::Stopped, Event::Recover]).0, Phase::Closed);
        assert_eq!(after(&[Event::Playing, check, TO_PHONE, Event::Recover]).0, Phase::OnPhone);
        assert_eq!(after(&[Event::Playing, check, BORROWED, Event::Recover]).0,
            Phase::Borrowed { resume: false });
        assert_eq!(after(&[Event::Playing, TAKEN, visible, Event::Recover]).0, Phase::Open);
        assert_eq!(after(&[Event::Playing, visible]).1, [Action::Open]);
    }

    #[test]
    fn borrowing_the_speakers_resumes_the_phone_after() {
        use Action::{Close, Open, Pause, Resume};
        let returned = [Event::Playing, BORROWED, Event::Stopped, RETURNED];
        assert_eq!(after(&returned), (Phase::Lingering, vec![Open, Pause, Close, Open, Resume]));
        assert_eq!(after(&[&returned[..], &[Event::Playing]].concat()).0, Phase::Open);
    }

    #[test]
    fn a_borrow_leaves_a_silent_phone_silent() {
        use Action::{Close, Open};
        assert_eq!(after(&[BORROWED, RETURNED]), (Phase::Closed, vec![Close]));
        assert_eq!(
            after(&[Event::Playing, Event::Stopped, BORROWED, RETURNED]),
            (Phase::Closed, vec![Open, Close, Close])
        );
    }

    #[test]
    fn keeping_what_was_borrowed_doesnt_resume() {
        assert_eq!(after(&[Event::Playing, BORROWED, TAKEN, RETURNED]).0, Phase::Closed);
    }

    const TO_PHONE: Event = Event::Output(Output::Phone);
    const TO_ACCESSORY: Event = Event::Output(Output::Accessory);

    #[test]
    fn moving_to_the_phone_and_back_plays_on() {
        use Action::{Close, Hold, LetGo, Open};
        let moved = [Event::Playing, TO_PHONE];
        assert_eq!(after(&moved), (Phase::OnPhone, vec![Open, Close, LetGo]));
        assert_eq!(
            after(&[&moved[..], &[TO_ACCESSORY, Event::Playing]].concat()),
            (Phase::Open, vec![Open, Close, LetGo, Hold, Open])
        );
    }

    #[test]
    fn sound_on_the_phone_leaves_the_accessory_alone() {
        let used = [TO_PHONE, Event::Playing, TAKEN, BORROWED, Event::Stopped];
        assert_eq!(after(&used), (Phase::OnPhone, vec![Action::LetGo]));
    }

    #[test]
    fn moving_an_interrupted_player_to_the_phone_resumes_it() {
        use Action::{Close, LetGo, Open, Pause, Resume};
        assert_eq!(
            after(&[Event::Playing, BORROWED, Event::Stopped, TO_PHONE, RETURNED]),
            (Phase::OnPhone, vec![Open, Pause, Close, LetGo, Resume, Close])
        );
    }

    #[test]
    fn interruptions_come_from_mode_changes() {
        use ResourceState::{AccessoryBorrowed, AccessoryHas, ControllerHas, Invalid};
        let between = Interruption::between;
        assert_eq!(between(ControllerHas, AccessoryHas), Some(Interruption::Taken));
        assert_eq!(between(ControllerHas, AccessoryBorrowed), Some(Interruption::Borrowed));
        assert_eq!(between(AccessoryBorrowed, ControllerHas), Some(Interruption::Returned));
        assert_eq!(between(AccessoryBorrowed, AccessoryHas), Some(Interruption::Taken));
        assert_eq!(between(AccessoryHas, Invalid), None);
        assert_eq!(between(AccessoryHas, AccessoryHas), None);
    }
}
