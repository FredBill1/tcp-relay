#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    tcp_relay_lib::run();
}
