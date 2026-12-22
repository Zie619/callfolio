package app.callfolio.ui

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.callfolio.app
import app.callfolio.core.Call
import app.callfolio.core.CallStatus
import app.callfolio.core.CallSummary
import app.callfolio.core.NoteBuilder
import app.callfolio.core.NoteStyle
import app.callfolio.core.Settings
import app.callfolio.core.Transcript
import app.callfolio.core.formatClock
import app.callfolio.core.formatMinutes
import app.callfolio.core.isRtl
import app.callfolio.phone.AndroidPhone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallScreen(id: String, onBack: () -> Unit) {
    val calls by app.calls.calls.collectAsState()
    val call = calls.firstOrNull { it.id == id } ?: return
    val settings by app.settings.flow.collectAsState()
    val summary = call.summary
    // Read again when a step finishes: translating adds the English lines.
    val transcript by produceState<Transcript?>(null, call.hasTranscript, call.status) { value = withContext(Dispatchers.IO) { app.calls.transcript(id) } }
    val player = remember(id) { Player(app.audio.file(call)) }
    DisposableEffect(player) { onDispose { player.release() } }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var original by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar({}, navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } }, actions = { CallMenu(call, transcript, settings, onBack) })
        },
        bottomBar = { BottomBar(call, transcript, settings) },
    ) { inner ->
        LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            part { Header(call, transcript) }
            part { PlayerCard(player, settings.keepAudioDays) }
            if (call.status.isWorking) part { Steps(call, transcript, settings) }
            if (summary != null || transcript != null) {
                part { Choice(listOf("Summary", "Transcript"), tab) { tab = it } }
                if (tab == 0) {
                    if (summary != null) part { Summary(summary) } else part { Card { Small("The summary appears here when it is ready.") } }
                } else transcript?.let { t ->
                    val both = t.spokenLanguage != "en" && t.isTranslated
                    if (both) part { Choice(listOf("English", "Original"), if (original) 1 else 0) { original = it == 1 } }
                    lines(t, summary, english = both && !original) { player.playFrom(it) }
                }
            }
        }
    }
}

/** One block of the page, with room below it. */
private fun LazyListScope.part(content: @Composable () -> Unit) = item { Box(Modifier.padding(bottom = 14.dp)) { content() } }

@Composable
fun Choice(options: List<String>, selected: Int, onSelect: (Int) -> Unit) = SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
    options.forEachIndexed { i, label -> SegmentedButton(i == selected, { onSelect(i) }, SegmentedButtonDefaults.itemShape(i, options.size), icon = {}) { Text(label) } }
}

@Composable
private fun Header(call: Call, transcript: Transcript?) = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val recipes by app.recipes.recipes.collectAsState()
    Text(call.displayTitle(), Modifier.fillMaxWidth(), colors.ink, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, style = ByContent)
    val date = Instant.ofEpochMilli(call.recordedAt).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH))
    Small("$date, ${clockTime(call.recordedAt)} · ${formatMinutes(call.durationSec)}")
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
        recipes.firstOrNull { it.id == call.recipeId }?.let { Chip(it.name, Icons.AutoMirrored.Rounded.Article, colors.accent, colors.accentTint) }
        if (transcript != null) Chip(transcript.provider.replaceFirstChar { it.uppercase() }, Icons.Rounded.GraphicEq)
        for (tag in call.summary?.tags.orEmpty()) Chip("#$tag")
    }
}

// MARK: Menu and bottom bar

private class Note(val name: String, val text: String)

private fun note(call: Call, transcript: Transcript?, settings: Settings): Note? {
    val s = call.summary ?: return null
    return Note(NoteBuilder.baseName(call, s.title), NoteBuilder.markdown(call, s, transcript ?: return null, app.recipes.recipe(s.recipe_id), NoteStyle.PLAIN, settings))
}

private fun share(context: Context, note: Note, asFile: Boolean) {
    val send = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, note.name)
    if (asFile) {
        val dir = File(context.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "${note.name}.md").apply { writeText(note.text) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
        send.setType("text/markdown").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(note.name, uri)
    } else {
        send.setType("text/plain").putExtra(Intent.EXTRA_TEXT, note.text)
    }
    context.startActivity(Intent.createChooser(send, null))
}

/** The app the saved note opens in, if there is one. */
private fun opener(context: Context, call: Call, s: Settings): Pair<String, () -> Unit>? = when {
    call.driveLink != null -> "Open in Drive" to { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(call.driveLink))) }; Unit }
    call.noteUri != null && s.noteStyle == NoteStyle.OBSIDIAN -> "Open in Obsidian" to { AndroidPhone.openInObsidian(context, call); Unit }
    else -> null
}

@Composable
private fun CallMenu(call: Call, transcript: Transcript?, settings: Settings, onBack: () -> Unit) {
    val context = LocalContext.current
    val recipes by app.recipes.recipes.collectAsState()
    var open by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    @Composable
    fun Item(label: String, color: Color = colors.ink, action: () -> Unit) = DropdownMenuItem({ Text(label, color = color) }, { open = false; action() })

    Box {
        IconButton({ open = true }) { Icon(Icons.Rounded.MoreVert, "More") }
        DropdownMenu(open, { open = false }) {
            if (transcript != null && !call.status.isWorking) Item("Re-summarize as…") { picking = true }
            if (call.status == CallStatus.SAVED) opener(context, call, settings)?.let { (label, action) -> Item(label, action = action) }
            note(call, transcript, settings)?.let { n ->
                Item("Share as text") { share(context, n, asFile = false) }
                Item("Share as a file") { share(context, n, asFile = true) }
            }
            Item("Delete call", colors.warn) { deleting = true }
        }
        DropdownMenu(picking, { picking = false }) {
            DropdownMenuItem({ Text("Pick for me", color = colors.accent) }, { picking = false; app.pipeline.resummarize(call.id, null) })
            HorizontalDivider(color = colors.line)
            for (r in recipes) DropdownMenuItem({ Text(r.name) }, { picking = false; app.pipeline.resummarize(call.id, r.id) })
        }
    }
    if (deleting) AlertDialog(
        { deleting = false }, title = { Text("Delete this call from Callfolio?") },
        text = { Text("The audio and transcript are removed from the app. A note that was already saved stays where it is.") },
        confirmButton = { TextButton({ deleting = false; onBack(); app.audio.delete(call) }) { Text("Delete", color = colors.warn) } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } },
    )
}

@Composable
private fun BottomBar(call: Call, transcript: Transcript?, settings: Settings) {
    val context = LocalContext.current
    when (call.status) {
        CallStatus.SAVED -> {
            val action = opener(context, call, settings) ?: note(call, transcript, settings)?.let { n -> "Share" to { share(context, n, asFile = true) } }
            Bar(Icons.Rounded.CheckCircle, colors.ok, colors.okTint, "Saved to ${if (call.driveFileId != null) "Google Drive" else settings.folderName ?: "Documents › Callfolio"}", call.notePath.orEmpty(), action)
        }
        CallStatus.SKIPPED -> Bar(Icons.Rounded.Inbox, colors.secondary, colors.surface, "Not saved to your notes", call.skipReason.orEmpty(), "Save anyway" to { app.pipeline.saveAnyway(call.id) })
        CallStatus.FAILED -> Bar(Icons.Rounded.Warning, colors.warn, colors.warnTint, "Something went wrong", call.errorMessage.orEmpty(), "Retry" to { app.pipeline.retry(call.id) })
        else -> {}
    }
}

@Composable
private fun Bar(icon: ImageVector, tint: Color, bg: Color, title: String, detail: String, action: Pair<String, () -> Unit>?) = Row(
    Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth().background(bg, RoundedCornerShape(18.dp))
        .border(1.dp, colors.line, RoundedCornerShape(18.dp)).padding(14.dp),
    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Icon(icon, null, Modifier.size(22.dp), tint = tint)
    Column(Modifier.weight(1f)) {
        Text(title, color = colors.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        if (detail.isNotEmpty()) Small(detail, maxLines = 4)
    }
    if (action != null) Button(action.second) { Text(action.first) }
}

// MARK: Playing

private class Player(file: File?) {
    private var player: MediaPlayer? = file?.let { f -> MediaPlayer().runCatching { setDataSource(f.path); prepare(); this }.getOrNull() }
    val duration: Float = (player?.duration ?: 0) / 1000f
    val hasAudio: Boolean = player != null
    var isPlaying by mutableStateOf(false)
        private set
    var position by mutableFloatStateOf(0f)

    init { player?.setOnCompletionListener { isPlaying = false; position = 0f } }

    fun toggle() { val p = player ?: return; if (p.isPlaying) p.pause() else p.start(); isPlaying = p.isPlaying }
    fun seek(to: Float) { position = to; player?.seekTo((to * 1000).toLong(), MediaPlayer.SEEK_CLOSEST) }
    fun playFrom(ms: Int) { seek(ms / 1000f); if (!isPlaying) toggle() }
    fun tick() { player?.let { position = it.currentPosition / 1000f } }
    fun release() { isPlaying = false; player?.release(); player = null }
}

@Composable
private fun PlayerCard(player: Player, keepDays: Int) = Card(padding = 14.dp) {
    if (!player.hasAudio) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.AutoMirrored.Rounded.VolumeOff, null, Modifier.size(18.dp), tint = colors.secondary)
            Small("Audio deleted after $keepDays days. The note and transcript stay.")
        }
        return@Card
    }
    LaunchedEffect(player.isPlaying) { while (player.isPlaying) { player.tick(); delay(200) } }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton({ player.toggle() }, Modifier.size(44.dp)) {
                Icon(if (player.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (player.isPlaying) "Pause" else "Play")
            }
            Column(Modifier.weight(1f)) {
                Slider(player.position, player::seek, valueRange = 0f..player.duration.coerceAtLeast(1f))
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Small(formatClock(player.position.toDouble())); Small(formatClock(player.duration.toDouble())) }
            }
        }
    }
}

// MARK: Content

@Composable
private fun Steps(call: Call, transcript: Transcript?, s: Settings) = Card(spacing = 12.dp) {
    @Composable
    fun Step(title: String, done: Boolean, active: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(20.dp), Alignment.Center) {
            when {
                done -> Icon(Icons.Rounded.CheckCircle, null, tint = colors.ok)
                active -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                else -> Icon(Icons.Rounded.RadioButtonUnchecked, null, tint = colors.chipBorder)
            }
        }
        Text(title, color = if (done || active) colors.ink else colors.secondary, fontSize = 15.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
    }
    Step("Transcribe", call.hasTranscript, call.status <= CallStatus.TRANSCRIBING)
    if (s.notesInEnglish) Step("Translate to English", transcript?.isTranslated == true, call.status == CallStatus.TRANSLATING)
    Step("Summarize with ${s.provider.label}", call.summary != null, call.status == CallStatus.SUMMARIZING)
    Step("Save the note", false, call.status == CallStatus.WRITING)
    if (call.stepDetail.isNotEmpty()) Small(call.stepDetail, Modifier.padding(start = 30.dp), colors.accent)
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.fillMaxWidth(), colors.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, style = ByContent)

@Composable
private fun Summary(s: CallSummary) = CompositionLocalProvider(LocalLayoutDirection provides if (s.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card {
                Text("TL;DR", color = colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                MarkdownText(s.tldr)
            }
            for (section in s.sections) Card { Heading(section.heading); MarkdownText(section.body_markdown) }
            if (s.tasks.isNotEmpty()) Card(spacing = 10.dp) {
                Heading(if (s.isHebrew) "משימות" else "Tasks")
                for (t in s.tasks) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Rounded.CheckBoxOutlineBlank, null, Modifier.size(20.dp), tint = colors.secondary)
                    Column {
                        MarkdownText(t.text)
                        val meta = listOf(t.owner, t.due).filter { it.isNotEmpty() }.joinToString(" · ")
                        if (meta.isNotEmpty()) Small(meta)
                    }
                }
            }
            if (s.speakers.isNotEmpty()) Card {
                Heading(if (s.isHebrew) "דוברים" else "Speakers")
                s.speakers.forEachIndexed { i, sp ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(colors.speakers[i % colors.speakers.size], CircleShape))
                        Text(sp.name, color = colors.ink, fontSize = 15.sp)
                    }
                }
            }
            if (s.diagram_mermaid.isNotBlank()) Card {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    Text(if (s.isHebrew) "תרשים" else "Diagram", color = colors.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Small("Mermaid")
                }
                Text(
                    s.diagram_mermaid, Modifier.horizontalScroll(rememberScrollState()), colors.secondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    softWrap = false, style = ByContent.copy(textDirection = TextDirection.Ltr),
                )
            }
        }
    }
}

/** The transcript as one card. Each line is its own list item: a long call has many hundreds of them. */
private fun LazyListScope.lines(t: Transcript, summary: CallSummary?, english: Boolean, onSeek: (Int) -> Unit) {
    val labels = t.speakerLabels
    val rtl = !english && isRtl(t.segments.take(5).joinToString(" ") { it.text })
    if (!t.hasSpeakers) part { Small("This transcript has no speaker labels.") }
    itemsIndexed(t.segments, key = { _, seg -> "line ${seg.id}" }) { i, seg ->
        val top = if (i == 0) 16.dp else 0.dp
        val bottom = if (i == t.segments.lastIndex) 16.dp else 0.dp
        CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
            Column(
                Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(top, top, bottom, bottom))
                    .padding(start = 16.dp, end = 16.dp, top = if (i == 0) 16.dp else 7.dp, bottom = if (i == t.segments.lastIndex) 16.dp else 7.dp),
                Arrangement.spacedBy(4.dp),
            ) {
                Row(Modifier.clickable(onClickLabel = "Play from here") { onSeek(seg.startMs) }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    seg.speaker?.let { label ->
                        val color = colors.speakers[labels.indexOf(label).coerceAtLeast(0) % colors.speakers.size]
                        Text(summary?.nameFor(label) ?: "Speaker $label", color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Small(Transcript.clock(seg.startMs))
                }
                SelectionContainer {
                    Text(if (english) seg.englishOrOriginal else seg.text, Modifier.fillMaxWidth(), colors.ink, fontSize = 16.sp, lineHeight = 23.sp, style = ByContent)
                }
            }
        }
    }
}
