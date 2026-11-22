import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.net.URL
import java.util.zip.ZipFile

plugins {
    id("java-library")
    id("org.jetbrains.kotlin.kapt")
    kotlin("jvm") version "2.4.20"
    id("com.xuncorp.spw.workshop") version "0.1.0-dev23"
}

group = "io.github.saltreactor"
version = providers.gradleProperty("pluginVersion").get()

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

val workshopApiVersion = "0.1.0-dev23"
val workshopApi = "com.github.Moriafly.spw-workshop-api:spw-workshop-api:$workshopApiVersion"

dependencies {
    // 宿主提供 Kotlin 标准库与 Workshop API，不重复打包
    compileOnly(kotlin("stdlib"))
    compileOnly(workshopApi) { isTransitive = true }
    kapt(workshopApi) { isTransitive = true }
    compileOnly("org.pf4j:pf4j:3.12.0")
    // 测试需要真实的标准库与 API（compileOnly 不进入测试编译类路径）
    testImplementation(kotlin("stdlib"))
    testImplementation(workshopApi) { isTransitive = true }
}

// ---------------------------------------------------------------------------
// 原生辅助组件：.NET Framework 4.8 的 WinForms + WebView2 反应堆窗口
// 使用系统自带的 C# 5 编译器（csc.exe），无需安装额外 SDK
// ---------------------------------------------------------------------------
val frameworkDir = System.getenv("WINDIR")?.let { "$it/Microsoft.NET/Framework64/v4.0.30319" }
    ?: "C:/Windows/Microsoft.NET/Framework64/v4.0.30319"

val nativeSourceDir = layout.projectDirectory.dir("native/SaltReactor.Core")
val buildNativeDir = layout.buildDirectory.dir("native")

/**
 * WebView2 SDK 由 Gradle 在首次构建时从 NuGet 下载并解压，版本记录在 gradle.properties。
 * 只有 Microsoft.Web.WebView2.Core.dll / WinForms.dll / WebView2Loader.dll 参与分发。
 */
val webView2Version = providers.gradleProperty("webview2Version").get()
val webView2StagingDir = layout.buildDirectory.dir("webview2-sdk")
val webView2Dlls = listOf(
    "lib/net462/Microsoft.Web.WebView2.Core.dll",
    "lib/net462/Microsoft.Web.WebView2.WinForms.dll",
    "runtimes/win-x64/native/WebView2Loader.dll",
    "LICENSE.txt"
)

val fetchWebView2 = tasks.register("fetchWebView2") {
    group = "native"
    description = "Download and unpack the Microsoft.Web.WebView2 SDK used by the reactor window helper"
    outputs.dir(webView2StagingDir)
    doLast {
        val target = webView2StagingDir.get().asFile
        if (webView2Dlls.any { !File(target, it).isFile }) {
            target.mkdirs()
            val nupkg = File(target, "microsoft.web.webview2.$webView2Version.nupkg")
            if (!nupkg.isFile) {
                val url = "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/" +
                    "$webView2Version/microsoft.web.webview2.$webView2Version.nupkg"
                URL(url).openStream().use { input ->
                    nupkg.outputStream().use { output -> input.copyTo(output) }
                }
            }
            ZipFile(nupkg).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name in webView2Dlls }
                    .forEach { entry ->
                        val out = File(target, entry.name)
                        out.parentFile.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            out.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
            }
        }
    }
}

val buildReactorWindow = tasks.register<Exec>("buildReactorWindow") {
    group = "native"
    description = "Compile the reactor window helper (WinForms + WebView2) with the .NET Framework compiler"
    dependsOn(fetchWebView2)
    val output = buildNativeDir.map { it.file("SaltReactor.Window.exe") }
    inputs.dir(nativeSourceDir)
    inputs.dir(webView2StagingDir)
    outputs.file(output)
    doFirst {
        output.get().asFile.parentFile.mkdirs()
        val sdk = webView2StagingDir.get().asFile
        val sources = nativeSourceDir.asFile.walkTopDown()
            .filter { it.isFile && it.extension == "cs" }
            .sortedBy { it.path }
            .toList()
        check(sources.isNotEmpty()) { "native/SaltReactor.Core 中缺少 C# 源文件" }
        val args = mutableListOf(
            "-nologo", "-target:winexe", "-platform:x64", "-optimize+",
            "-win32manifest:${nativeSourceDir.file("app.manifest").asFile.absolutePath}",
            "-out:${output.get().asFile.absolutePath}",
            "-r:System.dll", "-r:System.Core.dll", "-r:System.Drawing.dll",
            "-r:System.Windows.Forms.dll", "-r:System.Web.Extensions.dll",
            "-r:${File(sdk, "lib/net462/Microsoft.Web.WebView2.Core.dll").absolutePath}",
            "-r:${File(sdk, "lib/net462/Microsoft.Web.WebView2.WinForms.dll").absolutePath}"
        )
        sources.forEach { args.add(it.absolutePath) }
        commandLine(listOf("$frameworkDir/csc.exe") + args)
        environment("VSLANG", "1033")
    }
}

val reactorWindowExe = buildNativeDir.map { it.file("SaltReactor.Window.exe") }

tasks.processResources {
    dependsOn(buildReactorWindow)
    // WebGL 资源
    from("webgl") { into("webgl") }
    // 原生辅助程序与 WebView2 加载器
    from(reactorWindowExe) { into("native") }
    // 与 exe 放在同一个目录：CLR 直接从 exe 目录加载托管 DLL，
    // WebView2Loader.dll 由同目录解析，无需运行时解包。
    from(webView2StagingDir) {
        include(
            "lib/net462/Microsoft.Web.WebView2.Core.dll",
            "lib/net462/Microsoft.Web.WebView2.WinForms.dll",
            "runtimes/win-x64/native/WebView2Loader.dll"
        )
        eachFile { path = "native/" + name }
        includeEmptyDirs = false
    }
    from(webView2StagingDir) {
        include("LICENSE.txt")
        rename { "WebView2-SDK-LICENSE.txt" }
        into("licenses")
    }
    // 第三方许可随 classes 一起进入插件目录
    from("licenses") { into("licenses") }
}

// .spmod 根目录附带项目许可证与第三方说明，便于分发与审阅
tasks.named<Zip>("plugin") {
    from("LICENSE") { into("") }
    from("THIRD_PARTY_NOTICES.md") { into("") }
    from("README.md") { into("") }
}

// 端到端烟雾测试：解包资源 → 启动辅助进程 → 等待 WebGL2 → 下发设置 → 关闭
tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    description = "Validate the .spmod package and run the helper end-to-end smoke test"
    dependsOn("testClasses", "plugin")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.saltreactor.host.PluginSmokeTestKt")
    val artifact = layout.buildDirectory.file("libs/plugin-io.github.saltreactor-$version.spmod")
    args(artifact.get().asFile.absolutePath)
    standardOutput = System.out
}

spmod {
    PluginClass = "io.github.saltreactor.host.SaltReactorPlugin"
    PluginId = "io.github.saltreactor"
    PluginName = "Salt Reactor"
    PluginVersion = project.version.toString()
    PluginProvider = "Salt Reactor contributors"
    PluginDescription = "把 Salt Player 正在播放的音乐实时驱动为独立的 RBMK 核反应堆控制棒阵列可视化窗口"
    PluginHasConfig = true
    PluginOpenSourceUrl = "https://github.com/salt-reactor/salt-reactor"
}
