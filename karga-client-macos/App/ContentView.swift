import SwiftUI

/// M1.1: an empty window at the design brief's minimum size (04-design-brief.md §5). M1.7 fills it with the chat
/// list, a plain transcript and the composer; nothing here is styled (03-engineering-plan.md rule 8).
struct ContentView: View {
    var body: some View {
        Color.clear
            .frame(minWidth: 720, minHeight: 520)
            .accessibilityIdentifier("karga.content")
    }
}
