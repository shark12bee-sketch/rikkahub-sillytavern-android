package me.rerere.rikkahub.listen

import java.io.File
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import android.util.AtomicFile

@Serializable
internal data class RolePlan(
    val plan: ListenPlan, val tool: ToolPreference,
    val uid: String = "", val peer: String = "", val auto: Boolean = false,
    val savedAt: Long = 0, val alternatives: Map<String, ListenPlan> = emptyMap(),
)

@Serializable
internal data class Story(val path: List<String>, val text: String, val summaryPath: List<String>, val pending: Boolean = false, val source: String = "")

@Serializable
internal data class TrackVisit(
    val song: String, val time: Long, val name: String, val artist: String,
    val played: Long = 0, val actions: List<String> = emptyList(),
)

@Serializable
internal data class VisitStats(val songs: Int, val bubbles: Int, val played: Long)

@Serializable
internal data class Visit(
    val chat: String, val role: String, val path: List<String>, val room: String, val uid: String, val peer: String,
    val started: Long, val id: String = UUID.randomUUID().toString(), val updated: Long = started,
    val tracks: List<TrackVisit> = emptyList(), val lines: List<RoomLine> = emptyList(),
    val ended: Long? = null, val reason: String = "", val memory: String = "", val enabled: Boolean = false,
    val state: String = "进行中", val replied: Boolean = false,
    val paused: Boolean = false, val liveSince: Long = started, val greeted: Boolean = false,
    val actions: List<String> = emptyList(),
    val stats: VisitStats? = null,
) {
    fun index(): Visit = if (ended == null || stats != null) this else copy(
        stats = VisitStats(tracks.size, lines.size, tracks.sumOf { it.played }),
        tracks = emptyList(), lines = emptyList(), actions = emptyList()
    )

    fun belongs(key: ListenKey, branch: List<String>) =
        chat == key.chat && role == key.role && branch.extendsPath(path)
    fun mayRespond(at: Long) = ended == null && !paused && at >= liveSince
    fun accepts(binding: Binding, time: Long) = ended == null && time >= started &&
        binding.conversation == chat && binding.assistant == role && binding.uid == uid && binding.peer == peer
}

// Keep command transitions and monotonic elapsed play time, independent of seeks.
internal class Timeline(initial: Visit) {
    var value = initial
        private set
    private var last: Playback? = null
    private var tick = 0L

    fun pause(wall: Long) {
        if (value.ended != null || value.paused) return
        value = value.copy(paused = true, updated = wall, state = "暂停监听", actions = value.actions + "$wall 暂停监听")
    }

    fun resume(b: Binding, room: Room, wall: Long): Boolean {
        if (!value.paused || !value.accepts(b, wall) || !room.valid(b.uid,b.peer) || value.room != room.id) return false
        value = value.copy(paused = false, updated = wall, state = "进行中", liveSince = wall,
            actions = value.actions + "$wall 恢复监听")
        return true
    }

    fun greeted() { value = value.copy(greeted = true) }

    fun append(line: RoomLine): Boolean {
        if (value.ended != null || line.time < value.started || line.room != value.room ||
            line.peer != value.peer || line.uid != value.uid ||
            value.lines.any { it.own == line.own && it.id == line.id }) return false
        val lines = value.lines + line
        value = value.copy(lines = if (value.lines.isEmpty() || value.lines.last().time <= line.time) lines
            else lines.sortedBy { it.time }, updated = maxOf(value.updated,line.time))
        return true
    }

    fun sample(next: Playback?, now: Long, wall: Long) {
        if (value.ended != null) return
        val old = last
        val tracks = value.tracks.toMutableList()
        if (old != null && tracks.isNotEmpty()) {
            val elapsed = if (old.playing) (now - tick).coerceAtLeast(0) else 0
            val remaining = old.duration?.let { total -> old.position(tick)?.let { total - it } }
            val played = minOf(elapsed, remaining ?: elapsed).coerceAtLeast(0)
            val track = tracks.last()
            tracks[tracks.lastIndex] = track.copy(played = track.played + played)
        }
        if (next != null && next.song.isNotBlank()) {
            if (next.song != (old?.song ?: tracks.lastOrNull()?.song)) tracks.add(TrackVisit(next.song, wall, next.name, next.artist))
            val t = tracks.last()
            val action = when {
                old?.song != next.song -> "同步 ${next.status}"
                old.status != next.status -> next.status
                next.anchor != old.anchor && next.progress != null && old.position(now)?.let {
                    kotlin.math.abs(it - next.progress) > 3000 } == true -> "进度变化至 ${next.progress}ms"
                else -> ""
            }
            tracks[tracks.lastIndex] = t.copy(name = next.name.ifBlank { t.name }, artist = next.artist.ifBlank { t.artist },
                actions = if (action.isEmpty()) t.actions else t.actions + "$wall $action")
        }
        tick = now
        last = next?.takeIf { it.song.isNotBlank() }
        value = value.copy(updated = wall, tracks = tracks)
    }

    fun messages(lines: List<RoomLine>) {
        if (value.ended == null) value = value.copy(lines = lines.sortedBy { it.time })
    }

    fun finish(reason: String, now: Long, wall: Long): Visit? {
        if (value.ended != null) return null
        sample(null, now, wall)
        value = value.copy(reason = reason, paused = false, ended = wall, state = "已归档")
        return value
    }
}

internal fun migratedPlan(old: Map<String, ListenPlan>, tool: ToolPreference): RolePlan {
    val distinct = old.entries.filter { it.value != ListenPlan() && it.value != ListenPlan(historyCount = 16) }.distinctBy { it.value }
    return RolePlan(distinct.firstOrNull()?.value ?: old.values.firstOrNull() ?: ListenPlan(), tool,
        alternatives = if (distinct.size > 1) distinct.associate { it.toPair() } else emptyMap())
}

// All I/O runs under the brain's single writer mutex. Original listen-*.json files stay untouched.
internal class ListenArchive(private val root: File) {
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val folder = File(root, "listen-v3")
    private fun local(name: String): File {
        require(name.matches(Regex("[a-zA-Z0-9-]+")))
        return File(folder, "$name.json")
    }
    private inline fun <reified T> read(f: File): T? {
        val target = AtomicFile(f)
        if (!f.exists() && !File(f.path + ".bak").exists()) return null
        return codec.decodeFromString<T>(target.readFully().decodeToString())
    }
    private inline fun <reified T> put(f: File, value: T) {
        val bytes = codec.encodeToString(kotlinx.serialization.serializer<T>(), value).toByteArray()
        val target = AtomicFile(f)
        val out = target.startWrite()
        try { out.write(bytes); target.finishWrite(out) }
        catch (e: Exception) { target.failWrite(out); throw e }
    }
    private fun legacyPlan(file: File): ListenPlan? {
        val raw = read<JsonObject>(file)?.get("plan")?.jsonObject ?: return null
        return decodePlan(raw)
    }
    private fun decodePlan(raw: JsonObject): ListenPlan {
        val plan = codec.decodeFromJsonElement(ListenPlan.serializer(), raw)
        return if ("includeBubbles" in raw) plan else plan.migrateRanges()
    }
    private fun legacy(key: ListenKey) = File(root, "listen-${key.chat}-${key.role}.json")
    fun profile(role: String): RolePlan {
        val dest = local("role-$role")
        read<JsonObject>(dest)?.let { raw ->
            val saved = codec.decodeFromJsonElement(RolePlan.serializer(), raw)
            if ("includeBubbles" in raw.getValue("plan").jsonObject) return saved
            val migrated = saved.copy(plan = saved.plan.migrateRanges(),
                alternatives = saved.alternatives.mapValues { it.value.migrateRanges() })
            put(dest, migrated)
            return migrated
        }
        val tool = read<ToolPreference>(File(root, "listen-$role.json")) ?: ToolPreference()
        val old = linkedMapOf<String, ListenPlan>()
        root.listFiles().orEmpty().filter { it.name.startsWith("listen-") && it.name.endsWith("-$role.json") }
            .sortedBy { it.name }.forEach { f ->
                val chat = f.name.removePrefix("listen-").removeSuffix("-$role.json")
                if (runCatching { UUID.fromString(chat) }.isSuccess)
                    legacyPlan(f)?.let { old[chat] = it }
            }
        return migratedPlan(old, tool).also { put(dest, it) }
    }
    fun saveRole(role: String, value: RolePlan) = put(local("role-$role"), value)
    private fun stories(key: ListenKey): List<Story> {
        val dest = local("story-${key.chat}-${key.role}")
        read<List<Story>>(dest)?.let { return it }
        val old = read<ListenRecord>(legacy(key))
        if (old != null && old.history.isNotEmpty()) {
            val id = "legacy-${key.chat}-${key.role}"
            if (visit(id) == null) saveVisit(Visit(key.chat,key.role,old.path,"","","",
                old.history.minOf { it.time },id,lines = old.history,ended = old.history.maxOf { it.time },
                reason = "旧版未区分会话", state = "旧版记录"))
        }
        return listOfNotNull(old?.let { Story(it.path,it.summary,it.summaryPath) }).also { put(dest,it) }
    }
    fun load(key: ListenKey, path: List<String>, plan: ListenPlan): ListenRecord {
        val story = stories(key).asReversed().firstOrNull { path.extendsPath(it.path) && path.extendsPath(it.summaryPath) }
        return ListenRecord(plan,story?.text.orEmpty(),path,story?.summaryPath.orEmpty(), awaitingReview = story?.pending == true,
            summarySource = story?.source.orEmpty())
    }
    fun saveStory(key: ListenKey, record: ListenRecord, pending: Boolean) {
        val item = Story(record.path,record.summary,record.summaryPath,pending,record.summarySource)
        val all = stories(key).filterNot { it.path == item.path }.map {
            if (it.pending && item.path.extendsPath(it.path)) it.copy(pending = false) else it
        } + item
        put(local("story-${key.chat}-${key.role}"),all)
    }
    fun saveVisit(v: Visit) {
        require(v.stats == null) // an index must never overwrite the full transcript
        val header = local("index-${v.id}")
        if (v.ended != null) AtomicFile(header).delete()
        put(local("visit-${v.id}"),v)
        if (v.ended != null) put(header,v.index())
    }
    fun visit(id: String) = read<Visit>(local("visit-$id"))
    fun recover(failed: () -> Unit): List<Visit> = folder.listFiles().orEmpty()
        .filter { it.name.startsWith("visit-") && it.extension == "json" }
        .mapNotNull { file ->
            try {
                val id = file.nameWithoutExtension.removePrefix("visit-")
                val header = local("index-$id")
                val cached = runCatching { read<Visit>(header) }.getOrNull()
                if (cached != null && cached.id == id && cached.state !in setOf("总结中","写入中")) return@mapNotNull cached
                val v = visit(id) ?: return@mapNotNull null
                val restored = when {
                    v.ended == null -> v.copy(paused = true, state = "待恢复")
                    v.state == "写入中" -> v.copy(state = "写入中断，请核对原对话")
                    v.state == "总结中" -> v.copy(state = "总结中断，可重试")
                    else -> v
                }
                if (restored != v) saveVisit(restored)
                else if (v.ended != null) put(header,v.index())
                restored.index()
            } catch (_: Exception) { failed(); null }
        }.sortedByDescending { it.started }

}

internal fun ListenRecord.freshRoom() = copy(history = emptyList())
