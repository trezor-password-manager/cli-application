package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.input.BasicCharacterPattern
import com.googlecode.lanterna.input.KeyDecodingProfile
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.terminal.ansi.UnixLikeTerminal
import tpm2.cli.appLog
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_CHAR
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/**
 * The Windows console (cmd, PowerShell, Windows Terminal) as a Lanterna terminal: Lanterna 3.1 has
 * none of its own (it asks for `javaw`, then draws in a window of its own). Windows 10 and later
 * consoles speak the same escape sequences as Unix terminals once asked to, so this is a Unix-like
 * terminal whose input and output go through the console API (called with Java's FFM).
 */
internal class WindowsConsoleTerminal private constructor(ctrlC: CtrlCBehaviour) :
    UnixLikeTerminal(Console.input, Console.output, StandardCharsets.UTF_8, ctrlC) {

    // Lanterna calls these from its constructor, before this class's own fields exist: the state is in [Console].

    override fun getDefaultKeyDecodingProfile(): KeyDecodingProfile {
        val patterns = listOf(BasicCharacterPattern(KeyStroke(KeyType.Enter), '\r')) + super.getDefaultKeyDecodingProfile().patterns
        return KeyDecodingProfile { patterns }
    }

    override fun acquire() {
        super.acquire()
        Console.outputMode = Console.outputMode or ENABLE_VIRTUAL_TERMINAL_PROCESSING or DISABLE_NEWLINE_AUTO_RETURN
        // Escape sequences for keys and the mouse; clicks go to the app, not to the console's own selection.
        Console.inputMode = (Console.inputMode or ENABLE_WINDOW_INPUT or ENABLE_MOUSE_INPUT or ENABLE_VIRTUAL_TERMINAL_INPUT or ENABLE_EXTENDED_FLAGS) and
            ENABLE_QUICK_EDIT_MODE.inv()
    }

    override fun saveTerminalSettings() {
        Console.saved = Console.inputMode to Console.outputMode
    }

    override fun restoreTerminalSettings() {
        Console.saved?.let { (input, output) ->
            Console.inputMode = input
            Console.outputMode = output
        }
    }

    override fun keyEchoEnabled(enabled: Boolean) = Console.inputFlag(ENABLE_ECHO_INPUT, enabled)

    override fun canonicalMode(enabled: Boolean) = Console.inputFlag(ENABLE_LINE_INPUT, enabled)

    override fun keyStrokeSignalsEnabled(enabled: Boolean) = Console.inputFlag(ENABLE_PROCESSED_INPUT, enabled)

    override fun registerTerminalResizeListener(onResize: Runnable) {
        Console.onResize = onResize
    }

    override fun findTerminalSize(): TerminalSize = Console.windowSize()

    companion object {
        private const val ENABLE_PROCESSED_INPUT = 0x0001
        private const val ENABLE_LINE_INPUT = 0x0002
        private const val ENABLE_ECHO_INPUT = 0x0004
        private const val ENABLE_WINDOW_INPUT = 0x0008
        private const val ENABLE_MOUSE_INPUT = 0x0010
        private const val ENABLE_QUICK_EDIT_MODE = 0x0040
        private const val ENABLE_EXTENDED_FLAGS = 0x0080
        private const val ENABLE_VIRTUAL_TERMINAL_INPUT = 0x0200
        private const val ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004
        private const val DISABLE_NEWLINE_AUTO_RETURN = 0x0008

        val isWindows: Boolean = System.getProperty("os.name", "").startsWith("Windows")

        /** The console this runs in; `null` if it runs without one (`javaw`, or input or output redirected). */
        fun createOrNull(ctrlC: CtrlCBehaviour): WindowsConsoleTerminal? {
            if (!isWindows) return null
            val available = runCatching { Console.available() }
                .onFailure { appLog.warn { "Windows console: ${it.message ?: it.javaClass.simpleName}" } }
                .getOrDefault(false)
            if (!available) return null
            return WindowsConsoleTerminal(ctrlC)
        }
    }
}

/** The process's console, through kernel32. */
private object Console {
    private const val STD_INPUT_HANDLE = -10
    private const val STD_OUTPUT_HANDLE = -11
    private const val KEY_EVENT: Short = 1
    private const val WINDOW_BUFFER_SIZE_EVENT: Short = 4
    private const val INPUT_RECORD_SIZE = 20L
    private const val RECORDS = 64
    private const val VK_MENU: Short = 0x12
    private const val SIZE_CHECK_MS = 250L

    private val linker = Linker.nativeLinker()
    private val kernel32 by lazy { SymbolLookup.libraryLookup("kernel32", Arena.global()) }
    private fun function(name: String, result: java.lang.foreign.MemoryLayout?, vararg args: java.lang.foreign.MemoryLayout): MethodHandle =
        linker.downcallHandle(
            kernel32.find(name).orElseThrow { IllegalStateException("kernel32 has no $name") },
            if (result == null) FunctionDescriptor.ofVoid(*args) else FunctionDescriptor.of(result, *args),
        )

    private val getStdHandle by lazy { function("GetStdHandle", ADDRESS, JAVA_INT) }
    private val getConsoleMode by lazy { function("GetConsoleMode", JAVA_INT, ADDRESS, ADDRESS) }
    private val setConsoleMode by lazy { function("SetConsoleMode", JAVA_INT, ADDRESS, JAVA_INT) }
    private val getScreenBufferInfo by lazy { function("GetConsoleScreenBufferInfo", JAVA_INT, ADDRESS, ADDRESS) }
    private val readConsoleInput by lazy { function("ReadConsoleInputW", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS) }
    private val pendingEvents by lazy { function("GetNumberOfConsoleInputEvents", JAVA_INT, ADDRESS, ADDRESS) }
    private val writeConsole by lazy { function("WriteConsoleW", JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS) }

    private val inputHandle by lazy { getStdHandle.invokeWithArguments(STD_INPUT_HANDLE) as MemorySegment }
    private val outputHandle by lazy { getStdHandle.invokeWithArguments(STD_OUTPUT_HANDLE) as MemorySegment }

    @Volatile var onResize: Runnable? = null
    @Volatile var saved: Pair<Int, Int>? = null

    /** A high surrogate whose low half hasn't been read yet. */
    private var pendingHigh: Char? = null
    private var lastSize: TerminalSize? = null
    private var sizeCheckedAt = 0L

    val input: InputStream = ConsoleInputStream()
    val output: OutputStream = ConsoleOutputStream()

    /** Whether both input and output are a console (asking for their mode fails otherwise). */
    fun available(): Boolean = mode(inputHandle) != null && mode(outputHandle) != null

    var inputMode: Int
        get() = mode(inputHandle) ?: 0
        set(value) = setMode(inputHandle, value)

    var outputMode: Int
        get() = mode(outputHandle) ?: 0
        set(value) = setMode(outputHandle, value)

    fun inputFlag(flag: Int, on: Boolean) {
        inputMode = if (on) inputMode or flag else inputMode and flag.inv()
    }

    private fun mode(handle: MemorySegment): Int? {
        if (handle.address() == 0L || handle.address() == -1L) return null
        Arena.ofConfined().use { arena ->
            val mode = arena.allocate(JAVA_INT)
            return if (getConsoleMode.invokeWithArguments(handle, mode) as Int != 0) mode.get(JAVA_INT, 0) else null
        }
    }

    private fun setMode(handle: MemorySegment, value: Int) {
        setConsoleMode.invokeWithArguments(handle, value)
    }

    /** The visible window (not the scroll-back buffer). */
    fun windowSize(): TerminalSize = Arena.ofConfined().use { arena ->
        // CONSOLE_SCREEN_BUFFER_INFO: dwSize, dwCursorPosition (COORDs), wAttributes, srWindow (4 shorts), dwMaximumWindowSize.
        val info = arena.allocate(22, 2)
        if (getScreenBufferInfo.invokeWithArguments(outputHandle, info) as Int == 0) return TerminalSize(80, 24)
        val left = info.get(JAVA_SHORT, 10)
        val top = info.get(JAVA_SHORT, 12)
        val right = info.get(JAVA_SHORT, 14)
        val bottom = info.get(JAVA_SHORT, 16)
        TerminalSize(right - left + 1, bottom - top + 1)
    }

    /** The typed text (escape sequences, with virtual-terminal input on) of the waiting input events. */
    fun readText(blocking: Boolean): String {
        var resized = windowResized()
        val text = StringBuilder()
        pendingHigh?.let { text.append(it); pendingHigh = null }
        Arena.ofConfined().use { arena ->
            val count = arena.allocate(JAVA_INT)
            if (!blocking) {
                if (pendingEvents.invokeWithArguments(inputHandle, count) as Int == 0 || count.get(JAVA_INT, 0) == 0) {
                    if (resized) resize()
                    return keepHighSurrogate(text)
                }
            }
            val records = arena.allocate(INPUT_RECORD_SIZE * RECORDS, 4)
            if (readConsoleInput.invokeWithArguments(inputHandle, records, RECORDS, count) as Int == 0) throw EOFException()
            for (i in 0 until count.get(JAVA_INT, 0)) {
                val at = i * INPUT_RECORD_SIZE
                when (records.get(JAVA_SHORT, at)) {
                    // KEY_EVENT_RECORD: bKeyDown, wRepeatCount, wVirtualKeyCode, wVirtualScanCode, uChar, dwControlKeyState.
                    KEY_EVENT -> {
                        val down = records.get(JAVA_INT, at + 4) != 0
                        val char = records.get(JAVA_CHAR, at + 14)
                        // Alt+numpad codes (and some input methods) come as the release of Alt, with the character.
                        val altUp = !down && records.get(JAVA_SHORT, at + 10) == VK_MENU
                        if ((down || altUp) && char != '\u0000') {
                            repeat(records.get(JAVA_SHORT, at + 8).toInt().coerceAtLeast(1)) { text.append(char) }
                        }
                    }
                    WINDOW_BUFFER_SIZE_EVENT -> resized = true
                }
                // Mouse events come as escape sequences (asked for with them); the console's own records are left out.
            }
        }
        if (resized) resize()
        return keepHighSurrogate(text)
    }

    /** The text, without a high surrogate at its end: that one waits for its low half. */
    private fun keepHighSurrogate(text: StringBuilder): String {
        if (text.isNotEmpty() && text.last().isHighSurrogate()) {
            pendingHigh = text.last()
            text.setLength(text.length - 1)
        }
        return text.toString()
    }

    /**
     * Whether the window's size changed, checked now and then: the console reports only changes of
     * its buffer, and the classic console's buffer (with scroll-back) doesn't follow the window.
     */
    private fun windowResized(): Boolean {
        val now = System.currentTimeMillis()
        if (now - sizeCheckedAt < SIZE_CHECK_MS) return false
        sizeCheckedAt = now
        val size = windowSize()
        val changed = lastSize != null && size != lastSize
        lastSize = size
        return changed
    }

    /**
     * Tells Lanterna on a thread of its own: its handler asks for the size in a method synchronized on
     * the terminal, and the input lock this runs under mustn't wait for that.
     */
    private fun resize() {
        val handler = onResize ?: return
        Thread.ofVirtual().name("tpm2-console-resize").start {
            runCatching { handler.run() }.onFailure { appLog.warn { "Windows console resize: ${it.message ?: it.javaClass.simpleName}" } }
        }
    }

    fun write(text: String) {
        var rest = text
        Arena.ofConfined().use { arena ->
            val written = arena.allocate(JAVA_INT)
            while (rest.isNotEmpty()) {
                val chars = arena.allocateFrom(JAVA_CHAR, *rest.toCharArray())
                if (writeConsole.invokeWithArguments(outputHandle, chars, rest.length, written, MemorySegment.NULL) as Int == 0) throw EOFException()
                rest = rest.substring(written.get(JAVA_INT, 0).coerceIn(1, rest.length))
            }
        }
    }

    /** Console input as UTF-8 bytes; [available] doesn't block (Lanterna polls it). */
    private class ConsoleInputStream : InputStream() {
        private var buffer: ByteBuffer = ByteBuffer.allocate(0)

        private fun fill(blocking: Boolean) {
            while (!buffer.hasRemaining()) {
                buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(readText(blocking)))
                if (!blocking) return
            }
        }

        @Synchronized
        override fun read(): Int {
            fill(blocking = true)
            return buffer.get().toInt() and 0xFF
        }

        @Synchronized
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            fill(blocking = true)
            val n = minOf(len, buffer.remaining())
            buffer.get(b, off, n)
            return n
        }

        @Synchronized
        override fun available(): Int {
            if (!buffer.hasRemaining()) fill(blocking = false)
            return buffer.remaining()
        }
    }

    /** Collects what Lanterna writes (UTF-8) and hands it to the console on [flush]. */
    private class ConsoleOutputStream : OutputStream() {
        private val buffer = ByteArrayOutputStream()

        @Synchronized
        override fun write(b: Int) = buffer.write(b)

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) = buffer.write(b, off, len)

        @Synchronized
        override fun flush() {
            val text = buffer.toString(StandardCharsets.UTF_8)
            buffer.reset()
            if (text.isNotEmpty()) Console.write(text)
        }
    }
}
