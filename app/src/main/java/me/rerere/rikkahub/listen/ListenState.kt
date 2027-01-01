package me.rerere.rikkahub.listen

internal data class Binding(val conversation: String, val assistant: String, val uid: String, val peer: String)
internal enum class Delivery { Pending, Sent, Failed, Received }
internal data class Bubble(
    val id: String, val sender: String, val text: String, val time: Long, val delivery: Delivery,
    val remote: Boolean = false, val fallbackId: Boolean = false, val batch: String = "",
)
internal enum class ListenSignal {
    RoomJoined, RoomExited, TrackChanged, PlaybackStateChanged, UserMessageReceived, OwnMessageConfirmed, ConnectionChanged, ScheduledWakeup
}
internal data class ListenEvent(
    val signal: ListenSignal, val binding: Binding, val roomId: String?, val playback: Playback?,
    val connection: String, val chatConnected: Boolean, val message: Bubble? = null, val time: Long = System.currentTimeMillis(),
)

internal data class ListenState(
    val account: Identity? = null,
    val accountStatus: String = "未登录",
    val qr: String? = null,
    val busy: Boolean = false,
    val peer: String = "",
    val binding: Binding? = null,
    val status: String = "未监听",
    val invite: Invite? = null,
    val room: Room? = null,
    val playback: Playback? = null,
    val lyrics: List<Lyric> = emptyList(),
    val reception: Reception = Reception.Idle,
    val autoAccept: Boolean = false,
    val stopping: Boolean = false,
    val paused: Boolean = false, val resuming: Boolean = false,
    val pendingRoom: String? = null,
    val bubbles: List<Bubble> = emptyList(),
    val logs: List<String> = emptyList(),
) {
    fun autoAllows(invite: Invite, now: Long): Boolean =
        autoAccept && !stopping && binding != null && binding.peer == peer && pendingRoom == null && room == null && invite.allowed(binding, now)

    val connected get() = reception == Reception.Live
}

internal fun Bubble.matchesEcho(next: Bubble) = !remote && sender == next.sender && text == next.text &&
    next.time - time in -3000L..60000L

// HTTP acknowledgement and NIM echo may arrive in either order. Match only
// an unconfirmed local row, and consume it once, even for identical texts.
internal fun List<Bubble>.received(next: Bubble, self: String): List<Bubble> {
    val duplicate = any {
        it.remote && it.sender == next.sender && (it.id == next.id ||
            ((it.fallbackId || next.fallbackId) && it.time == next.time && it.text == next.text))
    }
    if (duplicate) return this
    val local = if (next.sender != self) -1 else indexOfFirst {
        it.matchesEcho(next)
    }
    return (filterIndexed { i, _ -> i != local } + next).sortedBy { it.time }.takeLast(200)
}

internal fun String.validPeer(self: String?) =
    self != null && this != self && !startsWith('0') && all { it in '0'..'9' } && (toLongOrNull() ?: 0) > 0
