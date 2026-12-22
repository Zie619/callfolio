package app.callfolio.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callfolio.app
import app.callfolio.core.Recipe

@Composable
fun RecipesScreen(onOpen: (String) -> Unit) {
    val recipes by app.recipes.recipes.collectAsState()
    val s by app.settings.flow.collectAsState()
    var resetting by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            BigTitle("Recipes") {
                IconButton({
                    val r = Recipe("recipe-${System.currentTimeMillis() / 1000}", "New recipe", "", "Other", listOf("Key points"), "", listOf("call"), allowDiagram = true)
                    app.recipes.set(recipes + r)
                    onOpen(r.id)
                }) { Icon(Icons.Rounded.Add, "Add recipe", tint = colors.accent) }
            }
        },
        contentWindowInsets = WindowInsets(0),
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 32.dp), Arrangement.spacedBy(24.dp)) {
            Card(spacing = 12.dp) {
                Text("A recipe is a note template.", color = colors.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Step(1, "After a call is transcribed, ${s.provider.label} reads it and picks the recipe that fits.")
                Step(2, "It writes the note in that recipe's shape: its sections and its instructions.")
                Step(3, if (s.sortByRecipe) "The note is saved in the recipe's folder." else "The note lands in your ${s.notesFolder} folder.")
                Small("Wrong pick? Open the call, tap ⋮ › Re-summarize as… and choose another recipe. Personal calls stay in Callfolio.")
            }
            Section("Your recipes") {
                recipes.forEachIndexed { i, r ->
                    if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = colors.line)
                    Line({ onOpen(r.id) }) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp), Arrangement.spacedBy(4.dp)) {
                            Text(r.name, color = colors.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            if (r.purpose.isNotEmpty()) Small(r.purpose, maxLines = 2)
                            val color = if (r.saveNote) colors.accent else colors.secondary
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (r.saveNote) Icons.Rounded.Folder else Icons.Rounded.Smartphone, null, Modifier.size(14.dp), tint = color)
                                Text(
                                    if (r.saveNote) "${s.place} › ${s.notesFolder}" + (if (s.sortByRecipe) " › ${r.folder}" else "") else "Stays in Callfolio",
                                    color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = colors.chipBorder)
                    }
                }
            }
            TextButton({ resetting = true }) { Text("Restore the built-in recipes", color = colors.warn) }
        }
    }
    if (resetting) AlertDialog(
        { resetting = false }, title = { Text("Replace your recipes with the built-in four?") },
        confirmButton = { TextButton({ resetting = false; app.recipes.set(Recipe.builtIn) }) { Text("Restore", color = colors.warn) } },
        dismissButton = { TextButton({ resetting = false }) { Text("Cancel") } },
    )
}

@Composable
private fun Step(n: Int, text: String) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
    Box(Modifier.size(22.dp).background(colors.accentTint, CircleShape), Alignment.Center) { Text("$n", color = colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
    Text(text, color = colors.ink, fontSize = 14.sp, lineHeight = 20.sp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecipeScreen(id: String, onBack: () -> Unit) {
    val recipes by app.recipes.recipes.collectAsState()
    val s by app.settings.flow.collectAsState()
    val r = recipes.firstOrNull { it.id == id } ?: return
    fun set(change: (Recipe) -> Recipe) { app.recipes.recipe(id)?.let { app.recipes.update(change(it)) } }
    Scaffold(
        topBar = {
            TopAppBar(
                { Text(r.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                actions = { if (recipes.size > 1) TextButton({ onBack(); app.recipes.set(recipes.filter { it.id != id }) }) { Text("Delete", color = colors.warn) } },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).imePadding().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 32.dp), Arrangement.spacedBy(24.dp)) {
            Section("Name") {
                FieldLine("Name", r.name) { v -> set { it.copy(name = v) } }
                FieldLine("When to use it", r.purpose, lines = 2) { v -> set { it.copy(purpose = v) } }
            }
            Section(
                "Where it goes",
                if (!r.saveNote) "The summary stays in Callfolio. Nothing is written to your notes." else "Notes go to ${s.place} › ${s.notesFolder}" + if (s.sortByRecipe) " › ${r.folder}" else "",
            ) {
                SwitchLine("Save the note", r.saveNote) { v -> set { it.copy(saveNote = v) } }
                if (r.saveNote && s.sortByRecipe) FieldLine("Folder", r.folder) { v -> set { it.copy(folder = v) } }
            }
            Section("Sections", "One per line. The headings are translated when the note is in another language.") {
                FieldLine("Sections", r.sections.joinToString("\n"), lines = 3) { v -> set { it.copy(sections = v.lines().map { l -> l.trim() }.filter { l -> l.isNotEmpty() }) } }
            }
            Section("Instructions for the model") { FieldLine("Instructions", r.instructions, lines = 4) { v -> set { it.copy(instructions = v) } } }
            Section("Tags", "Comma-separated. Added to every note made with this recipe.") {
                FieldLine("Tags", r.tags.joinToString(", "), plain = true) { v -> set { it.copy(tags = v.split(',').map { t -> t.trim() }.filter { t -> t.isNotEmpty() }) } }
                SwitchLine("Allow a diagram", r.allowDiagram) { v -> set { it.copy(allowDiagram = v) } }
            }
        }
    }
}
