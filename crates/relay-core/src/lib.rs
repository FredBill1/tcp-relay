mod pool;
mod udp;

use futures_util::{StreamExt, stream::FuturesUnordered};
use pool::{AddressPool, ip_literal};
use rand::rngs::OsRng;
use serde::{Deserialize, Serialize};
use std::fmt;
use std::future::Future;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::str::FromStr;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::copy_bidirectional;
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::Mutex as AsyncMutex;
use tokio::task::{JoinHandle, JoinSet};
use tokio_util::sync::CancellationToken;

const MAX_CONNECTIONS: usize = 64;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Transport {
    #[default]
    Tcp,
    Udp,
    Both,
}

impl fmt::Display for Transport {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(match self {
            Self::Tcp => "tcp",
            Self::Udp => "udp",
            Self::Both => "both",
        })
    }
}

impl FromStr for Transport {
    type Err = &'static str;

    fn from_str(value: &str) -> Result<Self, Self::Err> {
        match value {
            "tcp" => Ok(Self::Tcp),
            "udp" => Ok(Self::Udp),
            "both" => Ok(Self::Both),
            _ => Err("choose tcp, udp, or both"),
        }
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Settings {
    pub transport: Transport,
    pub listen_ip: String,
    pub listen_port: u16,
    pub target_port: u16,
    pub addresses: String,
    pub retries: u32,
    pub timeout_seconds: u32,
    pub per_address: bool,
    pub race: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            transport: Transport::default(),
            listen_ip: "127.0.0.1".into(),
            listen_port: 18443,
            target_port: 443,
            addresses: String::new(),
            retries: 2,
            timeout_seconds: 3,
            per_address: false,
            race: false,
        }
    }
}

pub struct Config {
    transport: Transport,
    listen: SocketAddr,
    target_port: u16,
    pool: AddressPool,
    attempts: u64,
    timeout: Duration,
    parallelism: usize,
}

impl Settings {
    pub fn validate(&self) -> Result<Config, String> {
        let listen = ip_literal(self.listen_ip.trim())
            .filter(|address| !address.is_multicast())
            .ok_or("输入可绑定的数字 IPv4 或 IPv6 地址")?;
        if self.listen_port == 0 || self.target_port == 0 {
            return Err("端口必须在 1 至 65535 之间".into());
        }
        if self.retries > i32::MAX as u32 {
            return Err("重试次数超出范围".into());
        }
        if !(1..=2_147_483).contains(&self.timeout_seconds) {
            return Err("单次建连超时必须在 1 至 2147483 秒之间".into());
        }
        Ok(Config {
            transport: self.transport,
            listen: SocketAddr::new(listen, self.listen_port),
            target_port: self.target_port,
            pool: AddressPool::parse(&self.addresses, self.per_address)?,
            attempts: u64::from(self.retries) + 1,
            timeout: Duration::from_secs(u64::from(self.timeout_seconds)),
            parallelism: if self.race { 2 } else { 1 },
        })
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub phase: Phase,
    pub address: Option<SocketAddr>,
    pub active: usize,
    pub failures: u64,
    pub error: Option<String>,
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Phase {
    Stopped,
    Starting,
    Running,
    Stopping,
}

impl Status {
    pub fn stopped(error: Option<String>) -> Self {
        Self {
            phase: Phase::Stopped,
            address: None,
            active: 0,
            failures: 0,
            error,
        }
    }
}

#[derive(Default)]
struct Metrics {
    active: AtomicUsize,
    failures: AtomicU64,
    error: Mutex<Option<String>>,
}

impl Metrics {
    fn record_failure(&self) {
        self.failures.fetch_add(1, Ordering::Relaxed);
    }
}

#[derive(Default)]
pub struct Relay {
    state: AsyncMutex<State>,
}

#[derive(Default)]
struct State {
    running: Option<Running>,
    error: Option<String>,
}

struct Running {
    address: SocketAddr,
    cancel: CancellationToken,
    task: JoinHandle<()>,
    metrics: Arc<Metrics>,
}

impl Drop for Running {
    fn drop(&mut self) {
        self.cancel.cancel();
    }
}

impl Relay {
    pub async fn start(&self, config: Config) -> Result<SocketAddr, String> {
        let mut state = self.state.lock().await;
        state.clear_finished();
        if state.running.is_some() {
            return Err("监听已在运行".into());
        }
        let listeners = match Listeners::bind(&config).await {
            Ok(listeners) => listeners,
            Err(message) => {
                state.error = Some(message.clone());
                return Err(message);
            }
        };
        let address = listeners.address;
        let cancel = CancellationToken::new();
        let metrics = Arc::new(Metrics::default());
        let task = tokio::spawn(listeners.serve(config, cancel.clone(), metrics.clone()));
        state.error = None;
        state.running = Some(Running {
            address,
            cancel,
            task,
            metrics,
        });
        Ok(address)
    }

    pub async fn stop(&self) {
        let mut state = self.state.lock().await;
        if let Some(mut running) = state.running.take() {
            running.cancel.cancel();
            let _ = (&mut running.task).await;
        }
        state.error = None;
    }

    pub async fn status(&self) -> Status {
        let mut state = self.state.lock().await;
        state.clear_finished();
        let Some(running) = &state.running else {
            return Status::stopped(state.error.clone());
        };
        Status {
            phase: Phase::Running,
            address: Some(running.address),
            active: running.metrics.active.load(Ordering::Relaxed),
            failures: running.metrics.failures.load(Ordering::Relaxed),
            error: None,
        }
    }
}

impl State {
    fn clear_finished(&mut self) {
        if let Some(running) = &self.running
            && running.task.is_finished()
        {
            self.error = running.metrics.error.lock().unwrap().clone();
            self.running = None;
        }
    }
}

struct Listeners {
    address: SocketAddr,
    tcp: Option<TcpListener>,
    udp: Option<UdpSocket>,
}

impl Listeners {
    async fn bind(config: &Config) -> Result<Self, String> {
        let mut listeners = Self {
            address: config.listen,
            tcp: None,
            udp: None,
        };
        if config.transport != Transport::Udp {
            let tcp = TcpListener::bind(listeners.address)
                .await
                .map_err(|error| format!("TCP 监听失败：{error}"))?;
            listeners.address = tcp.local_addr().map_err(|error| error.to_string())?;
            listeners.tcp = Some(tcp);
        }
        if config.transport != Transport::Tcp {
            let udp = UdpSocket::bind(listeners.address)
                .await
                .map_err(|error| format!("UDP 监听失败：{error}"))?;
            listeners.address = udp.local_addr().map_err(|error| error.to_string())?;
            listeners.udp = Some(udp);
        }
        Ok(listeners)
    }

    async fn serve(self, mut config: Config, cancel: CancellationToken, metrics: Arc<Metrics>) {
        config.listen = self.address;
        let config = Arc::new(config);
        let mut workers = JoinSet::new();
        if let Some(listener) = self.tcp {
            workers.spawn(serve_tcp(
                listener,
                config.clone(),
                cancel.clone(),
                metrics.clone(),
            ));
        }
        if let Some(socket) = self.udp {
            workers.spawn(udp::serve(socket, config, cancel.clone(), metrics.clone()));
        }
        let failure = match workers.join_next().await {
            Some(Ok(Err(error))) => Some(error),
            Some(Err(error)) => Some(error.to_string()),
            _ => None,
        };
        if let Some(error) = failure {
            *metrics.error.lock().unwrap() = Some(format!("监听已中止：{error}"));
        }
        cancel.cancel();
        while workers.join_next().await.is_some() {}
    }
}

async fn serve_tcp(
    listener: TcpListener,
    config: Arc<Config>,
    cancel: CancellationToken,
    metrics: Arc<Metrics>,
) -> Result<(), String> {
    let mut sessions = JoinSet::new();
    let result = loop {
        tokio::select! {
            biased;
            _ = cancel.cancelled() => break Ok(()),
            _ = sessions.join_next(), if !sessions.is_empty() => {}
            connection = listener.accept() => match connection {
                Ok((client, _)) if sessions.len() < MAX_CONNECTIONS => {
                    sessions.spawn(forward(client, config.clone(), Session::new(&metrics)));
                }
                Ok(_) => metrics.record_failure(),
                Err(error) if matches!(error.kind(),
                    io::ErrorKind::Interrupted | io::ErrorKind::ConnectionAborted
                ) => {}
                Err(error) => break Err(format!("TCP：{error}")),
            }
        }
    };
    drop(listener);
    sessions.shutdown().await;
    result
}

struct Session(Arc<Metrics>);

impl Session {
    fn new(metrics: &Arc<Metrics>) -> Self {
        metrics.active.fetch_add(1, Ordering::Relaxed);
        Self(metrics.clone())
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.0.active.fetch_sub(1, Ordering::Relaxed);
    }
}

fn destination_pool(config: &Config, local: Option<SocketAddr>) -> AddressPool {
    let mut pool = config.pool.clone();
    if let Some(local) = local
        && local.port() == config.target_port
    {
        pool.exclude(local.ip());
        if config.listen.ip().is_unspecified() {
            pool.exclude_loopback();
            if let Ok(interfaces) = if_addrs::get_if_addrs() {
                for interface in interfaces {
                    pool.exclude(interface.ip());
                }
            }
        } else {
            pool.exclude(config.listen.ip());
        }
    }
    pool
}

async fn forward(mut client: TcpStream, config: Arc<Config>, session: Session) {
    let mut pool = destination_pool(&config, client.local_addr().ok());
    let mut rng = OsRng;
    let upstream = dial(
        &config,
        config.parallelism,
        |previous| pool.pick(&mut rng, previous),
        TcpStream::connect,
    )
    .await;
    if let Some(mut upstream) = upstream {
        let _ = client.set_nodelay(true);
        let _ = upstream.set_nodelay(true);
        let _ = copy_bidirectional(&mut client, &mut upstream).await;
    } else {
        session.0.record_failure();
    }
}

async fn dial<T, F: Future<Output = io::Result<T>>>(
    config: &Config,
    parallelism: usize,
    mut next_address: impl FnMut(Option<IpAddr>) -> Option<IpAddr>,
    connect: impl Fn(SocketAddr) -> F,
) -> Option<T> {
    let mut pending = FuturesUnordered::new();
    let mut attempts = config.attempts;
    let mut previous = None;
    loop {
        while attempts > 0 && pending.len() < parallelism {
            let Some(address) = next_address(previous) else {
                attempts = 0;
                break;
            };
            previous = Some(address);
            attempts -= 1;
            pending.push(tokio::time::timeout(
                config.timeout,
                connect(SocketAddr::new(address, config.target_port)),
            ));
        }
        match pending.next().await {
            Some(Ok(Ok(upstream))) => return Some(upstream),
            Some(_) => {}
            None => return None,
        }
    }
}

#[cfg(test)]
mod tests;
