use crate::{Config, Metrics, Session, destination_pool, dial};
use rand::rngs::OsRng;
use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::net::UdpSocket;
use tokio::sync::mpsc::{self, error::TrySendError};
use tokio::task::JoinSet;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

const RECEIVE_BUFFER_SIZE: usize = 65_536;
const MAX_SESSIONS: usize = 64;
const QUEUE_DEPTH: usize = 16;
const IDLE_TIMEOUT: Duration = Duration::from_secs(120);

pub(super) async fn serve(
    socket: UdpSocket,
    config: Arc<Config>,
    cancel: CancellationToken,
    metrics: Arc<Metrics>,
) -> Result<(), String> {
    let socket = Arc::new(socket);
    let mut buffer = vec![0; RECEIVE_BUFFER_SIZE];
    let mut clients: HashMap<SocketAddr, mpsc::Sender<Vec<u8>>> = HashMap::new();
    let mut sessions = JoinSet::new();
    let result = loop {
        let received = tokio::select! {
            biased;
            _ = cancel.cancelled() => break Ok(()),
            _ = sessions.join_next(), if !sessions.is_empty() => {
                clients.retain(|_, sender| !sender.is_closed());
                continue;
            }
            received = socket.recv_from(&mut buffer) => received,
        };
        let (size, peer) = match received {
            Ok(received) => received,
            Err(error)
                if matches!(
                    error.kind(),
                    io::ErrorKind::Interrupted
                        | io::ErrorKind::ConnectionReset
                        | io::ErrorKind::ConnectionRefused
                ) =>
            {
                continue;
            }
            Err(error) => break Err(format!("UDP：{error}")),
        };
        let packet = buffer[..size].to_vec();
        let first = match clients.get(&peer) {
            Some(sender) => match sender.try_send(packet) {
                Ok(()) => continue,
                Err(TrySendError::Full(_)) => {
                    metrics.record_failure();
                    continue;
                }
                Err(TrySendError::Closed(packet)) => {
                    clients.remove(&peer);
                    packet
                }
            },
            None => packet,
        };
        if clients.len() >= MAX_SESSIONS {
            metrics.record_failure();
            continue;
        }
        let (sender, receiver) = mpsc::channel(QUEUE_DEPTH);
        clients.insert(peer, sender);
        sessions.spawn(forward(
            socket.clone(),
            peer,
            first,
            receiver,
            config.clone(),
            Session::new(&metrics),
        ));
    };
    sessions.shutdown().await;
    result
}

async fn forward(
    listener: Arc<UdpSocket>,
    peer: SocketAddr,
    first: Vec<u8>,
    mut packets: mpsc::Receiver<Vec<u8>>,
    config: Arc<Config>,
    session: Session,
) {
    let mut pool = destination_pool(&config, Some(config.listen));
    let first = first.as_slice();
    let mut rng = OsRng;
    // UDP connect selects a destination without confirming that it is reachable.
    // Keep the socket after the first successful send to pin the peer's session.
    let Some(upstream) = dial(
        &config,
        1,
        |previous| pool.pick(&mut rng, previous),
        |target| connect_and_send(target, first),
    )
    .await
    else {
        session.0.record_failure();
        return;
    };

    let mut buffer = vec![0; RECEIVE_BUFFER_SIZE];
    loop {
        let activity = timeout(IDLE_TIMEOUT, async {
            tokio::select! {
                packet = packets.recv() => {
                    let Some(packet) = packet else { return Ok(false); };
                    upstream.send(&packet).await.map(|_| true)
                }
                received = upstream.recv(&mut buffer) => {
                    let size = received?;
                    listener.send_to(&buffer[..size], peer).await.map(|_| true)
                }
            }
        })
        .await;
        match activity {
            Ok(Ok(true)) => {}
            Ok(Err(_)) => {
                session.0.record_failure();
                break;
            }
            _ => break,
        }
    }
}

async fn connect_and_send(target: SocketAddr, packet: &[u8]) -> io::Result<UdpSocket> {
    let bind_ip = if target.is_ipv4() {
        Ipv4Addr::UNSPECIFIED.into()
    } else {
        Ipv6Addr::UNSPECIFIED.into()
    };
    let socket = UdpSocket::bind(SocketAddr::new(bind_ip, 0)).await?;
    socket.connect(target).await?;
    socket.send(packet).await?;
    Ok(socket)
}
