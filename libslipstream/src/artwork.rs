//! A file transfer is scoped to one iAP2 link and advertised with its media-item transfer ID.
use std::time::Duration;
use tokio::time::Instant;

const LIMIT: usize = 128 * 1024;
const RESPONSE: Duration = Duration::from_secs(5);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase {
    AwaitStart,
    Send,
    Paused,
    AwaitComplete,
    Complete,
    Rejected,
}

pub(crate) struct Artwork {
    next_id: u8,
    transfer: Option<Transfer>,
}
struct Transfer {
    id: u8,
    key: u64,
    bytes: Vec<u8>,
    offset: usize,
    phase: Phase,
    deadline: Instant,
}
impl Default for Artwork {
    fn default() -> Self { Self { next_id: 0x80, transfer: None } }
}

impl Artwork {
    // If the current track has no cover, explicitly clear with a zero-byte transfer.
    pub(crate) fn replace(&mut self, key: u64, bytes: &[u8], enabled: bool, version: u8, now: Instant)
        -> (Option<Vec<u8>>, Option<Vec<u8>>)
    {
        let enabled = enabled && matches!(version, 1 | 2) && bytes.len() <= LIMIT;
        // An initial missing image does not need a file transfer. Clear only
        // after previously advertising real artwork on this link.
        if enabled && bytes.is_empty() && self.transfer.is_none() {
            return (None, None);
        }
        if enabled && self.transfer.as_ref().is_some_and(|t| (t.key == key || bytes.is_empty()) && t.bytes == bytes) {
            return (None, None);
        }
        let cancel = self.transfer.take().filter(|t| !matches!(t.phase, Phase::Complete | Phase::Rejected))
            .map(|t| vec![t.id, 2]);
        if !enabled { return (cancel, None) }
        let id = self.next_id;
        self.next_id = if id == 0xff { 0x80 } else { id + 1 };
        let mut setup = vec![id, 4];
        setup.extend_from_slice(&(bytes.len() as u64).to_be_bytes());
        if version == 2 { setup.extend_from_slice(&2u16.to_be_bytes()); }
        self.transfer = Some(Transfer { id, key, bytes: bytes.to_vec(), offset: 0,
            phase: Phase::AwaitStart, deadline: now + RESPONSE });
        (cancel, Some(setup))
    }
    pub(crate) fn reference(&self) -> Option<u8> {
        self.transfer.as_ref().filter(|t| t.phase != Phase::Rejected).map(|t| t.id)
    }
    pub(crate) fn response(&mut self, data: &[u8], now: Instant) -> Option<Vec<u8>> {
        let t = self.transfer.as_mut()?;
        if data.len() != 2 || data[0] != t.id { return None; }
        match data[1] {
            1 if matches!(t.phase, Phase::AwaitStart | Phase::Paused) => t.phase = Phase::Send,
            3 if t.phase == Phase::Send => { t.phase = Phase::Paused; t.deadline = now + RESPONSE;
                return Some(vec![t.id, 3]); }
            5 if t.phase == Phase::AwaitComplete => t.phase = Phase::Complete,
            2 | 6 if !matches!(t.phase, Phase::Complete | Phase::Rejected) => t.phase = Phase::Rejected,
            _ => return None,
        }
        t.deadline = now + RESPONSE;
        None
    }
    pub(crate) fn expire(&mut self, now: Instant) -> Option<Vec<u8>> {
        let t = self.transfer.as_mut()?;
        if !matches!(t.phase, Phase::Complete | Phase::Rejected) && now >= t.deadline {
            t.phase = Phase::Rejected;
            return Some(vec![t.id, 2]);
        }
        None
    }
    pub(crate) fn sending(&self) -> bool {
        self.transfer.as_ref().is_some_and(|t| t.phase == Phase::Send)
    }
    pub(crate) fn chunk(&mut self, capacity: usize, now: Instant) -> Option<Vec<u8>> {
        let t = self.transfer.as_mut()?;
        if t.phase != Phase::Send || capacity < 1 { return None; }
        let end = t.bytes.len().min(t.offset + capacity);
        let mut payload = vec![t.id, (if t.offset == 0 { 0x80 } else { 0 }) | (if end == t.bytes.len() { 0x40 } else { 0 })];
        payload.extend_from_slice(&t.bytes[t.offset..end]);
        t.offset = end;
        t.deadline = now + RESPONSE;
        if end == t.bytes.len() { t.phase = Phase::AwaitComplete; }
        Some(payload)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn versioned_setup_waits_for_matching_start_and_chunks() {
        let now = Instant::now();
        let mut a = Artwork::default();
        assert_eq!(a.replace(42, b"", true, 1, now), (None, None));
        let (_, setup) = a.replace(42, b"abcde", true, 1, now);
        assert_eq!(setup.unwrap(), vec![0x80,4,0,0,0,0,0,0,0,5]);
        assert_eq!(a.reference(), Some(0x80));
        assert!(a.chunk(2,now).is_none());
        let _ = a.response(&[0x81,1],now);
        assert!(a.chunk(2,now).is_none());
        let _ = a.response(&[0x80,1],now);
        assert_eq!(a.chunk(2,now).unwrap(),vec![0x80,0x80,b'a',b'b']);
        assert_eq!(a.response(&[0x80,3],now),Some(vec![0x80,3]));
        assert!(a.chunk(2,now).is_none());
        let _ = a.response(&[0x80,1],now);
        assert_eq!(a.chunk(2,now).unwrap(),vec![0x80,0,b'c',b'd']);
        assert_eq!(a.chunk(2,now).unwrap(),vec![0x80,0x40,b'e']);
        let _ = a.response(&[0x80,5],now);
        assert_eq!(a.replace(42,b"abcde",true,1,now),(None,None));
        let (_,setup) = a.replace(43,b"z",true,2,now);
        assert_eq!(setup.unwrap(),vec![0x81,4,0,0,0,0,0,0,0,1,0,2]);
    }
    #[test]
    fn stale_track_cancel_and_empty_clear() {
        let now = Instant::now();
        let mut a=Artwork::default();
        let _ = a.replace(1,b"a",true,1,now);
        let (cancel,setup)=a.replace(2,b"",true,1,now);
        assert_eq!(cancel,Some(vec![0x80,2]));
        assert!(setup.is_some());
        let _ = a.response(&[0x80,1],now);
        assert!(!a.sending());
        let _ = a.response(&[0x81,1],now);
        assert_eq!(a.chunk(2,now),Some(vec![0x81,0xc0]));
        assert_eq!(a.expire(now+RESPONSE),Some(vec![0x81,2]));
        assert_eq!(a.reference(),None);
        assert_eq!(a.replace(2,b"",true,1,now),(None,None));
        assert_eq!(a.replace(2,b"",false,1,now),(None,None));
    }
}
