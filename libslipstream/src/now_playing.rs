//! iAP2 Now Playing over the negotiated control session.
use std::hash::{DefaultHasher, Hash, Hasher};

use iap2_proto::ops::control::{ControlMessage, ControlMessageId, GetParam, Parameter, ParameterId};

#[derive(Clone, Default, PartialEq, Eq)]
pub struct NowPlaying {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub app: String,
    pub package: String,
    pub duration_ms: u32,
    pub elapsed_ms: u32,
    pub status: u8,
    pub artwork: Vec<u8>,
}

impl NowPlaying {
    pub(crate) fn id(&self) -> u64 {
        if self.title.is_empty() {
            return 0;
        }
        let mut hash = DefaultHasher::new();
        (&self.package, &self.title, &self.artist, &self.album).hash(&mut hash);
        hash.finish().max(1)
    }
}

// Allow room for all five strings in a single control packet. iAP2 strings end in NUL.
fn text(value: &str) -> &str {
    let value = value.split('\0').next().unwrap_or_default();
    &value[..value.floor_char_boundary(192)]
}

#[derive(Default)]
pub(crate) struct Subscription {
    fields: Option<[u32; 2]>,
    last: Option<NowPlaying>,
    last_artwork: Option<u8>,
    explicit_control: bool,
}

impl Subscription {
    pub(crate) fn active(&self) -> bool {
        self.fields.is_some()
    }

    /// Compatibility for a known AutoKit accessory which declares 0x5001 but does
    /// not renew its subscription when the tunnel is established. Never overrides
    /// a real Start or Stop received on this link.
    pub(crate) fn start_fallback(&mut self) -> bool {
        if self.explicit_control || self.active() {
            return false;
        }
        self.fields = Some([
            1 | (1 << 1) | (1 << 4) | (1 << 6) | (1 << 12) | (1 << 26),
            1 | (1 << 1) | (1 << 7) | (1 << 13) | (1 << 16),
        ]);
        true
    }

    pub(crate) fn command(&mut self, message: &ControlMessage) -> bool {
        match message.message_id {
            ControlMessageId::StartNowPlayingUpdates => {
                self.explicit_control = true;
                self.last = None;
                self.last_artwork = None;
                self.fields = Some([0, 1].map(|group| {
                    message.parameters.get_param::<Vec<Parameter>>(ParameterId(group))
                        .unwrap_or_default().iter().fold(0u32, |mask, p| {
                            mask | 1u32.checked_shl(p.id.raw().into()).unwrap_or(0)
                        })
                }));
                true
            }
            ControlMessageId::StopNowPlayingUpdates => {
                *self = Self { explicit_control: true, ..Self::default() };
                false
            }
            _ => false,
        }
    }

    pub(crate) fn wants_artwork(&self) -> bool {
        self.fields.is_some_and(|fields| fields[0] & (1 << 26) != 0)
    }

    #[cfg(test)]
    pub(crate) fn update(&self, item: &NowPlaying) -> Option<ControlMessage> {
        self.update_with_artwork(item, None)
    }

    pub(crate) fn update_with_artwork(&self, item: &NowPlaying, artwork: Option<u8>) -> Option<ControlMessage> {
        let [media, playback] = self.fields?;
        let mut groups = Vec::new();
        let mut track = Vec::new();
        let mut state = Vec::new();
        let progress_only = self.last_artwork == artwork && self.last.as_ref().is_some_and(|last| {
            last.title == item.title && last.artist == item.artist && last.album == item.album
                && last.duration_ms == item.duration_ms && last.status == item.status
                && last.package == item.package && last.app == item.app
        });
        if progress_only {
            if self.last.as_ref().is_some_and(|last| last.elapsed_ms.abs_diff(item.elapsed_ms) < 1_000) {
                return None;
            }
        } else {
            if media & 1 != 0 { track.push(Parameter::new(ParameterId(0), item.id())); }
            if media & (1 << 1) != 0 { track.push(Parameter::new(ParameterId(1), text(&item.title))); }
            if media & (1 << 4) != 0 { track.push(Parameter::new(ParameterId(4), item.duration_ms)); }
            if media & (1 << 6) != 0 { track.push(Parameter::new(ParameterId(6), text(&item.album))); }
            if media & (1 << 12) != 0 { track.push(Parameter::new(ParameterId(12), text(&item.artist))); }
            if self.wants_artwork() && let Some(id) = artwork { track.push(Parameter::new(ParameterId(26), id)); }
            if playback & 1 != 0 { state.push(Parameter::new(ParameterId(0), item.status)); }
        }
        if playback & (1 << 1) != 0 {
            state.push(Parameter::new(ParameterId(1), item.elapsed_ms));
        }
        if !progress_only {
            if playback & (1 << 7) != 0 { state.push(Parameter::new(ParameterId(7), text(&item.app))); }
            if playback & (1 << 13) != 0 { state.push(Parameter::new(ParameterId(13), 0u8)); }
            if playback & (1 << 16) != 0 { state.push(Parameter::new(ParameterId(16), text(&item.package))); }
        }
        if !track.is_empty() { groups.push(Parameter::new(ParameterId(0), track)); }
        if !state.is_empty() { groups.push(Parameter::new(ParameterId(1), state)); }
        (!groups.is_empty()).then(|| ControlMessage::new(ControlMessageId::NowPlayingUpdate, groups))
    }

    #[cfg(test)]
    pub(crate) fn sent(&mut self, item: NowPlaying) {
        self.sent_with_artwork(item, None);
    }

    pub(crate) fn sent_with_artwork(&mut self, item: NowPlaying, artwork: Option<u8>) {
        self.last_artwork = artwork;
        self.last = Some(item);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use deku::prelude::*;

    fn start() -> ControlMessage {
        let request = concat!(
            "40400076500000340000000400000004000100040004000400060004000c000400100004001200040015",
            "0004001600040017000400180004001a003c000100040000000400010004000200040003000400040004",
            "0005000400060004000700040008000400090004000a0004000c0004000d00040010",
        );
        let bytes: Vec<_> = (0..request.len()).step_by(2)
            .map(|i| u8::from_str_radix(&request[i..i + 2], 16).unwrap()).collect();
        let (_, mut set) = iap2_proto::ops::control::ControlMessageSet::from_bytes((&bytes, 0)).unwrap();
        assert_eq!(set.messages.len(), 1);
        set.messages.remove(0)
    }

    fn track() -> NowPlaying {
        NowPlaying {
            title: "示例🎵".into(), artist: "Artist".into(), album: "Album".into(), app: "Player".into(),
            package: "example.test".into(), duration_ms: 210_000, elapsed_ms: 17_000, status: 1, artwork: vec![],
        }
    }

    fn group(message: &ControlMessage, id: u16) -> Vec<Parameter> {
        message.parameters.get_param(ParameterId(id)).unwrap()
    }

    #[test]
    fn autokit_subscription_round_trips_utf8_and_big_endian_fields() {
        let mut sub = Subscription::default();
        assert!(sub.update(&track()).is_none());
        assert!(sub.command(&start()));
        let bytes = sub.update(&track()).unwrap().to_bytes().unwrap();
        assert_eq!(&bytes[4..6], &[0x50, 1]);
        let (_, msg) = ControlMessage::from_bytes((&bytes, 0)).unwrap();
        let media = group(&msg, 0);
        assert_eq!(media.get_param::<String>(ParameterId(1)).unwrap(), track().title);
        assert_eq!(media.get_param::<u32>(ParameterId(4)), Some(210_000));
        assert_eq!(media.get_param::<String>(ParameterId(12)).unwrap(), "Artist");
        assert_eq!(media.get_param::<String>(ParameterId(6)).unwrap(), "Album");
        let state = group(&msg, 1);
        assert_eq!(state.get_param::<u8>(ParameterId(0)), Some(1));
        assert_eq!(state.get_param::<u32>(ParameterId(1)), Some(17_000));
        assert_eq!(state.get_param::<String>(ParameterId(7)).unwrap(), "Player");
        assert_eq!(state.get_param::<String>(ParameterId(16)).unwrap(), "example.test");
    }

    #[test]
    fn progress_is_sparse_and_repeat_subscriptions_refresh_the_snapshot() {
        let mut sub = Subscription::default();
        sub.command(&start());
        sub.sent(track());
        let mut next = track();
        next.elapsed_ms += 200;
        assert!(sub.update(&next).is_none());
        next.elapsed_ms += 5_000;
        let tick = sub.update(&next).unwrap();
        assert_eq!(tick.parameters.len(), 1);
        assert_eq!(group(&tick, 1).len(), 1);
        sub.command(&start());
        assert_eq!(sub.update(&next).unwrap().parameters.len(), 2);
        sub.sent(next.clone());
        next.status = 2;
        let paused = sub.update(&next).unwrap();
        assert_eq!(group(&paused, 1).get_param::<u8>(ParameterId(0)), Some(2));
        let clear = sub.update(&NowPlaying::default()).unwrap();
        assert_eq!(group(&clear, 0).get_param::<Vec<u8>>(ParameterId(1)), Some(vec![0]));
        assert_eq!(group(&clear, 1).get_param::<u8>(ParameterId(0)), Some(0));
        sub.command(&ControlMessage::new(ControlMessageId::StopNowPlayingUpdates, vec![]));
        assert!(!sub.active());
        assert!(sub.update(&next).is_none());
    }

    #[test]
    fn fallback_is_replaced_by_explicit_subscription_and_never_overrides_stop() {
        let mut sub = Subscription::default();
        assert!(sub.start_fallback());
        assert!(!sub.start_fallback());
        let implicit = sub.update(&track()).unwrap();
        let media = group(&implicit, 0);
        let state = group(&implicit, 1);
        assert_eq!(media.get_param::<String>(ParameterId(1)).unwrap(), track().title);
        assert_eq!(state.get_param::<u8>(ParameterId(0)), Some(1));

        let start_title_only = ControlMessage::new(ControlMessageId::StartNowPlayingUpdates,
            vec![Parameter::new(ParameterId(0), vec![Parameter::new(ParameterId(1), Vec::<u8>::new())])]);
        assert!(sub.command(&start_title_only));
        assert!(!sub.start_fallback());
        let explicit = sub.update(&track()).unwrap();
        assert_eq!(explicit.parameters.len(), 1);
        assert_eq!(group(&explicit, 0).len(), 1);

        let stop = ControlMessage::new(ControlMessageId::StopNowPlayingUpdates, vec![]);
        sub.command(&stop);
        assert!(!sub.start_fallback());
        assert!(sub.update(&track()).is_none());
        // Stop before the timeout must also suppress an implicit update.
        let mut fresh = Subscription::default();
        fresh.command(&stop);
        assert!(!fresh.start_fallback());
        assert!(fresh.command(&start_title_only));
        assert!(fresh.update(&track()).is_some());
    }

    #[test]
    fn artwork_reference_requires_the_requested_field_and_changes_with_cover() {
        let mut sub = Subscription::default();
        sub.command(&start());
        assert!(sub.wants_artwork());
        let item = track();
        let update = sub.update_with_artwork(&item, Some(0x80)).unwrap();
        assert_eq!(group(&update, 0).get_param::<u8>(ParameterId(26)), Some(0x80));
        sub.sent_with_artwork(item.clone(), Some(0x80));
        assert!(sub.update_with_artwork(&item, Some(0x80)).is_none());
        let update = sub.update_with_artwork(&item, Some(0x81)).unwrap();
        assert_eq!(group(&update, 0).get_param::<u8>(ParameterId(26)), Some(0x81));
        sub.command(&ControlMessage::new(ControlMessageId::StartNowPlayingUpdates,
            vec![Parameter::new(ParameterId(0), vec![Parameter::new(ParameterId(1), Vec::<u8>::new())])]));
        assert!(!sub.wants_artwork());
        let update = sub.update_with_artwork(&item, Some(0x81)).unwrap();
        assert!(group(&update, 0).get_param::<u8>(ParameterId(26)).is_none());
    }

    #[test]
    fn sends_only_requested_attributes_and_bounds_strings() {
        let mut sub = Subscription::default();
        sub.command(&ControlMessage::new(ControlMessageId::StartNowPlayingUpdates,
            vec![Parameter::new(ParameterId(0), vec![Parameter::new(ParameterId(1), Vec::<u8>::new())])]));
        let mut item = track();
        item.title = "a".repeat(191) + "🎵truncated";
        let msg = sub.update(&item).unwrap();
        assert_eq!(msg.parameters.len(), 1);
        assert_eq!(group(&msg, 0).len(), 1);
        assert_eq!(group(&msg, 0)[0].data.len(), 192);
        assert_eq!(text("ok\0ignore"), "ok");
    }
}
