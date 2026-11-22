# Salt Reactor

Salt Player for Windows 的创意工坊（Mod）插件：把 Salt Player **正在播放的真实声音**
驱动为一个独立的 RBMK 反应堆控制棒阵列可视化窗口。

- 709 根控制棒，WebGL2 实时渲染，视觉与动画沿用开源项目
  [reactor-webgl](https://github.com/tol127/reactor-webgl)（MIT）。
- 音频经 **WASAPI Process Loopback** 只捕获 Salt Player 进程树的声音，FFT 后送入本地
  WebGL 页面；音频不上传、不录制、不落盘。
- 反应堆是**独立窗口、独立进程**：不修改 Salt Player 本体，不替换其界面，关闭窗口即回收
  显卡渲染与音频设备。

## 使用

1. 在 Salt Player 的「创意工坊 / Mod」中导入 `build/libs/plugin-io.github.saltreactor-1.0.0.spmod`
   （由官方导入流程安装，无需手工复制文件）。
2. 启用 Salt Reactor，打开插件的配置页。
3. 点击「打开反应堆」，会出现独立的反应堆窗口；重复点击只会聚焦已打开的窗口。
4. 播放音乐，控制棒随真实频谱运动；暂停时自然回落，切歌无需重启窗口。

配置页提供：打开/关闭反应堆、运行状态、日志目录、灵敏度、运动平滑度、Bloom 开关、
帧率上限（30/60/120）、窗口置顶（默认关闭）、全屏、音频采集源、恢复默认设置。
配置项与窗口内设置是同一份数据（`reactor.json`），不存在两套互相冲突的设置。

窗口操作：拖动旋转视角、滚轮缩放、`F11` 切换全屏、`Esc` 退出全屏。窗口位置、大小与
全屏状态会记忆；最小化时自动暂停渲染与频谱刷新。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| 系统 | Windows 10/11 x64（进程音频捕获需要 Windows 11 Build 22000+ 或 Server 2022） |
| Salt Player for Windows | 1.19.x（Workshop API 0.1.0-dev23），Java 25 运行时 |
| WebView2 Runtime | 必须已安装；插件只检测并提示，不会静默下载安装 |
| 音频输出 | 共享模式即可；独占模式下系统不会向其他进程提供混音，插件会报告无法捕获 |

Windows 10 或不满足进程捕获条件的系统上，可在配置页把「音频采集源」切换为
「系统输出（可能含其他程序）」。插件不会伪造频谱：无法真实捕获时会明确说明原因。

## 验收状态

| 项目 | 状态 |
| --- | --- |
| 插件与原生辅助程序编译 | 已完成（Gradle `plugin` 任务） |
| `.spmod` 结构与清单校验 | 已自动测试（`gradlew smokeTest`） |
| 窗口启动 / 重复打开单实例 / 关闭回收 / 中文与空格路径 | 已自动测试（`gradlew smokeTest`） |
| WASAPI 进程回环 → FFT → WebGL 真实音频链路 | 已用真实 PCM 进程实测（`active=true`、`energy≈0.23`，静音时为 0） |
| 在真实 Salt Player 中导入 `.spmod` 并逐项点击配置页按钮 | 待人工验收 |
| 独占模式、音频设备切换、多显示器 / 高 DPI、关闭后显存释放 | 待人工验收 |

插件不会伪造频谱：无法真实捕获时会明确说明原因，控制棒保持静止而不是假装在动。

## 构建

环境：JDK 25、Windows 自带 .NET Framework 4.8 的 `csc.exe`（无需安装 .NET SDK）、
可访问 JitPack/Maven/Google/NuGet 的网络（Gradle 用户目录可配置代理）。

```bash
# Windows
set JAVA_HOME=D:\SDK\Jdk\jdk25
set GRADLE_USER_HOME=D:\SDK\GradleUserHome
gradlew.bat plugin
```

产物：`build/libs/plugin-io.github.saltreactor-1.0.0.spmod`

构建步骤会自动完成：

1. 从 NuGet 下载并解压 WebView2 SDK（版本在 `gradle.properties`）；
2. 用系统的 C# 5 编译器编译 `native/SaltReactor.Core` 为 `SaltReactor.Window.exe`；
3. 把 WebGL 资源、原生 exe、WebView2 DLL 与许可证打进 `.spmod`。

## 架构

```
Salt Player (Java 25)
 └─ Salt Reactor 插件（Kotlin）
     ├─ 配置页按钮 → 启动/聚焦/关闭
     └─ 命名管道（当前用户）⇄ SaltReactor.Window.exe（独立进程）
                                 ├─ WinForms + WebView2 + WebGL2（本地 webgl/ 资源）
                                 └─ WASAPI Process Loopback → FFT（2048 点 / 1024 bin）
                                       └─ PostWebMessageAsJson → app.js（原版渲染逻辑未改）
```

- 插件首次打开时把 `native/` 与 `webgl/` 资源解包到
  `%LOCALAPPDATA%\SaltReact\helper\runtime`，不写 Salt Player 安装目录。
- 窗口关闭、插件停用或 Salt Player 退出时，辅助进程随之结束并释放 WebGL 与音频设备。
- WebGL 页面由 WebView2 的虚拟主机映射加载本地文件，不启动任何 HTTP 服务。

详见 `docs/ARCHITECTURE.md`。

## 已知限制

- 独占模式音频输出下无法捕获（系统限制，插件会提示）。
- Windows 10 不支持进程级 Loopback，只能使用系统输出回退。
- 首次打开窗口需要解包资源并初始化 WebView2，约 1–3 秒；之后复用缓存。
- 高 DPI、多显示器与设备切换已实现，仍需在更多设备组合上人工验收。

## 许可证

- 本项目：MIT（`LICENSE`）。
- reactor-webgl：MIT，见 `licenses/Reactor-WebGL-MIT.txt`。
- WebView2 SDK：Microsoft 许可条款，见 `licenses/WebView2-SDK-LICENSE.txt`。
- 其他组件与使用说明见 `THIRD_PARTY_NOTICES.md`。
