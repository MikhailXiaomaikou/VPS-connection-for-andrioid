# 云渡 · VPS Link for Android

云渡将 Clash 配置里的一个节点接入 Android 系统 VPN。适用于已经有可用 Clash 节点或订阅的用户。手机无需 root。只有 SSH 登录信息时，需先在服务器上提供兼容的代理服务。

## 从 Clash Verge 迁移

1. 在电脑上打开 Clash Verge 的「订阅」，找到当前选中的配置。复制原始 HTTPS 订阅链接，或通过配置菜单打开本地文件所在目录，将含 `proxies:` 列表的 YAML 安全传到手机。不同版本的菜单名称可能有差异。电脑上的 `127.0.0.1:7890` 之类的本地监听地址无法用作 VPS 地址。
2. 在 **Android 9 或更新版本的 ARM64 手机**上安装 `VPSLink-arm64-v8a.apk`。这是本地测试签名包。若系统要求，临时允许本次安装来源，安装后可关闭权限。
3. 在手机上复制节点或订阅文字。打开云渡，点「导入配置」→「从剪贴板导入」→「导入」。已有节点时请点「管理配置」。也可选择「手动粘贴或输入」或「选择配置文件」。成功导入会替换本机节点列表，订阅更新时请重新导入。
4. 点「当前节点」下方的卡片选择与电脑一致的节点，点电源键并允许系统 VPN 请求。允许通知后可从通知栏断开。手机一般只能同时运行一个 VPN。
5. **已连接**表示最近一次经所选节点的 HTTPS 请求成功。**待验证**表示 VPN 已启用，但检测失败，应用会重试。可在浏览器中检查出口 IP 是否与 VPS 相符。点电源键断开后才可切换节点。

切勿把含密码的 YAML、订阅链接、UUID 或私钥发布到仓库或聊天里。使用剪贴板后及时清除，文件导入后可删除原始副本。

## 直接复制文字

只在点击「从剪贴板导入」时读取剪贴板文字。确认前不会下载订阅或保存新配置。空剪贴板或系统拒绝访问时，可以长按输入框手动粘贴。导入失败或取消会保留原有配置。

- **Clash 配置**可复制完整 YAML、单个节点或连续的节点列表。保留节点内部缩进，包含节点所有必需的连接参数即可，无需把规则一起复制。
- **分享链接**可粘贴一条或多条，每行一条。支持常见的 `vless://`、`vmess://`、`trojan://`、`ss://`、`ssr://`、`hysteria://`、`hysteria2://`、`hy2://`、`tuic://` 和 `anytls://` 链接，也可粘贴这些链接组成的 Base64 订阅内容。链接转换由本机 Mihomo 完成。
- **HTTPS 订阅**请单独粘贴一个完整的 `https://` 地址。下载内容须为节点配置或节点链接列表。若只提供了 VPS 的 IP、登录密码或 SSH 命令，无法直接作为 Clash 节点使用。

## 兼容性与隐私

- Clash YAML 支持顶层 `proxies` 或 `payload` 列表、单个节点及其列表。每次最多 2 MiB、1000 项。可识别 SS、SSR、VMess、VLESS、Trojan、Hysteria、Hysteria2、TUIC、AnyTLS、Snell、WireGuard、SOCKS5、HTTP。具体参数由 Mihomo 校验。跳过不支持、需本地证书文件、链式代理或要求跳过 TLS 证书验证的节点。仅含 `proxy-providers` 引用的文件、规则组和脚本不受支持。混合配置可能只导入其中支持的节点。
- 全局转发其他应用的 IPv4 流量。IPv6 被 Android VPN 阻止，UDP 取决于节点支持。不会照搬桌面端的分流策略、DNS、端口或控制器。云渡进程本身排除在 VPN 外以避免回环。关闭或意外退出后系统可能恢复直连，无断网保护。
- 节点以 Android Keystore 密钥和 AES-GCM 加密保存在应用私有目录，禁用备份。选择「管理配置 → 删除本机配置」可清除节点和密钥。订阅仅在导入时通过 HTTPS 下载，不自动刷新。未集成统计或广告服务。
- 仅导入信任的节点。运营方可能看到目的地址和未加密内容，普通 HTTP 或 SOCKS5 代理本身不提供隧道加密。节点域名通过阿里或 Cloudflare 的 HTTPS DNS 解析。使用 fake-IP，需远端解析时通过节点向 Cloudflare 或 Google 发送 DoH。启动时经节点向 `https://www.gstatic.com/generate_204` 发起 HEAD 检测，成功后每两分钟复测，失败后每 20 秒重试。该站点不可用时可能出现误判。

## 构建和测试

Linux x86_64 环境需要 JDK 21、Go 1.26、Android SDK Platform 35 和 Build Tools 35.0.0、Bash、curl、zip、sha256sum。设置 `ANDROID_HOME` 指向 SDK。也可单独指定 `ANDROID_JAR` 和 `BUILD_TOOLS`。首次构建需要访问 Maven Central 和 Go 模块源。

```bash
./build.sh test
./build.sh
adb install -r build/VPSLink-arm64-v8a.apk
```

构建脚本校验 SnakeYAML 下载及 Go 模块，编译独立的 Mihomo 进程，并执行 APK 签名、签名验证和对齐检查。测试密钥仅位于被忽略的 `build/debug.keystore`。请勿将其用于正式发布。不同测试签名覆盖安装前需先卸载旧包，卸载会清除配置。

使用 x86_64 Android 模拟器时，额外设置 `ANDROID_NDK_HOME` 指向 Android NDK r27c，运行 `./build.sh x86_64`。该包仅适合相应架构。

Java 测试位于 `tests/`，会在 Linux 上编译内核，验证剪贴板文字样例、分享链接转换和配置往返。Linux 集成测试用本地 SOCKS5 服务和 Unix 数据报套接字模拟网络与 TUN 设备，无需真实节点、root 或外网。真机验收请分别测试导入、切换、后台运行、退出后恢复网络及真实节点的出口。

## 源码及许可

Android 界面和服务在 `app/src/main`，独立的 Go 进程与测试在 `core/`。进程经应用私有 Unix 套接字接收 VPN 文件描述符和单个节点，不开放 TCP 控制端口。处理分享链接时，应用另用一次性子进程，通过标准输入和输出交换数据，避免把密码放在命令行参数中。

仓库原有 MIT 许可见 [LICENSE](LICENSE)。独立内核使用 [Mihomo v1.19.36](https://github.com/MetaCubeX/mihomo/tree/v1.19.36)，内核部分适用 [GPLv3](app/src/main/assets/Mihomo-GPL-3.txt)。[SnakeYAML 2.3](https://repo.maven.apache.org/maven2/org/yaml/snakeyaml/2.3/) 使用 [Apache 2.0](app/src/main/assets/SnakeYAML-Apache-2.txt)。分发 APK 时请一并提供相应完整源代码、构建脚本和第三方许可。
