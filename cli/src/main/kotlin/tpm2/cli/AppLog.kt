package tpm2.cli

import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.bridge.SLF4JBridgeHandler
import tpm2.vault.AppDirs
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories

/** The app's log (see logback.xml). Never passwords, notes, keys, PINs, passphrases or tokens. */
internal val appLog = KotlinLogging.logger("tpm2.app")

internal object AppLog {
    /** Where the log is written: `logs/` in the config folder. */
    val dir: Path get() = AppDirs.config().resolve("logs")
    val file: Path get() = dir.resolve("tpm2.log")

    /** The level asked for with TPM2_LOG, if any. */
    private val asked: String? get() = System.getenv("TPM2_LOG")?.takeIf { it.isNotBlank() }?.uppercase()

    val level: String get() = asked ?: "INFO"

    /** Debug detail in the log, or not (Settings › General); TPM2_LOG, if set, decides instead. */
    fun debug(on: Boolean) {
        if (asked != null) return
        val context = org.slf4j.LoggerFactory.getILoggerFactory() as? ch.qos.logback.classic.LoggerContext ?: return
        val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val wanted = if (on) ch.qos.logback.classic.Level.DEBUG else ch.qos.logback.classic.Level.INFO
        if (root.level != wanted) {
            root.level = wanted
            appLog.info { "log level: $wanted" }
        }
    }

    /** Sets the log up; before anything logs. Libraries that log with java.util.logging end up there too. */
    fun init() {
        System.setProperty("kotlin-logging.logStartupMessage", "false") // printed on the terminal otherwise
        runCatching {
            dir.createDirectories()
            // What the log tells (which vaults, when, from where) is for this user only.
            runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
        }
        System.setProperty("tpm2.log.dir", dir.toString())
        System.setProperty("tpm2.log.level", level)
        SLF4JBridgeHandler.removeHandlersForRootLogger() // no java.util.logging on the console
        SLF4JBridgeHandler.install()
    }
}
