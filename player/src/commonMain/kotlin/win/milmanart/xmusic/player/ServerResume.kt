package win.milmanart.xmusic.player

import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.connect.remoteTrackIndex
import win.milmanart.xmusic.innertube.Song

/** Where a cold start continues from the account's shared state: the queue, the track in it and the exact position. */
class ServerResumePlan(
    val items: List<Song>,
    val index: Int,
    val positionMs: Long,
    val context: String? = null,
)

/**
 * The shared state the broker hands over in `welcome`, as a place to continue from — or null when there is nothing to
 * continue or another online device holds playback (playing or paused: the player then mirrors that device, and its
 * own play button takes playback over from the same track and position).
 *
 * The position is taken as the broker froze it, never moved back; it is only kept inside the track.
 */
fun serverResumePlan(
    state: RemoteState,
    queue: List<Song>,
    selfId: String?,
    onlineIds: Set<String>,
    context: String? = null,
): ServerResumePlan? {
    if (state.trackId == null || queue.isEmpty()) return null
    val active = state.activeDeviceId
    if (active != null && active != selfId && active in onlineIds) return null
    val index = queue.remoteTrackIndex(state)
    if (index < 0) return null
    val duration = queue[index].durationMs
    var position = state.positionMs.coerceAtLeast(0)
    if (duration > 0) position = position.coerceAtMost((duration - 1).coerceAtLeast(0))
    return ServerResumePlan(queue, index, position, normalizeQueueContext(context))
}
