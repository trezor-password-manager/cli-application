package tpm2.cli

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertTrue

class LoggingTest {
    /** The app's logback.xml (tests use logback-test.xml, which logs nothing), into [dir]. */
    private fun withAppConfig(dir: java.nio.file.Path, block: () -> Unit) {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        System.setProperty("tpm2.log.dir", dir.toString())
        System.setProperty("tpm2.log.level", "INFO")
        try {
            context.reset()
            JoranConfigurator().apply { setContext(context) }.doConfigure(javaClass.getResource("/logback.xml"))
            block()
        } finally {
            context.reset()
            JoranConfigurator().apply { setContext(context) }.doConfigure(javaClass.getResource("/logback-test.xml"))
        }
    }

    @Test
    fun theAppLogsToAFileAndJavaUtilLoggingGoesThereToo() {
        val dir = Files.createTempDirectory("tpm2-log")
        try {
            withAppConfig(dir) {
                org.slf4j.bridge.SLF4JBridgeHandler.removeHandlersForRootLogger()
                org.slf4j.bridge.SLF4JBridgeHandler.install()
                appLog.info { "tpm2 started: test" }
                appLog.debug { "not at the info level" }
                java.util.logging.Logger.getLogger("net.codecrete.usb").warning("a USB library warning")
            }
            val text = dir.resolve("tpm2.log").readText()
            assertTrue("INFO  [" in text && "tpm2.app - tpm2 started: test" in text, text)
            assertTrue("not at the info level" !in text, text)
            assertTrue("net.codecrete.usb - a USB library warning" in text, text)
        } finally {
            org.slf4j.bridge.SLF4JBridgeHandler.uninstall()
            dir.toFile().deleteRecursively()
        }
    }
}
