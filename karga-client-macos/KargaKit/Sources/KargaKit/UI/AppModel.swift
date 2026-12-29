import Foundation
import Observation
import OSLog

/// What the window shows, as one object: the paired identity, the connection, the session core's state, the
/// chat list, and the composer's draft. Lives in the package so its logic is tested without a screen; the app
/// target holds only views.
@MainActor
@Observable
public final class AppModel {
    public enum PairingState: Hashable, Sendable {
        case unknown
        /// The keychain is asked for this device's key; macOS may be asking the person first.
        case readingKey
        /// The keychain did not give the key. The pairing still stands: this is not a device that was never paired.
        case keyRefused(ServerAddress)
        case unpaired
        case pairing
        case paired(ServerAddress)
        case failed(String)
    }

    public private(set) var state = SessionState() {
        didSet {
            if state.transcript != oldValue.transcript { items = state.transcript.items }
        }
    }
    /// The chat as the window draws it.
    public private(set) var items: [ChatItem] = []
    /// Every state in order, for the app's notifications and for tests; `state` is the latest.
    public nonisolated let stateChanges: AsyncStream<SessionState>
    private let stateContinuation: AsyncStream<SessionState>.Continuation
    public private(set) var chats: [SessionListRow] = []
    /// The last read of the list failed, or read a part: `chats` may be out of date.
    public private(set) var chatsAreStale = false
    /// The server's bots; `nil` until it has named them.
    public private(set) var roster: BotRoster?
    /// The bot on screen, as this Mac remembers it (D5); `nil` is the server's default bot.
    public private(set) var bot: String?
    public private(set) var pairing: PairingState = .unknown
    public private(set) var fingerprint: String?
    /// The pairing screens' place, while this Mac has no server, and until Start Chatting.
    public private(set) var pairingStep = PairingStep.welcome
    /// When the chats on screen were last known to be the server's.
    public private(set) var lastLiveAt: Date?
    public var draft = "" {
        didSet {
            let has = !draft.allSatisfy(\.isWhitespace)
            if has != hasDraft { hasDraft = has }
            reportUI()
        }
    }
    /// Changes when a draft begins or ends, not with every letter: the menu bar watches it, and is built anew each time.
    public private(set) var hasDraft = false
    public var readingHistory = false {
        didSet { reportUI() }
    }

    public let appName: String
    public let profile: String
    /// Phase changes and send states with their times, for the round trip's timings (M1.8): no text, ever.
    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.session")
    private let identityFactory: @Sendable (ServerAddress) -> any IdentityStore
    private let defaults: UserDefaults
    private let cacheRoot: URL?
    private let serverOverride: ServerAddress?
    private let pairOnStart: String?
    /// A cached chat the store opens on when it holds none: `KARGA_DEV_SNAPSHOT` under the memory identity, so a UI
    /// test opens the app cold on a transcript of its own making. A chat the device cached itself always wins.
    private let seedSnapshot: SessionSnapshot?
    private let fetcher: any ChallengeFetcher
    private var core: SessionCore?
    private var key: SoftwareDeviceKey?
    /// What was being typed in each bot, by its folder.
    private var drafts: [String: String] = [:]
    private var listing: Task<Void, Never>?
    /// Counts this Mac's own writes to the list: a read that began before one would undo it on screen.
    private var listWrites = 0
    /// Whether the server pins and branches chats.
    public private(set) var pinsAndBranches = false
    /// What went wrong with a change to a chat, for one alert.
    public var chatWriteFailure: String?
    private var isSwitching = false
    private var starting = false
    private var owner: ConnectionOwner?
    private var watchers: SystemWatchers?
    private var observation: Task<Void, Never>?
    private var openedAt: Date?
    private var loggedSends: [String: DeliveryState] = [:]

    /// - Parameters:
    ///   - appName: the Application Support folder name (`Karga Dev` or `Karga`), so identities never share a cache
    ///   - identityFactory: the seed store for a server (the keychain, one item per bundle ID and server)
    ///   - defaults: where the paired server is remembered (the standard defaults are per bundle ID)
    ///   - cacheRoot: `nil` for the default location; a temporary folder in tests and under `KARGA_DEV_IDENTITY`
    ///   - serverOverride: a development server that replaces the remembered one (KARGA_DEV_SERVER)
    ///   - pairOnStart: a `karga-pair://` code to join with at start when this device holds no key yet (the same
    ///     path as the Pair button): the development switch KARGA_DEV_PAIR, and tests
    ///   - seedChats: the list before the server has given one (KARGA_DEV_CHATS under the memory identity): UI tests
    ///   - seedSnapshot: the cached chat the store opens on when it holds none (KARGA_DEV_SNAPSHOT under the memory
    ///     identity; never with the standard identity, whose cache is the device's own)
    public init(appName: String, profile: String = "default", identityFactory: @escaping @Sendable (ServerAddress) -> any IdentityStore,
                defaults: UserDefaults, cacheRoot: URL? = nil, serverOverride: ServerAddress? = nil, pairOnStart: String? = nil,
                seedSnapshot: SessionSnapshot? = nil, seedChats: [SessionListRow] = [], fetcher: any ChallengeFetcher = URLSessionChallengeFetcher()) {
        self.appName = appName
        self.profile = profile
        self.identityFactory = identityFactory
        self.defaults = defaults
        self.cacheRoot = cacheRoot
        self.serverOverride = serverOverride
        self.pairOnStart = pairOnStart
        self.seedSnapshot = seedSnapshot
        chats = seedChats
        self.fetcher = fetcher
        let (stream, continuation) = AsyncStream.makeStream(of: SessionState.self, bufferingPolicy: .bufferingNewest(64))
        stateChanges = stream
        stateContinuation = continuation
    }

    public var serverLabel: String? {
        guard case .paired(let server) = pairing else { return nil }
        return "\(server.host):\(server.port)"
    }

    /// The server's name as the window says it: the first part of a machine's name, an address whole.
    public var serverName: String? {
        guard case .paired(let server) = pairing else { return nil }
        return server.name
    }

    public enum Link: Sendable, Hashable {
        case connected, connecting, offline
    }

    /// The connection in one word for the sidebar's foot; the status line says why.
    public var link: Link {
        switch state.phase {
        case .live: .connected
        case .idle, .opening, .cached, .resuming: state.trouble == nil ? .connecting : .offline
        case .unavailable: .offline
        }
    }

    public var canSend: Bool {
        // without a connection the message waits on this Mac, under the chat it is for
        (state.isLive || state.isNewChat || state.sessionId != nil) && !state.isDeleted && hasDraft
    }

    public var isStreaming: Bool {
        state.transcript.inflight != nil
    }

    // MARK: lifecycle

    /// The remembered identity; the pairing prompt, or a join with `pairOnStart` when this device holds no key.
    /// Also "Try again" after a refused read of the key.
    public func start() async {
        guard core == nil, !starting else { return }
        starting = true
        defer { starting = false }
        guard let server = rememberedServer() else {
            await pairFromScratch()
            return
        }
        pairing = .readingKey
        let identity = identityFactory(server)
        let seed: Data?
        do {
            seed = try await Self.offMain { try identity.loadSeed() }
        } catch {
            Self.log.notice("key read failed · \(String(describing: error), privacy: .public)")
            pairing = .keyRefused(server)
            return
        }
        guard let seed, let key = try? SoftwareDeviceKey(rawRepresentation: seed) else {
            await pairFromScratch()
            return
        }
        pairing = .paired(server)
        bot = defaults.string(forKey: botKey(server))
        await connect(to: server, key: key)
    }

    /// The keychain blocks its caller while macOS asks the person: never the main thread, nor one of the few that
    /// Swift's concurrency runs on.
    private nonisolated static func offMain<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(with: Result(catching: work))
            }
        }
    }

    private func pairFromScratch() async {
        guard let code = pairOnStart else {
            pairing = .unpaired
            return
        }
        await pair(code: code)
    }

    // The pairing screens: a link never joins by itself, the person checks the server first (M01.04).

    public func askForLink(expired: Bool = false) { pairingStep = .link(expired: expired) }

    public func leavePairing() { pairingStep = .welcome }

    /// A link typed, pasted or clicked. False: it is not one of Karga's.
    @discardableResult
    public func review(link: String) -> Bool {
        guard let offer = try? PairingURI.parse(link) else { return false }
        if case .paired(let server) = pairing {
            chatWriteFailure = "This Mac is paired with \(server.name). Unpair it in Settings before you pair it with another server."
            return true
        }
        guard pairing != .pairing else { return true }
        pairingStep = .confirm(offer)
        return true
    }

    /// Pair, and Try Again.
    public func join(_ offer: PairingOffer) async {
        guard pairing != .pairing else { return }
        pairingStep = .joining(offer)
        switch await join(with: offer) {
        case .paired: pairingStep = .joined(offer)
        case .refused(.expired): pairingStep = .link(expired: true)
        case .refused(let refusal): pairingStep = .failed(offer, PairingTrouble(refusal))
        case .failed: pairingStep = .failed(offer, .unreachable)
        }
    }

    public var isJoined: Bool {
        if case .joined = pairingStep { return true }
        return false
    }

    /// Joins with a `karga-pair://` code at once: the development switch, and tests.
    public func pair(code: String) async {
        do {
            _ = await join(with: try PairingURI.parse(code))
        } catch {
            pairing = .failed((error as? PairingURIFailure)?.errorDescription ?? "Not a pairing code.")
        }
    }

    /// A fresh device key signs the join, and the seed is kept for that server.
    private func join(with offer: PairingOffer) async -> PairingResult {
        pairing = .pairing
        let key = SoftwareDeviceKey()
        let result = await PairingClient().join(offer: offer, signer: key)
        guard case .paired(let printed) = result else {
            pairing = .failed(result.userMessage)
            return result
        }
        let identity = identityFactory(offer.server)
        let seed = key.rawRepresentation
        do {
            try await Self.offMain { try identity.saveSeed(seed) }
        } catch {
            pairing = .failed("Pairing failed: \(error.localizedDescription)")
            return .failed
        }
        remember(offer.server)
        fingerprint = printed
        pairing = .paired(offer.server)
        // beside the screen: it says "paired" now, not when the chats are read
        Task { await connect(to: offer.server, key: key) }
        return result
    }

    /// "Unpair": the server forgets this Mac, then this Mac forgets the server. False: the server could not be asked, and
    /// nothing changed (Android's rule).
    public func unpairEverywhere() async -> Bool {
        guard case .paired(let server) = pairing, let key else { return false }
        guard await SignedRequest(server: server, key: key, fetcher: fetcher).unpairSelf() else { return false }
        await unpair()
        return true
    }

    public func tryAgain() async { await owner?.tryAgain() }

    /// Forgets this device on this Mac: the seed goes, the cache stays where it is (never shared anyway).
    public func unpair() async {
        await tearDown()
        if let server = rememberedServer() {
            remember(bot: nil, on: server)
            let identity = identityFactory(server)
            try? await Self.offMain { try identity.deleteSeed() }
            forget(server)
        }
        fingerprint = nil
        state = SessionState()
        chats = []
        chatsAreStale = false
        roster = nil
        bot = nil
        key = nil
        drafts = [:]
        lastLiveAt = nil
        pairingStep = .welcome
        pairing = .unpaired
    }

    // MARK: actions

    public func send(_ text: String) async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let core else { return }
        draft = ""
        await core.send(trimmed)
    }

    /// Asks again what a turn was asked: a new turn, the one before stays.
    public func retry(_ prompt: String) async {
        guard state.isLive, !isStreaming, let core else { return }
        await core.send(prompt)
    }

    /// Stops the reply. The messages that waited behind it come back to the composer, before what is typed there.
    public func stop() async {
        guard let core else { return }
        putBack(await core.stop())
    }

    /// A waiting message goes back to the composer.
    public func edit(waiting entryID: String) async {
        guard let text = await core?.takeBack(entryID) else { return }
        putBack([text])
    }

    private func putBack(_ texts: [String]) {
        draft = (texts + [draft]).filter { !$0.allSatisfy(\.isWhitespace) }.joined(separator: "\n\n")
    }

    // `false`: the answer did not arrive, and the card still asks.

    public func answerApproval(_ entry: OpenRequestEntry, choice: ApprovalChoice) async -> Bool {
        await core?.answerApproval(id: entry.id, choice: choice) ?? false
    }

    /// `nil` skips the questions.
    public func answerClarify(_ entry: OpenRequestEntry, answers: [String: String]?) async -> Bool {
        await core?.answerClarify(id: entry.id, answers: answers) ?? false
    }

    /// An empty value declines.
    public func answerValue(_ entry: OpenRequestEntry, value: String) async -> Bool {
        await core?.answerValue(id: entry.id, value: value) ?? false
    }

    public func declineUnsupported(_ entry: OpenRequestEntry) async -> Bool {
        await core?.declineUnsupported(id: entry.id) ?? false
    }

    /// An empty chat; a draft that is being typed comes along.
    public func newChat() async {
        await core?.newChat()
    }

    public func select(_ chat: SessionListRow) async {
        await core?.select(chat.id)
    }

    /// Reads the whole list. What was read before stays where a read fails (BL-25).
    public func refreshChats() async {
        await readChats(pages: SessionCore.allPages)
    }

    private func readChats(pages: Int) async {
        guard let core else { return }
        var writes = listWrites
        var read = await core.listChats(pages: pages)
        while writes != listWrites, core === self.core {
            writes = listWrites
            read = await core.listChats(pages: pages)
        }
        guard core === self.core else { return }
        pinsAndBranches = await core.pinsAndBranches
        if read.isWhole {
            chats = read.chats
        } else {
            let ids = Set(read.chats.map(\.id))
            chats = read.chats + chats.filter { !ids.contains($0.id) }
        }
        chatsAreStale = read.hasFailed
        let (count, isWhole, hasFailed) = (chats.count, read.isWhole, read.hasFailed)
        Self.log.notice("chats \(count, privacy: .public) · whole \(isWhole, privacy: .public) · failed \(hasFailed, privacy: .public)")
    }

    /// The server said its list changed, perhaps many times in a row: one short read, a moment later.
    private func chatsChanged() {
        guard listing == nil else { return }
        listing = Task { [weak self] in
            try? await Task.sleep(for: .seconds(1))
            guard let self, !Task.isCancelled else { return }
            self.listing = nil
            await self.readChats(pages: 1)
        }
    }

    // MARK: changes to a chat

    /// Renames, pins, branches or deletes a chat. The list follows once the server has said so; what went wrong is said
    /// in one sentence (Android's words).
    public func write(_ write: ChatWrite, to chat: SessionListRow) async {
        guard let core else { return }
        let result = await core.write(write, to: chat.id)
        guard core === self.core else { return }
        guard case .done(let title, let branch) = result else {
            chatWriteFailure = Self.sentence(write, result)
            // it may have been made all the same
            if result == .unconfirmed { chatsChanged() }
            return
        }
        listWrites += 1
        switch write {
        case .rename: amend(chat.id) { $0.title = title }
        case .pin(let pinned): amend(chat.id) { $0.pinned = pinned }
        case .delete: chats.removeAll { $0.id == chat.id }
        case .branch: if let branch { await core.select(branch) }
        }
        chatsChanged()
    }

    private func amend(_ id: String, _ change: (inout SessionListRow) -> Void) {
        guard let index = chats.firstIndex(where: { $0.id == id }) else { return }
        change(&chats[index])
    }

    nonisolated static func sentence(_ write: ChatWrite, _ result: ChatWriteResult) -> String? {
        switch (write, result) {
        case (_, .done): nil
        case (.delete, .busy): "A reply is still running in this chat. Stop it, then delete it."
        case (_, .busy): "A reply is still running in this chat. Try again when it has ended."
        case (.rename, .unconfirmed): "Title change not confirmed. Check the chat list if the connection changed."
        case (.rename, _): "Hermes couldn’t save this title. Try another title or reopen the chat list."
        case (.pin, .unsupported): "This server doesn’t support pinning saved chats."
        case (.pin, .unconfirmed): "Pin not confirmed. Check your chats before trying again."
        case (.pin, .refused): "Hermes couldn’t save the pin. Refresh your chats and try again."
        case (.branch, .unsupported): "This server doesn’t support branching saved chats."
        case (.branch, .unconfirmed): "Branch not confirmed. Check your chats before trying again."
        case (.branch, .refused): "Hermes couldn’t branch this chat."
        case (.delete, .unconfirmed): "Delete not confirmed. Check your chats before trying again."
        case (.delete, _): "Hermes couldn’t delete this chat."
        }
    }

    // MARK: bots

    /// The bot on screen by name, once the server has named its bots.
    public var botName: String? {
        bot ?? roster?.defaultName
    }

    /// Who answers, as the window says it: the bot where the server has several, else Hermes (Android's rule).
    public var speaker: String {
        guard let roster, roster.bots.count > 1, let botName else { return "Hermes" }
        return botName
    }

    /// Opens another bot where this Mac left it. A reply that runs goes on at the server.
    public func switchBot(to name: String) async {
        guard let roster, let target = roster.bot(name), target.isRunning, name != botName, !isSwitching else { return }
        await show(bot: name == roster.defaultName ? nil : name)
    }

    private func show(bot next: String?) async {
        guard case .paired(let server) = pairing, let key else { return }
        isSwitching = true
        defer { isSwitching = false }
        let typed = draft
        await tearDown()
        drafts[CacheLocation.folder(bot: bot)] = typed
        bot = next
        remember(bot: next, on: server)
        chats = []
        chatsAreStale = false
        state = SessionState()
        await connect(to: server, key: key)
        draft = drafts[CacheLocation.folder(bot: next)] ?? ""
    }

    /// Asks the server for its bots. A bot that is gone from it leaves the screen to the default bot (A2).
    public func refreshBots() async {
        guard case .paired(let server) = pairing, let read = await BotRoster.fetch(from: server) else { return }
        guard case .paired(server) = pairing else { return }
        roster = read
        if let bot, read.bot(bot) == nil, !isSwitching {
            await show(bot: nil)
        }
    }

    private func botKey(_ server: ServerAddress) -> String { "karga.bot.\(server.key)" }

    private func remember(bot: String?, on server: ServerAddress) {
        if let bot { defaults.set(bot, forKey: botKey(server)) } else { defaults.removeObject(forKey: botKey(server)) }
    }

    public func resend(_ entryID: String) async {
        await core?.resend(entryID)
    }

    public func dismiss(_ entryID: String) async {
        await core?.dismiss(entryID)
    }

    public func checkAgain() async {
        await core?.checkAgain()
    }

    public func setBackground(_ background: Bool) {
        Task { await owner?.setBackground(background) }
    }

    // MARK: wiring

    private func connect(to server: ServerAddress, key: SoftwareDeviceKey) async {
        let fetcher = self.fetcher
        let owner = ConnectionOwner(key: key, fetcher: fetcher, factory: { server in
            WebSocketTransport(server: server, key: key, fetcher: fetcher)
        })
        self.key = key
        fingerprint = key.deviceID
        let folder = CacheLocation.folder(bot: bot)
        // the default bot's folder is the one every earlier build wrote
        let root = cacheRoot.map { bot == nil ? $0 : $0.appendingPathComponent(folder, isDirectory: true) }
            ?? (try? CacheLocation.defaultRoot(appName: appName, server: server, profile: bot == nil ? profile : folder))
        let store: any SessionStore = root.map { FileSessionStore(root: $0) } ?? InMemorySessionStore()
        if let seedSnapshot, (try? await store.loadSnapshot()) == nil {
            // the given chat stands in for what the device would have cached; a chat it cached itself is kept
            try? await store.save(snapshot: seedSnapshot)
        }
        var config = SessionCore.Config()
        config.bot = bot
        let core = SessionCore(server: server, owner: owner, store: store, config: config)
        self.owner = owner
        self.core = core
        openedAt = Date()
        loggedSends = [:]
        let watchers = SystemWatchers(owner: owner)
        watchers.start()
        self.watchers = watchers
        observe(core)
        await core.open()
    }

    private func tearDown() async {
        observation?.cancel()
        observation = nil
        listing?.cancel()
        listing = nil
        watchers?.stop()
        watchers = nil
        if let core {
            await core.close()
        }
        core = nil
        owner = nil
    }

    private func observe(_ core: SessionCore) {
        observation = Task { [weak self] in
            var wasLive = false
            var lastChat: String?
            var lastRevision = 0
            var wasStreaming = false
            var lastPhase: SessionState.Phase?
            var lastEpoch: String?
            for await state in core.states {
                guard let self else { return }
                self.logTransitions(from: self.state, to: state, lastPhase: lastPhase, lastEpoch: lastEpoch)
                lastPhase = state.phase
                lastEpoch = state.epoch
                if state.phase == .live || wasLive { self.lastLiveAt = Date() }
                self.state = state
                self.stateContinuation.yield(state)
                let isNewToList = state.chatId != lastChat && !self.chats.contains { $0.id == state.chatId }
                if state.phase == .live, !wasLive || (state.chatId != nil && isNewToList) {
                    // beside the states, not between them: a long history takes a while to read
                    Task { await self.refreshChats() }
                    if !wasLive { Task { await self.refreshBots() } }
                } else if state.phase == .live, state.listRevision != lastRevision || (wasStreaming && state.transcript.inflight == nil) {
                    self.chatsChanged()
                }
                lastRevision = state.listRevision
                wasStreaming = state.transcript.inflight != nil
                lastChat = state.chatId
                wasLive = state.phase == .live
            }
        }
    }

    private func logTransitions(from previous: SessionState, to state: SessionState, lastPhase: SessionState.Phase?, lastEpoch: String?) {
        let elapsed = Self.ms(since: openedAt)
        if lastPhase != state.phase {
            let from = lastPhase.map { String(describing: $0) } ?? "start"
            let detail = state.lastError.map { " · " + $0 } ?? ""
            let to = String(describing: state.phase)
            Self.log.notice("\(elapsed, privacy: .public) ms phase \(from, privacy: .public) → \(to, privacy: .public)\(detail, privacy: .public)")
        }
        if let lastEpoch, lastEpoch != state.epoch {
            Self.log.notice("\(elapsed, privacy: .public) ms epoch changed")
        }
        for entry in state.outbox {
            if loggedSends[entry.id] != entry.state {
                loggedSends[entry.id] = entry.state
                Self.log.notice("\(elapsed, privacy: .public) ms send \(entry.id.prefix(8), privacy: .public) \(entry.state.rawValue, privacy: .public) attempt \(entry.attempts, privacy: .public)")
            }
        }
        if let rowId = state.transcript.rows.last?.rowId, rowId > (previous.transcript.maxConfirmedRowID ?? 0) {
            Self.log.notice("\(elapsed, privacy: .public) ms confirmed row \(rowId, privacy: .public) · \(state.transcript.rows.count, privacy: .public) rows")
        }
    }

    private static func ms(since date: Date?) -> Int {
        guard let date else { return 0 }
        return Int(Date().timeIntervalSince(date) * 1000)
    }

    private func reportUI() {
        guard let core else { return }
        let draft = draft
        let readingHistory = readingHistory
        Task { await core.uiChanged(draft: draft, readingHistory: readingHistory) }
    }

    // MARK: the remembered server

    private var hostKey: String { "karga.server.\(profile).host" }
    private var portKey: String { "karga.server.\(profile).port" }

    private func rememberedServer() -> ServerAddress? {
        if let serverOverride {
            return serverOverride
        }
        guard let host = defaults.string(forKey: hostKey), defaults.object(forKey: portKey) != nil else { return nil }
        return ServerAddress(host: host, port: defaults.integer(forKey: portKey))
    }

    private func remember(_ server: ServerAddress) {
        defaults.set(server.host, forKey: hostKey)
        defaults.set(server.port, forKey: portKey)
    }

    private func forget(_ server: ServerAddress) {
        defaults.removeObject(forKey: hostKey)
        defaults.removeObject(forKey: portKey)
    }
}
