package app.callfolio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The same colours as the iPhone app. */
class Palette(
    val ground: Color, val surface: Color, val ink: Color, val secondary: Color, val line: Color, val chipBorder: Color,
    val accent: Color, val accentTint: Color, val onAccent: Color, val warn: Color, val warnText: Color, val warnTint: Color,
    val ok: Color, val okTint: Color, val chipFill: Color, val speakers: List<Color>,
)

private val Dark = Palette(
    Color(0xFF0D1412), Color(0xFF17201D), Color(0xFFECEDEF), Color(0xFF9BA1AB), Color(0xFF26312D), Color(0xFF3A4742),
    Color(0xFFF5A623), Color(0xFF33260F), Color(0xFF16120A), Color(0xFFFF7466), Color(0xFFFF9A8F), Color(0xFF361A17),
    Color(0xFF4CC38A), Color(0xFF12291D), Color(0xFF222D29),
    listOf(Color(0xFFF5A623), Color(0xFFFF7466), Color(0xFF4CC38A), Color(0xFFA48BFF), Color(0xFF6EB1FF)),
)
private val Light = Palette(
    Color(0xFFF5F4F0), Color(0xFFFFFFFF), Color(0xFF15171C), Color(0xFF5A5F69), Color(0xFFE4E2DC), Color(0xFFDEDBD3),
    Color(0xFF945800), Color(0xFFFBEFD9), Color(0xFFFFFFFF), Color(0xFFB3261E), Color(0xFF8C1D18), Color(0xFFFBE9E7),
    Color(0xFF1E6B47), Color(0xFFE3F1E8), Color(0xFFF5F4F0),
    listOf(Color(0xFF945800), Color(0xFFB3261E), Color(0xFF1E6B47), Color(0xFF6B4FB8), Color(0xFF1F5FA8)),
)

private val LocalPalette = staticCompositionLocalOf { Dark }

val colors: Palette @Composable get() = LocalPalette.current

@Composable
fun isDark(appearance: String): Boolean = when (appearance) { "light" -> false; "system" -> isSystemInDarkTheme(); else -> true }

@Composable
fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
    val p = if (dark) Dark else Light
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = p.accent, onPrimary = p.onAccent, primaryContainer = p.accentTint, onPrimaryContainer = p.accent,
        secondary = p.accent, onSecondary = p.onAccent, secondaryContainer = p.accentTint, onSecondaryContainer = p.accent,
        tertiary = p.ok, tertiaryContainer = p.okTint, onTertiaryContainer = p.ok,
        background = p.ground, onBackground = p.ink, surface = p.ground, onSurface = p.ink,
        surfaceVariant = p.chipFill, onSurfaceVariant = p.secondary, surfaceTint = p.surface,
        surfaceContainerLowest = p.ground, surfaceContainerLow = p.surface, surfaceContainer = p.surface,
        surfaceContainerHigh = p.surface, surfaceContainerHighest = p.chipFill,
        outline = p.chipBorder, outlineVariant = p.line, error = p.warn, errorContainer = p.warnTint, onErrorContainer = p.warnText,
    )
    CompositionLocalProvider(LocalPalette provides p) { MaterialTheme(scheme, content = content) }
}

/** Text whose side follows its own language: Hebrew and Arabic start on the right on any phone. */
val ByContent = TextStyle(textDirection = TextDirection.Content)

@Composable
fun Card(modifier: Modifier = Modifier, padding: Dp = 16.dp, spacing: Dp = 8.dp, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(16.dp)).padding(padding), Arrangement.spacedBy(spacing), content = content,
)

@Composable
fun Chip(text: String, icon: ImageVector? = null, fg: Color = colors.ink, bg: Color = colors.chipFill) = Row(
    Modifier.background(bg, CircleShape).height(26.dp).padding(PaddingValues(horizontal = 10.dp)),
    Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
) {
    if (icon != null) Icon(icon, null, Modifier.size(13.dp), tint = fg)
    Text(text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
}

@Composable
fun Small(text: String, modifier: Modifier = Modifier, color: Color = colors.secondary, maxLines: Int = Int.MAX_VALUE) =
    Text(text, modifier, color, fontSize = 13.sp, lineHeight = 18.sp, maxLines = maxLines, overflow = TextOverflow.Ellipsis, style = ByContent)

/** The note's Markdown (bold, italics, code, links, bullet lines), with line breaks kept. */
@Composable
fun MarkdownText(source: String, modifier: Modifier = Modifier) =
    Text(markdown(source), modifier.fillMaxWidth(), colors.ink, fontSize = 15.sp, lineHeight = 22.sp, style = ByContent)

private val INLINE = Regex("""\*\*(.+?)\*\*|\*(\S(?:.*?\S)?)\*|`([^`]+)`|\[([^\]]+)]\((https?://[^)\s]+)\)""")

fun markdown(source: String): AnnotatedString = buildAnnotatedString {
    source.lines().forEachIndexed { i, raw ->
        if (i > 0) append('\n')
        val line = raw.replace(Regex("""^(\s*)[-*] """), "$1• ")
        var at = 0
        for (m in INLINE.findAll(line)) {
            append(line.substring(at, m.range.first))
            val (bold, italic, code, label, url) = m.destructured
            when {
                bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(bold) }
                italic.isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(italic) }
                code.isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(code) }
                else -> withLink(LinkAnnotation.Url(url)) { append(label) }
            }
            at = m.range.last + 1
        }
        append(line.substring(at))
    }
}
