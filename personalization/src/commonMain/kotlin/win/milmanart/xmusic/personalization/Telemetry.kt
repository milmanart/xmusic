package win.milmanart.xmusic.personalization

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

val telemetryJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

fun telemetrySnapshotJson(value: ContextSnapshot): JsonElement =
    telemetryJson.encodeToJsonElement(ContextSnapshot.serializer(), value)

fun telemetryHabitsJson(value: HabitSnapshot): JsonElement =
    telemetryJson.encodeToJsonElement(HabitSnapshot.serializer(), value)

fun telemetryPredictionJson(value: PredictionRecord): JsonElement =
    telemetryJson.encodeToJsonElement(PredictionRecord.serializer(), value)

fun telemetryChoiceJson(value: ChoiceRecord): JsonElement =
    telemetryJson.encodeToJsonElement(ChoiceRecord.serializer(), value)

fun telemetryCandidateJson(value: RecommendationCandidate): JsonElement =
    telemetryJson.encodeToJsonElement(RecommendationCandidate.serializer(), value)

fun telemetryTrainingExampleJson(value: TrainingExample): JsonElement =
    telemetryJson.encodeToJsonElement(TrainingExample.serializer(), value)

/**
 * Local-only action logger for training / big-data analysis.
 *
 * - Basic events are always recorded (when local history is enabled): navigation, play/pause/seek,
 *   like, queue changes, search, prediction/choice/qualification outcomes.
 * - Detailed payload fields / [detail] events are recorded only while the detail provider is true.
 *   For now xMusic ships with detailed=true by default (single-owner phase); later this becomes
 *   dev-mode-only while basic events stay on for everyone.
 * - Data lives in the local SQLite `events` table and the protected JSON backup; Android also uploads
 *   batches to the owner's Connect broker (`analytics`) automatically while connected, so model/action
 *   diagnostics can be inspected without manual export. Never log tokens, cookies, passwords or QR payloads.
 */
object Telemetry {
    data class Config(
        val detailed: () -> Boolean = { true },
        val now: () -> Long = { 0L },
        val sessionId: () -> String = { "app" },
        val writer: (AnalyticsEvent) -> Unit = {},
    )

    private var config: Config? = null

    fun install(config: Config) {
        this.config = config
    }

    fun uninstall() {
        config = null
    }

    fun isDetailed(): Boolean = config?.detailed?.invoke() ?: false

    fun log(
        type: String,
        payload: JsonObject? = null,
        basic: Boolean = true,
        source: String = "",
        label: String? = null,
        choiceId: String? = null,
        predictionId: String? = null,
        audibleDeltaMs: Long = 0L,
    ) {
        val c = config ?: return
        if (!basic && !c.detailed()) return
        val event = AnalyticsEvent(
            eventId = ChoiceTracker.newId("ev"),
            sessionId = runCatching { c.sessionId() }.getOrDefault("app"),
            choiceId = choiceId,
            predictionId = predictionId,
            createdUtcMs = runCatching { c.now() }.getOrDefault(0L),
            type = type,
            source = source,
            audibleDeltaMs = audibleDeltaMs,
            label = label,
            payloadJson = payload?.toString(),
            schemaVersion = 1,
        )
        runCatching { c.writer(event) }
    }

    /** Records an event only in detailed logging mode (dev-mode-only diagnostics). */
    fun detail(
        type: String,
        payload: JsonObject? = null,
        source: String = "",
        label: String? = null,
        choiceId: String? = null,
        predictionId: String? = null,
    ) = log(type, payload, basic = false, source = source, label = label, choiceId = choiceId, predictionId = predictionId)
}
