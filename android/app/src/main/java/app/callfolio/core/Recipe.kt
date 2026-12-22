package app.callfolio.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import java.io.File

/** A summary format: which sections the note gets, extra instructions for the model, and where it is saved. */
@Serializable
data class Recipe(
    val id: String,
    val name: String,
    val purpose: String,
    /** Folder inside the calls folder, e.g. "Interviews". */
    val folder: String,
    /** Section names; the model translates them when the note is in another language. */
    val sections: List<String>,
    val instructions: String,
    val tags: List<String>,
    val allowDiagram: Boolean,
    /** False: the summary stays in Callfolio and nothing is written to the notes folder (personal calls). */
    val saveNote: Boolean = true,
) {
    companion object {
        val builtIn = listOf(
            Recipe(
                "customer-interview", "Customer interview", "Learning from a customer: what they do today and what hurts", "Interviews",
                listOf("How they work today", "The pain, in their words", "What they have tried or paid for", "Commitments and next steps", "Red flags"),
                "Follow The Mom Test. Keep facts about what they actually did in the past apart from opinions, compliments and hypotheticals. Quote them word for word where it matters, with the timestamp. Treat compliments and \"I would use it\" as red flags, not signals. Note any concrete commitment (time, money, intro, pilot).",
                listOf("call", "interview"), allowDiagram = true,
            ),
            Recipe(
                "meeting", "Meeting", "Decisions, who does what, by when", "Meetings",
                listOf("Decisions", "Key points", "Open questions"),
                "Be concrete: names, numbers, dates. Every task needs an owner when one was said.",
                listOf("call", "meeting"), allowDiagram = true,
            ),
            Recipe(
                "personal", "Personal call", "A short summary and any reminders. Stays in Callfolio.", "Personal",
                listOf("Key points"), "Keep it short. Capture plans, dates and anything I promised to do.",
                listOf("call", "personal"), allowDiagram = false, saveNote = false,
            ),
            Recipe(
                "voice-note", "Voice note", "Cleans up my thinking aloud", "Voice notes",
                listOf("Note"),
                "This is me thinking aloud. Turn it into a clean, well-structured note in my own voice. Keep every idea; drop filler and repetition.",
                listOf("voice-note"), allowDiagram = true,
            ),
        )
    }
}

class RecipeStore(private val file: File) {
    private val state = MutableStateFlow(
        file.readJson<List<Recipe>>()?.takeIf { it.isNotEmpty() } ?: Recipe.builtIn,
    )
    val recipes: StateFlow<List<Recipe>> = state

    fun recipe(id: String?): Recipe? = state.value.firstOrNull { it.id == id }

    fun set(recipes: List<Recipe>) {
        state.value = recipes
        file.writeJson(recipes)
    }

    fun update(recipe: Recipe) = set(state.value.map { if (it.id == recipe.id) recipe else it })
}
