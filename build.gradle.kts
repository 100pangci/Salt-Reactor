import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("java-library")
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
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
        jvmDefault = org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY
    }
}

val workshopApi = "com.github.Moriafly.spw-workshop-api:spw-workshop-api:0.1.0-dev23"
dependencies {
    // Compose、PF4J、Kotlin 由宿主提供；不在插件包内再加载一份。
    compileOnly(kotlin("stdlib"))
    compileOnly(workshopApi)
    testImplementation(kotlin("stdlib"))
    testImplementation(workshopApi)
}

tasks.named<Zip>("plugin") {
    from("LICENSE", "THIRD_PARTY_NOTICES.md", "README.md")
    from("licenses") { into("licenses") }
}

val smokeTest = tasks.register<JavaExec>("smokeTest") {
    group = "verification"
    description = "Verify the .spmod, host hook discovery, playback clock, and streaming spectrum engine"
    dependsOn("testClasses", "plugin")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.saltreactor.host.PluginSmokeTestKt")
    args(layout.buildDirectory.file("libs/plugin-io.github.saltreactor-$version.spmod").get().asFile.absolutePath)
    providers.gradleProperty("hostArchives").orNull?.let { args(it.split(File.pathSeparator).map { path -> file(path).absolutePath }) }
}

// The WASAPI process-loopback helper is a small .NET Framework executable compiled by the
// csc.exe that ships with Windows. Non-Windows builds still compile and test the JVM side.
val isWindows = System.getProperty("os.name").lowercase().contains("windows")
val spectrumExe = layout.buildDirectory.file("native/salt-reactor-spectrum.exe")
val buildSpectrum = tasks.register<Exec>("buildSpectrum") {
    group = "build"
    description = "Compile the WASAPI process-loopback helper"
    inputs.files(fileTree("native") { include("*.cs") })
    outputs.file(spectrumExe)
    onlyIf { isWindows }
    doFirst { spectrumExe.get().asFile.parentFile.mkdirs() }
    executable = "${System.getenv("WINDIR") ?: "C:/Windows"}/Microsoft.NET/Framework64/v4.0.30319/csc.exe"
    args(
        "/nologo", "/target:exe", "/platform:x64", "/optimize+",
        "/out:${spectrumExe.get().asFile.absolutePath}",
        file("native/AudioInterop.cs").absolutePath,
        file("native/ProcessLoopback.cs").absolutePath
    )
}
tasks.processResources {
    if (isWindows) {
        dependsOn(buildSpectrum)
        from(spectrumExe) { into("native") }
    }
}

// Verification uses the executable smoke test rather than JUnit discovery.
tasks.test { failOnNoDiscoveredTests = false }
tasks.check { dependsOn(smokeTest) }

spmod {
    PluginClass = "io.github.saltreactor.host.SaltReactorPlugin"
    PluginId = "io.github.saltreactor"
    PluginName = "椒盐反应堆"
    PluginVersion = project.version.toString()
    PluginProvider = "Salt Reactor contributors"
    PluginDescription = "在 Salt Player 的播放界面原生绘制仅由当前音乐文件驱动的反应堆"
    PluginHasConfig = true
    PluginPermissions = listOf(PluginPermission.CLASS_TRANSFORM, PluginPermission.LIBRARY_READ)
    PluginOpenSourceUrl = "https://github.com/100pangci/Salt-Reactor"
}
