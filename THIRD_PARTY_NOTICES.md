# 第三方组件与许可声明

Salt Reactor 自身以 MIT 许可证发布（见 `LICENSE`）。本项目包含或依赖以下第三方组件：

## reactor-webgl

- 来源：https://github.com/tol127/reactor-webgl
- 作者：Andy Wang（tol127）、wzk112 / Distorted_W（原作者）
- 许可证：MIT
- 使用方式：`webgl/` 下的 `index.html`、`app.js`、`style.css` 来自上游，保留了原有的
  几何、相机、Bloom 与动画算法；仅扩展了音频数据输入（`bridge.js` 与 `app.js` 中的
  `HOST` 分支）。完整许可证文本见 `licenses/Reactor-WebGL-MIT.txt`。

## SPW Workshop API

- 来源：https://github.com/Moriafly/spw-workshop-api
- 作者：Moriafly
- 许可证：Apache License 2.0
- 使用方式：作为编译期依赖（`compileOnly`），不随插件分发包重新分发；插件通过公开的
  `SpwPlugin` / `WorkshopApi` 接口与 Salt Player 交互。

## Microsoft Edge WebView2 SDK

- 来源：NuGet 包 `Microsoft.Web.WebView2`（版本见 `gradle.properties`）
- 许可证：Microsoft 软件许可条款（随包分发 `LICENSE.txt`）
- 使用方式：`Microsoft.Web.WebView2.Core.dll`、`Microsoft.Web.WebView2.WinForms.dll`、
  `WebView2Loader.dll` 随插件分发包分发，用于承载本地 WebGL 页面。WebView2 Runtime
  本身是系统级外部依赖，插件只检测、不静默安装。许可证文本见
  `licenses/WebView2-SDK-LICENSE.txt`。

## PF4J

- 来源：https://github.com/pf4j/pf4j
- 许可证：Apache License 2.0
- 使用方式：由 Salt Player 宿主提供，本插件不重新分发。

## 音频数据说明

Salt Reactor 通过 Windows WASAPI Process Loopback 在内存中捕获 Salt Player 输出，
经 FFT 后直接送入本机 WebGL 页面渲染；音频数据不上传、不录制、不写入磁盘。
