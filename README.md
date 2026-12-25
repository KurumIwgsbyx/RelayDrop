# RelayDrop

**拖入即传，拖出即用** —— 轻量化局域网跨设备文本 / 图片 / 文件中转站，包含 **Python 服务端**、**Windows 桌面端（WPF）** 与 **Android 客户端（Kotlin）**。

<p align="center">
  <a href="./Assets/demo-3way.mp4">
    <img src="./Assets/demo-3way-preview.jpg" alt="RelayDrop 三端同屏实时传输演示" width="100%" />
  </a>
  <br />
  <sub>▲ <b>三端同屏实时同步演示</b>（左：发送端手机 · 中：接收端手机 · 右：接收端 Windows）— <a href="./Assets/demo-3way.mp4">▶ 点击观看完整视频 (26.8s)</a></sub>
</p>

---

## 为什么做 RelayDrop？

市面上大多数局域网传输工具依然是“打开 App → 选择文件 → 等待发送 → 去下载目录找文件”的传统步骤。RelayDrop 面向**高频日常图文/文件流转**，把整个过程压缩成一步直觉交互：

- **随手拖入即传**：电脑端拖到桌面极简悬浮胶囊、手机端拖到磨砂悬浮面板或系统分享直传；
- **无感实时同步**：SSE + UDP 局域网广播双通道推送，收到后自动静默预缓存到本地；
- **随手拖出即用**：无需打开文件管理器，直接从置顶面板/悬浮窗按住卡片拖进微信、QQ、浏览器或任意文件夹。

---

## 演示与界面

### 1. 演示视频

| 场景 | 内容说明 | 视频 |
| --- | --- | :---: |
| **三端实时同步** | 一键贴传文本、悬浮窗双区拖放（左侧本机暂存 / 右侧上传中转站）、手机与 Windows 毫秒级同步到达及原生 Toast 通知 | [▶ 观看 demo-3way.mp4](./Assets/demo-3way.mp4) |
| **Windows 完整工作流** | 资源管理器拖拽至悬浮胶囊上传 → 右键胶囊呼出剪贴板历史 → 打开置顶大面板 → 直接把图片拖入微信发送 | [▶ 观看 demo-windows-workflow.mp4](./Assets/demo-windows-workflow.mp4) |
| **Android 悬浮窗跨 App 拖出** | 在 QQ / 微信聊天界面上方直接唤出悬浮面板，将文本、图片、文件拖拽进聊天框秒发 | [▶ 观看 demo-android-drag.mp4](./Assets/demo-android-drag.mp4) |

### 2. 界面预览

<p align="center">
  <img src="./Assets/win-panel.png" alt="Windows 主面板与悬浮胶囊" width="76%" />
  <img src="./Assets/win-clipboard.png" alt="Windows 右键剪贴板历史选择器" width="21%" />
  <br />
  <sub>左：Windows 主面板（自适应多列瀑布流 + 桌面悬浮胶囊） · 右：右键胶囊呼出的系统剪贴板历史选择器</sub>
</p>

---

## 核心亮点

- **「拖入即传，拖出即用」桌面体验（Windows）**
  - **桌面悬浮胶囊**：极简常驻桌面（自动防 `Win+D` 误隐藏），拖放文件即上传；左键单击秒发当前剪贴板，右键呼出 **WinRT 剪贴板历史选择器**（还原截图缩略图与复制记录，点击卡片即发）。
  - **静默预缓存 + 直接拖出**：收到远端图片/文件自动后台暂存到本地，置顶主面板内**直接按住卡片即可拖进聊天框或文件夹**，或右键复制原图/文件 `Ctrl+V` 粘贴。
  - **原生 Toast 通知**：收到推送时弹出带缩略图的 Windows 原生通知，支持不切窗口直接点「复制 / 下载」。
- **悬浮中转窗与双分区拖放（Android）**
  - **全局磨砂悬浮面板**：可收起为贴边胶囊，支持桌面快捷方式一键开关；支持系统“分享”菜单后台透明直传（不跳转主界面）。
  - **局域网 + 本机暂存双分区**：悬浮窗支持按左右或上下对称分区（可自定义高亮色），拖入一侧上传局域网中转站，拖入另一侧存入**本机暂存**（临时中转单机跨 App 素材，3 天进本机回收站、14 天自动清理）。
  - **无障碍增强（可选）**：开启后通过 `TYPE_ACCESSIBILITY_OVERLAY` 穿透三星 One UI「智能拖放」全屏拦截层实现免分屏直拖，并支持长按文字卡片自动粘贴到当前光标输入框（仅按需触发，不后台采集屏幕内容）。
- **双通道实时同步与防误删机制**
  - **SSE + UDP 8788 双通道**：文本直带全文、图片带缩略图、32 KB 以内小文件直接内联广播；通过 `X-Relay-Client` 自动过滤自身回声。
  - **本地/服务端解耦防误删**：客户端“仅删本地 / 清空本地”不影响服务端留存；3 秒内连按 3 次「同步」可呼出高级同步菜单（强行同步最近 15 条 / 彻底拉取全库）。服务端删除与超期淘汰均先移入**服务端内部回收站**（默认保留 30 天）。
- **统一克制的双端设计 + 极致轻量工程**
  - **视觉统一**：Windows 与 Android 采用一致的浅色 / 深色 / 跟随系统配色，支持自适应瀑布流、分类筛选与**日期快捷搜索**（如输入 `11/18` 筛选当日记录）。
  - **极简零臃肿**：服务端单文件纯 Python 标准库（仅缩略图可选 `Pillow`），支持最大 **8 GB** 流式上传、损坏 PNG CRC 内存自动修复，并内置网页版中转面板；Android 端**零第三方依赖**（纯 Android SDK + Kotlin）；Windows 端为原生 .NET 8 WPF，单目录便携运行并附带 15 项集成测试。

---

## 架构与目录结构

```text
┌───────────────────┐          HTTP (8787)          ┌───────────────────┐
│  Windows Client   │ ◄───────────────────────────► │   Relay Server    │
│  (WPF / .NET 8)   │ ◄──── SSE + UDP (8788) ────── │  (lan_relay.py)   │
└───────────────────┘                               └─────────▲─────────┘
                                                              │
                                           HTTP (8787) + SSE / UDP (8788)
                                                              │
                                                    ┌─────────▼─────────┐
                                                    │  Android Client   │
                                                    │  (Kotlin / SDK)   │
                                                    └───────────────────┘
```

```text
RelayDrop/
├── server/     # 官方 Python 参考服务端（单文件，纯标准库，跨平台）
├── windows/    # Windows 桌面端（C# / WPF / .NET 8 + 15 项集成测试）
├── android/    # Android 客户端（Kotlin / Gradle，零第三方库依赖）
└── Assets/     # 演示视频与界面截图
```

---

## 快速开始

### 1. 启动服务端（Linux / Windows / macOS / NAS / 树莓派 / Termux 通用）

服务端为单文件纯 Python 实现，不限定运行设备，有 Python 3 即可运行：

```bash
cd server
python3 lan_relay.py
```

如需为上传图片自动生成缩略图，可安装可选依赖 `Pillow`（不装也能正常运行）：

```bash
pip install -r requirements.txt
```

启动后访问 `http://<服务器局域网IP>:8787` 即可使用内置网页版中转面板。

**环境变量与保留策略（可选）**：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `LAN_RELAY_HOST` | `0.0.0.0` | HTTP 监听地址 |
| `LAN_RELAY_PORT` | `8787` | HTTP 监听端口 |
| `LAN_RELAY_UDP_PORT` | `8788` | 局域网事件广播 UDP 端口 |
| `LAN_RELAY_HOME` | `~/lanrelay` | 数据目录（存放 `files/`、`thumbs/`、`trash/`、`index.json`） |
| `LAN_RELAY_NAME` | 本机主机名 | `/api/v1/info` 返回的服务名称 |

可在数据目录下放置 `config.json` 自定义保留天数与条数上限（默认 `{"max_age_days": 30, "max_items": 300, "trash_days": 30}`）。后台常驻方式因平台而异，可自行配合 `systemd`、`nohup`、Docker（如需 UDP 广播请用 `host` 网络）或 Windows 任务计划程序托管。

---

### 2. 编译与运行 Windows 端

环境要求：Windows 10/11 + [.NET 8 SDK](https://dotnet.microsoft.com/)（确保 `dotnet` 在 `PATH` 中）。

```powershell
cd windows
.\build.bat        # 编译 Release -> windows\bin\Release\RelayDrop.exe
.\build_tests.bat  # 运行 15 项端到端集成测试
```

运行 `RelayDrop.exe` 后，点击主面板左上角的地址徽章（或右键系统托盘图标 → `设置服务器地址...`），填入你的服务端地址（如 `http://192.168.1.100:8787`）。配置与本地缓存默认保存在程序所在目录，绿色便携。

---

### 3. 编译与运行 Android 端

环境要求：JDK 17 + Android SDK（配置好 `JAVA_HOME`、`ANDROID_HOME` 或 `android/local.properties`）。

```powershell
cd android
.\gradlew.bat assembleDebug
```

安装生成的 `android/app/build/outputs/apk/debug/app-debug.apk`，在应用右上角设置中填写服务端地址即可。下载的文件会静默保存至 `Pictures/RelayDrop`（图片）或 `Download/RelayDrop`（其他文件），重名自动编号。

---

## 技术参考

<details>
<summary><b>HTTP / UDP 协议一览（便于自行用 Go / Rust / Node 重写服务端或扩展新客户端）</b></summary>

| 接口 | 说明 |
| --- | --- |
| `GET /` | 内置极简网页版中转面板 |
| `GET /api/v1/info` | 服务信息、端口与保留策略 |
| `GET /api/v1/health` | 健康检查与磁盘剩余空间 |
| `GET /api/v1/events` | SSE 实时事件流（`item_created` / `item_deleted` / `cleared`） |
| `GET /api/v1/items` | 条目列表（支持 `type` / `since` / `before` / `limit`，同时返回 `active_ids`） |
| `POST /api/v1/items` | 发送文本（JSON `{"text": "..."}`） |
| `POST /api/v1/files` | 表单上传文件（`multipart/form-data`，字段名 `file`，最大 512 MB） |
| `PUT /api/v1/files/<name>` | 流式上传大文件（最大 8 GB） |
| `GET /api/v1/items/<id>/content` | 下载内容（`?inline=1` 可内联预览） |
| `GET /api/v1/items/<id>/thumbnail?w=320` | 获取图片缩略图（需安装 Pillow） |
| `DELETE /api/v1/items/<id>` / `DELETE /api/v1/items` | 删除单条或清空（服务端内部软删除进回收站） |

- **回声过滤**：客户端在写请求中携带 `X-Relay-Client: <client-id>`，服务端会在 SSE 与 UDP 8788 广播事件中附带 `from.client`，接收端据此忽略自己刚刚发出的事件。
- **UDP 8788 广播载荷**：JSON 格式，单包自动裁剪在 1400 字节内（超长时优先移除内联 `thumbnail_b64` / `content_b64` 或截断预览文本，客户端可再按 `id` 回源拉取完整内容）。

</details>

<details>
<summary><b>Android 端技术笔记：三星 One UI「智能拖放」全屏拦截穿透方案</b></summary>

- **现象与根因**：在三星 One UI 单应用全屏模式下触发「智能拖放」（`com.samsung.android.onetouch`）时，系统会创建一层铺满全屏、可响应命中的透明系统窗（`type=2440`，WMS **Layer 23**），严格压在普通第三方悬浮窗 `TYPE_APPLICATION_OVERLAY`（`type=2038`，**Layer 11**）与普通 Activity（**Layer 2**）之上，导致普通悬浮窗只能收到 `ACTION_DRAG_STARTED` 却接不到 `ENTERED` / `DROP`。
- **落地方案**：
  1. 当用户开启可选的 `RelayPasteAccessibilityService` 后，同进程悬浮窗服务通过无障碍服务的 `WindowManager`（携带无障碍 `mWindowToken`）改挂 **`TYPE_ACCESSIBILITY_OVERLAY`（`type=2032`，Layer 31 > Layer 23）**，免分屏直接穿透拦截层；未开启无障碍时自动回退至 `TYPE_APPLICATION_OVERLAY` 并支持运行中热切换。
  2. 识别三星 OneTouch 特征（`ClipDescription.label == "OneTouchLongPress"` 或含 `IGNORE_LEFT_EDGE` / `IGNORE_RIGHT_EDGE` extras）时，跳过下层透明代理 Activity（Layer 2 会被 Layer 23 截断），直接由悬浮窗在 `ACTION_DROP` 中通过 `ContentResolver` 读取三星临时放行的共享 URI 流。
  3. 仅在用户主动触发悬浮窗拖放或长按文字直贴时按需调用无障碍能力，不在后台监听或采集屏幕内容。

</details>

---

## 版权声明

Copyright (c) 2026 Author of RelayDrop. **All Rights Reserved.**

本仓库仅用于个人项目作品展示与技术交流，**未授予任何开源许可**。未经作者书面许可，禁止任何形式的复制、修改、分发、二次衍生或商业使用（详见 [LICENSE](LICENSE)）。
