plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(libs.serialization.json)
            api(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmMain.dependencies {
            api(libs.slf4j.api) // kotlin-logging logs through SLF4J on the JVM; the app picks the backend
        }
        jvmTest.dependencies {
            runtimeOnly(libs.slf4j.nop)
        }
    }
}
