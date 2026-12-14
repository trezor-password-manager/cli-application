// The desktop GUI (Compose): draws what :app holds, as the TUI does. See docs/gui-design.md.
import java.time.Duration
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
}

/** Compose's desktop runtime for the computer building it (Skia's native library is per platform). */
val desktopRuntime: String = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
    val platform = when {
        "win" in os -> "windows"
        "mac" in os -> "macos"
        else -> "linux"
    }
    "org.jetbrains.compose.desktop:desktop-jvm-$platform-${if (arm) "arm64" else "x64"}:${libs.versions.compose.asProvider().get()}"
}

dependencies {
    implementation(project(":app"))
    implementation(desktopRuntime)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.swing)
    implementation(libs.kotlin.logging)
    // The file choosers (Swing's) dark or light, as the system is, not Swing's own white look.
    implementation(libs.flatlaf)
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4:${libs.versions.compose.asProvider().get()}")
}

compose.desktop {
    application {
        mainClass = "tpm2.gui.MainKt"
        jvmArgs += "--enable-native-access=ALL-UNNAMED"
        nativeDistributions {
            targetFormats(TargetFormat.Deb, TargetFormat.Msi, TargetFormat.Dmg)
            packageName = "tpm2-gui"
            packageVersion = "1.0.0"
        }
    }
}

tasks.test {
    // Few fonts, so Skia starts quickly and draws the same everywhere (the system's may be thousands).
    if (System.getProperty("os.name").lowercase().contains("linux")) {
        environment("FONTCONFIG_FILE", file("src/test/resources/fonts.conf").absolutePath)
        workingDir = layout.buildDirectory.get().asFile.also { it.mkdirs() }
    }
    timeout = Duration.ofMinutes(3)
}

/**
 * The GUI and all it needs in one runnable JAR, `tpm2-gui.jar`: for every platform (Compose's
 * runtime brings Skia's native library for each). deploy/package.sh bundles it.
 */
tasks.register<Jar>("guiJar") {
    group = "build"
    description = "Builds a runnable JAR of the GUI with all its dependencies."
    archiveFileName = "tpm2-gui.jar"
    manifest {
        attributes(
            "Main-Class" to "tpm2.gui.MainKt",
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
    }
}
