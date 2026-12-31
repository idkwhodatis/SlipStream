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
    run_with_metadata(iap2, watch::channel(None).1).await;
}

pub(crate) async fn run_with_metadata<S>(
    iap2: Iap2<S>,
    mut playing: watch::Receiver<Option<NowPlaying>>,
) where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send,
{
    let control = iap2.control_session_id().await.ok();
    let mut subscription = Subscription::default();
    let mut connected = true;
    loop {
        let mut publish = false;
        tokio::select! {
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
                    } else {
                        tracing::debug!(bytes = packet.payload.len(), "iAP2 tunnel: unhandled data");
                    }
                }
                Err(e) => {
                    tracing::warn!(?e, "iAP2 tunnel link ended");
                    return;
                }
            },
            changed = playing.changed(), if connected && subscription.active() => {
                connected = changed.is_ok();
                publish = connected;
            }
            // Transmitting must stay outside the select; it isn't cancellation-safe.
            () = iap2.wait_for_link_work() => {}
        }
        if publish && connected && let Some(sid) = control {
            let snapshot = playing.borrow_and_update().clone();
            if let Some(item) = snapshot && let Some(update) = subscription.update(&item) {
                match update.to_bytes() {
                    Ok(bytes) => {
                        let status = item.status;
                        let groups = update.parameters.len();
                        match iap2.send_packet(ControlByte::with_ack(), sid, bytes).await {
                            Ok(()) => {
                                tracing::info!(status, groups, "iAP2 NowPlayingUpdate queued");
                                subscription.sent(item);
                            }
                            Err(e) => tracing::warn!(?e, "iAP2 NowPlayingUpdate failed"),
                        }
                    }
                    Err(e) => tracing::warn!(?e, "Could not encode iAP2 NowPlayingUpdate"),
                }
            }
        }
        if let Err(e) = iap2.maintain().await {
            tracing::warn!(?e, "iAP2 tunnel maintenance failed");
            return;
        }
    }
}
