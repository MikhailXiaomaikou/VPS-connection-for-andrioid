# 云渡 · VPS Link for Android

云渡将 Clash 配置里的一个节点接入 Android 系统 VPN。适用于已经有可用 Clash 节点或订阅的用户。手机无需 root。只有 SSH 登录信息时，需先在服务器上提供兼容的代理服务。

**[下载最新版安卓安装包](https://github.com/MikhailXiaomaikou/VPS-connection-for-andrioid/releases/latest)**。大多数手机选 ARM64。打开下载的 APK 直接覆盖安装，保留原有节点。可保持 VPN 下载，安装前请保存正在进行的工作，覆盖安装时 VPN 会中断。

## 随 GitHub 更新

从 1.2 开始，打开云渡或切回前台时，应用默认每 24 小时最多检查一次。发现新版后，首页顶部会出现提示。点提示可查看版本、架构和下载大小，点「下载更新」后才会下载。首次可能需要允许云渡安装应用，返回后由 Android 显示安装确认。安装后可关闭此权限。

在首页底部点「版本更新」可随时手动检查或关闭自动检查。应用退出后不会常驻后台检查，也不会静默安装。这个功能更新云渡本身，订阅仍需手动重新导入。

手机读取本仓库 `main` 上的 [updates.txt](updates.txt)。启用自动发布后，推送到 `main` 会触发构建。发布流程核对安装包并更新清单后，手机才能看到新版。应用根据本机架构选择安装包，固定从本项目的版本标签或 GitHub Release 下载，校验大小、SHA-256、包名、版本、系统兼容性、内核架构及签名证书。版本号没有增加或校验不通过时停止安装。

从 **1.4** 开始，VPN 运行时，检查版本和下载 APK 都经当前节点访问 GitHub，域名交给代理处理。若节点不可用，请切换节点后重试。断开 VPN 后发起的检查或下载使用直连。主地址 `raw.githubusercontent.com` 连接失败时改用 GitHub 官方 API 读取清单和标签中的安装包。GitHub Release 附件仍从发布页下载。全程使用 HTTPS，大小、摘要或签名不符时会停止安装。

检查只访问 GitHub，不上传节点、订阅或剪贴板。GitHub 会看到访问它的网络出口地址。自动检查失败时不会影响现有节点和 VPN。**1.2 和 1.3** 的内置更新只支持直连。直连受限时，可先连上可用节点，再用手机浏览器打开上方发布页下载 1.4 或更新版本。

## 从 Clash Verge 迁移

1. 在电脑上打开 Clash Verge 的「订阅」，找到当前选中的配置。复制原始 HTTPS 订阅链接，或通过配置菜单打开本地文件所在目录，将含 `proxies:` 列表的 YAML 安全传到手机。不同版本的菜单名称可能有差异。电脑上的 `127.0.0.1:7890` 之类的本地监听地址无法用作 VPS 地址。
2. 在 **Android 9 或更新版本的 ARM64 手机**上安装 `VPSLink-arm64-v8a.apk`。这是本地测试签名包。若系统要求，临时允许本次安装来源，安装后可关闭权限。
3. 在手机上复制节点或订阅文字。打开云渡，点「导入配置」→「从剪贴板导入」→「导入」。已有节点时请点「管理配置」。也可选择「手动粘贴或输入」或「选择配置文件」。成功导入会替换本机节点列表，订阅更新时请重新导入。
4. 点「当前节点」下方的卡片选择与电脑一致的节点，点电源键并允许系统 VPN 请求。允许通知后可从通知栏断开。手机一般只能同时运行一个 VPN。
5. **已连接**表示最近一次经所选节点的 HTTPS 请求成功。**待验证**表示 VPN 已启用，但检测失败，应用会重试。可在浏览器中检查出口 IP 是否与 VPS 相符。点电源键断开后才可切换节点。

切勿把含密码的 YAML、订阅链接、UUID 或私钥发布到仓库或聊天里。使用剪贴板后及时清除，文件导入后可删除原始副本。

## Wi-Fi 和移动数据切换

从 1.3 开始，切网时保留系统 VPN，关闭旧网络连接，重新绑定到当前网络，再经节点检测。没有可用网络时显示「等待网络」，恢复后显示「正在重连」。原来已打开的网页可能需要刷新。

从 1.9 开始，云渡在 Android 12 及以上版本跟踪系统选定的 Wi-Fi 或移动数据等底层网络，避免把 VPN 自身当成上网线路，导致切网后仍绑定旧线路。Android 9–11 沿用默认网络回调。切网后，先确认「连接诊断」中节点检测的网络与手机直连一致，再看网页是否通过。切换成功与节点可用是两件事。

### 一键检测

从 1.8 开始，点首页「连接诊断」→「一键检测」。没有导入节点或未连接 VPN 时也能检查手机本身的网络。云渡运行时，同一次点击还会复查当前节点。已有检测正在运行时，直接等待它的结果。等两项完成后点「复制报告」，即可一起复制手机直连和节点检测结果。

从 1.10 开始，「一键检测」会等待本轮节点结果再开放复制。直连先完成时，不会混入上一轮节点超时记录。检测中断开 VPN 时仍可以复制本轮直连结果。检测期间切网后，请重新检测。

- 手机通过当前网络向 223.5.5.5 发送 3 次 Ping，使用该网络的系统解析器查询 www.baidu.com，并向百度发送 HTTPS HEAD 请求。三项并行，直连部分最多等待 12 秒。报告还会显示网络类型、系统验证状态、IPv4 网关和网络代理的配置状态。
- 只有点「一键检测」才会发起这些直连请求。它们不经过所选节点，目标服务可见手机的网络出口地址。检测不更改系统代理、路由或 DNS，不上传报告。复制内容不包含本机地址、热点名称、节点名称、端口或凭据。
- 部分设备或网络不支持 Ping。若百度 HTTPS 有响应而节点检测失败，可在同一地点对比移动数据和 Wi-Fi。检测期间切网会使直连结果失效，请重新点「一键检测」。

### 电脑连接手机热点

手机无法读取电脑上的代理和网卡设置。如需检测电脑端，点「使用帮助」→「导出电脑检测脚本」，保存并传输 Yundu-Hotspot.zip 到 Windows 电脑。先断开手机上的云渡，在电脑上关掉 Clash 的系统代理及 TUN 并退出 Clash，连上手机热点，解压并双击 Yundu-Hotspot.cmd。报告会自动用记事本打开。ZIP 只包含固定的 [Windows 检测脚本](app/src/main/assets/Yundu-Hotspot.cmd)，不包含手机配置或检测记录。

### 自动诊断

从 1.5 开始，连接、切换网络和定期复测时会自动生成节点报告。点首页右上角的「连接诊断」查看，也可以在「待验证」下方点「查看自动诊断和建议」。若想对比移动数据和 Wi-Fi，请先在一种网络下连通，然后保持 VPN 开启并切换网络。

| 检测结果 | 建议 |
| --- | --- |
| 系统尚未确认可上网 | Android 暂未确认当前网络能访问互联网。先检查普通网页或网络登录页。 |
| 节点域名解析失败 | 核对配置中的服务器域名。直接填写 IP 的节点无需这一步。 |
| 连接节点超时或被拒绝 | 对比同一节点在另一网络下的表现，检查节点端口、代理服务与防火墙。 |
| TLS 握手超时 | 已建立到节点的连接，尚未确认代理转发成功。检查节点参数和服务器出口。SS 端口可达不能证明密码正确。 |
| 等待响应超时或 HTTP 状态异常 | 加密握手已完成，检测站点未按预期响应。可尝试其他网页并核对实际出口。 |

**Hysteria2 连接较慢时**，1.6 将节点连接、网页 TLS 握手和 HTTP 响应分开计时。建立 Hysteria2 会话依赖 UDP。若已连到节点但网页握手超时，还需考虑节点到目标站点的连接时间。若仅在移动数据下失败，可在同一网络下试用已导入的普通 SS 节点，再对比同一 Hysteria2 节点在 Wi-Fi 下的表现。

Hysteria2 默认使用 15 秒的共享握手期限。同一网络下的并发请求可等待同一次握手，个别请求提前结束不会中断其它请求。切网时关闭旧会话并重新建立。已有配置中的 `handshake-timeout` 会保留。经过 VPN 的应用首次通过 Hysteria2 建立连接时，内核允许等待最多 15 秒，具体应用也可能自行提前超时。

**从 1.10 开始**，直接填写 IPv4 地址的普通 Hysteria2 节点在建连 4 秒后，如果 QUIC 已尝试发包却仍未收到数据，云渡会用新的 IPv4 UDP 套接字再试一次。两次连接使用相同的节点、端口、证书设置和总时限。原连接仍可成功，只有先建立的连接会继续节点认证。握手时限小于 8 秒、使用域名、IPv6 或 Realm 时不启用这项重试。

两项网页检测同时等候同一次节点连接并超时后，报告只显示一组建连统计。发送数由 QUIC 协议栈记录，无法证明服务器收到。收到的字节在解包前统计，已处理的包数另计。

- **未观察到回包**时，手机上的 QUIC 连接没有记录到返回数据。百度直连成功只能说明该直连请求可用。可在同一网络用已导入的 SS 节点对比 TCP，单凭超时无法判断是哪一段网络或哪一方丢包。
- **收到数据，QUIC 握手超时**时，连接有数据返回，但未完成握手。可结合服务端日志排查握手过程。
- **QUIC 已握手，节点会话建立超时**时，可先查 Hysteria2 服务端认证和负载。这两项网站请求均尚未发出。

**从 1.7 开始**，Google 检测失败或 1.5 秒内尚未完成时，云渡会经相同节点启动 Cloudflare 检测。任一站点通过后停止等待另一站点。报告会区分提前结束和超时。首页显示通过的那次网页请求的耗时，达到 5 秒时会提示响应较慢。加快检测无法保证所有网页都能打开。

Hysteria2 报告中的「打开代理流」包含等待可用会话和打开数据流的时间，复用时可能只需 1 毫秒。要看手机与节点间的延迟，请看「QUIC 往返」。这是 QUIC 会话的平滑往返时间，断流时可能仍是上次的估计。发、收、丢包估计分别是打开代理流后到网页检测结束时该会话发包、收包和估计丢包的增量。从 1.9 开始，切换到 BBR 等外部拥塞控制器后，云渡也会统计内核判定丢失的数据包，不含路径 MTU 探测包。旧版可能漏记这部分丢包。丢包估计为零不能排除握手阶段丢包或下行丢包。两个检测时段可能重叠，且包含其他应用的流量，请勿相加或直接当作整条线路的丢包率。

若两站都超时且均发包无回包，请优先对比同一节点在 Wi-Fi 和移动数据下的表现。若 QUIC 有回包而网页握手耗时较长，还需考虑节点出口和目标网站。开启 Hysteria2 会话时，初始 QUIC 数据包采用 1200 字节的 UDP 载荷，随后仍由内核探测路径可用的包大小。

报告中的系统状态来自 Android 当前网络。若两次都在建立节点连接时失败，域名节点会通过内核原有的 DNS 服务复查一次。使用 IP 地址时跳过域名复查。报告不包含节点地址、名称、端口、订阅、凭据或底层错误原文。最近结果和上次异常仅在内存中保留，重新连接或更换配置后清除。点「复制报告」只复制已完成的结果，不自动上传。

若持续「待验证」且网页打不开，先断开 VPN，用移动数据确认手机本身可以上网，再用同一节点直接连接。如果只有一个节点在移动数据下失败，可切换另一个节点对比。运营商路由、网络过滤（包括 GFW）、服务器防火墙或节点配置问题可能有相同表现。切网重连不能保证被阻断的服务器恢复可达，应用不会自动把流量切到其他节点。

## 直接复制文字

只在点击「从剪贴板导入」时读取剪贴板文字。确认前不会下载订阅或保存新配置。空剪贴板或系统拒绝访问时，可以长按输入框手动粘贴。导入失败或取消会保留原有配置。

- **Clash 配置**可复制完整 YAML、单个节点或连续的节点列表。保留节点内部缩进，包含节点所有必需的连接参数即可，无需把规则一起复制。
- **分享链接**可粘贴一条或多条，每行一条。支持常见的 `vless://`、`vmess://`、`trojan://`、`ss://`、`ssr://`、`hysteria://`、`hysteria2://`、`hy2://`、`tuic://` 和 `anytls://` 链接，也可粘贴这些链接组成的 Base64 订阅内容。链接转换由本机 Mihomo 完成。
- **HTTPS 订阅**请单独粘贴一个完整的 `https://` 地址。下载内容须为节点配置或节点链接列表。若只提供了 VPS 的 IP、登录密码或 SSH 命令，无法直接作为 Clash 节点使用。

## 兼容性与隐私

- Clash YAML 支持顶层 `proxies` 或 `payload` 列表、单个节点及其列表。每次最多 2 MiB、1000 项。可识别 SS、SSR、VMess、VLESS、Trojan、Hysteria、Hysteria2、TUIC、AnyTLS、Snell、WireGuard、SOCKS5、HTTP。具体参数由 Mihomo 校验。跳过不支持、需本地证书文件、链式代理或要求跳过 TLS 证书验证的节点。仅含 `proxy-providers` 引用的文件、规则组和脚本不受支持。混合配置可能只导入其中支持的节点。
- 全局转发其他应用的 IPv4 流量。IPv6 被 Android VPN 阻止，UDP 取决于节点支持。不会照搬桌面端的分流策略、DNS、端口或控制器。云渡进程本身排除在 VPN 外以避免回环。关闭或意外退出后系统可能恢复直连，无断网保护。
- 节点以 Android Keystore 密钥和 AES-GCM 加密保存在应用私有目录，禁用备份。选择「管理配置 → 删除本机配置」可清除节点和密钥。订阅仅在导入时通过 HTTPS 下载，不自动刷新。未集成统计或广告服务。
- 仅导入信任的节点。运营方可能看到目的地址和未加密内容，普通 HTTP 或 SOCKS5 代理本身不提供隧道加密。节点域名通过阿里或 Cloudflare 的 HTTPS DNS 解析。使用 fake-IP，需远端解析时通过节点向 Cloudflare 或 Google 发送 DoH。启动或切网后经节点向 `https://www.gstatic.com/generate_204` 发起 HEAD 检测，失败或等待超过 1.5 秒时同时尝试 `https://cp.cloudflare.com/generate_204`。Hysteria2 连接节点最多等待 15 秒，其他节点两次分别等待 5 秒和 9 秒。随后另给网页 TLS 握手 10 秒、响应头 6 秒，收到 HTTPS 204 视为通过。成功后每两分钟复测，首次失败 5 秒后重试，后续每 20 秒重试。

## 构建和测试

Linux x86_64 环境需要 JDK 21、Go 1.26、Android SDK Platform 35、Build Tools 35.0.0、NDK r27c、Bash、patch、curl、zip、sha256sum 和 Python 3。设置 `ANDROID_HOME` 指向 SDK，`ANDROID_NDK_HOME` 指向 NDK（如 `$ANDROID_HOME/ndk/27.2.12479018`）。也可单独指定 `ANDROID_JAR` 和 `BUILD_TOOLS`。两个架构都需要 NDK，以便将出站连接绑定到 Android 网络。首次构建需要访问 Maven Central 和 Go 模块源。

```bash
./build.sh test
./build.sh
adb install -r build/VPSLink-arm64-v8a.apk
```

构建脚本校验 SnakeYAML 下载及 Go 模块，编译独立的 Mihomo 进程，并执行 APK 签名、签名验证和对齐检查。默认使用本地的 `build/debug.keystore`，没有时会生成测试密钥。自行构建的包通常与已安装包签名不同，无法覆盖安装。卸载会清除配置，请先保留原始配置。需要自有签名时，可通过环境变量 `VPSLINK_KEYSTORE` 和 `VPSLINK_STOREPASS` 指定密钥库和口令，另可指定 `VPSLINK_ALIAS`、`VPSLINK_KEYPASS`。密钥和口令都不应提交到 Git。

使用 x86_64 Android 模拟器时，运行 `./build.sh x86_64`。构建和测试时脚本在临时目录为 sing-tun v0.4.30 应用 [启动顺序修复](core/sing-tun-startup.patch)，为 sing-quic 添加 [QUIC 会话统计](core/sing-quic-stats.patch)，为 quic-go 补上 [外部拥塞控制器的丢包计数](core/quic-go-loss-stats.patch)，为 Mihomo v1.19.36 应用 [Hysteria2 连接等待时间和初始包大小调整](core/mihomo-hysteria2-timeouts.patch)。原 Go 模块缓存保持不变。

Java 测试位于 `tests/`，会在 Linux 上编译内核，验证剪贴板文字样例、分享链接转换和配置往返。Linux 集成测试用本地 SOCKS5、Shadowsocks 和 Unix 数据报套接字模拟网络与 TUN 设备，覆盖检测站点故障、断网、恢复及切网后的 DNS 和双向数据。另用本地 Hysteria2 节点模拟约 7 秒的连接延迟，验证网页检测与应用的并发请求，再在已认证会话里丢弃一个数据包，检查重传后交付和丢包统计。另用本地 HTTPS 服务验证 GitHub 更新请求经节点发出。可运行 `VPSLINK_RACE=true ./build.sh test` 检查并发问题。真机验收请分别测试导入、Wi-Fi 与移动数据双向切换、后台运行、退出后恢复网络及真实节点的出口。

更新测试涵盖检查频率、版本格式、架构、重定向域名、下载完整性和取消。运行上面的测试及 ARM64 构建后，另可安装 Maven 3.9、unzip，执行 `tests/android/run.sh`，在 Robolectric 的 Android 11 环境测试界面、更新提示、授权流程和包校验。测试使用临时密钥与模拟系统信息，不访问真实节点。

## 发布新版

本项目的公开测试包沿用初版签名。发布者应将原签名密钥单独加密备份。丢失原密钥将无法给已安装的用户提供同签名更新。`release.py` 固定校验原证书指纹，遇到不同签名会停止。私钥不会被放入源码、APK 或发布标签。

### GitHub Actions 自动发布

1. 仓库所有者在 [Actions secrets](https://github.com/MikhailXiaomaikou/VPS-connection-for-andrioid/settings/secrets/actions/new) 添加 `VPSLINK_KEYSTORE_B64`，值为原签名密钥库的单行 Base64。Base64 可还原私钥，切勿提交到仓库或作为普通变量保存。已持有原密钥库且登录 GitHub CLI 的发布者也可在仓库根目录执行 `base64 < build/debug.keystore | tr -d '\n' | gh secret set VPSLINK_KEYSTORE_B64`。如果另行更改了密钥库口令，请同步设置 `VPSLINK_STOREPASS`。
2. 在 [Android APK](https://github.com/MikhailXiaomaikou/VPS-connection-for-andrioid/actions/workflows/android.yml) 选择 **Run workflow → main**，或推送代码到 `main`。工作流需要写入 Release 和主分支的权限。请仅让受信任的维护者修改主分支和发布脚本。未设置密钥时只测试和编译，手机仍使用上次成功发布的版本。

每次推送会自动计算更高的版本号、运行测试、构建并签名两个架构的 APK。发布前核对原证书，发布后从 GitHub 下载并复核安装包，再向主分支提交 `updates.txt`。仅变更清单的提交不会重复触发构建。连续推送时以最新主分支为准，过期任务不更新清单。自动版本号仅写入构建时的清单文件，发布版本以 `updates.txt` 为准。修改应用主次版本时请保留递增顺序。

### 手动发布

1. 若已启用自动发布，请在手动发布的推送中使用 `[skip ci]`。在 `app/src/main/AndroidManifest.xml` 中同时将 `versionCode` 和 `versionName` 提高到超过上次发布的值，准备好双架构构建环境、原签名密钥和 Python 3。先提交并复查源码。
2. 在仓库根目录执行下面的构建和检查。检查通过后，将生成的 `build/updates.txt` 复制到仓库根目录，复查后提交。请勿在这一步重新构建 APK，重新构建会改变文件摘要。

```bash
./build.sh test
./build.sh
./build.sh x86_64
./release.py
java -cp build/tests dev.vpslink.UpdateFeedTest build/updates.txt build
cp build/updates.txt updates.txt
git add updates.txt
git commit -m "Update the Android release feed [skip ci]" -- updates.txt
```

3. 工作区干净后执行 `./release.py --tag`。它只创建本地标签，标签内的 `dist/` 附带两份 APK 和依赖源码索引，主分支保留源码和版本清单。用以下命令将主分支和标签一起推送，发布后核对手机实际访问的两个下载地址。需要 GitHub CLI 写权限。推送前请确认目标仓库、分支和发布说明。

```bash
tag="v$(awk 'NR==1 {print $2}' updates.txt)"
git push --atomic origin HEAD:refs/heads/main "refs/tags/$tag"
gh release create "$tag" --verify-tag --title "云渡 $tag" --notes-file build/release-notes.md
java -cp build/tests dev.vpslink.UpdateFeedTest --live
java -cp build/tests dev.vpslink.UpdateFeedTest --live-api
```

`--live-api` 模拟原始文件域名不可用，验证 GitHub 官方备用地址。GitHub 的原始文件服务可能会缓存几分钟。若在线核对仍读到旧清单，稍后重新核对即可。不要覆盖已发布的同名标签。发布修正时请提高版本号。

## 源码及许可

Android 界面和服务在 `app/src/main`，独立的 Go 进程与测试在 `core/`。进程经应用私有 Unix 套接字接收 VPN 文件描述符和单个节点，不开放 TCP 控制端口。处理分享链接时，应用另用一次性子进程，通过标准输入和输出交换数据，避免把密码放在命令行参数中。

仓库原有 MIT 许可见 [LICENSE](LICENSE)。独立内核使用 [Mihomo v1.19.36](https://github.com/MetaCubeX/mihomo/tree/v1.19.36)，内核部分适用 [GPLv3](app/src/main/assets/Mihomo-GPL-3.txt)。[SnakeYAML 2.3](https://repo.maven.apache.org/maven2/org/yaml/snakeyaml/2.3/) 使用 [Apache 2.0](app/src/main/assets/SnakeYAML-Apache-2.txt)。分发 APK 时请一并提供相应完整源代码、构建脚本和第三方许可。
