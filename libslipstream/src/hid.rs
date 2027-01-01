//! Decodes `hidSendReport`s against the descriptors in `/info`'s `hidDevices` into Android key
//! events. Touch is handled elsewhere.

use std::collections::{BTreeSet, HashMap};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeyEvent {
    pub code: u32,
    pub down: bool,
}

/// Android `KeyEvent` codes.
mod key {
    pub const HOME: u32 = 3;
    pub const BACK: u32 = 4;
    pub const ENDCALL: u32 = 6;
    pub const DPAD_UP: u32 = 19;
    pub const DPAD_DOWN: u32 = 20;
    pub const DPAD_LEFT: u32 = 21;
    pub const DPAD_RIGHT: u32 = 22;
    pub const DPAD_CENTER: u32 = 23;
    pub const HEADSETHOOK: u32 = 79;
    pub const MEDIA_PLAY_PAUSE: u32 = 85;
    pub const MEDIA_STOP: u32 = 86;
    pub const MEDIA_NEXT: u32 = 87;
    pub const MEDIA_PREVIOUS: u32 = 88;
    pub const MEDIA_PLAY: u32 = 126;
    pub const MEDIA_PAUSE: u32 = 127;
    /// Opens the assistant past the profile's mapping.
    pub const ASSIST: u32 = 219;
    pub const VOICE_ASSIST: u32 = 231;
    // Private bridge codes, consumed before Android key injection.
    pub const ROTARY_NEGATIVE: u32 = 65536;
    pub const ROTARY_POSITIVE: u32 = 65537;
    pub const SWIPE_UP: u32 = 65538;
    pub const SWIPE_DOWN: u32 = 65539;
    pub const SWIPE_LEFT: u32 = 65540;
    pub const SWIPE_RIGHT: u32 = 65541;
}

/// For `requestSiri`, which arrives as a command.
pub fn voice_assist(down: bool) -> KeyEvent {
    KeyEvent { code: key::VOICE_ASSIST, down }
}

pub fn assist(down: bool) -> KeyEvent {
    KeyEvent { code: key::ASSIST, down }
}

fn key_for(page: u16, usage: u16) -> Option<u32> {
    Some(match (page, usage) {
        // A knob's press.
        (0x09, 1) => key::DPAD_CENTER,
        (0x01, 0x90) => key::DPAD_UP,
        (0x01, 0x91) => key::DPAD_DOWN,
        (0x01, 0x92) => key::DPAD_RIGHT,
        (0x01, 0x93) => key::DPAD_LEFT,
        // Consumer Voice Command and AC Search.
        (0x0c, 0xcf | 0x221) => key::VOICE_ASSIST,
        (0x0c, 0x223) => key::HOME,
        (0x0c, 0x224) => key::BACK,
        (0x0c, 0xb0) => key::MEDIA_PLAY,
        (0x0c, 0xb1) => key::MEDIA_PAUSE,
        (0x0c, 0xb5) => key::MEDIA_NEXT,
        (0x0c, 0xb6) => key::MEDIA_PREVIOUS,
        (0x0c, 0xb7) => key::MEDIA_STOP,
        (0x0c, 0xcd) => key::MEDIA_PLAY_PAUSE,
        (0x0b, 0x20) => key::HEADSETHOOK,
        (0x0b, 0x26) => key::ENDCALL,
        _ => return None,
    })
}

#[derive(Debug, Clone, PartialEq)]
struct Field {
    page: u16,
    usage: u16,
    bit: usize,
    size: usize,
    relative: bool,
    signed: bool,
    logical_min: i32,
    logical_max: u32,
}

#[derive(Default)]
struct Layout {
    application: Option<(u16, u16)>,
    fields: Vec<Field>,
    numbered: bool,
    media_selector: Option<Vec<Option<u32>>>,
}

impl Layout {
    fn rotary(&self) -> bool {
        // A multi-axis controller with separate X/Y nudges and a relative wheel.
        self.application == Some((1, 8))
            && !self.numbered
            && [0x30, 0x31].iter().all(|&usage| {
                self.fields.iter().any(|f| is_nudge(f) && f.usage == usage)
            })
            && self.fields.iter().any(|f| is_dial(f) && f.signed && f.size == 8)
    }

    fn pad(&self) -> bool {
        // Contact, padding, absolute X/Y. Optional trailing gesture data is not keyboard input.
        self.application == Some((0x0d, 5))
            && !self.numbered
            && matches!(self.fields.as_slice(), [tip, x, y, ..]
                if (tip.page, tip.usage, tip.bit, tip.size) == (0x0d, 0x33, 0, 1)
                && (x.page, x.usage, x.bit, x.size) == (1, 0x30, 8, 16)
                && (y.page, y.usage, y.bit, y.size) == (1, 0x31, 24, 16)
                && !x.relative && !y.relative)
    }
}

pub(crate) fn has_rotary(descriptor: &[u8]) -> bool {
    parse_descriptor(descriptor).rotary()
}

/// Only a recognized navigation pad with bounded zero-based coordinates.
pub(crate) fn navigation_pad(descriptor: &[u8]) -> Option<(u32, u32)> {
    let layout = parse_descriptor(descriptor);
    if !layout.pad() {
        return None;
    }
    let extent = |usage| {
        layout.fields.iter().find(|f| f.page == 1 && f.usage == usage)
            .filter(|f| f.logical_min == 0 && (1..65535).contains(&f.logical_max))
            .map(|f| f.logical_max + 1)
    };
    Some((extent(0x30)?, extent(0x31)?))
}

pub(crate) fn is_touchscreen(descriptor: &[u8]) -> bool {
    let layout = parse_descriptor(descriptor);
    layout.application == Some((0x0d, 4)) && !layout.numbered
}

fn is_nudge(field: &Field) -> bool {
    field.page == 1 && matches!(field.usage, 0x30 | 0x31)
        && field.signed && field.size == 8 && !field.relative
}

fn direction(horizontal: bool, positive: bool) -> u32 {
    match (horizontal, positive) {
        (true, false) => key::DPAD_LEFT,
        (true, true) => key::DPAD_RIGHT,
        (false, false) => key::DPAD_UP,
        (false, true) => key::DPAD_DOWN,
    }
}

fn tap(events: &mut Vec<KeyEvent>, code: u32) {
    events.push(KeyEvent { code, down: true });
    events.push(KeyEvent { code, down: false });
}

#[derive(Debug, Clone)]
enum Controls {
    Buttons,
    Rotary,
    Pad(Contact),
    MediaSelector { codes: Vec<Option<u32>>, active: Option<u32> },
}

#[derive(Debug, Clone)]
pub struct Device {
    pub name: String,
    controls: Controls,
    fields: Vec<Field>,
    /// Previous values, for edge detection.
    last: Vec<i32>,
}

impl Device {
    /// None when no field maps to a key.
    pub fn new(name: &str, descriptor: &[u8]) -> Option<Device> {
        let layout = parse_descriptor(descriptor);
        let rotary = layout.rotary();
        let pad = layout.pad();
        if matches!(layout.application, Some((0x0d, _) | (1, 6 | 7))) && !pad {
            return None;
        }
        let fields: Vec<Field> = layout.fields
            .into_iter()
            .filter(|f| key_for(f.page, f.usage).is_some() || is_dial(f) || stick_keys(f).is_some())
            .collect();
        let controls = if let Some(codes) = layout.media_selector {
            Controls::MediaSelector { codes, active: None }
        } else if pad {
            Controls::Pad(Contact::Idle)
        } else if rotary {
            Controls::Rotary
        } else if !fields.is_empty() {
            Controls::Buttons
        } else {
            return None;
        };
        Some(Device {
            name: name.to_string(),
            controls,
            last: vec![0; fields.len()],
            fields,
        })
    }

    pub(crate) fn navigation_source(&self) -> Option<&'static str> {
        match self.controls {
            Controls::Rotary => Some("knob"),
            Controls::Pad(_) => Some("pad"),
            Controls::MediaSelector { .. } => Some("media"),
            Controls::Buttons => None,
        }
    }

    /// Every key code this device can actually emit, including the private bridge codes.
    pub fn codes(&self) -> impl Iterator<Item = u32> + '_ {
        let codes = match &self.controls {
            Controls::Pad(_) => vec![key::SWIPE_UP, key::SWIPE_DOWN, key::SWIPE_LEFT, key::SWIPE_RIGHT],
            Controls::MediaSelector { codes, .. } => codes.iter().flatten().copied().collect(),
            _ => self.fields.iter().flat_map(|f| {
                if is_dial(f) {
                    if matches!(self.controls, Controls::Rotary) {
                        vec![key::ROTARY_NEGATIVE, key::ROTARY_POSITIVE]
                    } else {
                        vec![key::DPAD_UP, key::DPAD_DOWN]
                    }
                } else if let Some(keys) = stick_keys(f) {
                    keys.to_vec()
                } else {
                    key_for(f.page, f.usage).into_iter().collect()
                }
            }).collect(),
        };
        codes.into_iter()
    }

    pub fn decode(&mut self, report: &[u8]) -> Vec<KeyEvent> {
        self.decode_at(report, 24)
    }

    pub(crate) fn decode_at(&mut self, report: &[u8], threshold: i32) -> Vec<KeyEvent> {
        self.decode_report(report, threshold, &mut Vec::new())
    }

    /// Pulses are ephemeral and must never enter held-state reconciliation.
    pub(crate) fn decode_report(&mut self, report: &[u8], threshold: i32, pulses: &mut Vec<KeyEvent>) -> Vec<KeyEvent> {
        if let Controls::MediaSelector { codes, active } = &mut self.controls {
            let [selector] = *report else { return vec![] };
            let Some(&next) = codes.get(selector as usize) else { return vec![] };
            if *active == next {
                return vec![];
            }
            let mut events = Vec::new();
            if let Some(code) = *active {
                events.push(KeyEvent { code, down: false });
            }
            if let Some(code) = next {
                events.push(KeyEvent { code, down: true });
            }
            *active = next;
            return events;
        }
        if let Controls::Pad(contact) = &mut self.controls {
            let events = swipe(contact, report, threshold);
            pulses.extend_from_slice(&events);
            return events;
        }
        let mut events = Vec::new();
        if self.fields.iter().any(|f| f.bit + f.size > report.len() * 8) {
            return events;
        }
        for (i, field) in self.fields.iter().enumerate() {
            let value = read(report, field);
            if is_dial(field) {
                let first = events.len();
                if matches!(self.controls, Controls::Rotary) {
                    let code = if value > 0 { key::ROTARY_POSITIVE } else { key::ROTARY_NEGATIVE };
                    for _ in 0..value.unsigned_abs().min(8) {
                        tap(&mut events, code);
                    }
                } else if value != 0 {
                    // Some d-pads encode each press as a relative ±127.
                    tap(&mut events, direction(false, value > 0));
                }
                pulses.extend_from_slice(&events[first..]);
            } else if matches!(self.controls, Controls::Rotary) && is_nudge(field) {
                let old = self.last[i];
                if old.signum() != value.signum() {
                    let horizontal = field.usage == 0x30;
                    if old != 0 {
                        events.push(KeyEvent { code: direction(horizontal, old > 0), down: false });
                    }
                    if value != 0 {
                        events.push(KeyEvent { code: direction(horizontal, value > 0), down: true });
                    }
                }
            } else if let Some(keys) = stick_keys(field) {
                let (was, is) = (tilt(field, self.last[i]), tilt(field, value));
                if was != is {
                    events.extend(was.map(|way| KeyEvent { code: keys[way], down: false }));
                    events.extend(is.map(|way| KeyEvent { code: keys[way], down: true }));
                }
            } else if let Some(code) = key_for(field.page, field.usage) {
                let (was, is) = (self.last[i] != 0, value != 0);
                if was != is {
                    events.push(KeyEvent { code, down: is });
                }
            }
            self.last[i] = value;
        }
        events
    }

    /// Snapshot only sustained controls, including aliases across HID fields.
    fn held(&self) -> impl Iterator<Item = u32> + '_ {
        let selector = match &self.controls {
            Controls::MediaSelector { active, .. } => *active,
            _ => None,
        };
        let fields = self.fields.iter().zip(&self.last).filter_map(|(field, &value)| {
            if value == 0 || is_dial(field) { return None; }
            if matches!(self.controls, Controls::Pad(_) | Controls::MediaSelector { .. }) { return None; }
            if matches!(self.controls, Controls::Rotary) && is_nudge(field) {
                Some(direction(field.usage == 0x30, value > 0))
            } else if let Some(keys) = stick_keys(field) {
                tilt(field, value).map(|way| keys[way])
            } else {
                key_for(field.page, field.usage)
            }
        });
        selector.into_iter().chain(fields)
    }
}

/// The physical snapshot and the state admitted to the downstream FIFO are
/// separate. A lost release must be retried without requiring another report.
#[derive(Default)]
pub(crate) struct HeldKeys {
    desired: BTreeSet<u32>,
    admitted: BTreeSet<u32>,
}

impl HeldKeys {
    pub(crate) fn update(&mut self, devices: &HashMap<String, Device>, voice: bool) {
        self.desired = devices.values().flat_map(Device::held).collect();
        if voice { self.desired.insert(key::VOICE_ASSIST); }
    }

    pub(crate) fn next(&self) -> Option<KeyEvent> {
        self.admitted.difference(&self.desired).next().copied().map(|code| KeyEvent { code, down: false })
            .or_else(|| self.desired.difference(&self.admitted).next().copied().map(|code| KeyEvent { code, down: true }))
    }

    pub(crate) fn admit(&mut self, event: KeyEvent) {
        if event.down { self.admitted.insert(event.code); } else { self.admitted.remove(&event.code); }
    }

    pub(crate) fn flush(&mut self, tx: &tokio::sync::mpsc::Sender<KeyEvent>) {
        while let Some(event) = self.next() {
            if tx.try_send(event).is_err() { break; }
            self.admit(event);
        }
    }

    pub(crate) async fn retry(&mut self, tx: &tokio::sync::mpsc::Sender<KeyEvent>) {
        if let Some(edge) = self.next()
            && let Ok(permit) = tx.reserve().await
        {
            permit.send(edge);
            self.admit(edge);
        }
    }

    /// Do not emit a pulse's release for a code physically held by another
    /// device. Pulses are best-effort, atomic per report, and never retried.
    pub(crate) fn pulse(&self, tx: &tokio::sync::mpsc::Sender<KeyEvent>, mut events: Vec<KeyEvent>) -> bool {
        events.retain(|event| !self.admitted.contains(&event.code) && !self.desired.contains(&event.code));
        if events.is_empty() { return true; }
        if let Ok(slots) = tx.try_reserve_many(events.len()) {
            for (slot, event) in slots.zip(events) { slot.send(event); }
            true
        } else { false }
    }
}

#[derive(Debug, Clone, Copy)]
enum Contact {
    Idle,
    Tracking(i32, i32),
    Fired,
}

fn swipe(contact: &mut Contact, report: &[u8], threshold: i32) -> Vec<KeyEvent> {
    let mut events = Vec::new();
    let [status, x0, x1, y0, y1, ..] = *report else { return events };
    if status & 1 == 0 {
        *contact = Contact::Idle;
        return events;
    }
    let x = i32::from(u16::from_le_bytes([x0, x1]));
    let y = i32::from(u16::from_le_bytes([y0, y1]));
    let (dx, dy) = match *contact {
        Contact::Idle => {
            *contact = Contact::Tracking(x, y);
            return events;
        }
        Contact::Tracking(x0, y0) => (x - x0, y - y0),
        Contact::Fired => return events,
    };
    let horizontal = dx.abs() >= dy.abs();
    let delta = if horizontal { dx } else { dy };
    if delta.abs() >= threshold {
        *contact = Contact::Fired;
        let code = match (horizontal, delta > 0) {
            (true, false) => key::SWIPE_LEFT,
            (true, true) => key::SWIPE_RIGHT,
            (false, false) => key::SWIPE_UP,
            (false, true) => key::SWIPE_DOWN,
        };
        tap(&mut events, code);
    }
    events
}

fn is_dial(field: &Field) -> bool {
    field.page == 0x01 && matches!(field.usage, 0x37 | 0x38) && field.relative
}

/// A stick axis's keys, negative first; a touchscreen's axes are unsigned.
fn stick_keys(field: &Field) -> Option<[u32; 2]> {
    if field.relative || field.logical_min >= 0 {
        return None;
    }
    match (field.page, field.usage) {
        (0x01, 0x30) => Some([key::DPAD_LEFT, key::DPAD_RIGHT]),
        (0x01, 0x31) => Some([key::DPAD_UP, key::DPAD_DOWN]),
        _ => None,
    }
}

/// Which of its [`stick_keys`] a stick at `value` holds, from halfway out.
fn tilt(field: &Field, value: i32) -> Option<usize> {
    let held = i64::from(value).abs() * 2 >= i64::from(field.logical_min).abs();
    held.then_some(usize::from(value > 0))
}

/// Keyed by the `uuid` reports carry.
pub fn devices<'a>(
    declared: impl IntoIterator<Item = (&'a str, &'a str, &'a [u8])>,
) -> HashMap<String, Device> {
    declared
        .into_iter()
        .filter_map(|(uuid, name, descriptor)| {
            Device::new(name, descriptor).map(|d| (uuid.to_ascii_lowercase(), d))
        })
        .collect()
}

fn read(report: &[u8], field: &Field) -> i32 {
    let mut value: u32 = 0;
    for i in 0..field.size.min(32) {
        let bit = field.bit + i;
        let Some(byte) = report.get(bit / 8) else { break };
        if byte >> (bit % 8) & 1 != 0 {
            value |= 1 << i;
        }
    }
    if field.logical_min < 0 && field.size > 0 && field.size < 32 && value >> (field.size - 1) & 1 != 0 {
        (value | !0u32 << field.size) as i32
    } else {
        value as i32
    }
}

/// Input fields in report order. Handles only the items buttons, consumer keys and dials use.
fn parse_descriptor(descriptor: &[u8]) -> Layout {
    let mut layout = Layout::default();
    let (mut page, mut logical_min, mut logical_max, mut size, mut count) = (0u16, 0i32, 0u32, 0usize, 0usize);
    let mut usages: Vec<(u16, u16)> = Vec::new();
    let mut usage_range: Option<(u32, u32)> = None;
    let mut bit = 0usize;
    let mut i = 0;
    while i < descriptor.len() {
        let prefix = descriptor[i];
        let len = match prefix & 3 {
            3 => 4,
            n => n as usize,
        };
        let data = descriptor.get(i + 1..i + 1 + len).unwrap_or(&[]);
        i += 1 + len;
        let unsigned = data.iter().rev().fold(0u32, |v, b| v << 8 | *b as u32);
        let signed = match *data {
            [b] => b as i8 as i32,
            [lo, hi] => i16::from_le_bytes([lo, hi]) as i32,
            [_, _, _, _] => unsigned as i32,
            _ => 0,
        };
        match (prefix >> 2 & 3, prefix >> 4) {
            (1, 0) => page = unsigned as u16,
            (1, 1) => logical_min = signed,
            (1, 2) => logical_max = unsigned,
            (1, 7) => size = unsigned as usize,
            (1, 8) => layout.numbered = true,
            (1, 9) => count = unsigned as usize,
            // A 4-byte usage carries its own page.
            (2, 0) if len == 4 => usages.push(((unsigned >> 16) as u16, unsigned as u16)),
            (2, 0) => usages.push((page, unsigned as u16)),
            (2, 1) => usage_range = Some((unsigned, usage_range.map_or(unsigned, |r| r.1))),
            (2, 2) => usage_range = Some((usage_range.map_or(unsigned, |r| r.0), unsigned)),
            // Input.
            (0, 8) => {
                if size > 32 || count > 1024 || layout.fields.len() + count > 1024 {
                    return Layout::default();
                }
                let constant = unsigned & 1 != 0;
                let relative = unsigned & 4 != 0;
                if let Some((min, max)) = usage_range.take() {
                    usages.extend((min..=max).take(count).map(|u| (page, u as u16)));
                }
                // AutoKit Music Control is an eight-bit array selector, not a
                // one-bit variable. Its value indexes the declared usage list.
                if layout.application == Some((0x0c, 1))
                    && !layout.numbered && unsigned & 7 == 0 && bit == 0
                    && size == 8 && count == 1 && logical_min == 0
                    && logical_max < 256 && usages.len() == logical_max as usize + 1
                    && usages.iter().all(|(p, _)| *p == 0x0c)
                {
                    let codes: Vec<_> = usages.iter().map(|&(p, u)| key_for(p, u)).collect();
                    let is_media = |c| matches!(c, key::MEDIA_PLAY_PAUSE | key::MEDIA_NEXT |
                        key::MEDIA_PREVIOUS | key::MEDIA_PLAY | key::MEDIA_PAUSE);
                    if codes.first() == Some(&None)
                        && codes.iter().flatten().copied().any(is_media)
                        && codes.iter().flatten().copied().all(is_media)
                    {
                        layout.media_selector = Some(codes);
                    }
                }
                for n in 0..count {
                    if !constant {
                        let (field_page, usage) = usages
                            .get(n)
                            .or(usages.last())
                            .copied()
                            .unwrap_or((page, 0));
                        layout.fields.push(Field {
                            page: field_page,
                            usage,
                            bit,
                            size,
                            relative,
                            signed: logical_min < 0,
                            logical_min,
                            logical_max,
                        });
                    }
                    bit += size;
                }
                usages.clear();
            }
            (0, tag) => {
                if tag == 10 && unsigned == 1 && layout.application.is_none() {
                    layout.application = usages.first().copied();
                }
                usages.clear();
                usage_range = None;
            }
            _ => {}
        }
    }
    if layout.numbered || bit != 8 {
        layout.media_selector = None;
    }
    layout
}

#[cfg(test)]
mod tests {
    use super::*;

    /// CFMOTO "Knob & Buttons".
    const KNOB: &[u8] = &[
        0x05, 0x01, 0x09, 0x08, 0xa1, 0x01, 0x05, 0x09, 0x09, 0x01, 0x15, 0x00, 0x25, 0x01, 0x75,
        0x01, 0x95, 0x01, 0x81, 0x02, 0x05, 0x0c, 0x0a, 0x24, 0x02, 0x95, 0x01, 0x81, 0x02, 0x95,
        0x06, 0x81, 0x01, 0x05, 0x01, 0x09, 0x37, 0x15, 0x81, 0x25, 0x7f, 0x75, 0x08, 0x95, 0x01,
        0x81, 0x06, 0xc0,
    ];
    /// The AUTO BOX's "Knob & Buttons": select, home and back, a stick, then a dial.
    const STICK: &[u8] = &[
        0x05, 0x01, 0x09, 0x08, 0xa1, 0x01, 0x05, 0x09, 0x09, 0x01, 0x15, 0x00, 0x25, 0x01, 0x75,
        0x01, 0x95, 0x01, 0x81, 0x02, 0x05, 0x0c, 0x0a, 0x23, 0x02, 0x0a, 0x24, 0x02, 0x95, 0x02,
        0x81, 0x02, 0x95, 0x05, 0x81, 0x01, 0x05, 0x01, 0x09, 0x01, 0xa1, 0x00, 0x09, 0x30, 0x09,
        0x31, 0x15, 0x81, 0x25, 0x7f, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02, 0xc0, 0x09, 0x38, 0x15,
        0x81, 0x25, 0x7f, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06, 0xc0,
    ];
    /// CFMOTO "Media Buttons".
    const MEDIA: &[u8] = &[
        0x05, 0x0c, 0x09, 0x01, 0xa1, 0x01, 0x15, 0x00, 0x25, 0x01, 0x09, 0xb0, 0x09, 0xb1, 0x09,
        0xb5, 0x09, 0xb6, 0x09, 0xcd, 0x95, 0x05, 0x75, 0x01, 0x81, 0x02, 0x95, 0x03, 0x75, 0x01,
        0x81, 0x01, 0xc0,
    ];
    const TOUCH: &[u8] = &[
        0x05, 0x0d, 0x09, 0x04, 0xa1, 0x01, 0x05, 0x0d, 0x09, 0x22, 0xa1, 0x02, 0x05, 0x0d, 0x09,
        0x33, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02, 0x75, 0x07, 0x95, 0x01,
        0x81, 0x01, 0x05, 0x01, 0x09, 0x30, 0x15, 0x00, 0x26, 0x20, 0x03, 0x75, 0x10, 0x95, 0x01,
        0x81, 0x02, 0x09, 0x31, 0x15, 0x00, 0x26, 0x00, 0x05, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02,
        0xc0, 0xc0,
    ];

    // AutoKit multi-axis controller and digitizers. Reports below are synthetic.
    const AUTO_KNOB: &[u8] = &[
        0x05, 0x01, 0x09, 0x08, 0xa1, 0x01, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x05, 0x09, 0x09,
        0x01, 0x95, 0x01, 0x81, 0x02, 0x05, 0x0c, 0x0a, 0x23, 0x02, 0x0a, 0x24, 0x02, 0x95, 0x02,
        0x81, 0x02, 0x95, 0x05, 0x81, 0x01, 0x05, 0x01, 0x09, 0x01, 0xa1, 0x00, 0x09, 0x30, 0x09,
        0x31, 0x15, 0x81, 0x25, 0x7f, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02, 0xc0, 0x09, 0x38, 0x15,
        0x81, 0x25, 0x7f, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06, 0xc0,
    ];
    const AUTO_PAD: &[u8] = &[
        0x05, 0x0d, 0x09, 0x05, 0xa1, 0x01, 0x05, 0x0d, 0x09, 0x22, 0xa1, 0x02, 0x05, 0x0d, 0x09,
        0x33, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02, 0x75, 0x07, 0x95, 0x01,
        0x81, 0x01, 0x05, 0x01, 0x09, 0x30, 0x15, 0x00, 0x26, 0xec, 0x00, 0x35, 0x00, 0x46, 0x28,
        0x00, 0x55, 0x0f, 0x65, 0x11, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02, 0x09, 0x31, 0x15, 0x00,
        0x26, 0x62, 0x01, 0x35, 0x00, 0x46, 0x3c, 0x00, 0x55, 0x0f, 0x65, 0x11, 0x75, 0x10, 0x95,
        0x01, 0x81, 0x02, 0xc0, 0x05, 0x0d, 0x09, 0x24, 0xa1, 0x02, 0x05, 0x0d, 0x09, 0x63, 0x75,
        0x20, 0x95, 0x01, 0x82, 0x02, 0x01, 0x09, 0x65, 0x09, 0x62, 0x75, 0x08, 0x95, 0x02, 0x81,
        0x02, 0x09, 0x61, 0x15, 0x00, 0x25, 0x64, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, 0xc0, 0x05,
        0x0d, 0x09, 0x24, 0xa1, 0x02, 0x05, 0x0d, 0x09, 0x63, 0x75, 0x20, 0x95, 0x01, 0x82, 0x02,
        0x01, 0x09, 0x65, 0x09, 0x62, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02, 0x09, 0x61, 0x15, 0x00,
        0x25, 0x64, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, 0xc0, 0xc0,
    ];
    const AUTO_SCREEN: &[u8] = &[
        0x05, 0x0d, 0x09, 0x04, 0xa1, 0x01, 0x05, 0x0d, 0x09, 0x22, 0xa1, 0x02, 0x05, 0x0d, 0x09,
        0x38, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, 0x09, 0x33, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01,
        0x95, 0x01, 0x81, 0x02, 0x75, 0x07, 0x95, 0x01, 0x81, 0x01, 0x05, 0x01, 0x09, 0x30, 0x15,
        0x00, 0x26, 0xff, 0x7f, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02, 0x09, 0x31, 0x15, 0x00, 0x26,
        0xff, 0x7f, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02, 0xc0, 0x05, 0x0d, 0x09, 0x22, 0xa1, 0x02,
        0x05, 0x0d, 0x09, 0x38, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02, 0x09, 0x33, 0x15, 0x00, 0x25,
        0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02, 0x75, 0x07, 0x95, 0x01, 0x81, 0x01, 0x05, 0x01,
        0x09, 0x30, 0x15, 0x00, 0x26, 0xff, 0x7f, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02, 0x09, 0x31,
        0x15, 0x00, 0x26, 0xff, 0x7f, 0x75, 0x10, 0x95, 0x01, 0x81, 0x02, 0xc0, 0xc0,
    ];
    const AUTO_MEDIA: &[u8] = &[
        0x05, 0x0c, 0x09, 0x01, 0xa1, 0x01, 0x15, 0x00, 0x25, 0x06, 0x05, 0x0c, 0x0a, 0x00, 0x00,
        0x0a, 0x00, 0x00, 0x0a, 0xb0, 0x00, 0x0a, 0xb1, 0x00, 0x0a, 0xcd, 0x00, 0x0a, 0xb5, 0x00,
        0x0a, 0xb6, 0x00, 0x75, 0x08, 0x95, 0x01, 0x81, 0x00, 0xc0,
    ];
    const AUTO_PHONE: &[u8] = &[
        0x05, 0x0b, 0x09, 0x01, 0xa1, 0x01, 0x15, 0x00, 0x25, 0x0f, 0x05, 0x0b, 0x09, 0x00, 0x09,
        0x20, 0x09, 0x21, 0x09, 0x26, 0x09, 0xb0, 0x09, 0xb1, 0x09, 0xb2, 0x09, 0xb3, 0x09, 0xb4,
        0x09, 0xb5, 0x09, 0xb6, 0x09, 0xb7, 0x09, 0xb8, 0x09, 0xb9, 0x09, 0xba, 0x09, 0xbb, 0x75,
        0x08, 0x95, 0x01, 0x81, 0x00, 0xc0,
    ];

    fn press(code: u32) -> KeyEvent {
        KeyEvent { code, down: true }
    }

    fn release(code: u32) -> KeyEvent {
        KeyEvent { code, down: false }
    }

    #[tokio::test]
    async fn lost_release_retries_when_capacity_returns_without_another_report() {
        for (name, descriptor, down, neutral, code) in [
            ("Music Control", AUTO_MEDIA, &[5][..], &[0][..], 87),
            ("My Knob", AUTO_KNOB, &[1, 0, 0, 0][..], &[0; 4][..], 23),
        ] {
            let mut devices = devices([("id", name, descriptor)]);
            let mut held = HeldKeys::default();
            let (tx, mut rx) = tokio::sync::mpsc::channel(1);
            devices.get_mut("id").unwrap().decode(down);
            held.update(&devices, false);
            held.flush(&tx); // queue contains the down edge
            assert_eq!(devices.get_mut("id").unwrap().decode(neutral), [release(code)]);
            held.update(&devices, false);
            held.flush(&tx); // full; keep desired release pending
            assert_eq!(held.next(), Some(release(code)));
            assert!(devices.get_mut("id").unwrap().decode(neutral).is_empty());
            assert_eq!(rx.recv().await, Some(press(code)));
            held.retry(&tx).await; // the event loop's capacity branch, no new HID input
            assert_eq!(rx.recv().await, Some(release(code)));
            assert!(held.next().is_none());
        }
    }

    #[tokio::test]
    async fn cancelled_capacity_wait_does_not_admit_or_replay_stale_press() {
        let mut devices = devices([("knob", "My Knob", AUTO_KNOB)]);
        let mut held = HeldKeys::default();
        let (tx, mut rx) = tokio::sync::mpsc::channel(1);
        tx.try_send(press(87)).unwrap();
        devices.get_mut("knob").unwrap().decode(&[1, 0, 0, 0]);
        held.update(&devices, false);
        // A newer report can win select while we are waiting for queue capacity.
        assert!(tokio::time::timeout(std::time::Duration::from_millis(1), held.retry(&tx)).await.is_err());
        assert_eq!(held.next(), Some(press(23)));
        devices.get_mut("knob").unwrap().decode(&[0; 4]);
        held.update(&devices, false);
        assert!(held.next().is_none());
        assert_eq!(rx.recv().await, Some(press(87)));
        held.flush(&tx);
        assert!(rx.try_recv().is_err());
    }

    #[tokio::test]
    async fn mixed_pulses_are_atomic_and_never_replayed_while_aliases_stay_held() {
        let mut devices = devices([("one", "My Knob", AUTO_KNOB), ("two", "My Knob", AUTO_KNOB)]);
        let mut held = HeldKeys::default();
        let (tx, mut rx) = tokio::sync::mpsc::channel(2);
        let mut pulses = Vec::new();
        devices.get_mut("one").unwrap().decode_report(&[1, 0, 0, 1], 24, &mut pulses);
        held.update(&devices, false);
        held.flush(&tx); // 1 free slot is insufficient for a rotary tap
        assert!(!held.pulse(&tx, pulses));
        devices.get_mut("two").unwrap().decode(&[1, 0, 0, 0]);
        devices.get_mut("one").unwrap().decode(&[0; 4]);
        held.update(&devices, false); // other device still holds select
        held.flush(&tx);
        assert_eq!(rx.recv().await, Some(press(23)));
        assert!(rx.try_recv().is_err()); // no false release or replayed pulse
        devices.get_mut("two").unwrap().decode(&[0; 4]);
        held.update(&devices, false);
        held.flush(&tx);
        assert_eq!(rx.recv().await, Some(release(23)));
        let mut pulses = Vec::new();
        devices.get_mut("one").unwrap().decode_report(&[0, 0, 0, 1], 24, &mut pulses);
        assert!(held.pulse(&tx, pulses));
        assert_eq!(rx.recv().await, Some(press(65537)));
        assert_eq!(rx.recv().await, Some(release(65537)));
    }

    #[test]
    fn only_the_digitizer_screen_accepts_direct_touches() {
        for descriptor in [AUTO_PAD, AUTO_KNOB, AUTO_MEDIA, AUTO_PHONE, KNOB, MEDIA, &[]] {
            assert!(!is_touchscreen(descriptor));
        }
        assert!(is_touchscreen(TOUCH));
        assert!(is_touchscreen(AUTO_SCREEN));
        assert!(Device::new("TouchPad", AUTO_SCREEN).is_none());
        assert!(has_rotary(AUTO_KNOB));
        assert!(!has_rotary(KNOB));
        assert!(!has_rotary(AUTO_PAD));
        assert!(!has_rotary(AUTO_SCREEN));
        assert_eq!(navigation_pad(AUTO_PAD), Some((237, 355)));
        assert_eq!(navigation_pad(AUTO_SCREEN), None);
        assert_eq!(navigation_pad(AUTO_KNOB), None);
        assert_eq!(navigation_pad(AUTO_MEDIA), None);
        assert_eq!(navigation_pad(&[]), None);
    }

    #[test]
    fn autokit_media_array_decodes_selector_edges_without_affecting_the_knob() {
        let mut media = Device::new("Music Control", AUTO_MEDIA).unwrap();
        assert_eq!(media.navigation_source(), Some("media"));
        assert!(media.decode(&[0]).is_empty());
        assert_eq!(media.decode(&[5]), [press(key::MEDIA_NEXT)]);
        assert!(media.decode(&[5]).is_empty());
        assert!(media.decode(&[]).is_empty());
        assert!(media.decode(&[0, 0]).is_empty());
        assert!(media.decode(&[7]).is_empty());
        assert_eq!(media.decode(&[6]), [release(key::MEDIA_NEXT), press(key::MEDIA_PREVIOUS)]);
        assert_eq!(media.decode(&[0]), [release(key::MEDIA_PREVIOUS)]);
        for (selector, code) in [(2, key::MEDIA_PLAY), (3, key::MEDIA_PAUSE), (4, key::MEDIA_PLAY_PAUSE)] {
            assert_eq!(media.decode(&[selector]), [press(code)]);
            assert_eq!(media.decode(&[1]), [release(code)]);
        }
        assert!(Device::new("PhoneControl", AUTO_PHONE).is_none());
        let mut knob = Device::new("My Knob", AUTO_KNOB).unwrap();
        assert_eq!(knob.decode(&[0, 0, 0, 1]), [press(key::ROTARY_POSITIVE), release(key::ROTARY_POSITIVE)]);
    }

    #[test]
    fn knob_buttons_and_signed_nudges_are_held_until_neutral() {
        let mut knob = Device::new("My Knob", AUTO_KNOB).unwrap();
        for (report, code) in [
            ([1, 0, 0, 0], 23),
            ([2, 0, 0, 0], 3),
            ([4, 0, 0, 0], 4),
            ([0, 0xff, 0, 0], 21),
            ([0, 0x7f, 0, 0], 22),
            ([0, 0, 0x81, 0], 19),
            ([0, 0, 1, 0], 20),
        ] {
            assert_eq!(knob.decode(&report), [press(code)]);
            assert!(knob.decode(&report).is_empty());
            assert!(knob.decode(&[0, 0, 0]).is_empty());
            assert_eq!(knob.decode(&[0; 4]), [release(code)]);
        }
        assert_eq!(knob.decode(&[0, 1, 0, 0]), [press(22)]);
        assert!(knob.decode(&[0, 127, 0, 0]).is_empty());
        assert_eq!(knob.decode(&[0, 255, 0, 0]), [release(22), press(21)]);
    }

    #[test]
    fn wheel_steps_can_repeat_without_releasing_a_held_button() {
        let mut knobs = devices([("aBC", "Knob", AUTO_KNOB)]);
        let knob = knobs.get_mut("abc").unwrap();
        assert_eq!(knob.decode(&[1, 0, 0, 0]), [press(23)]);
        for _ in 0..2 {
            assert_eq!(knob.decode(&[1, 0, 0, 2]), [press(65537), release(65537), press(65537), release(65537)]);
        }
        assert_eq!(knob.decode(&[1, 0, 0, 255]), [press(65536), release(65536)]);
        assert_eq!(knob.decode(&[1, 0, 0, 127]).len(), 16);
        assert_eq!(knob.decode(&[0; 4]), [release(23)]);
    }

    #[test]
    fn pad_swipes_are_distinct_from_nudges_and_ignore_jitter_and_lift() {
        let mut pad = Device::new("TouchPad", AUTO_PAD).unwrap();
        for (x, y, code) in [(100, 70, 65538), (99, 130, 65539), (70, 101, 65540), (130, 100, 65541)] {
            let mut report = [0u8; 19];
            report[..5].copy_from_slice(&[1, 100, 0, 100, 0]);
            assert!(pad.decode(&report).is_empty());
            assert!(pad.decode(&[1, 103, 0, 105, 0]).is_empty());
            report[..5].copy_from_slice(&[1, x, 0, y, 0]);
            assert_eq!(pad.decode(&report), [press(code), release(code)]);
            assert!(pad.decode(&report).is_empty());
            assert!(pad.decode(&[0; 19]).is_empty());
        }
        assert!(pad.decode(&[1, 0, 0, 0, 0]).is_empty());
        assert_eq!(pad.decode(&[1, 0, 0, 0x62, 1]), [press(65539), release(65539)]);
        assert!(pad.decode(&[1, 230, 0, 0, 0]).is_empty());
    }

    #[test]
    fn a_contact_can_fire_only_once_even_if_sensitivity_changes() {
        let mut pad = Device::new("TouchPad", AUTO_PAD).unwrap();
        for threshold in [12, 24, 40] {
            assert!(pad.decode_at(&[1, 0, 0, 0, 0], threshold).is_empty());
            assert!(pad.decode_at(&[1, threshold as u8 - 1, 0, 0, 0], threshold).is_empty());
            assert_eq!(pad.decode_at(&[1, threshold as u8, 0, 0, 0], threshold),
                [press(65541), release(65541)]);
            assert!(pad.decode_at(&[1, 0, 0, 250, 0], 12).is_empty());
            assert!(pad.decode(&[0; 19]).is_empty());
        }
    }

    #[test]
    fn voice_command_has_a_release_and_is_not_a_call_key() {
        let descriptor = [0x05,0x0c,0x09,1,0xa1,1,0x09,0xcf,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,0xc0];
        let mut voice = Device::new("Voice", &descriptor).unwrap();
        assert_eq!(voice.decode(&[1]), [voice_assist(true)]);
        assert!(voice.decode(&[1]).is_empty());
        assert_eq!(voice.decode(&[0]), [voice_assist(false)]);
    }

    #[test]
    fn touchscreen_has_no_keys() {
        assert!(Device::new("Touch Screen", TOUCH).is_none());
    }

    #[test]
    fn a_device_lists_the_keys_it_can_send() {
        let knob = Device::new("Knob & Buttons", KNOB).unwrap();
        assert_eq!(
            knob.codes().collect::<Vec<_>>(),
            vec![key::DPAD_CENTER, key::BACK, key::DPAD_UP, key::DPAD_DOWN]
        );
    }

    #[test]
    fn declaration_includes_actual_autokit_codes() {
        let knob = Device::new("My Knob", AUTO_KNOB).unwrap();
        assert_eq!(knob.codes().collect::<Vec<_>>(), [
            key::DPAD_CENTER, key::HOME, key::BACK,
            key::DPAD_LEFT, key::DPAD_RIGHT, key::DPAD_UP, key::DPAD_DOWN,
            key::ROTARY_NEGATIVE, key::ROTARY_POSITIVE,
        ]);
        let pad = Device::new("TouchPad", AUTO_PAD).unwrap();
        assert_eq!(pad.codes().collect::<Vec<_>>(), [
            key::SWIPE_UP, key::SWIPE_DOWN, key::SWIPE_LEFT, key::SWIPE_RIGHT,
        ]);
        let media = Device::new("Music Control", AUTO_MEDIA).unwrap();
        assert_eq!(media.codes().collect::<Vec<_>>(), [
            key::MEDIA_PLAY, key::MEDIA_PAUSE, key::MEDIA_PLAY_PAUSE, key::MEDIA_NEXT, key::MEDIA_PREVIOUS,
        ]);
    }

    #[test]
    fn knob_press_and_back_go_down_and_up() {
        let mut knob = Device::new("Knob & Buttons", KNOB).unwrap();
        assert_eq!(knob.decode(&[0b01, 0]), vec![KeyEvent { code: key::DPAD_CENTER, down: true }]);
        assert_eq!(knob.decode(&[0b00, 0]), vec![KeyEvent { code: key::DPAD_CENTER, down: false }]);
        assert_eq!(knob.decode(&[0b10, 0]), vec![KeyEvent { code: key::BACK, down: true }]);
    }

    #[test]
    fn dial_steps_once_either_way() {
        let mut knob = Device::new("Knob & Buttons", KNOB).unwrap();
        assert_eq!(
            knob.decode(&[0, 127]),
            vec![
                KeyEvent { code: key::DPAD_DOWN, down: true },
                KeyEvent { code: key::DPAD_DOWN, down: false },
            ]
        );
        assert_eq!(knob.decode(&[0, 0]), vec![]);
        assert_eq!(
            knob.decode(&[0, 129]),
            vec![
                KeyEvent { code: key::DPAD_UP, down: true },
                KeyEvent { code: key::DPAD_UP, down: false },
            ]
        );
    }

    #[test]
    fn a_stick_holds_an_arrow_until_it_leaves_it() {
        let mut descriptor = STICK.to_vec();
        descriptor[3] = 0x04; // generic joystick, not the multi-axis rotary application
        let mut stick = Device::new("Joystick", &descriptor).unwrap();
        assert_eq!(
            stick.codes().collect::<Vec<_>>(),
            vec![
                key::DPAD_CENTER,
                key::HOME,
                key::BACK,
                key::DPAD_LEFT,
                key::DPAD_RIGHT,
                key::DPAD_UP,
                key::DPAD_DOWN,
                key::DPAD_UP,
                key::DPAD_DOWN,
            ]
        );
        assert_eq!(stick.decode(&[0, 20, 0, 0]), vec![]);
        assert_eq!(stick.held().count(), 0);
        assert_eq!(
            stick.decode(&[0, 127, 0, 0]),
            vec![KeyEvent { code: key::DPAD_RIGHT, down: true }]
        );
        assert_eq!(stick.decode(&[0, 127, 0, 0]), vec![]);
        assert_eq!(stick.held().collect::<Vec<_>>(), [key::DPAD_RIGHT]);
        assert_eq!(
            stick.decode(&[0, 129, 0, 0]),
            vec![
                KeyEvent { code: key::DPAD_RIGHT, down: false },
                KeyEvent { code: key::DPAD_LEFT, down: true },
            ]
        );
        assert_eq!(
            stick.decode(&[0, 0, 129, 0]),
            vec![
                KeyEvent { code: key::DPAD_LEFT, down: false },
                KeyEvent { code: key::DPAD_UP, down: true },
            ]
        );
        assert_eq!(
            stick.decode(&[0, 0, 0, 0]),
            vec![KeyEvent { code: key::DPAD_UP, down: false }]
        );
    }

    #[test]
    fn media_keys_by_bit() {
        let mut media = Device::new("Media Buttons", MEDIA).unwrap();
        assert_eq!(media.decode(&[0b100]), vec![KeyEvent { code: key::MEDIA_NEXT, down: true }]);
        assert_eq!(media.decode(&[0]), vec![KeyEvent { code: key::MEDIA_NEXT, down: false }]);
    }
}
