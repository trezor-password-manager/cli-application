pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google() // the GUI's Compose libraries need AndroidX ones
    }
}

rootProject.name = "tpm2"

include(":trezor", ":vault", ":app", ":cli", ":gui")
