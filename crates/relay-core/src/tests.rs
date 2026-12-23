use super::*;
use std::sync::atomic::AtomicBool;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::{Instant, sleep, timeout};

fn config(ip: &str, port: u16) -> Config {
    let mut config = Settings {
        listen_ip: ip.into(),
        target_port: port,
        addresses: ip.into(),
        ..Settings::default()
    }
    .validate()
    .unwrap();
    config.listen.set_port(0);
    config
}

async fn verify_duplex(host: &str) {
    let upstream = TcpListener::bind((host, 0)).await.unwrap();
    let relay = Relay::default();
    let address = relay
        .start(config(host, upstream.local_addr().unwrap().port()))
        .await
        .unwrap();
    let mut client = TcpStream::connect(address).await.unwrap();
    let (mut peer, _) = upstream.accept().await.unwrap();
    peer.write_all(&[0, 255, 13]).await.unwrap();
    let mut hello = [0; 3];
    client.read_exact(&mut hello).await.unwrap();
    assert_eq!(hello, [0, 255, 13]);

    let bytes = (0..256_u16)
        .map(|i| i as u8)
        .cycle()
        .take(64 * 1024 + 19)
        .collect::<Vec<_>>();
    client.write_all(&bytes).await.unwrap();
    client.shutdown().await.unwrap();
    let mut received = Vec::new();
    peer.read_to_end(&mut received).await.unwrap();
    assert_eq!(received, bytes);
    peer.write_all(&[4, 8, 0]).await.unwrap();
    peer.shutdown().await.unwrap();
    let mut reply = Vec::new();
    client.read_to_end(&mut reply).await.unwrap();
    assert_eq!(reply, [4, 8, 0]);

    relay.stop().await;
    assert_eq!(relay.status().await.phase, Phase::Stopped);
    assert!(TcpStream::connect(address).await.is_err());
}

#[tokio::test]
async fn preserves_both_directions_and_half_close() {
    timeout(Duration::from_secs(8), async {
        verify_duplex("127.0.0.1").await;
        verify_duplex("::1").await;
    })
    .await
    .unwrap();
}

#[tokio::test(start_paused = true)]
async fn each_serial_attempt_has_an_independent_deadline_and_one_shared_budget() {
    let config = config("127.0.0.1", 443);
    let mut addresses = [
        "::1".parse().unwrap(),
        "127.0.0.1".parse().unwrap(),
        "127.0.0.2".parse().unwrap(),
        "127.0.0.3".parse().unwrap(),
    ]
    .into_iter();
    let attempts = AtomicUsize::new(0);
    let start = Instant::now();
    let result = dial(
        &config,
        config.parallelism,
        |_| addresses.next(),
        |_| {
            attempts.fetch_add(1, Ordering::Relaxed);
            std::future::pending::<io::Result<()>>()
        },
    )
    .await;
    assert!(result.is_none());
    assert_eq!(attempts.load(Ordering::Relaxed), 3);
    assert_eq!(start.elapsed(), Duration::from_secs(9));
}

#[tokio::test(start_paused = true)]
async fn race_prefers_first_success_and_cancels_the_losing_attempt() {
    struct DropFlag(Arc<AtomicBool>);
    impl Drop for DropFlag {
        fn drop(&mut self) {
            self.0.store(true, Ordering::Relaxed);
        }
    }

    let mut config = config("127.0.0.1", 443);
    config.parallelism = 2;
    let slow: IpAddr = "::1".parse().unwrap();
    let fast: IpAddr = "127.0.0.1".parse().unwrap();
    let mut candidates = [slow, fast].into_iter();
    let cancelled = Arc::new(AtomicBool::new(false));
    let winner = dial(
        &config,
        config.parallelism,
        |_| candidates.next(),
        |endpoint| {
            let cancelled = cancelled.clone();
            async move {
                if endpoint.ip() == slow {
                    let _guard = DropFlag(cancelled);
                    sleep(Duration::from_secs(2)).await;
                } else {
                    sleep(Duration::from_millis(100)).await;
                }
                Ok(endpoint.ip())
            }
        },
    )
    .await;
    assert_eq!(winner, Some(fast));
    assert!(cancelled.load(Ordering::Relaxed));
}

#[tokio::test]
async fn racing_connections_transmit_only_on_one_upstream() {
    timeout(Duration::from_secs(8), async {
        let server4 = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let port = server4.local_addr().unwrap().port();
        let server6 = TcpListener::bind(("::1", port)).await.unwrap();
        let relay = Relay::default();
        let mut config = config("127.0.0.1", port);
        config.pool = AddressPool::parse("127.0.0.1\n::1", false).unwrap();
        config.parallelism = 2;
        let address = relay.start(config).await.unwrap();
        let mut client = TcpStream::connect(address).await.unwrap();
        let bytes = [43, 0, 255, 11];
        client.write_all(&bytes).await.unwrap();
        client.shutdown().await.unwrap();

        async fn receive(listener: TcpListener) -> Vec<u8> {
            let Ok(Ok((mut incoming, _))) =
                timeout(Duration::from_secs(2), listener.accept()).await
            else {
                return Vec::new();
            };
            let mut data = Vec::new();
            let _ = incoming.read_to_end(&mut data).await;
            data
        }
        let (first, second) = tokio::join!(receive(server4), receive(server6));
        assert!(first.is_empty() || second.is_empty());
        assert_eq!(if first.is_empty() { second } else { first }, bytes);
        relay.stop().await;
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn stopping_cancels_open_sessions_and_releases_the_listener() {
    timeout(Duration::from_secs(8), async {
        let upstream = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let relay = Relay::default();
        let address = relay
            .start(config("127.0.0.1", upstream.local_addr().unwrap().port()))
            .await
            .unwrap();
        let mut client = TcpStream::connect(address).await.unwrap();
        let (mut target, _) = upstream.accept().await.unwrap();
        assert_eq!(relay.status().await.active, 1);
        relay.stop().await;
        assert_eq!(client.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(target.read(&mut [0]).await.unwrap(), 0);
        assert!(TcpListener::bind(address).await.is_ok());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn filters_the_bound_listener_as_a_destination() {
    let reservation = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let relay = Relay::default();
    let mut config = config("127.0.0.1", address.port());
    config.listen = address;
    relay.start(config).await.unwrap();
    let mut client = TcpStream::connect(address).await.unwrap();
    assert_eq!(
        timeout(Duration::from_secs(2), client.read(&mut [0]))
            .await
            .unwrap()
            .unwrap(),
        0
    );
    assert_eq!(relay.status().await.failures, 1);
    relay.stop().await;
}

#[tokio::test]
async fn udp_preserves_datagrams_and_pins_an_upstream_per_client() {
    timeout(Duration::from_secs(8), async {
        let server4 = UdpSocket::bind(("127.0.0.1", 0)).await.unwrap();
        let port = server4.local_addr().unwrap().port();
        let server6 = UdpSocket::bind(("::1", port)).await.unwrap();
        let relay = Relay::default();
        let mut config = config("127.0.0.1", port);
        config.transport = Transport::Udp;
        config.pool = AddressPool::parse("127.0.0.1\n::1", false).unwrap();
        config.parallelism = 2;
        let address = relay.start(config).await.unwrap();
        let client = UdpSocket::bind(("127.0.0.1", 0)).await.unwrap();
        client.connect(address).await.unwrap();
        client.send(b"hello").await.unwrap();

        let mut first4 = [0; 32];
        let mut first6 = [0; 32];
        let (upstream, upstream_peer) = tokio::select! {
            received = server4.recv_from(&mut first4) => {
                let (size, peer) = received.unwrap();
                assert_eq!(&first4[..size], b"hello");
                (&server4, peer)
            }
            received = server6.recv_from(&mut first6) => {
                let (size, peer) = received.unwrap();
                assert_eq!(&first6[..size], b"hello");
                (&server6, peer)
            }
        };
        let large = (0..256_u16)
            .map(|byte| byte as u8)
            .cycle()
            .take(60_000)
            .collect::<Vec<_>>();
        let mut buffer = vec![0; 65_536];
        for packet in [&[][..], b"second", large.as_slice(), b"final"] {
            client.send(packet).await.unwrap();
            let (size, peer) = upstream.recv_from(&mut buffer).await.unwrap();
            assert_eq!(peer, upstream_peer);
            assert_eq!(&buffer[..size], packet);
            upstream.send_to(packet, peer).await.unwrap();
            let size = client.recv(&mut buffer).await.unwrap();
            assert_eq!(&buffer[..size], packet);
        }
        assert_eq!(relay.status().await.active, 1);
        relay.stop().await;
        assert!(UdpSocket::bind(address).await.is_ok());
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn binding_both_releases_tcp_if_udp_is_already_in_use() {
    let occupied = UdpSocket::bind(("127.0.0.1", 0)).await.unwrap();
    let listen = occupied.local_addr().unwrap();
    let relay = Relay::default();
    let mut config = config("127.0.0.1", 443);
    config.transport = Transport::Both;
    config.listen = listen;
    let error = relay.start(config).await.unwrap_err();

    assert!(error.starts_with("UDP"));
    assert_eq!(relay.status().await.phase, Phase::Stopped);
    assert!(TcpListener::bind(listen).await.is_ok());
}
