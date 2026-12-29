import Foundation
import OSLog

/// What the device shows and whether it may act, as one value the UI observes.
public struct SessionState: Sendable, Hashable {
    public enum Phase: Sendable, Hashable {
        case idle
        case opening
        /// The last chat, from cache; actions disabled until the first sync.
        case cached
        case resuming
        case live
        case unavailable(String)
    }

    public var phase: Phase = .idle
    public var sessionId: String?
    /// The chat's stored id, the one the list shows and `session.resume` takes. Not the runtime id above: the gateway
    /// answers 4007 "session not found" to that one.
    public var chatId: String?
    /// An empty chat that Hermes does not know yet: its first message creates it (BL-76).
    public var isNewChat = false
    public var title: String?
    public var source: String?
    public var transcript = Transcript()
    public var info: SessionInfoPayload?
    public var openRequests: [OpenRequestEntry] = []
    /// Why a card went without this device answering it.
    public var settledNote: String?
    /// The outbox as it stands: parked sends and the ones still to be decided.
    public var outbox: [OutboxEntry] = []
    /// A more recent Karga chat exists that this device did not switch to.
    public var continueTitle: String?
    public var epoch: String?
    public var latestSeq: Int64?
    public var lastError: String?
    /// Why there is no connection; `nil` while there is one, or none has been tried yet.
    public var trouble: ConnectionTrouble?
    /// The chat on screen was deleted on another device.
    public var isDeleted = false
    public var cachedAt: Date?
    /// Counts what the server said about its list of chats: a new number, and the list is worth reading again.
    public var listRevision = 0

    public init() {}

    public var isLive: Bool {
        phase == .live
    }

    public var actionsDisabled: Bool {
        !isLive
    }
}

/// The session core: an open (cache, most recent Karga chat, resume, attach, replay, reconcile),
/// §4.3 (sending with an absence-checked outbox) and §4.4 (reconcile by Hermes identity) over the connection
/// owner. One chat at a time; the Mac's one window.
public actor SessionCore {
    public struct Config: Sendable, Hashable {
        /// The bot every call names; `nil` is the server's default bot, which is named by naming none.
        public var bot: String?
        public var listLimit: Int64 = 50
        public var rpcTimeout: TimeInterval = 30
        /// How far apart a send's local time and Hermes' row time may be and still be the same send.
        public var attributionSkew: TimeInterval = 300
        /// How long a transcript refetch waits before asking again after Hermes' 4007 / 4009 (it is writing the
        /// session during or right after a turn); one delay per retry.
        public var refetchRetryDelays: [TimeInterval] = [1, 2, 4]
        /// Deltas reach disk at most this often; everything else is written at once.
        public var snapshotDebounce: TimeInterval = 2

        public init() {}
    }

    public nonisolated let states: AsyncStream<SessionState>
    private let continuation: AsyncStream<SessionState>.Continuation

    public nonisolated let server: ServerAddress
    nonisolated let owner: ConnectionOwner
    nonisolated let store: any SessionStore
    nonisolated let watermarks: any WatermarkStore
    nonisolated let config: Config

    var state = SessionState()
    var outbox = Outbox()
    /// Whose the turn that starts next is, by what `prompt.submit` answered for this device's last send (M2.0, R1).
    /// `streaming`: the next start is this device's own, and only then — the flag is taken at that start, so it never
    /// outlives it (a start that beat the ack was decided by the rows, like any other). `queued` / `redirected`: the
    /// prompt waits behind the running turn, and one resume at the next start says whether that turn is its own.
    /// `steered`: no start of its own. An answer with a status the device does not know keeps the older rule.
    var ownStartsNext: Date?
    /// The sends whose answer is still to come on this connection: rows without them prove nothing yet.
    var submitting: Set<String> = []
    /// Writes to chats whose answer is missing, by chat and operation: the same one goes again as it went.
    var unanswered: [String: UnansweredWrite] = [:]
    var ownQueuedPrompt: (text: String, at: Date)?
    /// Set at a start that may be this device's queued prompt: the resume it asks for decides, by comparing prompts.
    var pendingOwnershipPrompt: String?
    /// Set while a replayed gap is applied: the replay fetches what was missed already, and its completion asks
    /// for the transcript when it is owed (F-B); a start must not refetch in the middle of it.
    var catchingUp = false
    /// The highest row known when a turn another device started began: by that turn's completion its user's row
    /// must be above this floor, or the transcript is owed again (the start-time refetch can run before Hermes
    /// has written the row).
    var foreignTurnFloor: Int64?
    /// Frames handled on this connection, in arrival order: the floor of an open request (`openRequestFloors`).
    var handledFrameCount = 0
    /// For each open request, the frame count when it arrived or was adopted. An event handled after that means the
    /// turn moved on: the request was answered on another device (H1, H2) or timed out without a cancel.
    var openRequestFloors: [String: Int64] = [:]
    /// A refetch asked for while one was in flight: that one asks again when it is done.
    var refetchAgain = false
    /// The id `session.resume` takes. Kept beside the runtime id, as Android's OwnSession keeps both.
    var resumeHandle: String? {
        get { state.chatId }
        set { state.chatId = newValue }
    }
    /// Counts the chats put on screen: an answer that arrives for one the window has left writes nothing.
    var shownChat = 0
    var creatingChat = false
    /// The requests an answer of this device is on its way to.
    var answering: Set<String> = []
    /// The chats this window showed before, by either id.
    var leftChats: Set<String> = []
    var draft = ""
    var readingHistory = false
    private var opened = false
    var everConnected = false
    var syncing = false
    var refetching = false
    var loops: [Task<Void, Never>] = []
    private var saveTask: Task<Void, Never>?

    public init(server: ServerAddress, owner: ConnectionOwner, store: any SessionStore, watermarks: any WatermarkStore = InMemoryWatermarks(), config: Config = Config()) {
        let (stream, continuation) = AsyncStream.makeStream(of: SessionState.self, bufferingPolicy: .bufferingNewest(1))
        states = stream
        self.continuation = continuation
        self.server = server
        self.owner = owner
        self.store = store
        self.watermarks = watermarks
        self.config = config
    }

    public var currentState: SessionState {
        state
    }

    // MARK: lifecycle

    /// The cached chat at once, then the most recent Karga chat, resume, replay, reconcile.
    public func open() async {
        guard !opened else { return }
        opened = true
        state.phase = .opening
        publish(persist: false)
        if let snapshot = try? await store.loadSnapshot() {
            adopt(snapshot)
        }
        outbox = (try? await store.loadOutbox()) ?? Outbox()
        state.outbox = outbox.entries
        publish(persist: false)
        startLoops()
        _ = await owner.serve(server)
    }

    public func close() async {
        for task in loops {
            task.cancel()
        }
        loops.removeAll()
        saveTask?.cancel()
        await persist()
        await owner.park()
    }

    // MARK: the UI's facts (switch only with no draft and not reading history)

    public func uiChanged(draft: String, readingHistory: Bool) async {
        self.draft = draft
        self.readingHistory = readingHistory
    }

    var maySwitch: Bool {
        draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !readingHistory && !outbox.parked.contains(where: isShown)
    }

    // MARK: publishing and persistence

    func publish(persist shouldPersist: Bool = true, immediate: Bool = true) {
        continuation.yield(state)
        guard shouldPersist else { return }
        saveTask?.cancel()
        let delay = immediate ? 0 : config.snapshotDebounce
        saveTask = Task { [weak self] in
            if delay > 0 {
                try? await Task.sleep(for: .seconds(delay))
            }
            guard !Task.isCancelled else { return }
            await self?.persist()
        }
    }

    func persist() async {
        guard let sessionId = state.sessionId else { return }
        let snapshot = SessionSnapshot(sessionId: sessionId, title: state.title, source: state.source, transcript: state.transcript, info: state.info,
                                      openRequests: state.openRequests, epoch: state.epoch, latestSeq: state.latestSeq, resumeHandle: resumeHandle)
        try? await store.save(snapshot: snapshot)
        try? await store.save(outbox: outbox)
    }

    func adopt(_ snapshot: SessionSnapshot) {
        state.sessionId = snapshot.sessionId
        resumeHandle = snapshot.resumeHandle
        state.title = snapshot.title
        state.source = snapshot.source
        state.transcript = snapshot.transcript
        state.info = snapshot.info
        state.openRequests = snapshot.openRequests
        state.epoch = snapshot.epoch
        state.latestSeq = snapshot.latestSeq
        state.cachedAt = snapshot.savedAt
        state.phase = .cached
        Task { [weak self] in
            await self?.seedWatermarks(from: snapshot)
        }
    }

    private func seedWatermarks(from snapshot: SessionSnapshot) async {
        let stored = await watermarks.snapshot()
        if stored.epoch == nil, let epoch = snapshot.epoch {
            await watermarks.setEpoch(epoch)
        }
        if stored.seq(for: snapshot.sessionId) == nil, let seq = snapshot.latestSeq {
            await watermarks.setSeq(sessionId: snapshot.sessionId, seq: seq)
        }
    }

    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.session")

    func fail(_ detail: String) {
        Self.log.notice("fail · \(detail, privacy: .public)")
        state.lastError = detail
        if !everConnected {
            state.phase = .unavailable(detail)
        }
        publish(persist: false)
    }
}
