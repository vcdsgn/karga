import Foundation
import OSLog

// MARK: - the loops and the sync

extension SessionCore {
    func startLoops() {
        loops.append(Task { await self.eventLoop() })
        loops.append(Task { await self.statusLoop() })
    }

    private func eventLoop() async {
        for await frame in owner.incoming {
            guard !Task.isCancelled else { return }
            await handle(frame)
        }
    }

    private func statusLoop() async {
        for await status in owner.statuses {
            guard !Task.isCancelled else { return }
            await handle(status)
        }
    }

    func handle(_ frame: GatewayFrame) async {
        handledFrameCount += 1
        switch frame {
        case .event(let event):
            await apply(event.params)
            closeRequestsSettledElsewhere(after: event.params)
        case .serverRequest(let request):
            let entry = OpenRequestEntry(id: request.id, method: request.method, params: request.params)
            do {
                if !state.openRequests.contains(where: { $0.id == entry.id }) {
                    state.openRequests.append(entry)
                    openRequestFloors[entry.id] = Int64(handledFrameCount)
                    let openCount = state.openRequests.count
                    Self.log.notice("request \(request.method, privacy: .public) · open \(openCount, privacy: .public)")
                }
                publish(persist: false)
            }
        case .response:
            break
        }
    }

    func handle(_ status: ConnectionOwner.Status) async {
        switch status.state {
        case .connected(let epoch):
            state.epoch = epoch
            state.lastError = nil
            guard !syncing else { return }
            syncing = true
            defer { syncing = false }
            await sync(first: !everConnected)
            everConnected = true
        case .halted(let detail):
            state.phase = .unavailable(detail)
            publish(persist: false)
        case .connecting, .idle:
            if state.phase == .live || everConnected, state.phase != .cached {
                state.phase = .resuming
            }
            if case .connecting = status.state, let detail = status.detail {
                state.lastError = detail
            }
            publish(persist: false)
        }
    }

    /// After `gateway.ready`: the first time, the open policy; every time, resume → replay → reconcile.
    func sync(first: Bool) async {
        guard case .connected(let replayEpoch?) = await owner.currentState else { return }
        let epoch = replayEpoch
        var shown = shownChat
        if !state.isNewChat, first || resumeHandle == nil {
            let read = await chooseSession()
            guard shown == shownChat else { return }
            if state.sessionId == nil {
                guard read else {
                    state.phase = .unavailable("the chats could not be read")
                    publish(persist: false)
                    return
                }
                // a server without a chat, or a draft that holds this window: an empty chat (M45.04)
                clearChat()
                state.isNewChat = true
                shown = shownChat
            }
        }
        guard !state.isNewChat, let sessionId = state.sessionId else {
            if await watermarks.snapshot().epoch != epoch {
                await watermarks.clear(newEpoch: epoch)
            }
            guard shown == shownChat else { return }
            state.phase = .live
            publish(persist: false)
            return
        }
        state.phase = .resuming
        publish(persist: false)
        let resumed: SessionResumeResult
        do {
            resumed = try await resume(resumeHandle ?? sessionId)
        } catch {
            guard shown == shownChat else { return }
            if case ConnectionOwner.OwnerError.rpc(let error) = error, SessionCore.settlingCodes.contains(error.code) {
                resumeHandle = nil
            }
            fail("resume failed: \(error)")
            return
        }
        guard shown == shownChat else { return }
        adopt(resumed)
        let stored = await watermarks.snapshot()
        switch ResyncDecision.decide(storedEpoch: stored.epoch, readyEpoch: epoch) {
        case .fresh:
            await watermarks.setEpoch(epoch)
        case .replay:
            await replay(sessionId: sessionId, epoch: epoch, lastSeen: stored.seq(for: sessionId))
        case .full:
            await watermarks.clear(newEpoch: epoch)
        }
        guard shown == shownChat else { return }
        await attributeAndResolve()
        await flushParked()
        guard shown == shownChat else { return }
        state.phase = .live
        publish()
    }

    /// Spec §4.1 steps 2 and 3: the most recent Karga chat, else the newest of the list; switch before the
    /// first paint of live content when nothing holds the device here, else offer "Continue".
    /// `false` when the server did not say which chats there are.
    func chooseSession() async -> Bool {
        var recent: (id: String, title: String?)?
        var answered = false
        if let result = try? await owner.call(GatewayMethods.sessionMostRecent, timeout: config.rpcTimeout),
           let most = result.decodingLenient(as: SessionMostRecentResult.self), most.isKargaChat, let id = most.sessionId {
            recent = (id, most.title)
        } else if let result = try? await owner.call(GatewayMethods.sessionList, params: JSONValue.encoding(SessionListParams(limit: config.listLimit)), timeout: config.rpcTimeout),
                  let list = result.decodingLenient(as: SessionListResult.self), Self.noting(&answered), let newest = list.kargaChats.first {
            recent = (newest.id, newest.title)
        }
        guard let recent else {
            state.continueTitle = nil
            return answered
        }
        if recent.id == (resumeHandle ?? state.sessionId) {
            state.continueTitle = nil
            return true
        }
        if maySwitch {
            state.sessionId = recent.id
            resumeHandle = recent.id
            state.title = recent.title
            state.transcript = Transcript()
            state.info = nil
            state.openRequests = []
            state.latestSeq = nil
            state.continueTitle = nil
        } else {
            state.continueTitle = recent.title ?? "untitled"
        }
        return true
    }

    private static func noting(_ flag: inout Bool) -> Bool {
        flag = true
        return true
    }

    func resume(_ sessionId: String) async throws -> SessionResumeResult {
        let params = SessionResumeParams(sessionId: sessionId, source: "karga")
        let result = try await owner.call(GatewayMethods.sessionResume, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
        guard let resumed = result.decodingLenient(as: SessionResumeResult.self) else {
            throw ConnectionOwner.OwnerError.rpc(RpcError(code: RpcError.malformedResult, message: "session.resume carried no session id"))
        }
        return resumed
    }

    func adopt(_ resumed: SessionResumeResult) {
        state.sessionId = resumed.sessionId
        state.transcript.replaceConfirmed(with: resumed.messages, whole: !(resumed.messagesOmitted ?? false))
        if let inflight = resumed.inflight, (inflight.streaming ?? false) {
            // the rows say what the turn holds so far: its pieces continue from their end (M2.0)
            state.transcript.adoptInflight(inflight)
        } else if resumed.inflight == nil {
            state.transcript.inflight = nil
        }
        adoptRequests(resumed.openRequests)
        state.info = resumed.info
        if let title = resumed.info?.title {
            state.title = title
        }
    }

    /// Spec §4.4 on reconnect: fill the gap from the ring; a truncated ring owes the whole transcript.
    func replay(sessionId: String, epoch: String, lastSeen: Int64?) async {
        guard let lastSeen else { return }
        let params = SessionEventsSinceParams(sessionId: sessionId, lastSeen: lastSeen, replayEpoch: epoch)
        do {
            let result = try await owner.call(GatewayMethods.sessionEventsSince, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
            guard let replayed = result.decodingLenient(as: SessionEventsSinceResult.self) else {
                throw ConnectionOwner.OwnerError.rpc(RpcError(code: RpcError.malformedResult, message: "session.events.since carried no epoch"))
            }
            if replayed.truncated {
                await refetch()
                return
            }
            catchingUp = true
            defer { catchingUp = false }
            for event in replayed.events {
                await apply(event)
            }
            if replayed.latestSeq > 0 {
                await watermarks.setSeq(sessionId: sessionId, seq: replayed.latestSeq)
                state.latestSeq = max(state.latestSeq ?? 0, replayed.latestSeq)
            }
            if state.transcript.stream.joined, state.transcript.inflight != nil {
                // the turn still runs, and the gap's pieces were older than its rows (M2.0): the rows are read again,
                // and the stream continues from their end
                Task { await refetch() }
            }
        } catch {
            fail("replay failed: \(error)")
        }
    }

    /// The transcript is owed (a truncated ring, a foreign turn): resume again, without re-attaching logic.
    /// Whose the turn that is starting is (R1): the ack of this device's last send says it — `streaming` names the
    /// next start as this device's own; a prompt the server queued waits behind whatever turn started, and the rows
    /// say whether that turn is its own. A send still on its way, or acknowledged without a row id to hold on to, is
    /// in the same doubt. Anything else is another device's turn.
    enum Ownership {
        case own
        case undecided(prompt: String)
        case foreign
    }

    func ownershipOfStartingTurn() -> Ownership {
        let now = Date()
        if let own = ownStartsNext, now.timeIntervalSince(own) < config.attributionSkew {
            return .own
        }
        if let queued = ownQueuedPrompt, now.timeIntervalSince(queued.at) < config.attributionSkew {
            return .undecided(prompt: queued.text)
        }
        if let sessionId = state.sessionId,
           let entry = outbox.entries.first(where: { entry in
               entry.sessionId == sessionId && (entry.state == .sending || entry.state == .checking)
                   && now.timeIntervalSince(entry.createdAt) < config.attributionSkew
           }) {
            return .undecided(prompt: entry.text)
        }
        return .foreign
    }

    /// Two prompts are the same message when they match (the Mac sends plain text; Android strips the plumbing the
    /// server keeps pictures in, `promptWithoutPictures`).
    func isSamePrompt(_ a: String?, _ b: String) -> Bool {
        a == b
    }

    private static let log = Logger(subsystem: Bundle.main.bundleIdentifier ?? "com.karga.macos", category: "karga.session")

    func refetch() async {
        guard let sessionId = resumeHandle ?? state.sessionId else { return }
        guard !refetching else {
            refetchAgain = true
            return
        }
        refetching = true
        defer { refetching = false }
        var attempt = 0
        while true {
            attempt += 1
            do {
                try await refetchOnce(sessionId: sessionId, attempt: attempt)
                if refetchAgain {
                    refetchAgain = false
                    continue
                }
                return
            } catch ConnectionOwner.OwnerError.rpc(let error) where SessionCore.settlingCodes.contains(error.code) && attempt <= config.refetchRetryDelays.count {
                // Hermes answers 4007 "session not found" and 4009 "settling" while it writes the session, during
                // or right after a turn: the session is alive, and Android retries the same resume (SessionRecovery)
                Self.log.notice("refetch · settling · attempt \(attempt, privacy: .public)")
                try? await Task.sleep(for: .seconds(config.refetchRetryDelays[attempt - 1]))
            } catch {
                fail("transcript refetch failed: \(error)")
                return
            }
        }
    }

    private static let settlingCodes: Set<Int> = [4007, 4009]

    private func refetchOnce(sessionId: String, attempt: Int) async throws {
        let shown = shownChat
        let resumed = try await resume(sessionId)
        guard shown == shownChat else { return }
        state.transcript.replaceConfirmed(with: resumed.messages, whole: !(resumed.messagesOmitted ?? false))
        if let inflight = resumed.inflight {
            if (inflight.streaming ?? false), state.transcript.inflight != nil {
                // the rows are ahead of a stream that was joined or that dropped a piece (M2.0): the screen takes their
                // text, and the pieces that come next continue from their end
                state.transcript.adoptInflight(inflight)
            }
            if let prompt = pendingOwnershipPrompt {
                // the turn that started may be this device's queued prompt (R1): the rows say whose it is
                pendingOwnershipPrompt = nil
                if isSamePrompt(inflight.user, prompt) {
                    foreignTurnFloor = nil
                    ownQueuedPrompt = nil
                }
            }
        } else {
            state.transcript.inflight = nil
            pendingOwnershipPrompt = nil
        }
        let maxRow = state.transcript.rows.compactMap(\.rowId).max() ?? 0
        let omitted = resumed.messagesOmitted ?? false
        Self.log.notice("refetch \(resumed.messages.count, privacy: .public) rows · max \(maxRow, privacy: .public) · omitted \(omitted, privacy: .public) · attempt \(attempt, privacy: .public)")
        adoptRequests(resumed.openRequests)
        await attributeAndResolve()
        publish()
    }

    func apply(_ event: GatewayEventParams) async {
        if let eventSession = event.sessionId, eventSession != state.sessionId {
            return
        }
        let replayedPiece = catchingUp && state.transcript.stream.joined
            && (event.type == GatewayEvents.messageDelta || event.type == GatewayEvents.messageInterim)
        // the gap's pieces of a turn whose rows were just shown are older than those rows (M2.0): nothing to place,
        // and the rows are read again once the gap is applied
        var outcome: Transcript.Outcome = replayedPiece ? .unchanged : state.transcript.apply(event)
        if event.type != GatewayEvents.messageDelta && event.type != GatewayEvents.reasoningDelta {
            // types and counts only, never text (M1.8 timings come from the unified log)
            let verdict = String(describing: outcome)
            Self.log.notice("apply \(event.type, privacy: .public) seq \(event.seq ?? 0, privacy: .public) · \(verdict, privacy: .public)")
        }
        if event.type == GatewayEvents.messageStart, outcome != .unchanged, !catchingUp {
            // F-B (M0): no event carries a user's text. A turn this device did not start owes the transcript:
            // ask for it as the turn starts (the row is usually written by then) ...
            switch ownershipOfStartingTurn() {
            case .own:
                // taken here, and only here: the flag never outlives this turn
                ownStartsNext = nil
            case .undecided(let prompt):
                // the prompt may wait in the queue behind this turn: the resume it asks for says whose turn it is
                pendingOwnershipPrompt = prompt
                foreignTurnFloor = state.transcript.maxConfirmedRowID ?? 0
                outcome = .needsTranscript
            case .foreign:
                foreignTurnFloor = state.transcript.maxConfirmedRowID ?? 0
                outcome = .needsTranscript
            }
        }
        if event.type == GatewayEvents.messageComplete, let floor = foreignTurnFloor {
            // ... and make sure of it when the turn ends, for the start-time answer that ran ahead of Hermes.
            foreignTurnFloor = nil
            let questionArrived = state.transcript.rows.contains { $0.role == "user" && ($0.rowId ?? 0) > floor }
            if !questionArrived {
                outcome = .needsTranscript
            }
        }
        if let seq = event.seq, let sessionId = state.sessionId {
            await watermarks.setSeq(sessionId: sessionId, seq: seq)
            state.latestSeq = max(state.latestSeq ?? 0, seq)
        }
        var metaChanged = false
        switch event.type {
        case GatewayEvents.sessionTitle:
            if let title = event.payload?["title"]?.stringValue, title != state.title {
                state.title = title
                metaChanged = true
            }
        case GatewayEvents.sessionInfo:
            let info = event.payload?.decodingLenient(as: SessionInfoPayload.self)
            if let info, info != state.info {
                state.info = info
                metaChanged = true
            }
        case GatewayEvents.requestCancel:
            if let id = event.payload?["id"]?.stringValue {
                let before = state.openRequests.count
                state.openRequests.removeAll { $0.id == id }
                openRequestFloors[id] = nil
                metaChanged = metaChanged || state.openRequests.count != before
            }
        default:
            break
        }
        // a title, info or card change alone is news too: it is often the last event of a turn
        if outcome != .unchanged || metaChanged {
            let isDelta = event.type == GatewayEvents.messageDelta || event.type == GatewayEvents.reasoningDelta || event.type == GatewayEvents.thinkingDelta
            publish(immediate: !isDelta)
        }
        if outcome == .needsTranscript {
            // off the event loop: a refetch that waits out Hermes must not hold back the events behind it
            Task { await refetch() }
        }
    }
}

// MARK: - for the window

extension SessionCore {
    /// The Karga chats on this identity, newest first (the listing cannot filter by source; M0).
    public func listChats() async -> [SessionListRow] {
        guard let result = try? await owner.call(GatewayMethods.sessionList, params: JSONValue.encoding(SessionListParams(limit: config.listLimit)), timeout: config.rpcTimeout),
              let list = result.decodingLenient(as: SessionListResult.self) else { return [] }
        return list.kargaChats
    }

    /// Another chat in the window: the transcript resets, the session resumes, the gap replays.
    public func select(_ sessionId: String) async {
        guard sessionId != openChat else { return }
        clearChat()
        state.sessionId = sessionId
        resumeHandle = sessionId
        publish(persist: false)
        guard case .connected = await owner.currentState else { return }
        syncing = true
        defer { syncing = false }
        await sync(first: false)
    }

    /// An empty chat in the window; Hermes hears of it with its first message.
    public func newChat() async {
        guard !state.isNewChat else { return }
        clearChat()
        state.isNewChat = true
        restoreUnsentRows()
        if await owner.currentState.isConnected {
            state.phase = .live
        } else if state.phase == .cached {
            state.phase = .opening
        }
        publish(persist: false)
    }

    private func clearChat() {
        shownChat += 1
        state.isNewChat = false
        state.sessionId = nil
        resumeHandle = nil
        state.title = nil
        state.source = nil
        state.transcript = Transcript()
        state.info = nil
        state.openRequests = []
        openRequestFloors = [:]
        state.latestSeq = nil
        state.continueTitle = nil
        ownStartsNext = nil
        ownQueuedPrompt = nil
        pendingOwnershipPrompt = nil
        foreignTurnFloor = nil
    }

    /// Stops the running turn (the composer's stop button).
    public func interrupt() async throws {
        guard let sessionId = state.sessionId else { throw ConnectionOwner.OwnerError.notConnected }
        _ = try await owner.call(GatewayMethods.sessionInterrupt, params: JSONValue.encoding(SessionInterruptParams(sessionId: sessionId)), timeout: config.rpcTimeout)
    }
}
