import SwiftUI

struct RecipesView: View {
    @EnvironmentObject private var store: RecipeStore
    @AppStorage(PrefKey.folderName) private var folderName = ""
    @AppStorage(PrefKey.destination) private var destination = Destination.folder.rawValue
    @AppStorage(PrefKey.callsFolder) private var callsFolder = "Calls"
    @AppStorage(PrefKey.sortByRecipe) private var sortByRecipe = false
    @State private var confirmReset = false

    private var root: String {
        destination == Destination.drive.rawValue ? "Google Drive › Callfolio" : (folderName.isEmpty ? NoteFolder.name : folderName)
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    RecipesExplainer(root: root, callsFolder: callsFolder, sortByRecipe: sortByRecipe)
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                }
                Section {
                    ForEach(store.recipes) { recipe in
                        NavigationLink(value: recipe.id) {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(recipe.name).font(.system(size: 16, weight: .semibold)).foregroundStyle(Theme.ink)
                                Text(recipe.purpose).font(.system(size: 13)).foregroundStyle(Theme.secondary).lineLimit(2)
                                Group {
                                    if recipe.saveNote {
                                        Label("\(root) › \(callsFolder)\(sortByRecipe ? " › \(recipe.folder)" : "")", systemImage: "folder")
                                            .foregroundStyle(Theme.accent)
                                    } else {
                                        Label("Stays in Callfolio", systemImage: "iphone")
                                            .foregroundStyle(Theme.secondary)
                                    }
                                }
                                .font(.system(size: 12, weight: .medium))
                            }
                            .padding(.vertical, 4)
                        }
                    }
                    .onDelete { store.recipes.remove(atOffsets: $0) }
                    .onMove { store.recipes.move(fromOffsets: $0, toOffset: $1) }
                } header: {
                    Text("Your recipes")
                }
                Section {
                    Button("Restore the built-in recipes", role: .destructive) { confirmReset = true }
                }
            }
            .scrollContentBackground(.hidden)
            .background(Theme.ground)
            .navigationTitle("Recipes")
            .navigationDestination(for: String.self) { id in
                if let i = store.recipes.firstIndex(where: { $0.id == id }) {
                    RecipeEditor(recipe: $store.recipes[i])
                }
            }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { EditButton() }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        let id = "recipe-\(Int(Date().timeIntervalSince1970))"
                        store.recipes.append(Recipe(id: id, name: "New recipe", purpose: "", folder: "Other",
                                                    sections: ["Key points"], instructions: "", tags: ["call"], allowDiagram: true))
                    } label: { Image(systemName: "plus") }
                    .accessibilityLabel("Add recipe")
                }
            }
            .confirmationDialog("Replace your recipes with the built-in four?", isPresented: $confirmReset, titleVisibility: .visible) {
                Button("Restore", role: .destructive) { store.resetToBuiltIn() }
            }
        }
    }
}

struct RecipeEditor: View {
    @Binding var recipe: Recipe

    var body: some View {
        Form {
            Section("Name") {
                TextField("Name", text: $recipe.name)
                TextField("When to use it", text: $recipe.purpose, axis: .vertical)
            }
            Section {
                Toggle("Save the note", isOn: $recipe.saveNote)
                if recipe.saveNote && Prefs.sortByRecipe {
                    TextField("Folder", text: $recipe.folder)
                        .textInputAutocapitalization(.never)
                }
            } header: { Text("Where it goes") } footer: {
                if !recipe.saveNote {
                    Text("The summary stays in Callfolio. Nothing is written to your notes.")
                } else if Prefs.sortByRecipe {
                    Text("Notes go to \(Prefs.callsFolder)/\(recipe.folder)/")
                } else {
                    Text("Notes go to \(Prefs.callsFolder)/")
                }
            }
            Section {
                TextField("One per line", text: Binding(
                    get: { recipe.sections.joined(separator: "\n") },
                    set: { recipe.sections = $0.split(whereSeparator: \.isNewline).map { String($0) } }
                ), axis: .vertical)
                .lineLimit(3...10)
            } header: { Text("Sections") } footer: {
                Text("One per line. The headings are translated when the note is in another language.")
            }
            Section("Instructions for the model") {
                TextField("Instructions", text: $recipe.instructions, axis: .vertical)
                    .lineLimit(4...14)
            }
            Section {
                TextField("Tags", text: Binding(
                    get: { recipe.tags.joined(separator: ", ") },
                    set: { recipe.tags = $0.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty } }
                ))
                .textInputAutocapitalization(.never)
                Toggle("Allow a diagram", isOn: $recipe.allowDiagram)
            } header: { Text("Tags") } footer: {
                Text("Comma-separated. Added to every note made with this recipe.")
            }
        }
        .scrollDismissesKeyboard(.immediately)
        .navigationTitle(recipe.name)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") { hideKeyboard() }
            }
        }
    }
}

/// Explains what a recipe is and where its notes land.
private struct RecipesExplainer: View {
    let root: String
    let callsFolder: String
    let sortByRecipe: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("A recipe is a note template.")
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(Theme.ink)
            VStack(alignment: .leading, spacing: 10) {
                step("1", "After a call is transcribed, \(Provider.current.name) reads it and picks the recipe that fits.")
                step("2", "It writes the note in that recipe's shape: its sections and its instructions.")
                if sortByRecipe {
                    step("3", "The note is saved in the recipe's folder.")
                } else {
                    step("3", "The note lands in your \(callsFolder) folder.")
                }
            }
            VStack(alignment: .leading, spacing: 4) {
                pathLine(0, "folder.fill", root)
                pathLine(1, "folder.fill", callsFolder)
                if sortByRecipe {
                    pathLine(2, "folder.fill", "Interviews  ← the recipe's folder")
                    pathLine(3, "doc.text", "2026-01-31 1430 Title.md")
                } else {
                    pathLine(2, "doc.text", "2026-01-31 1430 Title.md")
                }
            }
            .font(.system(size: 13, design: .monospaced))
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.chipFill, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            Text("Wrong pick? Open the call, tap ⋯ › Re-summarize as… and choose another recipe. Personal calls stay in Callfolio.")
                .font(.system(size: 13))
                .foregroundStyle(Theme.secondary)
        }
        .padding(16)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func step(_ n: String, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Text(n)
                .font(.system(size: 12, weight: .bold))
                .foregroundStyle(Theme.accent)
                .frame(width: 22, height: 22)
                .background(Theme.accentTint, in: Circle())
            Text(text)
                .font(.system(size: 14))
                .foregroundStyle(Theme.ink)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func pathLine(_ depth: Int, _ icon: String, _ name: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon).foregroundStyle(icon == "doc.text" ? Theme.secondary : Theme.accent)
            Text(name).foregroundStyle(Theme.ink)
        }
        .padding(.leading, CGFloat(depth) * 16)
    }
}
