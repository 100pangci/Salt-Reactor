# Salt Reactor 架构说明

## 目标与边界

Salt Reactor 是 Salt Player for Windows 的创意工坊插件。它把播放器**正在播放的真实
声音**驱动为独立的 RBMK 反应堆控制棒可视化窗口，同时严格保持：

- Salt Player 原界面、操作与音频引擎不变；
- 反应堆运行在**独立进程、独立窗口**，不嵌入也不替换主界面；
- 只有用户打开窗口时才启动渲染与音频捕获，关闭即全部释放；
- 插件内部任何异常都不会中断播放或影响曲库。

## 进程与数据流

```
┌─────────────────────────────┐
│ Salt Player for Windows     │  Java 25 / PF4J
│  └ Salt Reactor 插件 (Kotlin)│
│      ├ 配置页按钮            │  preference_config.json → on_click 静态方法
│      ├ ReactorProcess        │  资源解包、生命周期、单实例
│      └ ReactorPipe (client)  │  命名管道，非阻塞写
└──────────┬──────────────────┘
           │ \\.\pipe\salt-reactor-control-<jvmPid>（仅当前用户）
┌──────────▼──────────────────┐
│ SaltReactor.Window.exe       │  独立进程（.NET Framework 4.8 + C# 5）
│  ├ ReactorWindow (WinForms)  │  窗口、全屏、DPI、位置记忆
│  ├ WebView2                  │  本地虚拟主机 → webgl/（无 HTTP 服务）
│  ├ ReactorAudioCapture       │  WASAPI Process / System Loopback
│  ├ FftSpectrum               │  2048 点 FFT → 1024 bin（复刻 AnalyserNode）
│  └ ControlPipe (server)      │  每行一个 JSON 对象
└──────────┬──────────────────┘
           │ PostWebMessageAsJson（约 1.4 KB/帧，仅进程内存）
┌──────────▼──────────────────┐
│ webgl/（reactor-webgl 原版）  │
│  ├ app.js   渲染/相机/Bloom   │  几何与动画算法未修改
│  └ bridge.js 音频输入替换      │  window.__reactorHost
└─────────────────────────────┘
```

## 关键设计

### 1. 不伪造频谱

`FftSpectrum` 精确复刻 Chromium `AnalyserNode`：

1. 立体声下混为 `0.5*(L+R)`；
2. Blackman 窗 `0.42 - 0.5cos(2πi/N) + 0.08cos(4πi/N)`；
3. 2048 点 radix-2 FFT，幅度 `/N`；
4. 线性幅度域平滑 `0.75*old + 0.25*new`；
5. `20log10` 后映射到 0–255 字节。

这样上游 `app.js` 的频率→控制棒映射、`pow(amp,1.7)*gain`、`target = 0.07 + amp*4.8`
与原始视觉完全一致。进程捕获不可用时，插件明确报告原因并停止，不产生假数据。

### 2. 音频捕获策略

| 模式 | 实现 | 说明 |
| --- | --- | --- |
| 进程（默认） | `VAD\Process_Loopback` + `ActivateAudioInterfaceAsync`，`PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE` | 只含 Salt Player 进程树；需 Windows 11 22000+ / Server 2022 20348+ |
| 系统输出（显式回退） | 默认渲染端点 + `AUDCLNT_STREAMFLAGS_LOOPBACK` | 可能包含其他程序，配置页有明确说明 |

- 共享模式、事件驱动；`AUTO_CONVERT_PCM | SRC_DEFAULT_QUALITY` 允许重采样到
  44.1 kHz / 立体声 / 16 bit，使频率映射与浏览器一致。
- 设备切换（`AUDCLNT_E_DEVICE_INVALIDATED`）自动重新激活并报告“正在重新连接”。
- 目标进程退出 → 状态 `stopped`；不支持 → `unsupported` 并给出系统版本说明。
- 静音包（`AUDCLNT_BUFFERFLAGS_SILENT`）按 0 采样处理，控制棒自然回落。
- 音频线程整体包了兜底 catch：任何异常只影响频谱，不会让辅助进程崩溃。

### 3. 单一设置来源

`preference_config.json` → Salt Player 配置存储 `reactor.json` → 插件读取 →
命名管道 `{"cmd":"settings",...}` → 窗口 → 页面 `applyHostSettings()`。

窗口内 `F11`/`Esc` 改变的全屏状态会经同一管道回报，插件再写回 `reactor.json`，
因此配置页与窗口状态始终一致，没有第二套 WebGL 设置。

### 4. 生命周期与资源释放

- 插件 `start()` 只注册配置监听，**不启动**任何捕获或渲染。
- `openReactor` → `ReactorProcess.open()`：解包资源（按文件大小做增量校验）、
  以固定互斥体保证单实例、启动辅助进程。
- 重复点击 / 插件重启后再次打开：优先复用现有管道连接并发送 `focus`，
  不会产生第二个窗口。
- 窗口关闭 → 停止定时器、释放音频 COM 对象与 WebView2、退出进程。
- Salt Player 退出 → 辅助进程每秒检查父进程，自动关闭。
- 管道断开（插件被停用）→ 窗口自行关闭。
- 插件侧所有入口都包了 `runCatching`，异常只写日志与提示，不向宿主抛出。

### 5. 渲染与性能

- 默认 60 FPS，可配置 30/60/120；帧率由页面 `nextFrame()` 与窗口定时器双重限制。
- 最小化时窗口停止推送数据、页面停止渲染循环。
- 音频捕获在独立 MTA 线程；FFT 在窗口定时器线程；页面渲染在 WebView2 渲染进程。
- 每帧数据为 1024 字节频谱 + 少量数值，经 Base64 消息传递，不落盘、不上网络。
- 关闭窗口后 WebGL 上下文随 WebView2 进程销毁。

## 资源与分发

`.spmod` 结构：

```
classes/
  META-INF/MANIFEST.MF        PF4J 插件元数据
  native/SaltReactor.Window.exe
  native/Microsoft.Web.WebView2.*.dll
  native/WebView2Loader.dll
  webgl/{index.html,app.js,bridge.js,style.css}
  preference_config.json
  io/github/saltreactor/host/*.class
LICENSE / THIRD_PARTY_NOTICES.md / README.md
```

插件首次打开时把 `native/` 与 `webgl/` 复制到
`%LOCALAPPDATA%\SaltReact\helper\runtime`，后续按文件大小校验复用；
不向 Salt Player 安装目录写入任何文件。

## 已知风险

- WebView2 Runtime 是外部依赖：仅检测并提示，不自动安装。
- 进程 Loopback 需要较新的 Windows；旧系统只能用系统输出回退。
- WebView2 的 `SetVirtualHostNameToFolderMapping` 使用 `.local` 域名在个别环境
  可能有导航延迟，若出现可改用 `.test`。
