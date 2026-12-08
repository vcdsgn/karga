import Foundation
import Testing

@testable import KargaKit

/// M1.1: the test target runs, and it can reach the fixtures the contract tests read from M1.2 on.
struct RepoRootTests {
    @Test
    func contractFixturesAreInTheCheckout() {
        for fixture in ["karga-pairing/pairing-v1.json", "karga-chat/chat-v1.json"] {
            let url = RepoRoot.contract(fixture)
            #expect(FileManager.default.fileExists(atPath: url.path), "\(fixture) is missing from testdata/contracts")
        }
    }

    @Test
    func repoRootHoldsTheAndroidClientAndTheCore() {
        #expect(FileManager.default.fileExists(atPath: RepoRoot.root.appendingPathComponent("karga-client-android").path))
        #expect(FileManager.default.fileExists(atPath: RepoRoot.root.appendingPathComponent("karga-core").path))
    }
}
