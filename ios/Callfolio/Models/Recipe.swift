import Foundation

/// A summary format: which sections the note gets, extra instructions for the model, and where it is saved.
struct Recipe: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var purpose: String
    /// Folder inside the calls folder, e.g. "Interviews".
    var folder: String
    /// Section names; the model translates them when the note is in another language.
    var sections: [String]
    var instructions: String
    var tags: [String]
    var allowDiagram: Bool
    /// False: the summary stays in Callfolio and nothing is written to the notes folder (personal calls).
    var saveNote: Bool = true

    static let builtIn: [Recipe] = [
        Recipe(id: "customer-interview",
               name: "Customer interview",
               purpose: "Learning from a customer: what they do today and what hurts",
               folder: "Interviews",
               sections: ["How they work today", "The pain, in their words", "What they have tried or paid for", "Commitments and next steps", "Red flags"],
               instructions: "Follow The Mom Test. Keep facts about what they actually did in the past apart from opinions, compliments and hypotheticals. Quote them word for word where it matters, with the timestamp. Treat compliments and \"I would use it\" as red flags, not signals. Note any concrete commitment (time, money, intro, pilot).",
               tags: ["call", "interview"],
               allowDiagram: true),
        Recipe(id: "meeting",
               name: "Meeting",
               purpose: "Decisions, who does what, by when",
               folder: "Meetings",
               sections: ["Decisions", "Key points", "Open questions"],
               instructions: "Be concrete: names, numbers, dates. Every task needs an owner when one was said.",
               tags: ["call", "meeting"],
               allowDiagram: true),
        Recipe(id: "personal",
               name: "Personal call",
               purpose: "A short summary and any reminders. Stays in Callfolio.",
               folder: "Personal",
               sections: ["Key points"],
               instructions: "Keep it short. Capture plans, dates and anything I promised to do.",
               tags: ["call", "personal"],
               allowDiagram: false,
               saveNote: false),
        Recipe(id: "voice-note",
               name: "Voice note",
               purpose: "Cleans up my thinking aloud",
               folder: "Voice notes",
               sections: ["Note"],
               instructions: "This is me thinking aloud. Turn it into a clean, well-structured note in my own voice. Keep every idea; drop filler and repetition.",
               tags: ["voice-note"],
               allowDiagram: true),
    ]
}

extension Recipe {
    enum CodingKeys: String, CodingKey {
        case id, name, purpose, folder, sections, instructions, tags, allowDiagram, saveNote
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decode(String.self, forKey: .name)
        purpose = try c.decode(String.self, forKey: .purpose)
        folder = try c.decode(String.self, forKey: .folder)
        sections = try c.decode([String].self, forKey: .sections)
        instructions = try c.decode(String.self, forKey: .instructions)
        tags = try c.decode([String].self, forKey: .tags)
        allowDiagram = try c.decode(Bool.self, forKey: .allowDiagram)
        // Recipes saved before this field existed: personal calls stay in the app.
        saveNote = try c.decodeIfPresent(Bool.self, forKey: .saveNote) ?? (id != "personal")
    }
}

@MainActor
final class RecipeStore: ObservableObject {
    @Published var recipes: [Recipe] { didSet { save() } }

    private static var fileURL: URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent("recipes.json")
    }

    init() {
        if let data = try? Data(contentsOf: Self.fileURL),
           let saved = try? JSONDecoder().decode([Recipe].self, from: data), !saved.isEmpty {
            recipes = saved
        } else {
            recipes = Recipe.builtIn
        }
    }

    func recipe(id: String?) -> Recipe? {
        guard let id else { return nil }
        return recipes.first { $0.id == id }
    }

    func resetToBuiltIn() { recipes = Recipe.builtIn }

    private func save() {
        if let data = try? JSONEncoder().encode(recipes) {
            try? data.write(to: Self.fileURL, options: .atomic)
        }
    }
}
