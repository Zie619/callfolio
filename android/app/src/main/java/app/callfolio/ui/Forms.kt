package app.callfolio.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun BigTitle(text: String, action: @Composable () -> Unit = {}) = Row(
    Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 12.dp), Arrangement.SpaceBetween, Alignment.CenterVertically,
) {
    Text(text, color = colors.ink, fontSize = 32.sp, fontWeight = FontWeight.Bold)
    action()
}

@Composable
fun Section(title: String?, footer: String? = null, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
    if (title != null) Text(title, Modifier.padding(start = 4.dp), colors.secondary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    Card(padding = 0.dp, spacing = 0.dp) { Column(Modifier.padding(vertical = 6.dp), content = content) }
    if (footer != null) Small(footer, Modifier.padding(horizontal = 4.dp))
}

/** One line of a form. */
@Composable
fun Line(onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) = Row(
    Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) { content() }

@Composable
fun Label(text: String) = Text(text, color = colors.ink, fontSize = 16.sp)

@Composable
fun Value(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, colors.secondary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)

@Composable
fun LinkLine(label: String, value: String = "", onClick: () -> Unit) = Line(onClick) {
    Label(label)
    Value(value, Modifier.weight(1f))
    Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = colors.secondary)
}

@Composable
fun ActionLine(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    Line(if (enabled) onClick else null) { Text(label, color = if (enabled) colors.accent else colors.secondary, fontSize = 16.sp) }

@Composable
fun SwitchLine(label: String, on: Boolean, onChange: (Boolean) -> Unit) = Line({ onChange(!on) }) {
    Text(label, Modifier.weight(1f), colors.ink, fontSize = 16.sp)
    Switch(on, onChange)
}

@Composable
fun <T> PickLine(label: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Line({ open = true }) {
        Label(label)
        Value(options.firstOrNull { it.first == selected }?.second ?: selected.toString(), Modifier.weight(1f))
        Box {
            Icon(Icons.Rounded.UnfoldMore, null, Modifier.size(18.dp), tint = colors.secondary)
            DropdownMenu(open, { open = false }) {
                for ((value, name) in options) {
                    DropdownMenuItem({ Text(name, color = if (value == selected) colors.accent else colors.ink) }, { open = false; onPick(value) })
                }
            }
        }
    }
}

/** A text field that keeps its own copy while typing. */
@Composable
fun FieldLine(
    label: String, value: String, hint: String = "", lines: Int = 1, plain: Boolean = false, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(value) }
    OutlinedTextField(
        text, { text = it; onChange(it) }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        label = { Text(label) }, placeholder = if (hint.isEmpty()) null else ({ Text(hint, color = colors.secondary) }),
        singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else 12, textStyle = ByContent.copy(color = colors.ink, fontSize = 16.sp),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = !plain, keyboardType = keyboard),
    )
}
