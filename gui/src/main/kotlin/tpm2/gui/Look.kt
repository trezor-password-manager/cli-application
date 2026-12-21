package tpm2.gui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The window's look in one place: one corner, one button, one height; the colors by meaning, as the TUI's. */
object Look {
    /** Every rounded thing: buttons, the types, the menus' titles, the search. */
    val corner = RoundedCornerShape(6.dp)

    /** Buttons and the search: one height. */
    val controlHeight = 30.dp

    /** The colors by meaning (the TUI's Colors), in shades for a dark or a light background. */
    class Palette(
        val date: Color,
        val type: Color,
        val username: Color,
        val url: Color,
        val note: Color,
        val available: Color,
        val secret: Color,
    )

    val dark = Palette(
        date = Color(0xFF9AA0A6), type = Color(0xFF4DD0E1), username = Color(0xFFFFD54F),
        url = Color(0xFF81C784), note = Color(0xFFCE93D8), available = Color(0xFF81C784), secret = Color(0xFFE57373),
    )
    val light = Palette(
        date = Color(0xFF6B7178), type = Color(0xFF00838F), username = Color(0xFF9A6700),
        url = Color(0xFF2E7D32), note = Color(0xFF8E24AA), available = Color(0xFF2E7D32), secret = Color(0xFFC62828),
    )
}

/**
 * The window's one kind of button: the F-key bar's keys, the types (F6), the menus' titles. [key] in
 * bold before the [label] (e.g. F2 Reveal); [selected]: the type shown, the menu open; [plain]: no
 * fill until selected (the menu titles).
 */
@Composable
fun LookButton(
    label: AnnotatedString,
    onClick: () -> Unit,
    key: String? = null,
    selected: Boolean = false,
    plain: Boolean = false,
    enabled: Boolean = true,
    labelColor: Color = Color.Unspecified,
    modifier: Modifier = Modifier,
    /** The positive action's color (Save, Open, OK): its key, label and border. */
    accent: Color? = null,
) {
    val colors = MaterialTheme.colorScheme
    val fill = when {
        selected -> colors.secondaryContainer
        plain -> Color.Transparent
        else -> colors.surfaceContainerHigh
    }
    Surface(
        shape = Look.corner,
        color = fill,
        border = when {
            accent != null -> BorderStroke(1.dp, accent.copy(alpha = if (enabled) 1f else 0.4f))
            plain || selected -> null
            else -> BorderStroke(1.dp, colors.outlineVariant)
        },
        modifier = modifier.height(Look.controlHeight).clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(Modifier.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val alpha = if (enabled) 1f else 0.4f
            if (key != null) Text("$key ", fontWeight = FontWeight.Bold, color = (accent ?: colors.primary).copy(alpha = alpha))
            Text(label, color = (accent ?: if (labelColor == Color.Unspecified) colors.onSurface else labelColor).copy(alpha = alpha))
        }
    }
}

@Composable
fun LookButton(
    label: String, onClick: () -> Unit, key: String? = null, selected: Boolean = false, enabled: Boolean = true,
    labelColor: Color = Color.Unspecified, accent: Color? = null,
) = LookButton(AnnotatedString(label), onClick, key, selected, enabled = enabled, labelColor = labelColor, accent = accent)

/** A fixed width, or a share of what's left. */
sealed interface Width {
    data class Fixed(val dp: Dp) : Width
    data class Share(val weight: Float) : Width
}

/** A dialog's button: [key] says which key does it too (Enter, Esc), as the F-key bar's keys do. */
class DialogKey(
    val key: String?,
    val label: String,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    /** Enter does it. */
    val primary: Boolean = false,
    /** The positive action (Save, Open, OK): in green. */
    val positive: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * The window's one kind of dialog: its corner and border, a bold title, the content, the buttons at
 * the bottom right like the F-key bar's. Enter does the primary button; Esc [onDismiss]es.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LookDialog(
    title: String,
    onDismiss: () -> Unit,
    keys: List<DialogKey>,
    maxWidth: Dp = 600.dp,
    minWidth: Dp = 360.dp,
    /** The dialog's own keys (F-keys, paging), before Enter's. */
    onKey: (KeyEvent) -> Boolean = { false },
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus = remember { FocusRequester() }
    // Its own width (up to [maxWidth]), not the platform's narrow default.
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) { Scaled {
        Surface(
            shape = Look.corner,
            color = colors.surfaceContainer,
            border = BorderStroke(1.dp, colors.outlineVariant),
            modifier = Modifier.widthIn(min = minWidth, max = maxWidth).focusRequester(focus).focusable().onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && onKey(event)) return@onPreviewKeyEvent true
                val primary = keys.firstOrNull { it.primary && it.enabled }
                if (event.type == KeyEventType.KeyDown && event.key == ComposeKey.Enter && primary != null) {
                    primary.onClick()
                    true
                } else {
                    false
                }
            },
        ) {
            Column(Modifier.padding(16.dp)) {
                // The keys come here (onPreviewKeyEvent above), unless a field in it takes the focus.
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                content()
                if (keys.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    // Wrapping onto a second line if they don't fit.
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (k in keys) {
                            LookButton(
                                k.label, k.onClick, key = k.key, selected = k.primary, enabled = k.enabled,
                                labelColor = if (k.danger) colors.error else Color.Unspecified,
                                accent = if (k.positive) palette().available else null,
                            )
                        }
                    }
                }
            }
        }
    } }
}

/**
 * A text field's frame, as the search's: the corner, a thin border, [label] before the text;
 * [multiLine]: as tall as its lines (one control's height at least).
 */
@Composable
fun lookDecorator(label: String? = null, multiLine: Boolean = false, trailing: (@Composable () -> Unit)? = null): TextFieldDecorator {
    val colors = MaterialTheme.colorScheme
    return TextFieldDecorator { inner ->
        Row(
            Modifier.fillMaxWidth()
                .then(if (multiLine) Modifier.heightIn(min = Look.controlHeight) else Modifier.height(Look.controlHeight))
                .border(1.dp, colors.outline, Look.corner)
                .padding(horizontal = 10.dp, vertical = if (multiLine) 6.dp else 0.dp),
            verticalAlignment = if (multiLine) Alignment.Top else Alignment.CenterVertically,
        ) {
            if (label != null) Text("$label ", color = colors.onSurfaceVariant)
            Box(Modifier.weight(1f)) { inner() }
            trailing?.invoke()
        }
    }
}

/** A column that scrolls when taller than [maxHeight], with a scroll bar at the right then. */
@Composable
fun ScrollingColumn(maxHeight: Dp, spacing: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    val scroll = androidx.compose.foundation.rememberScrollState()
    Box(Modifier.heightIn(max = maxHeight)) {
        Column(
            Modifier.heightIn(max = maxHeight).verticalScroll(scroll).padding(end = if (scroll.maxValue > 0) 14.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
        if (scroll.maxValue > 0) {
            androidx.compose.foundation.VerticalScrollbar(
                androidx.compose.foundation.rememberScrollbarAdapter(scroll),
                Modifier.align(Alignment.CenterEnd).matchParentSize().wrapContentWidth(Alignment.End).width(8.dp),
            )
        }
    }
}

/** The text sizes Tools › Text size offers: how much larger everything is drawn (1: as the system draws it). */
internal val TEXT_SCALES = listOf(0.8f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)

/** "125%". */
internal fun percent(scale: Float) = "${kotlin.math.round(scale * 100).toInt()}%"

/** The text size chosen (Tools › Text size); it reaches into dialogs and popups too. */
internal val LocalTextScale = androidx.compose.runtime.compositionLocalOf { 1f }

/** The density [Scaled] gave, so it isn't scaled twice. */
private val LocalScaledDensity = androidx.compose.runtime.compositionLocalOf<androidx.compose.ui.unit.Density?> { null }

/**
 * [content] at the text size chosen: everything larger (text, fields, buttons, gaps), as a zoom, so
 * nothing gets cut off. Each window, dialog and popup starts from the screen's own density, so each
 * one's content is wrapped in it.
 */
@Composable
internal fun Scaled(content: @Composable () -> Unit) {
    val scale = LocalTextScale.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    if (scale == 1f || density === LocalScaledDensity.current) {
        content()
        return
    }
    val scaled = androidx.compose.ui.unit.Density(density.density * scale, density.fontScale)
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides scaled,
        LocalScaledDensity provides scaled,
        content = content,
    )
}
