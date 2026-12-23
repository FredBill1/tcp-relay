import { invoke } from "@tauri-apps/api/core";
import "./style.css";

type Transport = "tcp" | "udp" | "both";

type Settings = {
  transport: Transport;
  listenIp: string;
  listenPort: number;
  targetPort: number;
  addresses: string;
  retries: number;
  timeoutSeconds: number;
  perAddress: boolean;
  race: boolean;
};

type Status = {
  phase: "stopped" | "starting" | "running" | "stopping";
  address: string | null;
  active: number;
  failures: number;
  error: string | null;
};

type InitialSettings = {
  settings: Settings;
  desktop: boolean;
  autostart: boolean;
};

function element<T extends HTMLElement>(id: string): T {
  const found = document.getElementById(id);
  if (!found) throw new Error("Missing UI control " + id);
  return found as T;
}

const form = element<HTMLFormElement>("relay");
const fields = element<HTMLFieldSetElement>("settings");
const transport = element<HTMLSelectElement>("transport");
const listenIp = element<HTMLInputElement>("listen-ip");
const listenPort = element<HTMLInputElement>("listen-port");
const targetPort = element<HTMLInputElement>("target-port");
const addresses = element<HTMLTextAreaElement>("addresses");
const retries = element<HTMLInputElement>("retries");
const timeout = element<HTMLInputElement>("timeout");
const perAddress = element<HTMLInputElement>("per-address");
const race = element<HTMLInputElement>("race");
const action = element<HTMLButtonElement>("action");
const phaseLabel = element<HTMLParagraphElement>("phase");
const counts = element<HTMLParagraphElement>("counts");
const errorLabel = element<HTMLParagraphElement>("error");
const startup = element<HTMLElement>("startup");
const autostart = element<HTMLInputElement>("autostart");

let status: Status = { phase: "stopped", address: null, active: 0, failures: 0, error: null };
let busy = false;
let fetching = false;
let ready = false;
let desktop = false;
let startupEnabled = false;
let operationError: string | null = null;
let pendingPhase: "starting" | "stopping" | null = null;
let pendingUntil = 0;

function applySettings(settings: Settings) {
  transport.value = settings.transport;
  listenIp.value = settings.listenIp;
  listenPort.value = String(settings.listenPort);
  targetPort.value = String(settings.targetPort);
  addresses.value = settings.addresses;
  retries.value = String(settings.retries);
  timeout.value = String(settings.timeoutSeconds);
  perAddress.checked = settings.perAddress;
  race.checked = settings.race;
}

function readSettings(): Settings {
  return {
    transport: transport.value as Transport,
    listenIp: listenIp.value.trim(),
    listenPort: listenPort.valueAsNumber,
    targetPort: targetPort.valueAsNumber,
    addresses: addresses.value,
    retries: retries.valueAsNumber,
    timeoutSeconds: timeout.valueAsNumber,
    perAddress: perAddress.checked,
    race: race.checked,
  };
}

function displayError(cause: unknown) {
  return cause instanceof Error ? cause.message : String(cause);
}

function render() {
  const phase = pendingPhase || status.phase;
  const running = phase === "running";
  const stopped = phase === "stopped";
  const labels = {
    stopped: "已停止",
    starting: "正在启动",
    running: "监听 " + (status.address ?? ""),
    stopping: "正在停止",
  };
  phaseLabel.textContent = ready ? labels[phase] : "正在加载";
  phaseLabel.dataset.phase = phase;
  action.textContent = stopped ? "开始监听" : "停止监听";
  action.disabled = !ready || busy || !(stopped || running);
  fields.disabled = !ready || busy || !stopped;
  race.disabled = transport.value === "udp";
  counts.hidden = !running;
  counts.textContent = running ? status.active + " 个活动会话 · " + status.failures + " 次转发失败" : "";
  const error = operationError ?? status.error;
  errorLabel.textContent = error ?? "";
  errorLabel.hidden = !error;
}

async function refresh() {
  if (fetching || busy) return;
  fetching = true;
  try {
    status = await invoke<Status>("relay_status");
    const newPhase = pendingPhase === "starting" ? "stopped" : "running";
    if (status.phase !== newPhase || status.error || Date.now() >= pendingUntil) {
      pendingPhase = null;
    }
  } catch (cause) {
    status.error = displayError(cause);
  } finally {
    fetching = false;
    render();
  }
}

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!ready || busy || pendingPhase) return;
  if (status.phase !== "stopped" && status.phase !== "running") return;
  const start = status.phase === "stopped";
  const settings = start ? readSettings() : null;
  busy = true;
  operationError = null;
  pendingPhase = start ? "starting" : "stopping";
  pendingUntil = Date.now() + 2000;
  render();
  try {
    if (settings) {
      await invoke("start_relay", { settings });
    } else {
      await invoke("stop_relay");
    }
    if (desktop) pendingPhase = null;
  } catch (cause) {
    pendingPhase = null;
    operationError = displayError(cause);
  } finally {
    busy = false;
    await refresh();
    render();
  }
});

transport.addEventListener("change", render);

autostart.addEventListener("change", async () => {
  autostart.disabled = true;
  operationError = null;
  try {
    startupEnabled = await invoke<boolean>("set_start_on_login", { enabled: autostart.checked });
  } catch (cause) {
    operationError = displayError(cause);
  } finally {
    autostart.checked = startupEnabled;
    autostart.disabled = false;
    render();
  }
});

async function initialize() {
  try {
    const initial = await invoke<InitialSettings>("load_settings");
    applySettings(initial.settings);
    desktop = initial.desktop;
    startupEnabled = initial.autostart;
    autostart.checked = startupEnabled;
    startup.hidden = !desktop;
  } catch (cause) {
    operationError = displayError(cause);
  } finally {
    ready = true;
    await refresh();
  }
}

void initialize();
window.setInterval(() => {
  if (ready && !document.hidden) void refresh();
}, 750);
document.addEventListener("visibilitychange", () => {
  if (ready && !document.hidden) void refresh();
});
