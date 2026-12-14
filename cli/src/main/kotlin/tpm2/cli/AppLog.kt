package tpm2.cli

import io.github.oshai.kotlinlogging.KotlinLogging

/** The app's log (see logback.xml, tpm2.app.AppLog). Never passwords, notes, keys, PINs, passphrases or tokens. */
internal val appLog = KotlinLogging.logger("tpm2.app")
