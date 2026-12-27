package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.xlog

internal enum class DesktopPumpTrigger { PREFS, UPLOAD, PUSH_PREFS, ERASE, PUSH }

/**
 * One serialized, nonrecursive sync pump. Every timer, manual call, post-erase trigger, Ready transition and
 * incoming scoped push runs through [run] under one mutex. Each pass first revalidates the live authenticated
 * ticket and endpoint and binds the persisted scope in the FIFO. Network sends pin the client/ticket/scope/
 * generation/consent-revision operation and every reply is revalidated again inside the FIFO before it can apply.
 * The pump never logs through Telemetry.
 */
internal class DesktopSyncPump(
    private val svc: DesktopPersonalizationService,
) {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private data class SessionCtx(
        val client: ConnectClient,
        val ticket: ConnectClient.SyncSession,
        val scope: String,
    )

    private data class ParsedState(
        val eraseEpoch: Long,
        val stateRev: Long,
        val state: AccountPreferenceState,
    )

    internal suspend fun bindOnly(client: ConnectClient, ticket: ConnectClient.SyncSession) {
        if (!svc.canRunSync()) return
        mutex.withLock {
            if (!svc.canRunSync()) return@withLock
            if (client !== svc.currentClientOrNull()) return@withLock
            if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return@withLock
            try {
                prepareSession(client, ticket)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log("bind", t)
            }
        }
    }

    internal suspend fun run(
        trigger: DesktopPumpTrigger,
        pushClient: ConnectClient? = null,
        pushTicket: ConnectClient.SyncSession? = null,
        pushMsg: JsonObject? = null,
    ) {
        if (!svc.canRunSync()) return
        mutex.withLock {
            if (!svc.canRunSync()) return@withLock
            try {
                runLocked(trigger, pushClient, pushTicket, pushMsg)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log("pump", t)
            }
        }
    }

    private suspend fun runLocked(
        trigger: DesktopPumpTrigger,
        pushClient: ConnectClient?,
        pushTicket: ConnectClient.SyncSession?,
        pushMsg: JsonObject?,
    ) {
        val client = svc.currentClientOrNull() ?: return
        if (trigger == DesktopPumpTrigger.PUSH) {
            // Old callbacks are discarded before any bind.
            if (pushClient !== client || pushTicket == null || pushMsg == null) return
            if (client.syncSession.value !== pushTicket || !client.isCurrent(pushTicket)) return
        }
        val session = if (trigger == DesktopPumpTrigger.PUSH) {
            prepareSession(client, pushTicket)
        } else {
            prepareSession(client, null)
        } ?: return
        val op = svc.newOperation(session.scope)

        val pending = try {
            svc.storeCommand {
                val p = svc.readPendingInWriter(session.scope)
                svc.refreshFlagsInWriter(session.scope)
                p
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("pending_read", t)
            return
        }
        if (pending != null) {
            reconcilePending(session, op, pending)
            return
        }
        try {
            svc.storeCommand { svc.refreshFlagsInWriter(session.scope) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return
        }
        if (trigger == DesktopPumpTrigger.ERASE) return
        if (trigger == DesktopPumpTrigger.PUSH) {
            if (!svc.isEnabledNow()) return
            val parsed = parseRemoteState(pushMsg!!) ?: return
            applyIncomingPush(session, op, parsed)
            return
        }
        if (!svc.isEnabledNow()) return
        if (!svc.isOperationValid(op, session.client, session.ticket)) return
        when (trigger) {
            DesktopPumpTrigger.PREFS, DesktopPumpTrigger.PUSH_PREFS -> normalPrefsPass(session, op)
            DesktopPumpTrigger.UPLOAD -> uploadPass(session, op)
            else -> {}
        }
    }

    private suspend fun prepareSession(
        client: ConnectClient,
        expectedTicket: ConnectClient.SyncSession?,
    ): SessionCtx? {
        if (client !== svc.currentClientOrNull()) return null
        val ticket = client.syncSession.value ?: run {
            svc.markBoundInvalid()
            return null
        }
        if (expectedTicket != null && ticket !== expectedTicket) return null
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) {
            svc.markBoundInvalid()
            return null
        }
        val endpoint = svc.endpointIdForSync() ?: run {
            svc.markBoundInvalid()
            return null
        }
        val scope = desktopScope(endpoint, ticket.accountId, ticket.deviceId) ?: run {
            svc.markBoundInvalid()
            return null
        }
        val bound = try {
            svc.storeCommand { svc.performVerifiedBind(client, ticket, endpoint, scope) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("bind", t)
            false
        }
        if (!bound) return null
        return SessionCtx(client, ticket, scope)
    }

    // ---- deletion reconciliation ----------------------------------------------------------------------------------

    private suspend fun reconcilePending(session: SessionCtx, op: OperationId, initial: PendingClear) {
        val client = session.client
        val ticket = session.ticket
        val scope = session.scope

        if (initial.analyticsPending) {
            try {
                if (!svc.isOperationValid(op, client, ticket) || !client.isCurrent(ticket)) return
                val still = svc.storeCommand {
                    if (!svc.isOperationValid(op, client, ticket)) {
                        false
                    } else {
                        val cur = svc.readPendingInWriter(scope)
                        cur != null && cur.eraseGen == initial.eraseGen && cur.analyticsPending
                    }
                }
                if (still) {
                    client.clearAnalytics(ticket)
                    if (client.isCurrent(ticket)) {
                        svc.storeCommand {
                            if (svc.isOperationValid(op, client, ticket) && svc.isVerifiedTicket(client, ticket)) {
                                svc.confirmAnalyticsInWriter(scope, initial)
                            } else {
                                false
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log("analytics_clear", t)
            }
        }

        if (initial.prefsTarget > 0L) {
            try {
                if (!svc.isOperationValid(op, client, ticket) || !client.isCurrent(ticket)) return
                val still = svc.storeCommand {
                    if (!svc.isOperationValid(op, client, ticket)) {
                        false
                    } else {
                        val cur = svc.readPendingInWriter(scope)
                        cur != null && cur.eraseGen == initial.eraseGen && cur.prefsTarget == initial.prefsTarget
                    }
                }
                if (!still) {
                    svc.storeCommand { svc.refreshFlagsInWriter(scope) }
                    return
                }
                // Pending prefs reconciliation ALWAYS starts with a fresh get (first delivery, restart, ambiguous clear).
                val raw = client.getPrefs(ticket)
                if (!client.isCurrent(ticket)) return
                val parsed = parseRemoteState(raw) ?: return
                if (parsed.eraseEpoch >= initial.prefsTarget) {
                    svc.storeCommand {
                        if (!svc.isOperationValid(op, client, ticket) || !svc.isVerifiedTicket(client, ticket)) return@storeCommand
                        svc.applyRemoteStateInWriter(scope, parsed.state, svc.isEnabledNow(), initial)
                    }
                } else {
                    // Revalidate intent before the single clear send.
                    val intentOk = svc.storeCommand {
                        if (!svc.isOperationValid(op, client, ticket)) {
                            false
                        } else {
                            val cur = svc.readPendingInWriter(scope)
                            cur != null && cur.eraseGen == initial.eraseGen && cur.prefsTarget == initial.prefsTarget
                        }
                    }
                    if (!intentOk || !client.isCurrent(ticket)) return
                    val rawCleared = client.clearPrefs(ticket, initial.prefsTarget)
                    if (!client.isCurrent(ticket)) return
                    val cleared = parseCleared(rawCleared, initial.prefsTarget) ?: return
                    svc.storeCommand {
                        if (!svc.isOperationValid(op, client, ticket) || !svc.isVerifiedTicket(client, ticket)) return@storeCommand
                        svc.confirmPendingPrefsAfterClearInWriter(scope, initial, cleared.first, cleared.second)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // Timeout, disconnect, invalid reply, error or null keeps the flag; next pass reads afresh.
                log("prefs_reconcile", t)
            }
        }
        try {
            svc.storeCommand { svc.refreshFlagsInWriter(scope) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        }
    }

    private suspend fun applyIncomingPush(session: SessionCtx, op: OperationId, parsed: ParsedState) {
        try {
            svc.storeCommand {
                if (!svc.isOperationValid(op, session.client, session.ticket) || !svc.isVerifiedTicket(session.client, session.ticket)) return@storeCommand
                svc.applyRemoteStateInWriter(session.scope, parsed.state, historyOn = true, pending = null)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("push_apply", t)
        }
    }

    // ---- normal prefs sync ----------------------------------------------------------------------------------------

    private suspend fun normalPrefsPass(session: SessionCtx, op: OperationId) {
        val client = session.client
        val ticket = session.ticket
        val scope = session.scope
        if (!svc.isEnabledNow() || !svc.isOperationValid(op, client, ticket)) return
        val noPending = try {
            svc.storeCommand {
                svc.refreshFlagsInWriter(scope)
                svc.readPendingInWriter(scope) == null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("prefs_pending_check", t)
            return
        }
        if (!noPending || !client.isCurrent(ticket)) return
        val raw = try {
            client.getPrefs(ticket)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("prefs_get", t)
            return
        }
        if (!client.isCurrent(ticket)) return
        val parsed = parseRemoteState(raw) ?: return
        val outcome = try {
            svc.storeCommand {
                if (!svc.isOperationValid(op, client, ticket) || !svc.isVerifiedTicket(client, ticket)) return@storeCommand null
                if (!svc.isEnabledNow()) return@storeCommand null
                svc.applyRemoteStateInWriter(scope, parsed.state, historyOn = true, pending = null)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("prefs_apply", t)
            return
        }
        if (outcome == null || !outcome.accepted || outcome.wiped) return
        if (!svc.isEnabledNow() || !svc.isOperationValid(op, client, ticket)) return
        val bucket = try {
            svc.storeCommand {
                if (!svc.isOperationValid(op, client, ticket)) return@storeCommand null
                svc.sqliteStore?.buildUploadBucket(Platform.nowMs(), ticket.deviceId, scope)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("prefs_bucket", t)
            return
        }
        if (bucket == null) return
        if (bucket.global.isEmpty() && bucket.impressions.isEmpty()) return
        val remoteSelfSeq = parsed.state.devices[ticket.deviceId]?.seq ?: 0L
        if (bucket.eraseEpoch != parsed.eraseEpoch || bucket.seq <= remoteSelfSeq) return
        val noPending2 = try {
            svc.storeCommand {
                svc.readPendingInWriter(scope) == null && svc.isOperationValid(op, client, ticket)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return
        }
        if (!noPending2 || !client.isCurrent(ticket)) return
        val bucketJson = json.encodeToJsonElement(DevicePreferenceBucket.serializer(), bucket).jsonObject
        val reply = try {
            client.putPrefs(ticket, bucketJson)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("prefs_put", t)
            return
        }
        if (!client.isCurrent(ticket)) return
        when (reply.stringField("t")) {
            "prefs.state" -> {
                val stateReply = parseRemoteState(reply) ?: return
                try {
                    svc.storeCommand {
                        if (!svc.isOperationValid(op, client, ticket) || !svc.isVerifiedTicket(client, ticket)) return@storeCommand
                        if (!svc.isEnabledNow()) return@storeCommand
                        svc.applyRemoteStateInWriter(scope, stateReply.state, historyOn = true, pending = null)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    log("prefs_reply_apply", t)
                }
            }
            "prefs.ack" -> {
                // Acknowledges without devices; no devices are invented or applied here.
            }
            else -> {}
        }
    }

    // ---- analytics outbox upload ----------------------------------------------------------------------------------

    private suspend fun uploadPass(session: SessionCtx, op: OperationId) {
        val client = session.client
        val ticket = session.ticket
        val scope = session.scope
        if (!svc.isEnabledNow() || !svc.isOperationValid(op, client, ticket)) return
        val rows = try {
            svc.storeCommand {
                if (!svc.isOperationValid(op, client, ticket)) return@storeCommand emptyList()
                svc.sqliteStore?.pendingRows(scope, 960) ?: emptyList()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("outbox_read", t)
            return
        }
        if (rows.isEmpty()) return
        val validRows = ArrayList<Pair<OutboxRow, JsonObject>>(rows.size)
        for (row in rows) {
            if (!svc.isOperationValid(op, client, ticket) || !svc.isEnabledNow()) break
            val obj = try {
                json.parseToJsonElement(row.json).jsonObject
            } catch (_: Throwable) {
                null
            }
            val event = try {
                json.decodeFromString(AnalyticsEvent.serializer(), row.json)
            } catch (_: Throwable) {
                null
            }
            val valid = obj != null && event != null &&
                event.eventId.isNotEmpty() && event.eventId.length <= 80 &&
                event.type.isNotEmpty() && event.type.length <= 80 &&
                event.eventId == row.eventId
            if (!valid) {
                quarantineRow(session, op, row.seq, "invalid")
                continue
            }
            validRows.add(row to obj!!)
        }
        if (validRows.isEmpty()) return

        var index = 0
        var batches = 0
        while (index < validRows.size && batches < 16) {
            if (!svc.isOperationValid(op, client, ticket) || !svc.isEnabledNow() || !client.isCurrent(ticket)) break
            val hasPending = try {
                svc.storeCommand {
                    if (!svc.isOperationValid(op, client, ticket)) true
                    else svc.readPendingInWriter(scope) != null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                break
            }
            if (hasPending) break

            val batchRows = ArrayList<OutboxRow>(60)
            val jsonEvents = ArrayList<JsonObject>(60)
            var bytes = 0
            while (index < validRows.size && batchRows.size < 60) {
                val (row, obj) = validRows[index]
                val size = obj.toString().encodeToByteArray().size + 1
                if (size > 150_000) {
                    quarantineRow(session, op, row.seq, "oversize")
                    index++
                    continue
                }
                if (batchRows.isNotEmpty() && bytes + size > 150_000) break
                batchRows.add(row)
                jsonEvents.add(obj)
                bytes += size
                index++
            }
            if (batchRows.isEmpty()) break
            if (!svc.isOperationValid(op, client, ticket) || !svc.isEnabledNow() || !client.isCurrent(ticket)) break
            val accepted = try {
                client.uploadAnalytics(ticket, jsonEvents)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log("analytics_upload", t)
                break
            }
            if (accepted !in 1..batchRows.size) break
            if (!client.isCurrent(ticket)) break
            val lastSeq = batchRows[accepted - 1].seq
            val acked = try {
                svc.storeCommand {
                    if (!svc.isOperationValid(op, client, ticket) || !svc.isVerifiedTicket(client, ticket)) {
                        false
                    } else {
                        val ok = svc.sqliteStore?.ackThrough(scope, op.generation, lastSeq) == true
                        svc.refreshFlagsInWriter(scope)
                        ok
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                log("analytics_ack", t)
                break
            }
            if (!acked) break
            batches++
            if (accepted < batchRows.size) break
        }
    }

    private suspend fun quarantineRow(session: SessionCtx, op: OperationId, seq: Long, reason: String) {
        try {
            svc.storeCommand {
                if (svc.isOperationValid(op, session.client, session.ticket)) {
                    svc.sqliteStore?.quarantine(session.scope, op.generation, seq, reason)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            log("outbox_quarantine", t)
        }
    }

    // ---- strict reply parsing -------------------------------------------------------------------------------------

    private fun JsonObject.stringField(key: String): String? {
        val p = this[key] as? JsonPrimitive ?: return null
        if (p is JsonNull || !p.isString) return null
        return p.contentOrNull
    }

    private fun explicitNonNegativeLong(obj: JsonObject, key: String): Long? {
        val p = obj[key] as? JsonPrimitive ?: return null
        if (p is JsonNull || p.isString) return null
        val v = p.longOrNull ?: return null
        return v.takeIf { it >= 0L }
    }

    private fun parseRemoteState(msg: JsonObject): ParsedState? {
        if (msg.stringField("t") != "prefs.state") return null
        val schema = explicitNonNegativeLong(msg, "schema_version") ?: return null
        if (schema != 1L) return null
        val epoch = explicitNonNegativeLong(msg, "erase_epoch") ?: return null
        val rev = explicitNonNegativeLong(msg, "state_rev") ?: return null
        if (msg["devices"] !is JsonObject) return null
        val state = try {
            json.decodeFromJsonElement(AccountPreferenceState.serializer(), msg)
        } catch (_: Throwable) {
            null
        } ?: return null
        if (state.schemaVersion != 1 || state.eraseEpoch != epoch || state.stateRev != rev) return null
        return ParsedState(epoch, rev, state)
    }

    private fun parseCleared(msg: JsonObject, target: Long): Pair<Long, Long>? {
        if (msg.stringField("t") != "prefs.cleared") return null
        val epoch = explicitNonNegativeLong(msg, "erase_epoch") ?: return null
        if (epoch < target) return null
        val rev = explicitNonNegativeLong(msg, "state_rev") ?: return null
        return epoch to rev
    }

    private fun log(op: String, t: Throwable) {
        xlog("desktop: sync $op failed (${t::class.simpleName ?: "error"})")
    }
}
