use relay_core::{Settings, Status};
use serde::Serialize;
use tauri::AppHandle;

#[cfg(target_os = "android")]
mod android;
#[cfg(not(target_os = "android"))]
mod desktop;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct InitialSettings {
    settings: Settings,
    desktop: bool,
    autostart: bool,
}

#[tauri::command]
async fn load_settings(app: AppHandle) -> Result<InitialSettings, String> {
    #[cfg(target_os = "android")]
    return android::load(&app).await;
    #[cfg(not(target_os = "android"))]
    return desktop::load(&app);
}

#[tauri::command]
async fn start_relay(app: AppHandle, settings: Settings) -> Result<(), String> {
    let config = settings.validate()?;
    #[cfg(target_os = "android")]
    {
        drop(config);
        android::start(&app, settings).await
    }
    #[cfg(not(target_os = "android"))]
    return desktop::start(&app, settings, config).await;
}

#[tauri::command]
async fn stop_relay(app: AppHandle) -> Result<(), String> {
    #[cfg(target_os = "android")]
    return android::stop(&app).await;
    #[cfg(not(target_os = "android"))]
    return desktop::stop(&app).await;
}

#[tauri::command]
async fn relay_status(app: AppHandle) -> Result<Status, String> {
    #[cfg(target_os = "android")]
    return android::status(&app).await;
    #[cfg(not(target_os = "android"))]
    return Ok(desktop::status(&app).await);
}

#[cfg(not(target_os = "android"))]
#[tauri::command]
fn set_start_on_login(app: AppHandle, enabled: bool) -> Result<bool, String> {
    desktop::set_start_on_login(&app, enabled)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default();
    #[cfg(target_os = "android")]
    let builder = android::attach(builder).invoke_handler(tauri::generate_handler![
        load_settings,
        start_relay,
        stop_relay,
        relay_status
    ]);
    #[cfg(not(target_os = "android"))]
    let builder = desktop::attach(builder).invoke_handler(tauri::generate_handler![
        load_settings,
        start_relay,
        stop_relay,
        relay_status,
        set_start_on_login
    ]);
    builder
        .run(tauri::generate_context!())
        .expect("TCP Relay application failed to start");
}
