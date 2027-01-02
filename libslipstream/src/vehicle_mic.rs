//! Vehicle-only speech input. One generation per AA open, including across AA reconnects.
use std::sync::{Arc, Mutex, OnceLock, mpsc as sync};
use std::time::Duration;

use catplay_carplay::audio::{AudioPlayer, AudioSourceBox};
use catplay_carplay::msg::{AudioFormat, AudioFormatStruct, AudioType, StreamType};
use catplay_carplay::rtsp_frame::RtspResult;
use tokio::sync::{mpsc, watch};
use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

use crate::airplay::{MediaAudioConfig, MediaPcmRecorder};

const PERIOD: Duration = Duration::from_millis(20);
const FRAME: usize = 320;

fn choose(formats: &[AudioFormatStruct], kinds: &[AudioType]) -> Option<MediaAudioConfig> {
    for &kind in kinds {
        // CatPlay needs a single format common to both directions of this stream.
        for (format, hz) in [
            (AudioFormat::AAC_ELD_24000_MONO, 24_000),
            (AudioFormat::PCM_24000_MONO, 24_000),
            (AudioFormat::AAC_ELD_16000_MONO, 16_000),
            (AudioFormat::PCM_16000_MONO, 16_000),
        ] {
            if formats.iter().any(|f| {
                f.stream_type == StreamType::MainAudio && f.audio_type == Some(kind)
                    && f.audio_input_formats.is_some_and(|v| v.contains(format))
                    && f.audio_output_formats.is_some_and(|v| v.contains(format))
            }) {
                return Some(MediaAudioConfig {
                    stream_type: StreamType::MainAudio, audio_type: kind,
                    audio_format: format, sample_rate: hz, channels: 1,
                });
            }
        }
    }
    None
}

#[derive(Debug)]
struct Profiles {
    speech: Option<MediaAudioConfig>,
    other: Option<MediaAudioConfig>,
}

impl Profiles {
    fn select(&self, strict: bool) -> Option<(MediaAudioConfig, Option<MediaAudioConfig>)> {
        match (self.speech, strict) {
            (Some(primary), false) => Some((primary, self.other)),
            (Some(primary), true) => Some((primary, None)),
            (None, false) => self.other.map(|other| (other, None)),
            (None, true) => None,
        }
    }
}

#[derive(Clone, Default)]
pub struct VehicleMic {
    profiles: Arc<OnceLock<Profiles>>,
    current: watch::Sender<Option<Arc<Request>>>,
}

pub(crate) struct Request {
    pub id: i32,
    pub format: MediaAudioConfig,
    pub fallback: Option<MediaAudioConfig>,
    pub stop: CancellationToken,
    send: sync::SyncSender<[i16; FRAME]>,
    read: Mutex<sync::Receiver<[i16; FRAME]>>,
}

impl VehicleMic {
    pub(crate) fn subscribe(&self, formats: &[AudioFormatStruct]) -> watch::Receiver<Option<Arc<Request>>> {
        let selected = self.profiles.get_or_init(|| Profiles {
            speech: choose(formats, &[AudioType::SpeechRecognition]),
            other: choose(formats, &[AudioType::Default, AudioType::Compatibility]),
        });
        tracing::info!(?selected, "Vehicle microphone duplex capability");
        self.current.subscribe()
    }

    pub fn open(&self, id: i32, strict: bool) -> bool {
        let Some((format, fallback)) = self.profiles.get().and_then(|p| p.select(strict)) else {
            tracing::warn!(id, strict, "Vehicle microphone unavailable: no duplex format or session");
            return false;
        };
        if self.current.receiver_count() == 0 {
            tracing::warn!(id, "Vehicle microphone unavailable: media route inactive");
            return false;
        }
        let (send, read) = sync::sync_channel(4);
        let request = Arc::new(Request {
            id, format, fallback, stop: CancellationToken::new(), send, read: Mutex::new(read),
        });
        if let Some(old) = self.current.send_replace(Some(request)) {
            old.stop.cancel();
        }
        tracing::info!(id, ?format, "Vehicle microphone open");
        true
    }

    /// Called on the AA reader thread. Never hold a watch lock across a blocking read.
    pub fn read(&self, id: i32, out: &mut [i16; FRAME]) -> i32 {
        let Some(req) = (*self.current.borrow()).clone() else { return -1 };
        if req.id != id || req.stop.is_cancelled() {
            return -1;
        }
        let result = req.read.lock().unwrap().recv_timeout(Duration::from_millis(100));
        match result {
            Ok(frame) if !req.stop.is_cancelled() => {
                *out = frame;
                FRAME as i32
            }
            Err(sync::RecvTimeoutError::Timeout) if !req.stop.is_cancelled() => 0,
            _ => -1,
        }
    }

    pub fn close(&self, id: i32) {
        self.current.send_if_modified(|slot| {
            if slot.as_ref().is_some_and(|req| req.id == id) {
                slot.take().unwrap().stop.cancel();
                true
            } else {
                false
            }
        });
    }

    pub fn interrupt(&self, reason: &str) {
        // Retire the watch slot as well as the reader. A delayed AA close must
        // not keep clock recovery/manual refresh disabled after an interruption.
        self.current.send_if_modified(|slot| {
            let Some(req) = slot.take() else { return false; };
            if !req.stop.is_cancelled() {
                tracing::info!(id = req.id, reason, "Vehicle microphone interrupted");
                req.stop.cancel();
            }
            true
        });
    }
}

/// Causal windowed-sinc downsampling. Both audio clocks deliver whole 10 or 20 ms blocks.
/// Precompute one repeating block of phases and retain the FIR delay line across calls.
struct Converter {
    channels: usize,
    samples: usize,
    history: Vec<f32>,
    taps: Vec<(usize, [f32; 33])>,
}

impl Converter {
    fn new(from: u32, to: u32, channels: usize, millis: u32) -> Self {
        use std::f32::consts::PI;
        let samples = (from * millis / 1000) as usize;
        let count = (to * millis / 1000) as usize;
        let cutoff = 0.88 * to as f32 / from as f32;
        let taps = (0..count).map(|i| {
            let pos = i * samples;
            let fraction = (pos % count) as f32 / count as f32;
            let mut kernel: [f32; 33] = std::array::from_fn(|k| {
                let x = k as f32 - 16.0 - fraction;
                let arg = PI * cutoff * x;
                let sinc = if arg == 0.0 { 1.0 } else { arg.sin() / arg };
                sinc * (0.5 - 0.5 * (PI * k as f32 / 16.0).cos())
            });
            let sum = kernel.iter().sum::<f32>();
            for v in &mut kernel { *v /= sum; }
            (pos / count, kernel)
        }).collect();
        Self { channels, samples, history: vec![0.0; samples + 32], taps }
    }

    fn convert(&mut self, input: &[i16], output: &mut [i16]) {
        if input.len() != self.samples * self.channels || output.len() != self.taps.len() {
            output.fill(0);
            return;
        }
        for (v, channels) in self.history[32..].iter_mut().zip(input.chunks_exact(self.channels)) {
            *v = channels.iter().map(|s| f32::from(*s)).sum::<f32>() / self.channels as f32;
        }
        for (v, (pos, kernel)) in output.iter_mut().zip(&self.taps) {
            *v = self.history[*pos..].iter().zip(kernel).map(|(a, b)| a * b).sum::<f32>().round() as i16;
        }
        self.history.copy_within(self.samples.., 0);
    }
}

pub(crate) struct VehiclePlayer {
    request: Arc<Request>,
    source: Arc<Mutex<Option<AudioSourceBox<i16>>>>,
    task: Option<JoinHandle<()>>,
    runtime: tokio::runtime::Handle,
    rate: u32,
    accepted: watch::Receiver<bool>,
}

impl VehiclePlayer {
    pub(crate) fn new(request: Arc<Request>, rate: u32, accepted: watch::Receiver<bool>) -> Self {
        Self {
            request, rate, accepted, source: Arc::default(), task: None, runtime: tokio::runtime::Handle::current(),
        }
    }
}

impl AudioPlayer for VehiclePlayer {
    type Sample = i16;

    fn init(&mut self, source: AudioSourceBox<i16>) -> RtspResult<()> {
        *self.source.lock().unwrap() = Some(source);
        Ok(())
    }

    fn start(&mut self) {
        self.stop(false);
        let source = self.source.clone();
        let req = self.request.clone();
        let hz = self.rate;
        let mut accepted = self.accepted.clone();
        self.task = Some(self.runtime.spawn(async move {
            // The UDP listener is bound before RTSP has accepted the duplex stream.
            tokio::select! {
                () = req.stop.cancelled() => return,
                result = accepted.wait_for(|ready| *ready) => {
                    if result.is_err() { return; }
                }
            }
            let mut converter = Converter::new(hz, 16_000, 1, 20);
            let mut input = vec![0i16; (hz / 50) as usize];
            let mut tick = tokio::time::interval(PERIOD);
            tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let (mut frames, mut xruns, mut dropped, mut silent, mut consecutive) = (0u32, 0, 0, 0, 0);
            loop {
                tokio::select! {
                    biased;
                    () = req.stop.cancelled() => break,
                    _ = tick.tick() => {}
                }
                let ok = source.lock().unwrap().as_mut().is_some_and(|ring| ring.read(&mut input));
                if !ok {
                    xruns += 1;
                    consecutive += 1;
                    if consecutive >= 50 {
                        tracing::warn!(id = req.id, "Vehicle microphone RTP stalled");
                        req.stop.cancel();
                        break;
                    }
                } else {
                    consecutive = 0;
                }
                if frames == 0 && !ok {
                    continue;
                }
                let mut out = [0i16; FRAME];
                if hz == 16_000 { out.copy_from_slice(&input); } else { converter.convert(&input, &mut out); }
                if out.iter().all(|v| *v == 0) { silent += 1; }
                if req.send.try_send(out).is_err() { dropped += 1; }
                frames += 1;
                if frames == 1 || frames.is_multiple_of(100) {
                    tracing::info!(id = req.id, frames, xruns, dropped, silent, "Vehicle microphone RTP");
                }
            }
        }));
    }

    fn stop(&mut self, _drain: bool) {
        if let Some(task) = self.task.take() { task.abort(); }
    }
}

impl Drop for VehiclePlayer {
    fn drop(&mut self) {
        self.stop(false);
    }
}

/// Keep the playback mix held at its original rate while Gemini uses the duplex channel.
pub(crate) fn speech_output(
    mut rx: mpsc::Receiver<Vec<i16>>, media: MediaAudioConfig, target: u32, stop: CancellationToken,
) -> MediaPcmRecorder {
    let (tx, converted) = mpsc::channel(8);
    tokio::spawn(async move {
        let mut converter = Converter::new(media.sample_rate, target, media.channels.into(), 10);
        loop {
            let samples = tokio::select! {
                () = stop.cancelled() => break,
                samples = rx.recv() => samples,
            };
            let Some(samples) = samples else { break };
            let mut frame = vec![0i16; (target / 100) as usize];
            converter.convert(&samples, &mut frame);
            tokio::select! {
                () = stop.cancelled() => break,
                sent = tx.send(frame) => if sent.is_err() { break; },
            }
        }
    });
    MediaPcmRecorder::new(converted)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn duplex(kind: AudioType, format: AudioFormat) -> AudioFormatStruct {
        AudioFormatStruct {
            stream_type: StreamType::MainAudio,
            audio_type: Some(kind),
            audio_input_formats: Some(format),
            audio_output_formats: Some(format),
        }
    }

    #[test]
    fn autokit_prefers_speech_even_when_other_inputs_appear_first() {
        let mic = VehicleMic::default();
        let requests = mic.subscribe(&[
            duplex(AudioType::Compatibility, AudioFormat::PCM_24000_MONO),
            duplex(AudioType::Default, AudioFormat::AAC_ELD_16000_MONO),
            duplex(AudioType::SpeechRecognition, AudioFormat::AAC_ELD_24000_MONO),
        ]);
        assert!(mic.open(1, false));
        let primary = requests.borrow().as_ref().unwrap().clone();
        let selected = primary.format;
        assert_eq!(primary.fallback.unwrap().audio_type, AudioType::Default);
        assert!(mic.open(2, true));
        assert!(requests.borrow().as_ref().unwrap().fallback.is_none());
        assert_eq!(selected.audio_type, AudioType::SpeechRecognition);
        assert_eq!(selected.sample_rate, 24_000);
        assert_eq!(selected.channels, 1);
    }

    #[test]
    fn rejects_calls_unidirectional_and_mismatched_profiles() {
        let mut output = duplex(AudioType::SpeechRecognition, AudioFormat::PCM_16000_MONO);
        output.audio_input_formats = None;
        let mut mismatch = duplex(AudioType::Default, AudioFormat::PCM_16000_MONO);
        mismatch.audio_output_formats = Some(AudioFormat::PCM_24000_MONO);
        let mic = VehicleMic::default();
        let _requests = mic.subscribe(&[duplex(AudioType::Telephony, AudioFormat::PCM_16000_MONO), output, mismatch]);
        assert!(!mic.open(1, false));
    }

    #[test]
    fn fallback_is_vehicle_only_and_close_is_generation_scoped() {
        let mic = VehicleMic::default();
        let requests = mic.subscribe(&[
            duplex(AudioType::Compatibility, AudioFormat::PCM_24000_MONO),
            duplex(AudioType::Default, AudioFormat::AAC_ELD_16000_MONO),
        ]);
        assert!(!mic.open(1, true));
        assert!(mic.open(2, false));
        let old = requests.borrow().as_ref().unwrap().clone();
        assert_eq!(old.format.audio_type, AudioType::Default);
        assert!(mic.open(3, false));
        assert!(old.stop.is_cancelled());
        mic.close(2);
        let current = requests.borrow().as_ref().unwrap().clone();
        current.send.try_send([123; FRAME]).unwrap();
        let mut out = [0; FRAME];
        assert_eq!(mic.read(2, &mut out), -1);
        assert_eq!(mic.read(3, &mut out), FRAME as i32);
        assert_eq!(out, [123; FRAME]);
        mic.close(3);
        assert!(current.stop.is_cancelled());
        assert_eq!(mic.read(3, &mut out), -1);
    }

    #[test]
    fn interrupt_discards_queued_audio_without_poisoning_the_next_open() {
        let mic = VehicleMic::default();
        let requests = mic.subscribe(&[duplex(AudioType::Compatibility, AudioFormat::PCM_16000_MONO)]);
        assert!(mic.open(1, false));
        let req = requests.borrow().as_ref().unwrap().clone();
        req.send.try_send([77; FRAME]).unwrap();
        mic.interrupt("call");
        assert!(req.stop.is_cancelled());
        assert!(requests.borrow().is_none());
        let mut out = [0; FRAME];
        assert_eq!(mic.read(1, &mut out), -1);
        assert_eq!(out, [0; FRAME]);
        assert!(mic.open(2, false));
        assert!(!requests.borrow().as_ref().unwrap().stop.is_cancelled());
        drop(requests);
        assert!(!mic.open(3, false));
    }

    #[test]
    fn preserves_dc_and_downmixes_across_block_boundaries() {
        for (from, to) in [(44_100, 24_000), (48_000, 16_000)] {
            let mut converter = Converter::new(from, to, 2, 10);
            let input = [1000, 3000].repeat((from / 100) as usize);
            let mut out = vec![0; (to / 100) as usize];
            converter.convert(&input, &mut out);
            converter.convert(&input, &mut out);
            assert!(out.iter().all(|x| *x == 2000));
            converter.convert(&[], &mut out);
            assert!(out.iter().all(|x| *x == 0));
        }
    }

    #[test]
    fn suppresses_alias_above_aa_nyquist() {
        let mut converter = Converter::new(24_000, 16_000, 1, 20);
        let input: [i16; 480] = std::array::from_fn(|i| {
            let phase = std::f32::consts::TAU * i as f32 * (10_000.0 / 24_000.0);
            (phase.sin() * 16000.0) as i16
        });
        let mut out = [0; FRAME];
        converter.convert(&input, &mut out);
        converter.convert(&input, &mut out);
        assert!(out.iter().all(|x| x.unsigned_abs() < 500));
    }
}
