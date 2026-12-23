# TCP 转发

基于 Tauri 2 的 TCP 和 UDP 转发器，支持 Android 10 及以上、Windows x64 和 Linux x64。应用从地址池选择目标，双向透传 TCP 字节流和 UDP 数据报。HTTP/2 使用 TCP，HTTP/3 使用 UDP 上的 QUIC。

Android 提供已签名的 ARM64 Release APK，Windows 提供 x64 NSIS 安装包，Linux 提供 x64 DEB 和 AppImage。Windows 和 Linux 也提供独立的 x64 CLI 压缩包。所有产物可从 [GitHub Releases](https://github.com/FredBill1/tcp-relay/releases) 下载。

## 配置与使用

1. 选择 TCP、UDP 或 TCP + UDP，再设置监听 IP、监听端口和目标端口。默认使用 TCP 监听 `127.0.0.1:18443`，目标端口为 `443`。同时启用两种协议时，共用监听 IP、端口和目标地址池。绑定通配地址会接受相应网络接口上的流量。
2. 在地址池中每行填写一个 IPv4 或 IPv6 地址或 CIDR。支持任意有效前缀长度。例如 `192.0.2.34`、`198.51.100.0/28`、`2001:db8:1234::/64`。使用实际可到达的地址替换示例。
3. 点击「开始监听」以保存配置并开始转发。停止会关闭活动会话，之后可以编辑配置。

客户端使用原来的上层协议设置，包括所需的 TLS 服务器名和证书验证。目标地址上的服务需要按所选协议监听目标端口。HTTP/3 客户端需要将 QUIC 流量发往本地 UDP 监听端口。如果本机有覆盖全部应用的 VPN，且需要让本应用使用设备的底层网络，可将本应用加入该 VPN 的应用排除列表。

### 地址选择

默认先等概率抽取一行，再从该行抽取地址。重复行和重叠网段分别参与抽样。打开「按地址等概率」后，应用合并重叠地址，每个唯一地址有相同抽样概率。IPv4 网段会排除网络地址和广播地址，`/31` 的两个端点都可使用。

### 重试与竞速

默认首次尝试之后最多重试两次，每次超时三秒。两个参数均可配置。启用 TCP 并行竞速后，应用同时尝试最多两个不同地址，保留最先完成 TCP 建连的一条。所有尝试共用 `1 + 重试次数` 的总额度，字节只会发送给连通后选定的目标。

UDP 会话按客户端 IP 和源端口识别。在双向空闲 120 秒前，会话复用同一目标和上游套接字。UDP 在本地套接字建立或首个数据报发送失败时依次尝试其他目标。QUIC 客户端和目标服务负责握手与重传。

## 后台运行

- Android 通过独立进程中的前台服务维持监听。关闭应用界面后可以从通知停止监听，重新打开界面可以查看当前状态。安装时使用新的跨平台版配置。
- Windows 和 Linux 关闭窗口后收起至托盘。托盘菜单提供显示窗口、开始或停止监听与退出。开启「登录时自动启动」后，应用在用户登录时进入托盘，并按上次主动开始或停止的状态恢复监听。
- Linux 的托盘菜单使用 AppIndicator。使用 AppImage 自启时，将 AppImage 保存在固定位置。

## 命令行

解压对应平台的 CLI 压缩包即可从终端启动。用实际目标替换示例地址，每个 IPv4、IPv6 或 CIDR 使用一次 `--address`。启动成功后会打印监听地址，按 `Ctrl+C` 停止。

Linux 使用 Bash。

```bash
tar -xzf tcp-relay-cli-linux-x64.tar.gz
./tcp-relay-cli --address 192.0.2.34 --address 2001:db8:1234::/64 \
  --listen-port 18443 --target-port 443
```

Windows 使用 PowerShell。

```powershell
Expand-Archive .\tcp-relay-cli-windows-x64.zip -DestinationPath .\tcp-relay-cli
.\tcp-relay-cli\tcp-relay-cli.exe --address 192.0.2.34 --address 2001:db8:1234::/64 --listen-port 18443 --target-port 443
```

用 `--transport udp` 启用 UDP，或用 `--transport both` 同时监听 TCP 和 UDP。默认使用 TCP 监听 `127.0.0.1:18443`，目标端口为 `443`。用 `--listen-ip`、`--listen-port` 和 `--target-port` 覆盖。用 `--retries` 和 `--timeout-seconds` 修改重试次数和单次尝试超时，默认分别是两次和三秒。用 `--per-address` 和 `--race` 启用按地址等概率和 TCP 并行竞速。运行 `--help` 查看完整参数，运行 `--version` 查看版本。

### systemd

将解压出的 Linux 可执行文件安装到 `/usr/local/bin`。

```bash
sudo install -m 755 tcp-relay-cli /usr/local/bin/tcp-relay-cli
```

将下面的配置保存为 `/etc/systemd/system/tcp-relay-cli.service`，并按需要修改 `ExecStart` 参数。

```ini
[Unit]
Description=TCP Relay CLI
After=network.target

[Service]
Type=simple
DynamicUser=yes
ExecStart=/usr/local/bin/tcp-relay-cli --transport both --address 192.0.2.34 --address 2001:db8:1234::/64
Restart=on-failure
RestartSec=2s

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now tcp-relay-cli
```

用 `sudo journalctl -u tcp-relay-cli -f` 查看日志，用 `sudo systemctl stop tcp-relay-cli` 停止服务。

## 构建

安装 Node.js 24 和 Rustup。Rust 版本由 `rust-toolchain.toml` 固定。

```sh
npm ci
cargo test --locked -p relay-core
npm run build
```

在 Windows 或 Linux 上，运行 `cargo build --locked --release -p tcp-relay-cli` 构建本机的 CLI。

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
npm run tauri -- android build --target aarch64 --apk --split-per-abi
```

本地构建的未签名 Release APK 位于 `src-tauri/gen/android/app/build/outputs/apk/arm64/release/`。安装前需要进行 APK 签名。

后续版本需递增 Tauri 配置中的 Android `versionCode`。从早期显示为 `2.0.0` 的 Android 安装升级到 `0.0.3` 时，系统会使用提高后的版本码。

## 发布

从包含发布工作流的提交打标签并发布 GitHub Release。正式版和预发行版都会触发构建。工作流在默认分支运行以复用构建缓存，签出发布标签对应的提交。全部构建和验证成功后，四个安装包和两个 CLI 压缩包会上传到该 Release。仓库需要允许在发布后添加附件。

首次正式发布前，在 [仓库的 Actions Secrets](https://github.com/FredBill1/tcp-relay/settings/secrets/actions) 配置以下签名信息。后续发布沿用同一签名密钥，Android 用户才能原位升级。

| Secret | 值 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Android 签名 keystore 文件的 Base64 内容 |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore 密码 |
| `ANDROID_KEY_ALIAS` | 签名密钥别名 |
| `ANDROID_KEY_PASSWORD` | 签名密钥密码 |

预演时在 Actions 手动从 `main` 运行 **Build TCP Relay release**，将 `release_id` 留空。APK 使用临时测试密钥签名，可与其他安装包及 CLI 压缩包一起在运行的 `tcp-relay-release-assets` 产物中下载。

## 许可证

[MIT](LICENSE)
