// swift-tools-version: 6.0
// KargaKit: the Mac client's non-UI core (03-engineering-plan.md §1). No UI, Apple frameworks only,
// fully unit-testable with `swift test`.
import PackageDescription

let package = Package(
    name: "KargaKit",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .library(name: "KargaKit", targets: ["KargaKit"])
    ],
    targets: [
        .target(name: "KargaKit"),
        .testTarget(
            name: "KargaKitTests",
            dependencies: ["KargaKit"]
        )
    ]
)
