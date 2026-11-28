pluginManagement {
    repositories {
        maven("https://jitpack.io") {
            content { includeGroup("com.github.Moriafly.spw-workshop-api") }
        }
        gradlePluginPortal()
        mavenCentral()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.xuncorp.spw.workshop") {
                useModule(
                    "com.github.Moriafly.spw-workshop-api:spw-workshop-gradle-plugin:${requested.version}"
                )
            }
        }
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.Moriafly.spw-workshop-api") }
        }
    }
}

rootProject.name = "salt-reactor"
