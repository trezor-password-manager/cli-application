plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(libs.versions.jdk.get().toInt())
}

dependencies {
    implementation(project(":trezor"))
    implementation(project(":vault"))
    implementation(project(":app"))
    implementation(libs.clikt)
    implementation(libs.lanterna)
    implementation(libs.kotlin.logging)
    implementation(libs.logback)
    implementation(libs.jul.to.slf4j)
    testImplementation(kotlin("test"))
}

application {
    mainClass = "tpm2.cli.MainKt"
    applicationName = "tpm2"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds a runnable JAR containing all dependencies."
    archiveFileName = "tpm2.jar"
    manifest {
        attributes(
            "Main-Class" to application.mainClass.get(),
            "Enable-Native-Access" to "ALL-UNNAMED",
        )
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.map { cp -> cp.map { if (it.isDirectory) it else zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
    }
}
