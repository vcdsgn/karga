import Foundation

/// Finds the repository root from this test file's own path, so the tests read the shared contract fixtures from
/// `testdata/contracts/` in the checkout itself (03-engineering-plan.md M1.2: "from the repo, no copies").
///
/// The root is the nearest ancestor of this file that holds `testdata/contracts`. Android does the same from its
/// own sources (`GoldenCaptures.repoFile`), so both clients read the same bytes.
enum RepoRoot {
    static let root: URL = {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<12 {
            url.deleteLastPathComponent()
            if FileManager.default.fileExists(atPath: url.appendingPathComponent("testdata/contracts").path) {
                return url
            }
        }
        fatalError("no repository root (a folder holding testdata/contracts) above this test file")
    }()

    static func contract(_ relative: String) -> URL {
        root.appendingPathComponent("testdata/contracts").appendingPathComponent(relative)
    }
}
