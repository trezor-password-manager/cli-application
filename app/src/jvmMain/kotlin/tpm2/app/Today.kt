package tpm2.app

import java.time.LocalDate

actual fun today(): Pair<Int, Int> = LocalDate.now().let { it.year to it.monthValue }
