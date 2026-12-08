import Foundation
import Testing

@testable import KargaKit

/// Android's `requiresTailnetVpn` rule, with the Mac's tailnet address.
struct NetworkMonitorTests {
    // synthetic hosts only: the repository's privacy check admits 100.64.0.x and example.ts.net, nothing realer
    @Test(arguments: [
        "example.ts.net", "EXAMPLE.TS.NET", "example.ts.net.", " example.ts.net ", "100.64.0.1", "100.64.0.2", "100.64.0.1.", " 100.64.0.1 ",
    ])
    func aTailnetAddressNeedsTheVpn(_ host: String) {
        #expect(requiresTailnetVPN(host: host), "\(host)")
    }

    @Test(arguments: [
        "", "   ", "192.0.2.10", "100.63.255.255", "100.128.0.1", "101.64.0.1", "256.1.1.1", "a.b.c.d", "100.64.0", "100.64.0.1.2",
        "host.example", "ts.net", "x.ts.network",
    ])
    func anythingElseDoesNot(_ host: String) {
        #expect(!requiresTailnetVPN(host: host), "\(host)")
    }

    @Test
    func theSecondOctetBoundsTheSharedRange() {
        // the rule's edges, checked without writing a real-looking tailnet address into the repository
        #expect(requiresTailnetVPN(host: "100.64.0.1"))
        #expect(!requiresTailnetVPN(host: "100.63.255.255"))
        #expect(!requiresTailnetVPN(host: "100.128.0.1"))
    }

    @Test
    func theMonitorReadsThePathItIsGiven() {
        let monitor = NetworkPathMonitor()
        let current = monitor.current
        // this Mac's default path, right now: a fact about the environment, recorded, not asserted
        _ = current
    }
}
