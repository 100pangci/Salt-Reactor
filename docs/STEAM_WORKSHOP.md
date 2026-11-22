# Steam 创意工坊发布指南

本文件用于把 Salt Reactor 发布到 Salt Player for Windows 的 Steam 创意工坊。

## 1. 发布入口

官方发布工具内置在 Salt Player 中，不在 Steam 创意工坊网页上传：

1. Steam 库 → 右键 **Salt Player for Windows** → 属性 → 启动选项。
2. 填入 `--workshop-publisher`。
3. 通过 Steam 启动 Salt Player。
4. 打开 **创意工坊 → 创意工坊创作中心**。
5. 选择 **发布新 Mod**。

上传器**只接受 `.spmod` 文件**，封面图支持 PNG / JPG / GIF 且小于 1 MB。

## 2. 发布前构建

```bat
set JAVA_HOME=D:\SDK\Jdk\jdk25
set GRADLE_USER_HOME=D:\SDK\GradleUserHome
gradlew.bat clean plugin smokeTest
```

确认：

- [ ] `build/libs/plugin-io.github.saltreactor-1.0.0.spmod` 已生成；
- [ ] `gradlew.bat smokeTest` 输出 `SMOKE: PASS`；
- [ ] 包内包含 `classes/native/SaltReactor.Window.exe` 与 WebView2 DLL；
- [ ] 包内包含 `classes/webgl/` 四个资源文件；
- [ ] 包内含 `LICENSE`、`THIRD_PARTY_NOTICES.md`、`README.md`。

版本号在 `gradle.properties` 的 `pluginVersion` 中修改；发布更新时必须递增，
并在上传器里填写更新说明。

## 3. 上传字段

### 标题

```
Salt Reactor — 真实音频驱动的 RBMK 控制棒反应堆
```

（Steam 工坊标题有长度限制，可简化为 `Salt Reactor · 声场反应堆`。）

### 描述

见 `docs/workshop/description.bbcode`（可直接粘贴到 Steam 工坊的描述框）。
描述使用 Steam 支持的 BBCode：`[h1]`、`[b]`、`[list]`、`[url]`、`[img]`。

要点必须写清：

- 只捕获 Salt Player 正在播放的声音，音频不上传、不录制、不落盘；
- 独立窗口，不修改播放器界面；关闭窗口即释放 GPU 与音频设备；
- 需要 Windows 11 22000+ / Server 2022 才能使用进程级捕获，
  旧系统可在设置中显式切换到“系统输出”；
- 依赖 WebView2 Runtime（Win11 通常已预装），插件不会自动安装；
- 独占模式音频输出下无法捕获，这是系统限制。

### 封面

- 格式：PNG / JPG / GIF，< 1 MB。
- 建议尺寸：512×512 或 16:9 的 1280×720（Steam 会自行裁切）。
- 画面建议：深色堆芯背景 + 发光控制棒阵列，标题 “SALT REACTOR”。

## 4. 可见性

- 新条目默认 **私有**，先自行订阅测试，再在 Steam 物品页接受协议后设为公开。
- 首次公开前用另一个 Steam 账号验证一次订阅→启用→打开→播放→关闭的完整流程。

## 5. 更新流程

1. 递增 `pluginVersion`，构建新的 `.spmod`。
2. 创作中心 → **已上传 Mod** → 选择条目 → 替换插件包。
3. 填写更新说明（示例）：

```
1.0.1
- 修复音频输出设备切换后控制棒短暂静止的问题
- 降低最小化时的内存占用
```

4. 更新不会改变条目的可见性；旧版本订阅者由 Steam 自动更新。

## 6. 发布检查清单

已自动验证（每次 `gradlew smokeTest` 都会重跑）：`.spmod` 清单与资源完整性、
`preference_config.json` 的按钮目标、辅助窗口启动、重复打开单实例、关闭回收、
中文与空格路径。真实音频链路已单独实测通过。

下列条目必须在真实 Salt Player + Steam 环境中人工确认：

- [ ] 在真实 Salt Player + Steam 环境中导入 `.spmod` 并启用
- [ ] 配置页四个按钮均可用（打开 / 关闭 / 状态 / 日志）
- [ ] 重复点击“打开反应堆”只聚焦、不新开窗口
- [ ] 播放音乐时控制棒随真实频谱运动，低/中/高频有区分
- [ ] 暂停时控制棒自然回落，不残留高位
- [ ] 切歌无需关闭重开窗口
- [ ] 关闭窗口后任务管理器中无 `SaltReactor.Window.exe`
- [ ] 关闭 Salt Player 后辅助进程自动退出
- [ ] 插件异常（如未安装 WebView2）不导致播放器崩溃
- [ ] 中文用户名、包含空格的安装路径均可正常运行
- [ ] 多显示器、高 DPI、全屏 / 退出全屏正常
- [ ] 独占模式与无音频设备时给出明确提示而非静默失败
