package tpm2.app

import java.time.LocalDate

actual fun today(): Pair<Int, Int> = LocalDate.now().let { it.year to it.monthValue }

actual fun formatDate(millis: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(millis))

actual fun formatTime(millis: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(millis))
