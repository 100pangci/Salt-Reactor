# 椒盐反应堆

Salt Player for Windows 的创意工坊插件。在播放器的「正在播放」界面，用原生 Compose Canvas 绘制 709 根由当前曲目频谱驱动的控制棒。不弹窗，不需要 WebView，不采集播放器或系统的音频输出。

## 安装与使用

1. 使用 **Salt Player for Windows 1.19.3**。内嵌使用 Workshop UI Hook，后续播放器版本若改变界面实现，需要重新适配。
2. 安装 [FFmpeg](https://ffmpeg.org/download.html)，将包含 `ffmpeg.exe` 的目录加入 `PATH`。重新启动 Salt Player；若从 Steam 启动且新环境变量还没生效，重启 Steam。
3. 从 [GitHub Releases](https://github.com/100pangci/Salt-Reactor/releases/latest) 下载 `.spmod`，在 Salt Player 的「创意工坊 / Mod」导入。启用插件时勾选「类转换」和「读取媒体库」权限。前者用于挂载原生界面，后者是播放器读取当前曲目所必需的；插件不会遍历媒体库或修改播放器文件。
4. 播放本地曲目，展开「正在播放」并打开播放器的歌词区域。堆芯显示在歌词后方，收起歌词时一同消失，无需打开实验室的「音频可视化」。

堆芯随歌词区域大小自适应缩放，默认压低亮度，让原生歌词仍清晰可读。封面保持原样。控制棒的强峰值会逐渐压缩，不会同时撞上同一高度；控制棒从顶盖到底部保持等宽一体；切伦科夫光源位于堆芯底部：控制棒稍微抬起，缝里就能看到蓝光；棒身反光从根部向上衰减，柔和地铺过侧面，外圈也不会只亮两条边。控制棒回落时，露出的蓝光平滑淡去。堆芯网格使用局部子像素采样，减轻棒体移动时缝隙亮点的跳变；不对歌词或播放器界面重采样。视角固定，不拦截鼠标操作。

模组配置中的「只显示反应堆」默认关闭。开启后，展开歌词区域时不显示歌词，只显示堆芯；仍可用播放器的歌词按钮把整个区域收起。「隐藏播放器底部频谱」独立控制宿主的底部细频谱，默认关闭。配置页也可开关「缝隙蓝光」，并调整灵敏度、平滑度和帧率上限。灵敏度和平滑度的滑杆在拖动时就按 0.1 吸附，读数显示一位小数；平滑度的单位是 0.1 个百分点。

如果面板显示找不到 FFmpeg 或当前曲目无法分析，控制棒保持静止。不会回退到系统录音。网络媒体和不能定位到独立音频文件的曲目不支持；以 CUE 切分、但宿主未提供文件内起始位置的曲目不保证同步。

## 音频是怎么同步的

插件通过 Workshop API 获得当前曲目的本地文件和播放位置。FFmpeg 只静默解码播放点附近的片段；插件在后台用 FFT 计算频谱。暂停时控制棒回落，切歌或拖动进度条时按新时间读取。系统提示音、其他应用、共享或独占输出模式都不参与计算。插件不上传音频、不录制输出，也不在磁盘上保存解码的音频。

## 构建

需要 JDK 25。FFmpeg 不是编译或打包依赖；将它加入 `PATH` 可运行完整的音频烟雾测试。

```bat
gradlew.bat plugin smokeTest
```

- 插件包路径为 `build/libs/plugin-io.github.saltreactor-<pluginVersion>.spmod`。
- 自动验证：包结构、播放时钟、原生控制棒数量，以及本地 WAV/FLAC/MP3 解码、静音、跳转和切换曲目。
- 实际播放器验收清单见 `docs/STEAM_WORKSHOP.md`。实现与限制见 `docs/ARCHITECTURE.md`。

## CI 与发版

[GitHub Actions](https://github.com/100pangci/Salt-Reactor/actions) 在 Windows 上用 JDK 25 和 FFmpeg 检查向 `main` 提交的 PR 与推送，构建并测试 `.spmod`。测试通过后可从对应运行的 Artifacts 下载试用包。

正式发布时，先更新 `gradle.properties` 中的 `pluginVersion`，合入 `main` 并等待 CI 通过，再推送对应的 `v` 前缀标签（如 `v2.0.10`）。Actions 会确认标签与版本一致、提交在 `main` 上，重新构建并测试，然后创建 GitHub Release 并附上 `.spmod` 和 SHA-256 校验文件。不手动上传本地构建的安装包。

## 许可证

Copyright © 2026 Salt Reactor contributors.

本项目自有源代码以 [Mozilla Public License 2.0](LICENSE)（MPL-2.0）发布。从 GitHub 的[发布页面](https://github.com/100pangci/Salt-Reactor/releases)选择与 `.spmod` 相同的版本，即可下载对应的完整源代码（`Source code`）。

第三方素材与代码保留各自的许可证；反应堆布局参考的 `reactor-webgl` 仍为 MIT，详见[第三方声明](THIRD_PARTY_NOTICES.md)。
