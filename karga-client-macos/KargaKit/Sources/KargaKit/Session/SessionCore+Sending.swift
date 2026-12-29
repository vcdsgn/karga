import Foundation

// MARK: - sending (spec §4.3)

extension SessionCore {
    /// The pending row shows at once; the send goes when a socket is up, else it parks.
    @discardableResult
    public func send(_ text: String) async -> String? {
        guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, state.isNewChat || state.sessionId != nil else { return nil }
        let connected = await owner.currentState.isConnected
        // a second message typed while the chat is being made waits for it
        let goesNow = connected && !(state.isNewChat && creatingChat)
        let entry = OutboxEntry(sessionId: state.isNewChat ? "" : state.sessionId ?? "", chat: state.isNewChat ? nil : openChat, text: text,
                                state: goesNow ? .sending : .parked, afterRowId: state.transcript.maxConfirmedRowID)
        guard outbox.add(entry) else {
            fail("the outbox is full (\(outbox.capacity))")
            return nil
        }
        state.outbox = outbox.entries
        state.transcript.rows.append(TranscriptRow(role: "user", text: text, timestamp: entry.createdAt.timeIntervalSince1970, state: .pending, entryID: entry.id))
        publish()
        if entry.state == .sending {
            await deliver(entry)
        }
        return entry.id
    }

    /// "Send again": the same entry, a new attempt, anchored after the rows now confirmed.
    public func resend(_ entryID: String) async {
        guard var entry = outbox[entryID], entry.state == .notSent || entry.state == .unknown else { return }
        entry.attempts += 1
        entry.afterRowId = state.transcript.maxConfirmedRowID
        entry.createdAt = Date()
        let connected = await owner.currentState.isConnected
        entry.state = connected ? .sending : .parked
        outbox.remove(entryID)
        outbox.add(entry)
        state.outbox = outbox.entries
        state.transcript.resolveLocal(entryID: entryID, verdict: .pending)
        publish()
        if entry.state == .sending {
            await deliver(entry)
        }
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
            let result = try await owner.call(GatewayMethods.sessionCreate, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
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
            await flushParked()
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
        let params = PromptSubmitParams(sessionId: target, text: entry.text)
        do {
            let result = try await owner.call(GatewayMethods.promptSubmit, params: JSONValue.encoding(params), timeout: config.rpcTimeout)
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
            state.transcript.resolveLocal(entryID: entry.id, verdict: .pending)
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
                                                       state: entry.state == .notSent ? .notSent : .pending, entryID: entry.id))
        }
    }

    /// Sends of this chat that parked while no socket was up, in arrival order.
    func flushParked() async {
        for entry in outbox.parked where isShown(entry) && !entry.awaitsChat {
            outbox.mark(entry.id, .sending)
            state.transcript.resolveLocal(entryID: entry.id, verdict: .pending)
            publish()
            await submit(entry)
        }
    }
}

extension ConnectionOwner.State {
    var isConnected: Bool {
        if case .connected = self { return true }
        return false
    }
}
