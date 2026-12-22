import SwiftUI

/// "Names and jargon": names, products and jargon, shown as chips.
/// Soniox listens for them; the model that writes the note uses them to fix misheard words.
struct VocabularyEditor: View {
    @AppStorage(PrefKey.vocabulary) private var stored = ""
    @Environment(\.dismiss) private var dismiss
    @State private var draft = ""
    @FocusState private var typing: Bool

    private var words: [String] {
        stored.split(whereSeparator: \.isNewline).map(String.init).filter { !$0.isEmpty }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    Text("Names, companies, products and jargon that come up in your calls. They come out spelled right in your notes.")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.secondary)

                    HStack(spacing: 8) {
                        TextField("Add a word or name", text: $draft)
                            .focused($typing)
                            .submitLabel(.done)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .onSubmit { add() }
                            .padding(.horizontal, 14)
                            .frame(height: 44)
                            .background(Theme.surface, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous).stroke(Theme.line))
                        Button(action: add) {
                            Image(systemName: "plus")
                                .font(.system(size: 17, weight: .bold))
                                .frame(width: 44, height: 44)
                                .foregroundStyle(Theme.onAccent)
                                .background(Theme.accent, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        }
                        .disabled(draft.trimmingCharacters(in: .whitespaces).isEmpty)
                        .accessibilityLabel("Add word")
                    }
                    Text("Tip: paste a list separated by commas to add many at once.")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.secondary)

                    Text("\(words.count) WORDS")
                        .font(.system(size: 12, weight: .semibold))
                        .tracking(0.6)
                        .foregroundStyle(Theme.secondary)
                        .padding(.top, 4)

                    FlowLayout(spacing: 8) {
                        ForEach(words, id: \.self) { word in
                            WordChip(word: word) { remove(word) }
                        }
                    }
                }
                .padding(16)
            }
            .scrollDismissesKeyboard(.immediately)
            .background(Theme.ground)
            .navigationTitle("Names and jargon")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Menu {
                        Button("Remove all", role: .destructive) { stored = "" }
                    } label: { Image(systemName: "ellipsis.circle") }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { add(); dismiss() }.fontWeight(.semibold)
                }
            }
        }
    }

    private func add() {
        let parts = draft.split(whereSeparator: { $0 == "," || $0 == "\n" || $0 == "،" })
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
        merge(parts)
        draft = ""
    }

    private func merge(_ new: [String]) {
        var list = words
        for w in new where !list.contains(where: { $0.caseInsensitiveCompare(w) == .orderedSame }) {
            list.insert(w, at: 0)
        }
        stored = list.joined(separator: "\n")
    }

    private func remove(_ word: String) {
        stored = words.filter { $0 != word }.joined(separator: "\n")
    }
}

private struct WordChip: View {
    let word: String
    let onRemove: () -> Void
    var body: some View {
        HStack(spacing: 6) {
            Text(word)
                .font(.system(size: 14, weight: .medium))
                .foregroundStyle(Theme.ink)
            Button(action: onRemove) {
                Image(systemName: "xmark")
                    .font(.system(size: 10, weight: .bold))
                    .foregroundStyle(Theme.secondary)
                    .frame(width: 18, height: 18)
                    .background(Theme.chipFill, in: Circle())
            }
            .accessibilityLabel("Remove \(word)")
        }
        .padding(.leading, 12)
        .padding(.trailing, 6)
        .frame(height: 34)
        .background(Theme.surface, in: Capsule())
        .overlay(Capsule().stroke(Theme.line))
    }
}

/// Lays children out left to right and wraps to new lines, like words in a paragraph.
struct FlowLayout: Layout {
    var spacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? .infinity
        var x: CGFloat = 0, y: CGFloat = 0, rowHeight: CGFloat = 0, maxX: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > 0 && x + size.width > width {
                y += rowHeight + spacing
                x = 0
                rowHeight = 0
            }
            x += size.width + spacing
            maxX = max(maxX, x - spacing)
            rowHeight = max(rowHeight, size.height)
        }
        return CGSize(width: min(maxX, width), height: y + rowHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX, y = bounds.minY, rowHeight: CGFloat = 0
        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x > bounds.minX && x + size.width > bounds.maxX {
                y += rowHeight + spacing
                x = bounds.minX
                rowHeight = 0
            }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            rowHeight = max(rowHeight, size.height)
        }
    }
}
