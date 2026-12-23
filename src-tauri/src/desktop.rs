use crate::InitialSettings;
use relay_core::{Config, Phase, Relay, Settings, Status};
use serde::{Deserialize, Serialize};
use std::fs;
use std::io::{self, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::TrayIconBuilder;
use tauri::{AppHandle, Builder, Manager, WindowEvent, Wry};
use tauri_plugin_autostart::ManagerExt;
use tokio::sync::Mutex;

#[derive(Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
struct Saved {
    settings: Settings,
    resume: bool,
}

struct Desktop {
    directory: PathBuf,
    relay: Relay,
    actions: Mutex<()>,
    last_error: Mutex<Option<String>>,
    quitting: AtomicBool,
}

impl Desktop {
    fn new(directory: PathBuf) -> Self {
        Self {
            directory,
            relay: Relay::default(),
            actions: Mutex::new(()),
            last_error: Mutex::new(None),
            quitting: AtomicBool::new(false),
        }
    }

    fn read(&self) -> Result<Saved, String> {
        match fs::read(self.directory.join("settings.json")) {
            Ok(data) => serde_json::from_slice(&data).map_err(|error| error.to_string()),
            Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(Saved::default()),
            Err(error) => Err(format!("无法读取配置：{error}")),
        }
    }

    fn save(&self, saved: Saved) -> Result<(), String> {
        fs::create_dir_all(&self.directory).map_err(|error| error.to_string())?;
        let mut file =
            tempfile::NamedTempFile::new_in(&self.directory).map_err(|error| error.to_string())?;
        serde_json::to_writer(&mut file, &saved).map_err(|error| error.to_string())?;
        file.flush().map_err(|error| error.to_string())?;
        file.persist(self.directory.join("settings.json"))
            .map_err(|error| format!("无法写入配置：{error}"))?;
        Ok(())
    }

    async fn start(&self, settings: Settings, config: Config) -> Result<(), String> {
        let _action = self.actions.lock().await;
        if self.quitting.load(Ordering::Acquire) {
            return Err("应用正在退出".into());
        }
        *self.last_error.lock().await = None;
        self.relay.start(config).await?;
        if let Err(error) = self.save(Saved {
            settings,
            resume: true,
        }) {
            self.relay.stop().await;
            return Err(error);
        }
        Ok(())
    }

    async fn start_saved(&self, restore: bool) -> Result<(), String> {
        let _action = self.actions.lock().await;
        let mut saved = self.read()?;
        if self.quitting.load(Ordering::Acquire)
            || (restore && !saved.resume)
            || self.relay.status().await.phase == Phase::Running
        {
            return Ok(());
        }
        *self.last_error.lock().await = None;
        self.relay.start(saved.settings.validate()?).await?;
        if !saved.resume {
            saved.resume = true;
            if let Err(error) = self.save(saved) {
                self.relay.stop().await;
                return Err(error);
            }
        }
        Ok(())
    }

    async fn stop(&self, user: bool) -> Result<(), String> {
        let _action = self.actions.lock().await;
        self.relay.stop().await;
        *self.last_error.lock().await = None;
        if user {
            let mut saved = self.read()?;
            if saved.resume {
                saved.resume = false;
                self.save(saved)?;
            }
        }
        Ok(())
    }
}

pub(super) fn load(app: &AppHandle) -> Result<InitialSettings, String> {
    let saved = app.state::<Desktop>().read()?;
    Ok(InitialSettings {
        settings: saved.settings,
        desktop: true,
        autostart: app
            .autolaunch()
            .is_enabled()
            .map_err(|error| error.to_string())?,
    })
}

pub(super) async fn start(
    app: &AppHandle,
    settings: Settings,
    config: Config,
) -> Result<(), String> {
    app.state::<Desktop>().start(settings, config).await
}

pub(super) async fn stop(app: &AppHandle) -> Result<(), String> {
    app.state::<Desktop>().stop(true).await
}

pub(super) async fn status(app: &AppHandle) -> Status {
    let desktop = app.state::<Desktop>();
    let mut status = desktop.relay.status().await;
    if status.error.is_none() {
        status.error = desktop.last_error.lock().await.clone();
    }
    status
}

pub(super) fn set_start_on_login(app: &AppHandle, enabled: bool) -> Result<bool, String> {
    let autolaunch = app.autolaunch();
    if enabled {
        autolaunch.enable()
    } else {
        autolaunch.disable()
    }
    .map_err(|error| error.to_string())?;
    autolaunch.is_enabled().map_err(|error| error.to_string())
}

fn show(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

async fn report(app: &AppHandle, result: Result<(), String>) {
    if let Err(error) = result {
        *app.state::<Desktop>().last_error.lock().await = Some(error);
        show(app);
    }
}

pub(super) fn attach(builder: Builder<Wry>) -> Builder<Wry> {
    builder
        .plugin(tauri_plugin_single_instance::init(|app, args, _| {
            if !args.iter().any(|arg| arg == "--autostart") {
                show(app);
            }
        }))
        .plugin(
            tauri_plugin_autostart::Builder::new()
                .args(["--autostart"])
                .build(),
        )
        .setup(|app| {
            app.manage(Desktop::new(app.path().app_config_dir()?));
            let menu = Menu::with_items(
                app,
                &[
                    &MenuItem::with_id(app, "open", "显示窗口", true, None::<&str>)?,
                    &MenuItem::with_id(app, "start", "开始监听", true, None::<&str>)?,
                    &MenuItem::with_id(app, "stop", "停止监听", true, None::<&str>)?,
                    &MenuItem::with_id(app, "quit", "退出", true, None::<&str>)?,
                ],
            )?;
            TrayIconBuilder::new()
                .tooltip("TCP 转发")
                .icon(
                    app.default_window_icon()
                        .cloned()
                        .ok_or("Missing tray icon")?,
                )
                .menu(&menu)
                .on_menu_event(|app, event| {
                    if event.id().as_ref() == "open" {
                        show(app);
                        return;
                    }
                    let app = app.clone();
                    tauri::async_runtime::spawn(async move {
                        let desktop = app.state::<Desktop>();
                        match event.id().as_ref() {
                            "start" => report(&app, desktop.start_saved(false).await).await,
                            "stop" => report(&app, desktop.stop(true).await).await,
                            "quit" if !desktop.quitting.swap(true, Ordering::AcqRel) => {
                                let _ = desktop.stop(false).await;
                                app.exit(0);
                            }
                            _ => {}
                        }
                    });
                })
                .build(app)?;

            if std::env::args_os().any(|arg| arg == "--autostart") {
                let app = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    let result = app.state::<Desktop>().start_saved(true).await;
                    report(&app, result).await;
                });
            } else {
                show(app.handle());
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, SocketAddrV4, TcpListener};

    #[test]
    fn saved_settings_without_transport_use_tcp() {
        let directory = tempfile::tempdir().unwrap();
        fs::write(
            directory.path().join("settings.json"),
            r#"{"settings":{"targetPort":8443,"addresses":"127.0.0.1"},"resume":true}"#,
        )
        .unwrap();
        let saved = Desktop::new(directory.path().to_owned()).read().unwrap();
        assert_eq!(saved.settings.transport, relay_core::Transport::Tcp);
        assert_eq!(saved.settings.target_port, 8443);
        assert!(saved.resume);
    }

    #[tokio::test]
    async fn login_restores_explicit_start_but_respects_explicit_stop() {
        let directory = tempfile::tempdir().unwrap();
        let port = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0))
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        let settings = Settings {
            listen_port: port,
            addresses: "127.0.0.1".into(),
            ..Settings::default()
        };
        let first = Desktop::new(directory.path().to_owned());
        first
            .start(settings.clone(), settings.validate().unwrap())
            .await
            .unwrap();
        first.stop(false).await.unwrap();

        let after_login = Desktop::new(directory.path().to_owned());
        after_login.start_saved(true).await.unwrap();
        assert_eq!(after_login.relay.status().await.phase, Phase::Running);
        after_login.stop(true).await.unwrap();

        let later_login = Desktop::new(directory.path().to_owned());
        later_login.start_saved(true).await.unwrap();
        assert_eq!(later_login.relay.status().await.phase, Phase::Stopped);
    }
}
