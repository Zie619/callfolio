package app.callfolio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callfolio.app
import app.callfolio.core.Call
import app.callfolio.core.CallStatus
import app.callfolio.core.Destination
import app.callfolio.core.Keys
import app.callfolio.core.Settings
import app.callfolio.core.SpeechStore
import app.callfolio.core.formatMinutes
import app.callfolio.recorder.RecorderBanner
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

fun Call.displayTitle(): String {
    title?.takeIf { it.isNotEmpty() }?.let { return it }
    val time = clockTime(recordedAt)
    return when (source) {
        "record" -> "Recording $time"
        "recorder" -> "Call $time"
        else -> originalFilename.substringBeforeLast('.')
    }
}

/** 14:30 or 2:30 PM, as the phone is set. */
fun clockTime(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))

private fun day(ms: Long): String {
    val date = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
    return when (date) {
        LocalDate.now() -> "Today"
        LocalDate.now().minusDays(1) -> "Yesterday"
        else -> date.format(DateTimeFormatter.ofPattern(if (date.year == LocalDate.now().year) "EEEE, d MMM" else "d MMM yyyy", Locale.ENGLISH))
    }
}

/** What still has to be set up before a call can become a note. */
private fun missing(s: Settings, speech: SpeechStore.State): String? {
    val list = listOfNotNull(
        s.provider.missing(s, app.keys),
        if (s.useWhisper) "a speech model".takeIf { s.speechModel !in speech.ready } else "your Soniox key".takeIf { app.keys.get(Keys.SONIOX) == null },
        "Google Drive".takeIf { s.destination == Destination.DRIVE && !s.driveConnected },
    )
    if (list.isEmpty()) return null
    return "To finish setup, add ${if (list.size > 1) list.dropLast(1).joinToString(", ") + " and " + list.last() else list[0]} in Settings."
}

@Composable
fun CallsScreen(demo: Boolean, onOpen: (String) -> Unit, onSettings: () -> Unit, onRecord: () -> Unit, onImport: () -> Unit) {
    val calls by app.calls.calls.collectAsState()
    val recipes by app.recipes.recipes.collectAsState()
    val settings by app.settings.flow.collectAsState()
    val speech by app.speech.flow.collectAsState()
    Scaffold(
        topBar = { BigTitle("Calls") },
        floatingActionButton = {
            if (calls.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                SmallFloatingActionButton(onImport, containerColor = colors.chipFill, contentColor = colors.accent) { Icon(Icons.Rounded.FileOpen, "Import audio file") }
                ExtendedFloatingActionButton(
                    // Screen readers hear the icon's name: Android hides this button's text from them.
                    text = { Text("Record", fontWeight = FontWeight.SemiBold) }, icon = { Icon(Icons.Rounded.Mic, "Record") },
                    onClick = onRecord, containerColor = colors.accent, contentColor = colors.onAccent,
                )
            }
        },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
    ) { inner ->
        LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp)) {
            if (!demo) missing(settings, speech)?.let { text ->
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 12.dp).background(colors.accentTint, RoundedCornerShape(14.dp)).clickable(onClick = onSettings).padding(14.dp),
                        Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.Key, null, Modifier.size(20.dp), tint = colors.accent)
                        Text(text, color = colors.ink, fontSize = 14.sp)
                    }
                }
            }
            item { RecorderBanner() }
            if (calls.isEmpty()) item { EmptyCalls(onImport, onRecord) }
            for ((title, group) in calls.groupBy { day(it.recordedAt) }) {
                item(title) {
                    Text(title.uppercase(), Modifier.padding(start = 4.dp, top = 12.dp, bottom = 8.dp), colors.secondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp)
                }
                items(group.size, key = { group[it].id }, contentType = { "call" }) { i ->
                    val top = if (i == 0) 16.dp else 0.dp
                    val bottom = if (i == group.lastIndex) 16.dp else 0.dp
                    Column(Modifier.background(colors.surface, RoundedCornerShape(top, top, bottom, bottom))) {
                        CallRow(group[i], recipes.firstOrNull { it.id == group[i].recipeId }?.name) { onOpen(group[i].id) }
                        if (i < group.lastIndex) HorizontalDivider(Modifier.padding(start = 36.dp), color = colors.line)
                    }
                }
            }
        }
    }
}

@Composable
private fun CallRow(call: Call, recipe: String?, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(12.dp),
) {
    val dot = when (call.status) { CallStatus.SAVED -> colors.ok; CallStatus.FAILED -> colors.warn; CallStatus.SKIPPED -> colors.chipBorder; else -> colors.accent }
    Box(Modifier.padding(top = 7.dp).size(8.dp).background(dot, CircleShape))
    Column(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
        Text(call.displayTitle(), Modifier.fillMaxWidth(), colors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis, style = ByContent)
        Small(listOfNotNull(clockTime(call.recordedAt), formatMinutes(call.durationSec), recipe).joinToString(" · "))
        when {
            call.status.isWorking -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                Text(call.stepDetail.ifEmpty { "Working" }, color = colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            call.status == CallStatus.FAILED -> Small(call.errorMessage ?: "Failed", color = colors.warnText, maxLines = 2)
            call.status == CallStatus.SKIPPED -> Small("Not saved · ${call.skipReason.orEmpty()}", maxLines = 1)
            else -> call.summary?.tldr?.let {
                Text(it, Modifier.fillMaxWidth().padding(top = 2.dp), colors.ink.copy(alpha = 0.85f), fontSize = 14.sp, lineHeight = 19.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, style = ByContent)
            }
        }
    }
    Icon(Icons.Rounded.ChevronRight, null, Modifier.padding(top = 2.dp).size(18.dp), tint = colors.chipBorder)
}

@Composable
private fun EmptyCalls(onImport: () -> Unit, onRecord: () -> Unit) = Card(padding = 22.dp, spacing = 12.dp) {
    Icon(Icons.Rounded.GraphicEq, null, Modifier.size(32.dp), tint = colors.accent)
    Text("No calls yet", color = colors.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
    Text("Import a recording or record a meeting. Callfolio transcribes it, writes the note, and saves it where you want.", color = colors.secondary, fontSize = 15.sp)
    Spacer(Modifier.height(2.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(onImport) { Text("Import file") }
        OutlinedButton(onRecord) { Text("Record") }
    }
}
