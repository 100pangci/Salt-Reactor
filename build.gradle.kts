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
    description = "Verify the .spmod, playback clock, and local-file spectrum pipeline"
    dependsOn("testClasses", "plugin")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.saltreactor.host.PluginSmokeTestKt")
    args(layout.buildDirectory.file("libs/plugin-io.github.saltreactor-$version.spmod").get().asFile.absolutePath)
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
