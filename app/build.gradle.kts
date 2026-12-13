// The app's logic without any UI: what the TUI (and later the GUI) draw. See docs/gui-design.md.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    jvm()

    sourceSets {
        commonMain.dependencies {
            api(project(":vault"))
            api(libs.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
