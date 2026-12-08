import Foundation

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
        switch frame {
        case .event(let event):
            await apply(event.params)
        case .serverRequest(let request):
            let entry = OpenRequestEntry(id: request.id, method: request.method, params: request.params)
            do {
                if !state.openRequests.contains(where: { $0.id == entry.id }) {
                    state.openRequests.append(entry)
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
        if first {
            await chooseSession()
        }
        guard let sessionId = state.sessionId else {
            state.phase = .unavailable("no Karga chat on this identity yet")
            publish(persist: false)
            return
        }
        state.phase = .resuming
        publish(persist: false)
        let resumed: SessionResumeResult
        do {
            resumed = try await resume(sessionId)
        } catch {
            fail("resume failed: \(error)")
            return
        }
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
        await attributeAndResolve()
        await flushParked()
        state.phase = .live
        publish()
    }

    /// Spec §4.1 steps 2 and 3: the most recent Karga chat, else the newest of the list; switch before the
    /// first paint of live content when nothing holds the device here, else offer "Continue".
    func chooseSession() async {
        var recent: (id: String, title: String?)?
        if let result = try? await owner.call(GatewayMethods.sessionMostRecent, timeout: config.rpcTimeout),
           let most = result.decodingLenient(as: SessionMostRecentResult.self), most.isKargaChat, let id = most.sessionId {
            recent = (id, most.title)
        } else if let result = try? await owner.call(GatewayMethods.sessionList, params: JSONValue.encoding(SessionListParams(limit: config.listLimit)), timeout: config.rpcTimeout),
                  let list = result.decodingLenient(as: SessionListResult.self), let newest = list.kargaChats.first {
            recent = (newest.id, newest.title)
        }
        guard let recent else {
            state.continueTitle = nil
            return
        }
        if recent.id == state.sessionId {
            state.continueTitle = nil
            return
        }
        if maySwitch {
            state.sessionId = recent.id
            state.title = recent.title
            state.transcript = Transcript()
            state.info = nil
            state.openRequests = []
            state.latestSeq = nil
            state.continueTitle = nil
        } else {
            state.continueTitle = recent.title ?? "untitled"
        }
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
            state.transcript.inflight = inflight
        } else if resumed.inflight == nil {
            state.transcript.inflight = nil
        }
        state.openRequests = resumed.openRequests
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
            for event in replayed.events {
                await apply(event)
            }
            if replayed.latestSeq > 0 {
                await watermarks.setSeq(sessionId: sessionId, seq: replayed.latestSeq)
                state.latestSeq = max(state.latestSeq ?? 0, replayed.latestSeq)
            }
        } catch {
            fail("replay failed: \(error)")
        }
    }

    /// The transcript is owed (a truncated ring, a foreign turn): resume again, without re-attaching logic.
    func refetch() async {
        guard !refetching, let sessionId = state.sessionId else { return }
        refetching = true
        defer { refetching = false }
        do {
            let resumed = try await resume(sessionId)
            state.transcript.replaceConfirmed(with: resumed.messages, whole: !(resumed.messagesOmitted ?? false))
            if resumed.inflight == nil {
                state.transcript.inflight = nil
            }
            state.openRequests = resumed.openRequests
            await attributeAndResolve()
            publish()
        } catch {
            fail("transcript refetch failed: \(error)")
        }
    }

    func apply(_ event: GatewayEventParams) async {
        if let eventSession = event.sessionId, eventSession != state.sessionId {
            return
        }
        let outcome = state.transcript.apply(event)
        if let seq = event.seq, let sessionId = state.sessionId {
            await watermarks.setSeq(sessionId: sessionId, seq: seq)
            state.latestSeq = max(state.latestSeq ?? 0, seq)
        }
        switch event.type {
        case GatewayEvents.sessionTitle:
            if let title = event.payload?["title"]?.stringValue {
                state.title = title
            }
        case GatewayEvents.sessionInfo:
            state.info = event.payload?.decodingLenient(as: SessionInfoPayload.self) ?? state.info
        case GatewayEvents.requestCancel:
            if let id = event.payload?["id"]?.stringValue {
                state.openRequests.removeAll { $0.id == id }
            }
        default:
            break
        }
        if outcome != .unchanged {
            let isDelta = event.type == GatewayEvents.messageDelta || event.type == GatewayEvents.reasoningDelta || event.type == GatewayEvents.thinkingDelta
            publish(immediate: !isDelta)
        }
        if outcome == .needsTranscript {
            await refetch()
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
        guard sessionId != state.sessionId else { return }
        state.sessionId = sessionId
        state.title = nil
        state.transcript = Transcript()
        state.info = nil
        state.openRequests = []
        state.latestSeq = nil
        state.continueTitle = nil
        publish(persist: false)
        guard case .connected = await owner.currentState else { return }
        syncing = true
        defer { syncing = false }
        await sync(first: false)
    }

    /// Stops the running turn (the composer's stop button).
    public func interrupt() async throws {
        guard let sessionId = state.sessionId else { throw ConnectionOwner.OwnerError.notConnected }
        _ = try await owner.call(GatewayMethods.sessionInterrupt, params: JSONValue.encoding(SessionInterruptParams(sessionId: sessionId)), timeout: config.rpcTimeout)
    }
}
