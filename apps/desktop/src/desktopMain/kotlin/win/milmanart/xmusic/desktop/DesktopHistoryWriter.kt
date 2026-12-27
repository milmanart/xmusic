package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.ModelArtifact
import win.milmanart.xmusic.personalization.ModelRegistry
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import win.milmanart.xmusic.xlog
import java.util.concurrent.atomic.AtomicBoolean

/** Observable committed desktop personalization/sync state (W3 contract for W8). */
internal data class DesktopHistoryStatus(
    val persistent: Boolean = false,
    val enabled: Boolean = false,
    val generation: Long = 1L,
    val bound: Boolean = false,
    val pending: Boolean = false,
    val pendingElsewhere: Boolean = false,
    val cleanupPending: Boolean = false,
    val failed: Boolean = false,
)

/** Atomic submission snapshot captured under the state monitor. */
internal data class SubmissionStamp(
    val generation: Long,
    val consentRevision: Long,
    val scope: String,
    val lifetime: Long,
    val eligibleScope: String?,
)

/** Operation identity for one serialized sync pass / network send. */
internal data class OperationId(
    val sequence: Long,
    val lifetime: Long,
    val generation: Long,
    val consentRevision: Long,
    val scope: String,
)

/** Immutable boundary pin owned by one tracker/Home coordinator instance. */
internal data class BoundaryPin(
    val lifetime: Long,
    val generation: Long,
    val consentRevision: Long,
    val scope: String,
)

/**
 * Single-consumer FIFO command writer. All accepted commands run in submission order on the service's serial
 * dispatcher. The consumer is never cancelled during shutdown: sealing closes the channel and waits until every
 * accepted command has completed. Per-command failures are reported to [closeAndDrain] without stopping later
 * commands. [tryOffer] is nonblocking and is called by the service under its short submission monitor.
 */
internal class DesktopHistoryWriter(
    dispatcher: CoroutineDispatcher,
) {
    private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val failed = AtomicBoolean(false)
    private var started = false
    private var sealed = false
    private var consumerJob: Job? = null
    private val done = CompletableDeferred<Boolean>()

    fun tryOffer(command: suspend () -> Unit): Boolean = synchronized(lock) {
        if (sealed) return false
        ensureStartedLocked()
        channel.trySend(command).isSuccess
    }

    private fun ensureStartedLocked() {
        if (started) return
        started = true
        consumerJob = scope.launch {
            try {
                for (command in channel) {
                    try {
                        command()
                    } catch (t: Throwable) {
                        if (t is CancellationException) {
                            // Per-command timeout/cancellation must not kill draining of accepted work.
                        }
                        failed.set(true)
                        xlog("desktop: personalization writer command failed (${t::class.simpleName})")
                    }
                }
            } catch (t: Throwable) {
                failed.set(true)
                xlog("desktop: personalization writer stopped (${t::class.simpleName})")
            } finally {
                done.complete(!failed.get())
            }
        }
    }

    fun markFailed() {
        failed.set(true)
    }

    fun isSealed(): Boolean = synchronized(lock) { sealed }

    /** Seals admission and drains every accepted command without cancelling the consumer. */
    suspend fun sealAndDrain(): Boolean {
        synchronized(lock) {
            if (!sealed) {
                sealed = true
                channel.close()
            }
            ensureStartedLocked()
        }
        return done.await()
    }
}

/**
 * Store wrapper pinned to one tracker boundary. Reads stay synchronous; all tracker writes are redirected through
 * the guarded FIFO with the pinned generation (including callers that pass a null expected generation).
 */
internal class PinnedTrackerStore(
    private val base: PersonalizationStore,
    private val owner: DesktopPersonalizationService,
    private val pin: BoundaryPin,
) : PersonalizationStore by base {
    @Volatile
    private var retired = false

    fun retire() {
        retired = true
    }

    override fun dataGeneration(): Long = pin.generation

    private fun submit(block: (PersonalizationStore) -> Unit) {
        if (retired) return
        owner.submitTrackerWrite(pin, block)
    }

    override fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long?) {
        submit { it.saveSession(sessionId, startedUtcMs, entrySource, pin.generation) }
    }

    override fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long?) {
        submit { it.saveSnapshot(snapshot, pin.generation) }
    }

    override fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long?) {
        submit { it.saveChoice(choice, pin.generation) }
    }

    override fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long?) {
        submit { it.appendEvent(event, pin.generation) }
    }

    override fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long?) {
        submit { it.saveTrainingExample(example, pin.generation) }
    }
}

/**
 * Store view handed to one HomeSessionCoordinator. Mutations execute synchronously inside the guarded FIFO
 * command that owns the coordinator, but every write revalidates the boundary pin (generation, consent revision,
 * scope, lifetime and consent) immediately before touching the underlying store.
 */
internal class GuardedHomeStore(
    private val base: PersonalizationStore,
    private val owner: DesktopPersonalizationService,
    private val pin: BoundaryPin,
) : PersonalizationStore by base {
    override fun dataGeneration(): Long = pin.generation

    override fun historyEnabled(): Boolean = owner.isBoundaryWritable(pin)

    private fun allowed(expectedGeneration: Long?): Boolean =
        owner.isBoundaryWritable(pin) && (expectedGeneration == null || expectedGeneration == pin.generation)

    override fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveSession(sessionId, startedUtcMs, entrySource, pin.generation)
    }

    override fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveSnapshot(snapshot, pin.generation)
    }

    override fun savePrediction(prediction: PredictionRecord, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.savePrediction(prediction, pin.generation)
    }

    override fun updatePredictionFlags(
        predictionId: String,
        impressionLogged: Boolean?,
        dismissed: Boolean?,
        expectedGeneration: Long?,
    ) {
        if (allowed(expectedGeneration)) {
            base.updatePredictionFlags(predictionId, impressionLogged, dismissed, pin.generation)
        }
    }

    override fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveChoice(choice, pin.generation)
    }

    override fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.appendEvent(event, pin.generation)
    }

    override fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveTrainingExample(example, pin.generation)
    }

    override fun saveCuratedLabel(label: TrackCuratedLabel, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveCuratedLabel(label, pin.generation)
    }

    override fun saveAudioFeatures(record: TrackAudioFeatureRecord, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveAudioFeatures(record, pin.generation)
    }

    override fun saveTrackMood(record: TrackMoodRecord, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveTrackMood(record, pin.generation)
    }

    override fun saveCorrection(record: TrackCorrectionRecord, expectedGeneration: Long?) {
        if (allowed(expectedGeneration)) base.saveCorrection(record, pin.generation)
    }

    override fun pruneExpired(nowUtcMs: Long, rawEventDays: Int, exampleMonths: Int) {
        if (owner.isBoundaryWritable(pin)) base.pruneExpired(nowUtcMs, rawEventDays, exampleMonths)
    }

    /**
     * Owner erase is executed only by the service's FIFO erase command (SQL wipe + durable intent atomically).
     * A Home coordinator's legacy `eraseHistoryAndModels()` path must never double-erase SQL after that.
     */
    override fun eraseAll(): Long = pin.generation

    override fun importSnapshot(snapshot: AnalyticsSnapshot): ImportResult =
        if (owner.isBoundaryWritable(pin)) base.importSnapshot(snapshot) else ImportResult(0, 0)

    override fun recordMoodImpression(sessionId: String, canonicalKey: String, rank: Int, tsUtcMs: Long): Boolean =
        if (owner.isBoundaryWritable(pin)) base.recordMoodImpression(sessionId, canonicalKey, rank, tsUtcMs) else false

    override fun setHistoryEnabled(enabled: Boolean) {
        if (owner.isBoundaryWritable(pin)) base.setHistoryEnabled(enabled)
    }

    override fun setAccountId(accountId: String?): Boolean =
        if (owner.isBoundaryWritable(pin)) base.setAccountId(accountId) else false

    override fun applyRemotePreferenceState(state: win.milmanart.xmusic.personalization.AccountPreferenceState): Boolean =
        if (owner.isBoundaryWritable(pin)) base.applyRemotePreferenceState(state) else false
}

/** Model registry view pinned to one boundary; stale coordinators can never train, rollback or clear models. */
internal class GuardedModelRegistry(
    private val base: ModelRegistry,
    private val owner: DesktopPersonalizationService,
    private val pin: BoundaryPin,
) : ModelRegistry by base {
    override fun saveAndActivate(artifact: ModelArtifact, currentDataGeneration: Long): Boolean {
        if (!owner.isBoundaryWritable(pin)) return false
        if (currentDataGeneration != pin.generation || artifact.dataGeneration != pin.generation) return false
        return base.saveAndActivate(artifact, pin.generation)
    }

    override fun rollback(kind: String): ModelArtifact? =
        if (owner.isBoundaryWritable(pin)) base.rollback(kind) else null

    override fun clearAll() {
        if (owner.isBoundaryWritable(pin)) base.clearAll()
    }
}
