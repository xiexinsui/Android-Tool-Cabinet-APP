# 工具箱（ToolKit）

安卓手机工具合集，一个 APK 装齐日常要用的几件工具：分贝仪、声音回路延时、域名解析、STM32 固件下载、局域网设备发现、SMB 共享文件夹、内置远程桌面。

- **minSdk 24**（Android 7.0+），`targetSdk 34`，界面中文 / English 双语，深浅色跟随系统
- **内置远程桌面只支持 ARM64 / ARMv7**（APK 只带这两份原生库），x86 平板与模拟器上该入口会明确提示不可用，其余工具照常
- 数据全部只存本机（SharedPreferences + Android Keystore 加密凭据），不联网上传，不含任何预置的第三方域名或 IP

## 功能

| 入口 | 能做什么 |
| --- | --- |
| **分贝仪** | 实时 dB + 60 秒滚动曲线 + 9 段 1/1 倍频程频谱；可选输入设备（内置麦 / 耳机 / 蓝牙 / USB）、校准偏移、Leq 统计 |
| **声音回路延时** | 测「滴声离开输出设备 → 被输入设备采到」的总耗时，比较外放 / 有线 / USB DAC / 串流链路的实时性；双侧实时波形、互相关定位、五项自检 |
| **域名解析** | 同时查 A / AAAA，核对 dynv6 这类动态域名的当前 IP；长按域名可直接拿它开远程桌面 |
| **固件下载** | 手机经 OTG + USB 转串口（CH340 / CP210x / FTDI 等）把固件写进 STM32 片内 Flash，走芯片出厂 Bootloader（AN3155），不需要 ST-Link；含芯片识别、读保护判定、擦除、写入、回读校验、整片读回导出 Intel HEX |
| **局域网** | 四路并发发现（TCP 端口探测 / UDP 137 NBSTAT / mDNS / SSDP-UPnP）+ 网关 ARP 表取 MAC，判断每台设备能干什么（共享、远程桌面、网页管理页），支持收藏、凭据、Wake-on-LAN、CSV 导出 |
| **共享文件夹** | 浏览 SMB 共享、应用内预览图片 / 音视频 / PDF / 文本、断点续传与后台传输队列、跨主机复制移动、不下载直接看 ZIP、相册增量备份 |
| **远程桌面** | 内置 FreeRDP 官方 Android 客户端：连接簿、NLA/CredSSP、声音、剪贴板、会话内改分辨率、触控 / 触摸板两种指针模式、导出 `.rdp` |
| **已下载 / 最近打开** | 公共下载目录里的文件与最近预览过的共享文件，含下到一半的续传存档 |

每个功能的完整说明、实测数据与踩坑记录见 [docs/功能详解.md](docs/功能详解.md)。

## 下载

| | 地址 |
| --- | --- |
| GitHub Releases | <https://github.com/xiexinsui/Android-Tool-Cabinet-APP/releases> |
| Gitee Releases | <https://gitee.com/xiexinsui/Android-Tool-Cabinet-APP/releases> |

每个 Release 附 `ToolKit-<版本>.apk`（release 签名，v2 签名方案）与 SHA-256 校验值。

> **从 debug 包升级请先卸载**：release 与 debug 签名不同，直接覆盖安装会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。

## 构建

```bash
# 1. 先交叉编译 FreeRDP + OpenSSL 静态库（内置远程桌面必需，需 Git Bash + NDK 自带的 make + perl）
bash third_party/build-android.sh

# 2. 再打 APK
./gradlew assembleRelease     # 或 assembleDebug
# 产物：app/build/outputs/apk/release/ToolKit-<版本>.apk
```

环境要求、签名配置、镜像说明与常见安装问题见 [docs/构建与安装.md](docs/构建与安装.md)。

## 依赖与开源项目

本工程站在以下开源项目的肩膀上，逐项致谢（许可均为允许再分发 / 商用的类型）：

| 项目 | 许可 | 用在哪 |
| --- | --- | --- |
| [FreeRDP](https://github.com/FreeRDP/FreeRDP) 3.28.0 | Apache-2.0 | 内置远程桌面的协议层（NLA/CredSSP、TLS、位图与指针、RDPSND 音频、WinPR） |
| [aFreeRDP](https://github.com/FreeRDP/FreeRDP/tree/master/client/Android)（FreeRDP 官方 Android 客户端） | MPL-2.0 | `freerdpcore/` 直接是它 core 的裁剪：会话界面、触摸指针、键盘、剪贴板 |
| [OpenSSL](https://www.openssl.org/) 3.5.9 LTS | Apache-2.0 | FreeRDP 的 TLS / CredSSP 加密后端，静态链入 |
| [IronRDP](https://github.com/IronRDP/ironrdp) | MIT / Apache-2.0 | **1.x 的协议层**（Rust）。2.0 已整体换成 FreeRDP、不再链接它的代码；保留这一条是因为 1.x 的实测结论建立在它上面 |
| [jcifs-ng](https://github.com/AgNO3/jcifs-ng) 3.0.4 | LGPL-2.1 | 共享枚举（srvsvc）与 SMB 读写，默认引擎 |
| [SMBJ](https://github.com/hierynomus/smbj) 0.15.0 | Apache-2.0 | 可选的 SMB 读取引擎（实验） |
| [Bouncy Castle](https://www.bouncycastle.org/) | Bouncy Castle Licence | NTLMv2 / SMB3 加密原语（传递依赖） |
| [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android) 3.9.0 | MIT | USB 转串口（CH340/CH341、CP210x、FTDI、PL2303） |
| [AndroidX / Jetpack Compose / Material 3](https://developer.android.com/jetpack) | Apache-2.0 | 共享那条线的四页 Compose 界面 |
| [Coil](https://github.com/coil-kt/coil) 3.6.3 | Apache-2.0 | 缩略图与图片加载 |
| [Media3 / ExoPlayer](https://github.com/androidx/media) 1.11.1 | Apache-2.0 | 视频与音频播放 |
| [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) 2.1.5 | GPLv2 + Classpath Exception | API 24/25 上的 `java.time` 兜底 |
| STM32 **AN3155**（ST 应用笔记） | — | 串口 ISP 协议的字段依据 |
| **Microsoft 开放规范** MS-RDPBCGR / RDPEA / RDPEGDI / RDPEDISP / RDPEFS | — | RDP 协议字段与握手顺序的依据 |
| **Windows「远程桌面连接」(mstsc)** 与 **Windows App** | — | 连接质量对话框、触摸板手势与会话界面的交互参考（只观察运行界面，不反编译、不复制资源） |
| [KDE Connect](https://kdeconnect.kde.org/) / [LocalSend](https://localsend.org/) / [Syncthing](https://syncthing.net/) | — | 共享页多选、收藏、传输队列等交互的灵感 |

构建期还需要 Android NDK、CMake + Ninja、GNU make、perl（OpenSSL 的 `Configure`）、Gradle、Kotlin、Node.js（仅图标脚本），它们不进 APK；完整清单与换机器要装什么见 [docs/功能详解.md](docs/功能详解.md#原生层依赖) 与 [third_party/README.md](third_party/README.md)。

间接依赖（slf4j-api、mbassador、asn-one 等）与逐条许可核对方式见 [docs/功能详解.md](docs/功能详解.md#依赖)。

## 文档

| 文件 | 内容 |
| --- | --- |
| [docs/功能详解.md](docs/功能详解.md) | 每个功能的完整说明、实测数据、排障记录、依赖表、目录结构、原生层构建工具清单 |
| [docs/构建与安装.md](docs/构建与安装.md) | 环境要求、命令行 / Android Studio 构建、签名、安装到手机、无线调试常见问题 |
| [docs/开发约定.md](docs/开发约定.md) | 入库范围、隐私占位约定、换行符、提交信息格式、权限与写死上限、已知问题 |
| [CHANGELOG.md](CHANGELOG.md) | 每次推送的变更说明（新增 / 修改 / 修复 / 移除 / 验证） |
| [third_party/README.md](third_party/README.md) | FreeRDP + OpenSSL 交叉编译的版本、来源、许可与踩坑记录 |

## 注意事项

- **局域网扫描是真实网络行为**：一轮会向网段内每个地址发 TCP SYN、一次 UDP 137 广播、mDNS 浏览与 SSDP M-SEARCH。公共 WiFi 或严格管理的内网会把它判成扫描行为，不确定就别扫
- **共享页的写操作是真的写**：删除直接在共享上生效、撤不回来（有二次确认）；同名文件自动加 `(2)`，不覆盖
- **固件下载有变砖风险**：烧录会擦除片内 Flash，选项字节改写可能导致读保护、调试口关闭。操作前先用「读回」备份原片，确保供电稳定、串口线共地
- **分贝精度**：手机麦克风无声学标定，绝对精度约 ±3–10 dB，是参考级工具，不能替代声级计
- **USB 功能只能真机验证**：模拟器没有 USB 宿主，固件下载必须在带 OTG 的实机上测

## 许可

本工程以 **Apache License 2.0** 发布，全文见 [LICENSE](LICENSE)。

第三方组件的许可以「依赖与开源项目」一节为准；LGPL（jcifs-ng）与 GPLv2 + Classpath Exception（desugar_jdk_libs）的合规方式见 [docs/功能详解.md](docs/功能详解.md#依赖)。