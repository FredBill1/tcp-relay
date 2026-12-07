use crate::InitialSettings;
use jni::JNIEnv;
use jni::objects::{JObject, JString};
use jni::sys::jstring;
use relay_core::{Relay, Settings, Status};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use std::ptr;
use std::sync::LazyLock;
use tauri::plugin::{Builder as PluginBuilder, PluginHandle};
use tauri::{AppHandle, Builder, Manager, Wry};
use tokio::runtime::Runtime;

struct Native(PluginHandle<Wry>);

#[derive(Deserialize)]
struct Reply {
    json: Option<String>,
}

pub(super) fn attach(builder: Builder<Wry>) -> Builder<Wry> {
    builder.plugin(
        PluginBuilder::<Wry, ()>::new("relay-native")
            .setup(|app, api| {
                let plugin = api.register_android_plugin("dev.tcprelay.app", "RelayPlugin")?;
                app.manage(Native(plugin));
                Ok(())
            })
            .build(),
    )
}

async fn command<T: DeserializeOwned + Send + 'static>(
    app: &AppHandle,
    name: &'static str,
    payload: impl Serialize + Send + 'static,
) -> Result<T, String> {
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        app.state::<Native>()
            .0
            .run_mobile_plugin(name, payload)
            .map_err(|error| error.to_string())
    })
    .await
    .map_err(|error| error.to_string())?
}

pub(super) async fn load(app: &AppHandle) -> Result<InitialSettings, String> {
    let reply: Reply = command(app, "loadSettings", ()).await?;
    Ok(InitialSettings {
        settings: match reply.json {
            Some(json) => serde_json::from_str(&json).map_err(|error| error.to_string())?,
            None => Settings::default(),
        },
        desktop: false,
        autostart: false,
    })
}

pub(super) async fn start(app: &AppHandle, settings: Settings) -> Result<(), String> {
    let json = serde_json::to_string(&settings).map_err(|error| error.to_string())?;
    let _: Reply = command(app, "startRelay", serde_json::json!({ "json": json })).await?;
    Ok(())
}

pub(super) async fn stop(app: &AppHandle) -> Result<(), String> {
    let _: Reply = command(app, "stopRelay", ()).await?;
    Ok(())
}

pub(super) async fn status(app: &AppHandle) -> Result<Status, String> {
    let reply: Reply = command(app, "relayStatus", ()).await?;
    let json = reply.json.ok_or("无法读取监听状态")?;
    serde_json::from_str(&json).map_err(|error| error.to_string())
}

static RUNTIME: LazyLock<Result<Runtime, String>> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .map_err(|error| error.to_string())
});
static RELAY: LazyLock<Relay> = LazyLock::new(Relay::default);

fn start_in_service(json: &str) -> Result<(), String> {
    let settings = serde_json::from_str::<Settings>(json).map_err(|error| error.to_string())?;
    let runtime = RUNTIME.as_ref().map_err(Clone::clone)?;
    runtime.block_on(RELAY.start(settings.validate()?))?;
    Ok(())
}

fn java_string(env: &JNIEnv<'_>, value: String) -> jstring {
    env.new_string(value)
        .map(JString::into_raw)
        .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tcprelay_app_RelayNative_start(
    mut env: JNIEnv<'_>,
    _object: JObject<'_>,
    json: JString<'_>,
) -> jstring {
    let result = env
        .get_string(&json)
        .map_err(|error| error.to_string())
        .and_then(|json| start_in_service(&String::from(json)));
    match result {
        Ok(()) => ptr::null_mut(),
        Err(error) => java_string(&env, error),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tcprelay_app_RelayNative_stop(
    _env: JNIEnv<'_>,
    _object: JObject<'_>,
) {
    if let Ok(runtime) = RUNTIME.as_ref() {
        runtime.block_on(RELAY.stop());
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_tcprelay_app_RelayNative_status(
    env: JNIEnv<'_>,
    _object: JObject<'_>,
) -> jstring {
    let status = match RUNTIME.as_ref() {
        Ok(runtime) => runtime.block_on(RELAY.status()),
        Err(error) => Status::stopped(Some(error.clone())),
    };
    java_string(&env, serde_json::to_string(&status).unwrap_or_default())
}
