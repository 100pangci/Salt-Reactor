# 第三方组件与许可声明

椒盐反应堆的自有源代码以 GNU General Public License v3.0（GPL-3.0-only）发布（见 `LICENSE`）。下列第三方组件保留各自的版权与许可证。

- [SPW-island](https://github.com/GaBoron/SPW-island)：Copyright (C) 2026 GaBoron，GPL-3.0-only。`native/AudioInterop.cs` 与 `native/ProcessLoopback.cs` 改编自该项目的 WASAPI 进程回环实现，并修改为输出原始 PCM。本项目整体按 GPL-3.0-only 分发，完整许可证文本见 `LICENSE`。
- [reactor-webgl](https://github.com/tol127/reactor-webgl)：Andy Wang（tol127）及 wzk112 / Distorted_W，MIT。2.x 的原生画面沿用圆形控制棒布置与径向频段映射的设计。许可见 `licenses/Reactor-WebGL-MIT.txt`。
- [SPW Workshop API](https://github.com/Moriafly/spw-workshop-api)、[PF4J](https://github.com/pf4j/pf4j) 和 [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform)：Apache-2.0 编译期依赖，运行时由宿主提供，插件不重新分发。
