import Foundation

// MARK: - sending (spec §4.3)

extension SessionCore {
    /// The pending row shows at once; the send goes when a socket is up, else it parks.
    @discardableResult
    public func send(_ text: String) async -> String? {
        guard let sessionId = state.sessionId, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        let connected = await owner.currentState.isConnected
        let entry = OutboxEntry(sessionId: sessionId, text: text, state: connected ? .sending : .parked, afterRowId: state.transcript.maxConfirmedRowID)
        guard outbox.add(entry) else {
            fail("the outbox is full (\(outbox.capacity))")
            return nil
        }
        state.outbox = outbox.entries
        state.transcript.rows.append(TranscriptRow(role: "user", text: text, timestamp: entry.createdAt.timeIntervalSince1970, state: .pending, entryID: entry.id))
        publish()
        if entry.state == .sending {
            await submit(entry)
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
            await submit(entry)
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
        let params = PromptSubmitParams(sessionId: entry.sessionId, text: entry.text)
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
            noteSubmitAck(ack, text: entry.text)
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
        let verdicts = OutboxAttribution.attribute(entries: outbox.entries, rows: state.transcript.rows, whole: state.transcript.whole, skew: config.attributionSkew)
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

    /// Sends that parked while no socket was up, in arrival order.
    func flushParked() async {
        for entry in outbox.parked {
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
