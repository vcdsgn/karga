import Foundation

// MARK: - sending

extension SessionCore {
    /// The row shows at once. The message goes when there is a connection and no reply runs; else it waits, in its order
    /// (Android's Flow 44: typed as two, they are two turns). While the bot waits on one question, it is the answer.
    @discardableResult
    public func send(_ text: String) async -> String? {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, state.isNewChat || state.sessionId != nil else { return nil }
        if let asked = state.openRequests.first(where: { $0.clarify?.questions.count == 1 }), await answerClarify(id: asked.id, text: text) {
            return nil
        }
        let goesNow = await mayGoNow()
        let entry = OutboxEntry(sessionId: state.isNewChat ? "" : state.sessionId ?? "", chat: state.isNewChat ? nil : openChat, text: text,
                                state: goesNow ? .sending : .parked, afterRowId: state.transcript.maxConfirmedRowID)
        guard outbox.add(entry) else {
            fail("the outbox is full (\(outbox.capacity))")
            return nil
        }
        state.outbox = outbox.entries
        state.transcript.rows.append(TranscriptRow(role: "user", text: text, timestamp: entry.createdAt.timeIntervalSince1970,
                                                   state: goesNow ? .pending : .waiting, entryID: entry.id))
        publish()
        if goesNow {
            await deliver(entry)
        }
        return entry.id
    }

    /// "Send again": the same entry, a new attempt, anchored after the rows now confirmed.
    public func resend(_ entryID: String) async {
        guard var entry = outbox[entryID], entry.state == .notSent || entry.state == .unknown else { return }
        let goesNow = await mayGoNow()
        entry.attempts += 1
        entry.afterRowId = state.transcript.maxConfirmedRowID
        entry.createdAt = Date()
        entry.state = goesNow ? .sending : .parked
        outbox.remove(entryID)
        outbox.add(entry)
        state.outbox = outbox.entries
        state.transcript.sendNow(entryID: entryID)
        if !goesNow { state.transcript.wait(entryID: entryID) }
        publish()
        if goesNow {
            await deliver(entry)
        }
    }

    /// Whether a message can go at this moment: connected, no turn runs or is about to, and none is ahead of it.
    private func mayGoNow() async -> Bool {
        guard await owner.currentState.isConnected else { return false }
        return !isBusy && !outbox.parked.contains(where: isShown)
    }

    /// A turn runs in the open chat, or one of this device's is on its way to being one.
    private var isBusy: Bool {
        if creatingChat || state.transcript.inflight != nil || outbox.entries.contains(where: { $0.state == .sending && isShown($0) }) { return true }
        return ownStartsNext.map { Date().timeIntervalSince($0) < config.attributionSkew } ?? false
    }

    /// The message that has waited longest goes, when nothing stands in its way. Called where a turn ends and where a
    /// connection is back; the next one follows when that message's turn has ended.
    func sendNextWaiting() async {
        guard await owner.currentState.isConnected, !isBusy, let next = outbox.parked.first(where: isShown) else { return }
        outbox.mark(next.id, .sending)
        state.outbox = outbox.entries
        state.transcript.sendNow(entryID: next.id)
        publish()
        if let entry = outbox[next.id] { await deliver(entry) }
    }

    /// Takes a waiting message back to be edited; `nil` when it has gone meanwhile.
    public func takeBack(_ entryID: String) async -> String? {
        guard let entry = outbox[entryID], entry.state == .parked else { return nil }
        await dismiss(entryID)
        return entry.text
    }

    /// Stops the running turn. What waited behind it does not go: it comes back to be edited, the oldest first.
    public func stop() async -> [String] {
        let waiting = outbox.parked.filter(isShown)
        for entry in waiting {
            outbox.remove(entry.id)
            state.transcript.removeLocal(entryID: entry.id)
        }
        state.outbox = outbox.entries
        publish()
        try? await interrupt()
        return waiting.map(\.text)
    }

    /// The chat on screen by its stored id, else (a cache of an earlier build) by its runtime one.
    var openChat: String? {
        resumeHandle ?? state.sessionId
    }

    /// Whether a send belongs to the chat on screen. One without a stored id is from a file of an earlier build, which
    /// knew one chat.
    func isShown(_ entry: OutboxEntry) -> Bool {
        if entry.awaitsChat { return state.isNewChat }
        return entry.chat == nil || entry.chat == openChat
    }

    private func deliver(_ entry: OutboxEntry) async {
        // from the first moment: a refetch may end at any pause between here and the answer
        submitting.insert(entry.id)
        defer { submitting.remove(entry.id) }
        if entry.awaitsChat {
            await createChat(for: entry)
        } else {
            await submit(entry)
        }
    }

    /// The first message of a new chat makes the chat, so that an opened window leaves no empty ones behind (BL-76).
    /// The entry's id is the idempotency key: "Send again" after an answer that was lost is not a second chat.
    private func createChat(for entry: OutboxEntry) async {
        guard !creatingChat else { return }
        creatingChat = true
        let shown = shownChat
        do {
            let params = SessionCreateParams(idempotencyKey: entry.id)
            let result = try await call(GatewayMethods.sessionCreate, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
            guard let created = result.decodingLenient(as: SessionCreateResult.self) else {
                throw ConnectionOwner.OwnerError.rpc(RpcError(code: RpcError.malformedResult, message: "session.create carried no session id"))
            }
            creatingChat = false
            let chat = created.storedSessionId
            outbox.place(sessionId: created.sessionId, chat: chat)
            state.outbox = outbox.entries
            if shown == shownChat {
                state.isNewChat = false
                state.sessionId = created.sessionId
                resumeHandle = chat
                state.info = created.info
                state.transcript.whole = true
            }
            publish()
            guard let placed = outbox[entry.id] else { return }
            await submit(placed)
        } catch {
            // nothing was sent: the prompt goes only once the chat is there
            creatingChat = false
            for waiting in outbox.entries where waiting.awaitsChat {
                outbox.mark(waiting.id, .notSent)
                state.transcript.resolveLocal(entryID: waiting.id, verdict: .notSent)
            }
            state.outbox = outbox.entries
            if case ConnectionOwner.OwnerError.rpc(let refusal) = error {
                state.lastError = refusal.message
            }
            publish()
        }
    }

    /// The user dropped a row that was not sent.
    public func dismiss(_ entryID: String) async {
        outbox.remove(entryID)
        state.outbox = outbox.entries
        state.transcript.removeLocal(entryID: entryID)
        publish()
    }

    /// "Check again" on a delivery that is unknown.
    public func checkAgain() async {
        await refetch()
    }

    func submit(_ entry: OutboxEntry) async {
        // the chat's runtime id of now: the entry's may be of a gateway that has restarted since
        let shown = isShown(entry)
        let target = shown ? state.sessionId ?? entry.sessionId : entry.sessionId
        let params = PromptSubmitParams(sessionId: target, text: entry.text, submissionId: await owner.isSessionAuthority ? entry.id : nil)
        do {
            let result = try await call(GatewayMethods.promptSubmit, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
            let ack = result.decodingLenient(as: PromptSubmitResult.self)
            if let rowId = ack?.userRowId, rowId > 0 {
                outbox.mark(entry.id, .sent, userRowId: rowId)
                state.transcript.resolveLocal(entryID: entry.id, verdict: .sent(rowId))
                outbox.prune()
            } else {
                // accepted, but no row id to hold on to: the transcript will show it
                outbox.mark(entry.id, .checking)
                state.transcript.resolveLocal(entryID: entry.id, verdict: .checking)
            }
            if shown, isShown(entry) { noteSubmitAck(ack, text: entry.text) }
        } catch ConnectionOwner.OwnerError.rpc(let error) {
            outbox.mark(entry.id, .notSent)
            state.transcript.resolveLocal(entryID: entry.id, verdict: .notSent)
            state.lastError = error.message
        } catch ConnectionOwner.OwnerError.connectionLost, ConnectionOwner.OwnerError.timeout {
            // it may have reached Hermes: replay and transcript decide
            outbox.mark(entry.id, .checking)
            state.transcript.resolveLocal(entryID: entry.id, verdict: .checking)
        } catch {
            // never left: stays parked, flushed when the socket returns
            outbox.mark(entry.id, .parked)
            state.transcript.wait(entryID: entry.id)
        }
        state.outbox = outbox.entries
        publish()
    }

    /// What the ack says about the turn that starts next (R1). A `streaming` ack that arrives after the start already
    /// ran claims nothing: that start was decided by the rows, and the flag must not wait for another device's turn.
    func noteSubmitAck(_ ack: PromptSubmitResult?, text: String) {
        let now = Date()
        switch ack?.status {
        case .streaming, .unknown, .none:
            ownStartsNext = state.transcript.inflight == nil ? now : nil
            ownQueuedPrompt = nil
        case .queued, .redirected:
            ownQueuedPrompt = (text, now)
            ownStartsNext = nil
        case .steered:
            ownStartsNext = nil
            ownQueuedPrompt = nil
        }
    }

    /// After every transcript fetch: decide each unresolved send against Hermes' rows.
    func attributeAndResolve() async {
        restoreUnsentRows()
        // another chat's rows prove nothing about a send of this one
        let verdicts = OutboxAttribution.attribute(entries: outbox.entries.filter(isShown), rows: state.transcript.rows, whole: state.transcript.whole, skew: config.attributionSkew)
        for (id, verdict) in verdicts {
            // rows asked for before the send arrived lack it: its own answer is on the way and says what became of it
            if submitting.contains(id), verdict == .notSent || verdict == .unknown { continue }
            switch verdict {
            case .sent(let rowId):
                outbox.mark(id, .sent, userRowId: rowId)
            case .notSent:
                outbox.mark(id, .notSent)
            case .unknown:
                outbox.mark(id, .unknown)
            case .checking:
                outbox.mark(id, .checking)
            case .pending:
                continue
            }
            state.transcript.resolveLocal(entryID: id, verdict: verdict)
        }
        outbox.prune()
        state.outbox = outbox.entries
    }

    /// A chat opened again shows what was not sent in it.
    func restoreUnsentRows() {
        for entry in outbox.entries where isShown(entry) && entry.state != .sent {
            guard !state.transcript.rows.contains(where: { $0.entryID == entry.id }) else { continue }
            state.transcript.rows.append(TranscriptRow(role: "user", text: entry.text, timestamp: entry.createdAt.timeIntervalSince1970,
                                                       state: entry.state == .notSent ? .notSent : entry.state == .parked ? .waiting : .pending, entryID: entry.id))
        }
    }
}

extension ConnectionOwner.State {
    var isConnected: Bool {
        if case .connected = self { return true }
        return false
    }
}
