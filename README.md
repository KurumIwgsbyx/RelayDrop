# RelayDrop

**拖入即传，拖出即用** —— 轻量化局域网跨设备文本 / 图片 / 文件中转站，包含 **Python 服务端**、**Windows 桌面端（WPF）** 与 **Android 客户端（Kotlin）**。

<p align="center">
  <sub>▲ <b>三端同屏实时同步演示</b>（左：发送端手机 · 中：接收端手机 · 右：接收端 Windows）— 点击下方播放器直接观看</sub>
</p>

https://github.com/user-attachments/assets/7dc40008-99c7-4c93-a846-af32f08b32a1

---

## 为什么做 RelayDrop？

市面上大多数局域网传输工具依然是“打开 App → 选择文件 → 等待发送 → 去下载目录找文件”的传统步骤。RelayDrop 面向**高频日常图文/文件流转**，把整个过程压缩成一步直觉交互：

- **随手拖入即传**：电脑端拖到桌面极简悬浮胶囊、手机端拖到磨砂悬浮面板或系统分享直传；
- **无感实时同步**：SSE + UDP 局域网广播双通道推送，收到后自动静默预缓存到本地；
- **随手拖出即用**：无需打开文件管理器，直接从置顶面板/悬浮窗按住卡片拖进微信、QQ、浏览器或任意文件夹。

---

## 演示与界面

### 1. 演示视频

- **三端实时同步**（见页面顶部播放器）：一键贴传文本、悬浮窗双区拖放（左侧本机暂存 / 右侧上传中转站）、手机与 Windows 毫秒级同步到达及原生 Toast 通知（[本地源文件](./Assets/demo-3way.mp4)）。

**Windows 完整工作流**：资源管理器拖拽至悬浮胶囊上传 → 右键胶囊呼出剪贴板历史 → 打开置顶大面板 → 直接把图片拖入微信发送。

https://github.com/user-attachments/assets/5a5f364c-cfa9-480c-87ab-89245a7dc14e

**Android 悬浮窗跨 App 拖出**：在 QQ / 微信聊天界面上方直接唤出悬浮面板，将文本、图片、文件拖拽进聊天框秒发。

https://github.com/user-attachments/assets/e8575402-a90c-45ee-ad45-3afe1cc8f85d

### 2. 界面预览

<p align="center">
  <img src="./Assets/win-panel.png" alt="Windows 主面板与悬浮胶囊" width="76%" />
  <img src="./Assets/win-clipboard.png" alt="Windows 右键剪贴板历史选择器" width="21%" />
  <br />
  <sub>左：Windows 主面板（自适应多列瀑布流 + 桌面悬浮胶囊） · 右：右键胶囊呼出的系统剪贴板历史选择器</sub>
</p>

---

## 进阶交互与设计机制

> 常规按钮与拖拽操作见界面即可上手，以下仅说明**非显而易见的交互逻辑**、**数据回收机制**与**最佳体验配置**。

### 1. 隐藏交互与手势

- **Windows 悬浮胶囊**
  - **左键单击 / 连续点击**：单击发当前剪贴板（支持文字、文件、PNG/DIB 截图）；连续点击按顺序轮发系统剪贴板历史 `#2`、`#3`…；右键直接呼出 **WinRT 剪贴板历史选择器**。
  - **常驻防丢失**：自动拦截并恢复 `Win+D` / `Win+M` 导致的意外隐藏。
- **Android 悬浮窗双分区拖入**
  - 支持在设置中切换分区方向与自定义高亮 Hex 色：
    - **左右对称（默认）**：左侧 → 存入**本机暂存** · 右侧 → 上传**局域网服务器**
    - **上下对称**：上部 → 上传**局域网服务器** · 下部 → 存入**本机暂存**
- **Android 悬浮窗进阶手势**
  - **文本卡片**：短按复制；**长按卡片（或长按「复制」）**通过无障碍直接粘贴到当前光标输入框；**长按并拖动**发起跨应用原生拖放。
  - **图片 / 文件卡片**：长按卡片主体原生拖出到其他 App；**长按图片「下载」按钮**直接复制原图到剪贴板。
  - **长按刷新按钮**：忽略本地隐藏记录，直接强行同步。
- **双端隐藏同步与搜索**
  - 主界面 **3 秒内连按 3 次「同步」**：唤出高级同步（强行拉取最近 15 条 / 彻底同步服务端全库）。
  - Windows 搜索框支持直接输入日期（如 `11/18`）按天筛选；图片右键区分「复制图像（`Ctrl+V` 贴图）」与「复制文件」。

### 2. 数据生命周期与防误删

| 层级 | 默认行为 | 自动回收 | 防误删保障 |
| --- | --- | --- | --- |
| **Windows 后台暂存** | 收到远端文件后自动 2 路并发静默预缓存至 `cache/files/` 供即时拖出（不回拉自身上传） | 留存 **3 天**（每小时自动清理） | 点击正式下载后直接**移动**至下载目录（重名自动编号，不留双份），标记后永不自动清理 |
| **Android 本机暂存** | 拖入「本机」分区的内容仅留存本机私有目录，不广播不上云 | 留存 **3 天** → 进入**本机回收站（14 天）** → 物理删除 | 回收站内随时可恢复；已保存到相册/下载目录的文件不受影响 |
| **客户端防回溯** | 「仅删本地 / 清空本地」只隐藏本地视图并记录防回溯 ID（上限 **500 条**） | 常规同步（最近 **15 条**）自动跳过 | 服务端数据完好，连按 3 次同步即可随时拉回 |
| **服务端软删除** | 活跃库默认 **30 天 / 300 条**（表单 ≤512 MB，流式 `PUT` ≤8 GB） | 删除或淘汰条目先移入服务端 `trash/` 保留 **30 天** | 服务端回收站无客户端接口，彻底杜绝误删 |

### 3. 最佳体验配置

- **Android**：将应用**电池优化设为「不受限制」**并开启后台自启/锁后台（防止休眠杀掉 `:listener` 长连接）；授予**悬浮窗**与**无障碍增强**（穿透三星 One UI 智能拖放全屏拦截 + 解锁长按直贴）。
- **Windows**：开启系统剪贴板历史（`Win + V`）；在专用网络防火墙放行 `8787/TCP` 与 `8788/UDP`。
- **局域网**：建议在路由器 DHCP 为服务端主机固定内网 IP。

### 4. 工程实现亮点

- **双通道实时推送**：HTTP SSE + UDP 8788 广播（文本带全文、图片带缩略图、≤32 KB 小文件内联，单包自动裁剪 ≤1400 B），通过 `X-Relay-Client` 过滤自身回声。
- **极致轻量无臃肿**：服务端单文件纯 Python 标准库（仅缩略图可选 `Pillow`），内置网页端与**损坏 PNG Chunk CRC 内存自动修复**；Android 端**零第三方依赖**（纯 Android SDK + Kotlin）；Windows 端为原生 .NET 8 WPF，附带 **15 项端到端集成测试**及剪贴板占用冲突自动重试。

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

Copyright (c) 2026 Kurumiwgsbyx. **All Rights Reserved.**

本仓库仅用于个人项目作品展示与技术交流，**未授予任何开源许可**。未经作者书面许可，禁止任何形式的复制、修改、分发、二次衍生或商业使用（详见 [LICENSE](LICENSE)）。
