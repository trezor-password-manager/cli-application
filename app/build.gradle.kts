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
            // The browser protocol's messages (JSON).
            implementation(libs.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // The desktop's implementations of the ports, shared by the TUI and the GUI.
        jvmMain.dependencies {
            api(project(":trezor")) // UsbDevice is a TrezorUi
            // The log file (AppLog, logback.xml); libraries logging with java.util.logging end up there too.
            implementation(libs.logback)
            implementation(libs.jul.to.slf4j)
        }
    }
}
