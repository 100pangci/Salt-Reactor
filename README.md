# 椒盐反应堆

<a name="project-top"></a>

<p align="center"><img src=".github/readme-banner.svg" width="100%" alt="Salt Player / Windows — A reactor in rhythm"></p>

<p align="center"><a href="#guide-1">安装与使用</a> &nbsp; · &nbsp; <a href="#guide-2">音频是怎么同步的</a> &nbsp; · &nbsp; <a href="#guide-3">构建</a></p>

Salt Player for Windows 的创意工坊插件。在播放器的「正在播放」界面，用原生 Compose Canvas 绘制 709 根由当前音乐驱动的控制棒。不弹窗，不需要 WebView，不采集系统混音、麦克风或其他应用的声音。

<a name="guide-1"></a>

## 安装与使用

1. 使用 **Salt Player for Windows**。插件会自动定位界面挂载点，已用 1.20.0 和 1.19.3 的应用包验证。播放器更新若只改变内部类名，不需要手动适配；若歌词界面或 Workshop 接口发生变化，插件可能无法挂载，此时保留播放器原生界面。
2. 需要 **Windows 10 版本 2004（build 19041）或更高**，或 Windows 11。插件通过随包附带的 WASAPI 进程回环助手读取 Salt Player 自身进程树的播放输出，不需要安装 FFmpeg 或其他解码器。
3. 从 [GitHub Releases](https://github.com/100pangci/Salt-Reactor/releases/latest) 下载 `.spmod`，在 Salt Player 的「创意工坊 / Mod」导入。启用插件时勾选「类转换」和「读取媒体库」权限。前者用于挂载原生界面，后者是播放器提供当前曲目所必需的；插件不会遍历媒体库或修改播放器文件。
4. 播放曲目，展开「正在播放」并打开播放器的歌词区域。堆芯显示在歌词后方，收起歌词时一同消失，无需打开实验室的「音频可视化」。

堆芯随歌词区域大小自适应缩放，默认压低亮度，让原生歌词仍清晰可读。封面保持原样。控制棒的强峰值会逐渐压缩，不会同时撞上同一高度；控制棒从顶盖到底部保持等宽一体；切伦科夫光源位于堆芯底部：控制棒稍微抬起，缝里就能看到蓝光；棒身反光从根部向上衰减，柔和地铺过侧面，外圈也不会只亮两条边。控制棒回落时，露出的蓝光平滑淡去。堆芯网格使用局部子像素采样，减轻棒体移动时缝隙亮点的跳变；不对歌词或播放器界面重采样。视角固定，不拦截鼠标操作。

模组配置中的「只显示反应堆」默认关闭。开启后，展开歌词区域时不显示歌词，只显示堆芯；仍可用播放器的歌词按钮把整个区域收起。「隐藏播放器底部频谱」独立控制宿主的底部细频谱，默认关闭。其余选项的默认值见[模组配置](src/main/resources/preference_config.json)。

| 选项 | 默认值 | 可选范围 |
| --- | --- | --- |
| 控制棒灵敏度 | 1.4 | 0.3–3.0，每次调整 0.1 |
| 运动平滑度 | 75.0% | 0.0%–95.0%，每次调整 0.1 个百分点 |
| 缝隙蓝光 | 开启 | 开启或关闭 |
| 帧率上限 | 60 FPS | 30、60 或 120 FPS |

### 控制棒不动时

- 提示「请授予『读取媒体库』权限」时，检查模组权限。提示「无法获取当前曲目」时，先确认播放器已加载曲目。
- 提示「未收到播放器音频」时，先确认正在播放，再尝试切换到共享输出。独占或 ASIO 输出可能绕过共享混音。
- 提示「无法启动播放器音频采集」时，检查安装包是否包含 `classes/native/salt-reactor-spectrum.exe`。非 Windows 构建不含此助手，请使用 Windows 构建的发布包，重新展开歌词区域再试。

插件不会回退到麦克风或系统录音。网络媒体只要由播放器实际输出声音就可以驱动面板。

<a name="guide-2"></a>

## 音频是怎么同步的

插件随包附带一个小型原生助手，通过 Windows 的进程级回环（WASAPI process loopback）只捕获 Salt Player 进程树的播放输出，经标准输出送入插件内存。插件在后台用 FFT 计算频谱。暂停时控制棒回落；恢复播放后自动跟随；切歌和拖动进度条时按新声音更新。系统提示音、其他应用、麦克风以及共享混音中的其他声音都不参与。

因此画面反映播放器实际输出的声音：播放器的音量、均衡器和淡入淡出会影响控制棒；系统静音或音量调到零时堆芯静止。插件不上传音频、不录制输出，也不在磁盘上保存音频数据；回环数据只在内存中经过 FFT。

<a name="guide-3"></a>

## 构建

需要 JDK 25。原生助手使用 Windows 自带的 .NET Framework 4.8 编译器（`csc.exe`）构建；非 Windows 环境可以编译和测试 JVM 部分，但不会生成 Windows 助手。

```bat
gradlew.bat plugin smokeTest
```

- 插件包路径为 `build/libs/plugin-io.github.saltreactor-<pluginVersion>.spmod`。
- 自动验证：包结构、GPL 许可证与原生助手、挂载点识别、播放时钟、流式 PCM/FFT、原生控制棒数量与几何。可向 `smokeTest` 传 `"-PhostArchives=C:/path/to/app/ffmpeg-x64.dll"`，在实际播放器应用包上额外检查挂载目标与方法签名；Windows 下多个路径用分号隔开。
- 参阅[实际播放器验收清单](docs/STEAM_WORKSHOP.md)和[实现与限制](docs/ARCHITECTURE.md)。

## CI 与发版

[GitHub Actions](https://github.com/100pangci/Salt-Reactor/actions) 在 Windows 上用 JDK 25 检查向 `main` 提交的 PR 与推送，构建并测试 `.spmod`。测试通过后可从对应运行的 Artifacts 下载试用包。

正式发布时，先更新 `gradle.properties` 中的 `pluginVersion`，合入 `main` 并等待 CI 通过，再推送对应的 `v` 前缀标签（如 `v3.0.0`）。Actions 会确认标签与版本一致、提交在 `main` 上，重新构建并测试，然后创建 GitHub Release 并附上 `.spmod` 和 SHA-256 校验文件。不手动上传本地构建的安装包。

## 许可证

Copyright © 2026 Salt Reactor contributors.

本项目自有源代码以 [GNU General Public License v3.0](LICENSE)（GPL-3.0-only）发布。WASAPI 进程回环助手改编自 [SPW-island](https://github.com/GaBoron/SPW-island)（GPL-3.0-only）。从 GitHub 的[发布页面](https://github.com/100pangci/Salt-Reactor/releases)选择与 `.spmod` 相同的版本，即可下载对应的完整源代码（`Source code`）。

第三方素材与代码保留各自的许可证；反应堆布局参考的 `reactor-webgl` 仍为 MIT，详见[第三方声明](THIRD_PARTY_NOTICES.md)。

---

<p align="center"><a href="https://github.com/100pangci">100pangci</a> &nbsp; · &nbsp; <a href="#project-top">↑ Salt-Reactor</a></p>
