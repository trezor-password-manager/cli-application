plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.wire)
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    jvm()

    sourceSets {
        commonMain.dependencies {
            api(libs.wire.runtime)
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            implementation(libs.java.does.usb)
            implementation(libs.slf4j.api)
        }
    }
}

wire {
    sourcePath {
        srcDir("src/commonMain/proto")
    }
    // Only generate what the client uses; the full Trezor protocol is large.
    root(
        "hw.trezor.messages.MessageType",
        "hw.trezor.messages.common.Success",
        "hw.trezor.messages.common.Failure",
        "hw.trezor.messages.common.ButtonRequest",
        "hw.trezor.messages.common.ButtonAck",
        "hw.trezor.messages.common.PinMatrixRequest",
        "hw.trezor.messages.common.PinMatrixAck",
        "hw.trezor.messages.common.PassphraseRequest",
        "hw.trezor.messages.common.PassphraseAck",
        "hw.trezor.messages.management.Initialize",
        "hw.trezor.messages.management.GetFeatures",
        "hw.trezor.messages.management.Features",
        "hw.trezor.messages.management.Cancel",
        "hw.trezor.messages.crypto.CipherKeyValue",
        "hw.trezor.messages.crypto.CipheredKeyValue",
    )
    kotlin {}
}
