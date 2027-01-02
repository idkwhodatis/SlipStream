//! iAP2 carried in `iAPSendMessage` commands on the AirPlay control channel, where the session
//! moves once AirPlay is up and the accessory drops RFCOMM.
//!
//! A plain byte stream: messages don't align with iAP2 frames, so `Iap2` re-frames it as it does
//! over RFCOMM.

use catplay_carplay::carplay_tx::{AirPlayTransmitter, AirPlayTransmitterProxyRef};
use catplay_carplay::msg::{Command, CommandIApSendMessage};
use deku::prelude::*;
use iap2_proto::iap2::Iap2;
use iap2_proto::ops::control::ControlMessageSet;
use iap2_proto::packet::ControlByte;
use crate::now_playing::{NowPlaying, Subscription};
use crate::artwork::Artwork;
use iap2_proto::stream::SessionType;
use iap2_proto::packet::Packet;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt, DuplexStream};
use tokio::sync::{mpsc, watch, Notify};

const SEND_TIMEOUT: Duration = Duration::from_secs(5);

/// Large enough never to backpressure the AirPlay event loop.
const PIPE_CAPACITY: usize = 64 * 1024;

pub type TunnelStream = DuplexStream;

/// Incoming `iAPSendMessage` payloads go to [`Tunnel::deliver`].
pub fn open(tx: AirPlayTransmitterProxyRef) -> (TunnelStream, Tunnel) {
    let (ours, theirs) = tokio::io::duplex(PIPE_CAPACITY);
    let (inbound_tx, inbound_rx) = mpsc::channel::<Vec<u8>>(64);
    let used = Arc::new(Notify::new());
    tokio::spawn(pump(theirs, inbound_rx, tx));
    (
        ours,
        Tunnel {
            inbound: inbound_tx,
            used,
        },
    )
}

#[derive(Clone)]
pub struct Tunnel {
    inbound: mpsc::Sender<Vec<u8>>,
    used: Arc<Notify>,
}

impl Tunnel {
    /// Fires on the accessory's first message. Accessories don't advertise the tunnel, so a link
    /// started before then waits for a SYN that never comes.
    pub fn when_used(&self) -> Arc<Notify> {
        self.used.clone()
    }

    /// Drops when full rather than block the AirPlay command handler; the link layer retransmits.
    pub fn deliver(&self, data: Vec<u8>) {
        self.used.notify_one();
        if self.inbound.try_send(data).is_err() {
            tracing::warn!("iAP2 tunnel inbound full; dropping a frame");
        }
    }
}

async fn pump(
    mut pipe: DuplexStream,
    mut inbound: mpsc::Receiver<Vec<u8>>,
    tx: AirPlayTransmitterProxyRef,
) {
    let mut out = vec![0u8; 4096];
    loop {
        tokio::select! {
            read = pipe.read(&mut out) => match read {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    let cmd = Command::IApSendMessage(CommandIApSendMessage {
                        data: out[..n].to_vec().into(),
                    });
                    match tx.send_command_noresp(&cmd, SEND_TIMEOUT) {
                        Ok(_) => tracing::trace!(bytes = n, "iAP2 tunnel -> accessory"),
                        Err(e) => {
                            tracing::warn!(?e, "iAP2 tunnel send failed; closing");
                            break;
                        }
                    }
                }
            },
            frame = inbound.recv() => match frame {
                None => break,
                Some(data) => {
                    tracing::trace!(bytes = data.len(), "iAP2 tunnel <- accessory");
                    if pipe.write_all(&data).await.is_err() {
                        break;
                    }
                }
            },
        }
    }
    tracing::debug!("iAP2 tunnel closed");
}

pub async fn start_session(
    stream: TunnelStream,
    used: Arc<Notify>,
) -> eyre::Result<Iap2<TunnelStream>> {
    used.notified().await;
    tracing::info!("Accessory used the iAP tunnel; bringing iAP2 up over it");
    let iap2 = Iap2::start(stream).await?;
    tracing::info!("iAP2 tunnel link established");
    Ok(iap2)
}

/// Drives the link layer for the AirPlay session's life.
pub async fn run<S>(iap2: Iap2<S>)
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send,
{
    run_with_metadata(iap2, watch::channel(None).1, false).await;
}

pub(crate) async fn run_with_metadata<S>(
    iap2: Iap2<S>,
    mut playing: watch::Receiver<Option<NowPlaying>>,
    allow_fallback: bool,
) where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send,
{
    let control = iap2.control_session_id().await.ok();
    let file = iap2.session_table.lock().await.find_type(SessionType::FileTransfer)
        .filter(|entry| matches!(entry.version, 1 | 2)).cloned();
    let mut artwork = Artwork::default();
    let mut subscription = Subscription::default();
    let mut connected = true;
    let mut last_update_log = None;
    let mut queued_updates = 0u64;
    let mut fallback_pending = allow_fallback;
    // Let an ordinary subscription arrive first; the captured AutoKit request was ~1s after SYN.
    let fallback_at = tokio::time::Instant::now() + Duration::from_secs(3);
    tracing::info!(allow_fallback, ?control, file_session = ?file.as_ref().map(|f| f.id), "iAP2 Now Playing route ready");
    loop {
        let mut publish = false;
        let mut file_reply = None;
        // A paused track may not publish any more metadata updates. Schedule a
        // bounded retry even when the optional file transfer is idle.
        let retry_at = artwork.retry_at().filter(|_| connected && control.is_some()
            && subscription.wants_artwork() && playing.borrow().is_some());
        tokio::select! {
            biased;
            received = iap2.receive_packet() => match received {
                Ok(packet) => {
                    if packet.header.control.syn {
                        tracing::warn!("Accessory re-sent SYN on the tunnel; ending");
                        return;
                    }
                    if Some(packet.header.session_id) == control
                        && let Ok((_, set)) = ControlMessageSet::from_bytes((&packet.payload, 0))
                    {
                        for msg in set.messages {
                            tracing::info!(id = ?msg.message_id, params = msg.parameters.len(),
                                "iAP2 tunnel: control message");
                            publish |= subscription.command(&msg);
                        }
                    } else if file.as_ref().is_some_and(|entry| entry.id == packet.header.session_id) {
                        let before = artwork.reference();
                        tracing::debug!(opcode = ?packet.payload.get(1), "iAP2 artwork peer response");
                        file_reply = artwork.response(&packet.payload, tokio::time::Instant::now());
                        publish |= before != artwork.reference();
                    } else {
                        tracing::debug!(bytes = packet.payload.len(), "iAP2 tunnel: unhandled data");
                    }
                }
                Err(e) => {
                    tracing::warn!(?e, "iAP2 tunnel link ended");
                    return;
                }
            },
            () = tokio::time::sleep_until(fallback_at), if fallback_pending => {
                fallback_pending = false;
                if subscription.start_fallback() {
                    tracing::info!("AutoKit declared Now Playing support but did not renew its subscription; sending compatibility updates");
                    publish = true;
                }
            }
            changed = playing.changed(), if connected && subscription.active() => {
                connected = changed.is_ok();
                publish = connected;
            }
            // Transmitting must stay outside the select; it isn't cancellation-safe.
            () = iap2.wait_for_link_work() => {},
            () = async { tokio::time::sleep_until(retry_at.unwrap()).await }, if retry_at.is_some() => { publish = true; },
            () = tokio::time::sleep(Duration::from_millis(20)), if artwork.sending() => {}
        }
        let now = tokio::time::Instant::now();
        let timeout = artwork.expire(now);
        publish |= timeout.is_some() || retry_at.is_some_and(|deadline| now >= deadline);
        if let Some(entry) = &file {
            for reply in [file_reply, timeout].into_iter().flatten() {
                if let Err(e) = iap2.send_packet(ControlByte::with_ack(), entry.id, reply).await {
                    tracing::warn!(?e, "iAP2 artwork control failed");
                    return;
                }
            }
            if !subscription.wants_artwork() {
                let (cancel, _) = artwork.replace(0, &[], false, entry.version, now);
                if let Some(cancel) = cancel
                    && let Err(e) = iap2.send_packet(ControlByte::with_ack(), entry.id, cancel).await
                {
                    tracing::warn!(?e, "iAP2 artwork cancellation failed");
                    return;
                }
            }
        }
        if publish && connected && let Some(sid) = control {
            let snapshot = playing.borrow_and_update().clone();
            if let Some(item) = snapshot {
                let mut setup = None;
                if let Some(entry) = &file {
                    let (cancel, next) = artwork.replace(item.id(), &item.artwork,
                        subscription.wants_artwork(), entry.version, now);
                    setup = next;
                    if let Some(cancel) = cancel
                        && let Err(e) = iap2.send_packet(ControlByte::with_ack(), entry.id, cancel).await
                    {
                        tracing::warn!(?e, "iAP2 artwork cancellation failed");
                        return;
                    }
                }
                let reference = artwork.reference();
                if let Some(update) = subscription.update_with_artwork(&item, reference) {
                    match update.to_bytes() {
                        Ok(bytes) => {
                            let status = item.status;
                            let groups = update.parameters.len();
                            match iap2.send_packet(ControlByte::with_ack(), sid, bytes).await {
                                Ok(()) => {
                                    queued_updates += 1;
                                    let identity = (item.id(), status, reference);
                                    if last_update_log.is_none_or(|(previous, at)| {
                                        previous != identity || now - at >= Duration::from_secs(30)
                                    }) {
                                        tracing::info!(status, groups, queued_updates, has_title = !item.title.is_empty(), "iAP2 NowPlayingUpdate queued");
                                        last_update_log = Some((identity, now));
                                        queued_updates = 0;
                                    }
                                    subscription.sent_with_artwork(item, reference);
                                    if let (Some(entry), Some(setup)) = (&file, setup) {
                                        tracing::info!(version=entry.version, "iAP2 artwork setup");
                                        if let Err(e) = iap2.send_packet(ControlByte::with_ack(), entry.id, setup).await {
                                            tracing::warn!(?e, "iAP2 artwork setup failed");
                                            return;
                                        }
                                    }
                                }
                                Err(e) => tracing::warn!(?e, "iAP2 NowPlayingUpdate failed"),
                            }
                        }
                        Err(e) => tracing::warn!(?e, "Could not encode iAP2 NowPlayingUpdate"),
                    }
            }
        }
        }
        if let Err(e) = iap2.maintain().await {
            tracing::warn!(?e, "iAP2 tunnel maintenance failed");
            return;
        }
        // One optional chunk per turn, never queued behind a full iAP2 send window.
        if let Some(entry) = &file && artwork.sending() && iap2.can_send_now().await {
            let max = iap2.link.lock().await.params.max_length as usize;
            let capacity = max.saturating_sub(Packet::wire_len(2)).min(2000);
            if let Some(payload) = artwork.chunk(capacity, tokio::time::Instant::now())
                && let Err(e) = iap2.send_packet(ControlByte::with_ack(), entry.id, payload).await
            {
                tracing::warn!(?e, "iAP2 artwork data failed");
                return;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use iap2_proto::ops::control::{ControlMessage, ControlMessageId, GetParam, Parameter, ParameterId};
    use iap2_proto::packet::{Frame, Packet};

    // A real negotiated iAP2 control link, rather than a direct call to the metadata encoder.
    async fn next_packet(peer: &mut DuplexStream, buffered: &mut Vec<u8>) -> Packet {
        loop {
            if let Ok((frame, consumed)) = Frame::read(buffered) {
                buffered.drain(..consumed);
                if let Frame::Iap2(packet) = frame {
                    return packet;
                }
            } else {
                let mut chunk = [0u8; 512];
                let n = peer.read(&mut chunk).await.unwrap();
                assert!(n > 0, "the link closed before the packet");
                buffered.extend_from_slice(&chunk[..n]);
            }
        }
    }

    async fn test_silent_subscription(allow_fallback: bool) {
        let (ours, mut peer) = tokio::io::duplex(4096);
        let (_sender, playing) = watch::channel(Some(NowPlaying {
            title: "Test track".into(),
            artist: "Test artist".into(),
            status: 1,
            ..NowPlaying::default()
        }));
        let worker = tokio::spawn(async move {
            let link = Iap2::start(ours).await.unwrap();
            run_with_metadata(link, playing, allow_fallback).await;
        });
        // Known accessory SYN: the negotiated control session ID is 1.
        let syn = "ff5a001780a8000068017fffff07d003e81e0601000299";
        let bytes: Vec<_> = (0..syn.len()).step_by(2)
            .map(|i| u8::from_str_radix(&syn[i..i + 2], 16).unwrap())
            .collect();
        peer.write_all(&bytes).await.unwrap();
        let mut buffered = Vec::new();
        let reply = tokio::time::timeout(Duration::from_secs(2), next_packet(&mut peer, &mut buffered)).await.unwrap();
        assert!(reply.header.control.syn && reply.header.control.ack);
        let ack = Packet::new(ControlByte::with_ack(), 0xa8, reply.header.seq, 0, vec![]);
        peer.write_all(&Frame::Iap2(ack).to_bytes().unwrap()).await.unwrap();

        // The receiver deliberately sends no StartNowPlayingUpdates.
        let result = tokio::time::timeout(Duration::from_secs(4), async {
            loop {
                let packet = next_packet(&mut peer, &mut buffered).await;
                if !packet.payload.is_empty() {
                    return packet;
                }
            }
        }).await;
        worker.abort();

        if allow_fallback {
            let packet = result.expect("advertised AutoKit must send a snapshot");
            assert_eq!(packet.header.session_id, 1);
            let (_, message) = ControlMessage::from_bytes((&packet.payload, 0)).unwrap();
            assert_eq!(message.message_id, ControlMessageId::NowPlayingUpdate);
            let media = message.parameters.get_param::<Vec<Parameter>>(ParameterId(0)).unwrap();
            assert_eq!(media.get_param::<String>(ParameterId(1)).as_deref(), Some("Test track"));
        } else {
            assert!(result.is_err(), "unknown accessory must not receive unsolicited metadata");
        }
    }

    #[tokio::test(start_paused = true)]
    async fn negotiated_file_session_pairs_metadata_id_with_artwork_data() {
        use iap2_proto::stream::{SessionEntry, SynPayload};
        let (ours, mut peer) = tokio::io::duplex(8192);
        let image = vec![0xff, 0xd8, 1, 2, 0xff, 0xd9];
        let (_sender, playing) = watch::channel(Some(NowPlaying {
            title: "Test track".into(),
            status: 1,
            artwork: image.clone(),
            ..NowPlaying::default()
        }));
        let worker = tokio::spawn(async move {
            let link = Iap2::start(ours).await.unwrap();
            run_with_metadata(link, playing, true).await;
        });
        let syn = SynPayload {
            max_outstanding: 127,
            max_length: 2048,
            retx_timeout: 2000,
            cumack_timeout: 256,
            max_retx: 30,
            max_cumack: 1,
            sessions: vec![
                SessionEntry { id: 1, session_type: SessionType::Control, version: 2 },
                SessionEntry { id: 2, session_type: SessionType::FileTransfer, version: 1 },
            ],
            ..SynPayload::new()
        };
        let packet = Packet::new(ControlByte { syn: true, ..Default::default() }, 0xa8, 0, 0, syn.to_bytes());
        peer.write_all(&Frame::Iap2(packet).to_bytes().unwrap()).await.unwrap();
        let mut buffered = Vec::new();
        let reply = tokio::time::timeout(Duration::from_secs(2), next_packet(&mut peer, &mut buffered)).await.unwrap();
        assert!(reply.header.control.syn && reply.header.control.ack);
        let ack = Packet::new(ControlByte::with_ack(), 0xa8, reply.header.seq, 0, vec![]);
        peer.write_all(&Frame::Iap2(ack).to_bytes().unwrap()).await.unwrap();

        let (reference, setup_seq) = tokio::time::timeout(Duration::from_secs(5), async {
            let mut reference = None;
            loop {
                let packet = next_packet(&mut peer, &mut buffered).await;
                if packet.header.session_id == 1 && !packet.payload.is_empty() {
                    let (_, message) = ControlMessage::from_bytes((&packet.payload, 0)).unwrap();
                    assert_eq!(message.message_id, ControlMessageId::NowPlayingUpdate);
                    let media = message.parameters.get_param::<Vec<Parameter>>(ParameterId(0)).unwrap();
                    reference = media.get_param::<u8>(ParameterId(26));
                } else if packet.header.session_id == 2 && packet.payload.get(1) == Some(&4) {
                    assert_eq!(packet.payload[0], reference.expect("metadata must reference the file first"));
                    assert_eq!(packet.payload.len(), 10);
                    assert_eq!(u64::from_be_bytes(packet.payload[2..10].try_into().unwrap()), image.len() as u64);
                    return (packet.payload[0], packet.header.seq);
                }
            }
        }).await.unwrap();
        let start = Packet::new(ControlByte::with_ack(), 0xa9, setup_seq, 2, vec![reference, 1]);
        peer.write_all(&Frame::Iap2(start).to_bytes().unwrap()).await.unwrap();
        let data = tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                let packet = next_packet(&mut peer, &mut buffered).await;
                if packet.header.session_id == 2 && packet.payload.get(1) == Some(&0xc0) {
                    return packet.payload;
                }
            }
        }).await.unwrap();
        worker.abort();
        assert_eq!(data[..2], [reference, 0xc0]);
        assert_eq!(data[2..], image);
    }

    #[tokio::test(start_paused = true)]
    async fn paused_track_retries_timed_out_artwork_without_a_metadata_change() {
        use iap2_proto::stream::{SessionEntry, SynPayload};
        let (ours, mut peer) = tokio::io::duplex(8192);
        let image = vec![0xff, 0xd8, 7, 0xff, 0xd9];
        let (_sender, playing) = watch::channel(Some(NowPlaying {
            title: "Paused track".into(),
            status: 2,
            artwork: image.clone(),
            ..NowPlaying::default()
        }));
        let worker = tokio::spawn(async move {
            let link = Iap2::start(ours).await.unwrap();
            run_with_metadata(link, playing, true).await;
        });
        let syn = SynPayload {
            max_outstanding: 127,
            max_length: 2048,
            retx_timeout: 2000,
            cumack_timeout: 256,
            max_retx: 30,
            max_cumack: 1,
            sessions: vec![
                SessionEntry { id: 1, session_type: SessionType::Control, version: 2 },
                SessionEntry { id: 2, session_type: SessionType::FileTransfer, version: 1 },
            ],
            ..SynPayload::new()
        };
        let packet = Packet::new(ControlByte { syn: true, ..Default::default() }, 0xa8, 0, 0, syn.to_bytes());
        peer.write_all(&Frame::Iap2(packet).to_bytes().unwrap()).await.unwrap();
        let mut buffered = Vec::new();
        let reply = tokio::time::timeout(Duration::from_secs(2), next_packet(&mut peer, &mut buffered)).await.unwrap();
        assert!(reply.header.control.syn && reply.header.control.ack);
        let ack = Packet::new(ControlByte::with_ack(), 0xa8, reply.header.seq, 0, vec![]);
        peer.write_all(&Frame::Iap2(ack).to_bytes().unwrap()).await.unwrap();

        // Acknowledge link-layer traffic, but never START the first file transfer.
        // No watch publication occurs; retry must be driven by its own deadline.
        let (retry, retry_seq) = tokio::time::timeout(Duration::from_secs(15), async {
            let mut first = None;
            let mut cancelled = false;
            loop {
                let packet = next_packet(&mut peer, &mut buffered).await;
                if !packet.payload.is_empty() {
                    let ack = Packet::new(ControlByte::with_ack(), 0xa8, packet.header.seq, 0, vec![]);
                    peer.write_all(&Frame::Iap2(ack).to_bytes().unwrap()).await.unwrap();
                }
                if packet.header.session_id != 2 { continue; }
                match packet.payload.get(1) {
                    Some(4) if first.is_none() => first = Some(packet.payload[0]),
                    Some(2) if Some(packet.payload[0]) == first => cancelled = true,
                    Some(4) => {
                        assert!(cancelled);
                        assert_ne!(Some(packet.payload[0]), first);
                        return (packet.payload[0], packet.header.seq);
                    }
                    _ => {}
                }
            }
        }).await.unwrap();
        let start = Packet::new(ControlByte::with_ack(), 0xa9, retry_seq, 2, vec![retry, 1]);
        peer.write_all(&Frame::Iap2(start).to_bytes().unwrap()).await.unwrap();
        let data = tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                let packet = next_packet(&mut peer, &mut buffered).await;
                if packet.header.session_id == 2 && packet.payload.get(1) == Some(&0xc0) {
                    return packet.payload;
                }
            }
        }).await.unwrap();
        worker.abort();
        assert_eq!(data[..2], [retry, 0xc0]);
        assert_eq!(data[2..], image);
    }

    #[tokio::test(start_paused = true)]
    async fn silent_autokit_receives_a_real_control_packet_only_when_supported() {
        test_silent_subscription(true).await;
        test_silent_subscription(false).await;
    }
}
