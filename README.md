# TCP 转发

基于 Tauri 2 的 TCP 字节转发器，支持 Android 10 及以上、Windows x64 和 Linux x64。新建本地 TCP 连接时，应用从地址池选择目标，双向转发原始字节。连接建立后使用同一目标至结束。

从 [GitHub Actions](https://github.com/FredBill1/tcp-relay/actions/workflows/build.yml) 下载对应平台的构建产物。Android 提供 ARM64 调试签名 APK，Windows 提供 NSIS 安装包，Linux 提供 DEB 和 AppImage。

## 配置与使用

1. 设置监听 IP、监听端口和目标端口。默认监听 `127.0.0.1:18443`，目标端口为 `443`。本机客户端可连接回环地址。绑定通配地址会接受相应网络接口上的连接。
2. 在地址池中每行填写一个 IPv4 或 IPv6 地址或 CIDR。支持任意有效前缀长度。例如 `192.0.2.34`、`198.51.100.0/28`、`2001:db8:1234::/64`。使用实际可到达的地址替换示例。
3. 点击「开始监听」以保存配置并开始转发。停止会关闭活动连接，之后可以编辑配置。

客户端使用原来的上层协议设置，包括所需的 TLS 服务器名和证书验证。所有目标应在同一目标端口提供对应服务。如果本机有覆盖全部应用的 VPN，且需要让本应用使用设备的底层网络，可将本应用加入该 VPN 的应用排除列表。

### 地址选择

默认先等概率抽取一行，再从该行抽取地址。重复行和重叠网段分别参与抽样。打开「按地址等概率」后，应用合并重叠地址，每个唯一地址有相同抽样概率。IPv4 网段会排除网络地址和广播地址，`/31` 的两个端点都可使用。

### 重试与竞速

默认首次拨号之后最多重试两次，每次 TCP 建连超时为三秒。两个参数均可配置。启用并行竞速后，应用同时拨最多两个不同地址，保留最先完成 TCP 建连的一条。所有拨号共用 `1 + 重试次数` 的总额度，字节只会发送给连通后选定的目标。

## 后台运行

- Android 通过独立进程中的前台服务维持监听。关闭应用界面后可以从通知停止监听，重新打开界面可以查看当前状态。安装时使用新的跨平台版配置。
- Windows 和 Linux 关闭窗口后收起至托盘。托盘菜单提供显示窗口、开始或停止监听与退出。开启「登录时自动启动」后，应用在用户登录时进入托盘，并按上次主动开始或停止的状态恢复监听。
- Linux 的托盘菜单使用 AppIndicator。使用 AppImage 自启时，将 AppImage 保存在固定位置。

## 构建

安装 Node.js 24 和 Rustup。Rust 版本由 `rust-toolchain.toml` 固定。

```sh
npm ci
cargo test --locked -p relay-core
npm run build
```

### 桌面

按 [Tauri 构建前置条件](https://v2.tauri.app/start/prerequisites/) 安装当前平台的工具和库。Windows 使用 MSVC，Ubuntu 或 Debian Linux 安装 WebKitGTK 4.1、GTK AppIndicator 和打包依赖。

```sh
# Windows
npm run tauri -- build --target x86_64-pc-windows-msvc --bundles nsis

# Linux
APPIMAGE_EXTRACT_AND_RUN=1 npm run tauri -- build --target x86_64-unknown-linux-gnu --bundles deb,appimage
```

### Android

使用 JDK 21、SDK 36 和 NDK 28.2。将 `ANDROID_HOME` 指向 SDK，并将 `NDK_HOME` 指向 `$ANDROID_HOME/ndk/28.2.13676358`。

```sh
sdkmanager 'platforms;android-36' 'build-tools;36.0.0' 'build-tools;37.0.0' 'ndk;28.2.13676358'
rustup target add aarch64-linux-android
npm run tauri -- android build --target aarch64 --apk --debug --split-per-abi
```

APK 位于 `src-tauri/gen/android/app/build/outputs/apk/arm64/debug/`。
