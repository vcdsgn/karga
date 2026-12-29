import Testing

@testable import KargaKit

/// Where the window goes when the transcript changes under it: on the end it follows, above the end it stays.
struct TranscriptFollowTests {
    @Test
    func aColdOpenFollowsTheEnd() {
        #expect(TranscriptFollow().follows, "a window nobody has scrolled is on the end")
    }

    @Test
    func contentThatGrowsOrIsReplacedInPlaceKeepsFollowing() {
        var follow = TranscriptFollow()
        follow.changed(moved: false, atEnd: false) // the next piece of a reply arrives below the fold
        #expect(follow.follows)
        follow.changed(moved: false, atEnd: false) // the live transcript replaces the cached one
        #expect(follow.follows)
    }

    @Test
    func aReaderWhoScrolledUpStays() {
        var follow = TranscriptFollow()
        follow.changed(moved: true, atEnd: false)
        #expect(!follow.follows)
        follow.changed(moved: false, atEnd: false) // rows keep arriving below
        follow.changed(moved: false, atEnd: true) // a shorter end comes into view: not the reader's doing
        #expect(!follow.follows)
    }

    @Test
    func aReaderBackAtTheEndFollowsAgain() {
        var follow = TranscriptFollow(follows: false)
        follow.changed(moved: true, atEnd: true)
        #expect(follow.follows)
    }

    @Test
    func aSmallerTranscriptPullsTheWindowToItsEndAndItKeepsFollowing() {
        // a switch to a shorter chat, or the live transcript replacing the cached one, pulls the viewport back
        var follow = TranscriptFollow()
        follow.changed(moved: true, atEnd: true)
        #expect(follow.follows)
    }
}
