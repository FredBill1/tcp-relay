use clap::Parser;
use relay_core::{Config, Phase, Relay, Settings, Transport};
use std::future::Future;
use std::io;
use std::process::ExitCode;
use std::time::Duration;

#[derive(Parser)]
#[command(
    version,
    about = "Forward TCP streams and UDP datagrams through an address pool"
)]
struct Args {
    /// Target IPv4 address, IPv6 address, or CIDR. Repeat to add entries.
    #[arg(long, required = true, value_name = "IP_OR_CIDR")]
    address: Vec<String>,

    /// Numeric IP address to bind.
    #[arg(long, default_value_t = Settings::default().listen_ip)]
    listen_ip: String,

    /// Transport mode: tcp, udp, or both.
    #[arg(long, default_value_t = Transport::default())]
    transport: Transport,

    /// Local port to bind for the selected transports.
    #[arg(long, default_value_t = Settings::default().listen_port)]
    listen_port: u16,

    /// Port to connect to on the selected target.
    #[arg(long, default_value_t = Settings::default().target_port)]
    target_port: u16,

    /// Maximum connection retries after the first attempt.
    #[arg(long, default_value_t = Settings::default().retries)]
    retries: u32,

    /// Connection timeout for each attempt, in seconds.
    #[arg(long, default_value_t = Settings::default().timeout_seconds)]
    timeout_seconds: u32,

    /// Give each unique address the same selection probability.
    #[arg(long)]
    per_address: bool,

    /// Try up to two TCP connections in parallel and use the first to connect.
    #[arg(long)]
    race: bool,
}

fn main() -> ExitCode {
    let args = Args::parse();
    let settings = Settings {
        transport: args.transport,
        listen_ip: args.listen_ip,
        listen_port: args.listen_port,
        target_port: args.target_port,
        addresses: args.address.join("\n"),
        retries: args.retries,
        timeout_seconds: args.timeout_seconds,
        per_address: args.per_address,
        race: args.race,
    };
    let config = match settings.validate() {
        Ok(config) => config,
        Err(error) => {
            eprintln!("Invalid configuration: {error}");
            return ExitCode::from(2);
        }
    };

    let result = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|error| format!("Failed to create the runtime: {error}"))
        .and_then(|runtime| runtime.block_on(run(config)));
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("{error}");
            ExitCode::FAILURE
        }
    }
}

async fn run(config: Config) -> Result<(), String> {
    let shutdown =
        shutdown_signal().map_err(|error| format!("Failed to register signals: {error}"))?;
    tokio::pin!(shutdown);

    let relay = Relay::default();
    let address = relay.start(config).await?;
    println!("Listening on {address}");

    let mut health_check = tokio::time::interval(Duration::from_secs(1));
    let result = loop {
        tokio::select! {
            _ = &mut shutdown => break Ok(()),
            _ = health_check.tick() => {
                let status = relay.status().await;
                if status.phase == Phase::Stopped {
                    break Err(status.error.unwrap_or_else(|| "The listener stopped unexpectedly".into()));
                }
            }
        }
    };
    relay.stop().await;
    result
}

fn shutdown_signal() -> io::Result<impl Future<Output = ()>> {
    #[cfg(unix)]
    let (mut stop, mut interrupt) = {
        use tokio::signal::unix::{SignalKind, signal};
        (
            signal(SignalKind::terminate())?,
            signal(SignalKind::interrupt())?,
        )
    };
    #[cfg(windows)]
    let (mut stop, mut interrupt) = {
        use tokio::signal::windows::{ctrl_break, ctrl_c};
        (ctrl_break()?, ctrl_c()?)
    };

    Ok(async move {
        tokio::select! {
            _ = stop.recv() => {},
            _ = interrupt.recv() => {},
        }
    })
}
