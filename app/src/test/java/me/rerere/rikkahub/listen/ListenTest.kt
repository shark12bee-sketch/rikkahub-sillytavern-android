package me.rerere.rikkahub.listen

import java.net.URLEncoder
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import kotlinx.coroutines.*

class ListenTest {
    private val now = 1_000_000L
    private fun invite(sender: String = "12", inviter: String = sender, time: Long = now, type: Int = 23, roomId: String = "r-1") =
        buildJsonObject {
            put("time", time)
            putJsonObject("fromUser") { put("userId", sender) }
            val url = "orpheus://listenTogether?roomId=$roomId&inviterId=" + inviter
            put("msg", buildJsonObject {
                put("type", type)
                putJsonObject("generalMsg") {
                    put("nativeUrl", URLEncoder.encode(URLEncoder.encode(url, "UTF-8"), "UTF-8"))
                }
            }.toString())
        }

    @Test fun invitationRequiresBothIdentifiersAndFreshIncomingCard() {
        assertEquals("r-1", findInvite(listOf(invite()), "12", now, emptySet())?.id)
        for (bad in listOf(invite("99", "12"), invite(inviter = "99"),
            invite(time = now - 300001), invite(time = now + 1), invite(type = 1), json("{}"))) {
            assertNull(findInvite(listOf(bad), "12", now, emptySet()))
        }
        assertNull(findInvite(listOf(invite()), "12", now, setOf("r-1")))
    }

    @Test fun roomSendGuard() {
        val members = listOf(Member("a", ""), Member("b", ""))
        val room = Room("r", "1", members)
        assertTrue(room.valid("a", "b"))
        assertFalse(room.valid("a", "c"))
        assertFalse(room.copy(members = members + Member("c", "")).valid("a", "b"))
    }

    @Test fun freshRoomMustMatchTheDisplayedRoomAndBothParticipants() {
        val owner = Binding("c", "role", "12", "34")
        val room = Room("r", "12345", listOf(Member("12", ""), Member("34", "")))
        assertTrue(room.canChat)
        assertTrue(room.copy(members = room.members.reversed()).confirms(room, owner))
        assertFalse(room.copy(id = "other").confirms(room, owner))
        assertFalse(room.copy(chat = "456").confirms(room, owner))
        assertFalse(room.copy(members = room.members.take(1)).confirms(room, owner))
        assertFalse(room.confirms(room, owner.copy(peer = "56")))
        for (bad in listOf("", "0", "-1", "1a", "1".repeat(21))) assertFalse(room.copy(chat = bad).canChat)
    }

    @Test fun echoAndHistoryDoNotDuplicateOrMergeDifferentSpeakers() {
        val pending = Bubble("draft", "a", "hello", now, Delivery.Pending)
        val echo = pending.copy(id = "echo", remote = true, delivery = Delivery.Sent)
        val peer = echo.copy(id = "peer", sender = "b", delivery = Delivery.Received)
        val list = listOf(pending).received(peer, "a").received(echo, "a")
        assertEquals(2, list.size)
        assertTrue(list.contains(echo))
        assertTrue(list.contains(peer))
        assertSame(list, list.received(echo, "a"))
        assertEquals(3, list.received(peer.copy(id = "different"), "a").size)
    }

    @Test fun reconnectDelayIsBounded() {
        assertEquals(2000L, ListenConfig.retry(0))
        assertEquals(ListenConfig.maxDelay, ListenConfig.retry(1000))
    }

    private val owner = Binding("chat", "assistant", "34", "12")
    private val room = Room("room", "7", listOf(Member("12", ""), Member("34", "")))

    @Test fun automaticRequiresExplicitOptInActiveOwnerAndFreshCard() {
        val state = ListenState(peer = "12", binding = owner)
        val invitation = findInvite(listOf(invite()), "12", now, emptySet())!!
        val auto = state.copy(autoAccept = true)
        assertTrue(auto.autoAllows(invitation, now))
        for (no in listOf(state, auto.copy(peer = ""), auto.copy(peer = "56"), auto.copy(stopping = true),
            auto.copy(binding = null), auto.copy(room = room))) assertFalse(no.autoAllows(invitation, now))
        assertFalse(auto.autoAllows(invitation, now + ListenConfig.expiry + 1))
        assertFalse(auto.autoAllows(invitation, now - 1))
        assertFalse(auto.autoAllows(Invite("r", now, "56"), now))
    }

    @Test fun timeoutIdentifiesLastStageAndNetworkErrorsAreRedacted() {
        var t = 0L
        val logs = mutableListOf<String>()
        val trace = ChannelTrace({ t }) { logs.add(it) }
        assertEquals(Reception.Connecting, trace.status)
        trace.step("端口就绪", "云信登录")
        t += ListenConfig.connectTimeout
        trace.failed(channelProblem(ChannelFault("连接超时")))
        assertEquals(Reception.Retry, trace.status)
        assertTrue(logs.last().contains("端口就绪") && logs.last().contains("云信登录") && logs.last().contains("30000ms"))
        assertEquals("DNS 解析失败", channelProblem(java.net.UnknownHostException("secret")))
        assertEquals("网络超时", channelProblem(java.net.SocketTimeoutException("secret")))
        assertFalse(channelProblem(Exception("secret")).contains("secret"))
        val retry = ChannelTrace({ t }) {}
        retry.connected()
        assertEquals(Reception.Live, retry.status)
        retry.failed("断线")
        assertEquals(Reception.Retry, retry.status)
    }

    @Test fun oldCallbacksCannotCrossReconnectStopOrSwitch() {
        val gate = ChannelGate()
        val state = ListenState(binding = owner, room = room)
        val first = gate.advance()
        assertTrue(gate.current(first, owner, room, state))
        val retry = gate.advance()
        assertFalse(gate.current(first, owner, room, state))
        assertFalse(gate.current(retry, owner, room, state.copy(room = room.copy(id = "other"))))
        assertFalse(gate.current(retry, owner, room, state.copy(stopping = true)))
        assertFalse(gate.current(retry, owner, room, state.copy(binding = owner.copy())))
        assertTrue(gate.current(retry, owner, room, state))
    }

    @Test fun historyReplayAndLiveCallbacksUseTheSameIdentity() {
        fun packet(self: Boolean, history: Boolean) = buildJsonObject {
            put("sender", if (self) "nim" else owner.peer)
            put("self", self); put("history", history); put("time", now)
            put("text", "message"); put("id", if (self) "x" else "y")
        }.bubble(owner) { fail(it) }!!
        var rows = listOf(Bubble("p", owner.uid, "message", now, Delivery.Pending))
        for (h in listOf(true, false, true)) for (self in listOf(true,false))
            rows = rows.received(packet(self,h), owner.uid)
        assertEquals(listOf(owner.uid,owner.peer), rows.map { it.sender })
        assertTrue(rows.all { it.remote })
        assertNull(json("{}").bubble(owner) {})
    }

    @Test fun acceptedInvitationDoesNotResurfaceAnOlderRoom() {
        val cards = listOf(invite(time = now - 100, roomId = "old"), invite())
        assertNull(findInvite(cards, "12", now, setOf("r-1")))
    }

    @Test fun missingServerIdDoesNotDuplicateHistoryOrMergeDistinctRemoteIds() {
        val a = Bubble("a", owner.peer, "same", now, Delivery.Received, remote = true)
        val rows = listOf(a)
        assertSame(rows, rows.received(a.copy(id = "fallback", fallbackId = true), owner.uid))
        assertEquals(2, rows.received(a.copy(id = "b"), owner.uid).size)
    }

    @Test fun timelineRecalibratesWithoutResettingRepeatedCommands() {
        val raw = Playback("7", "PLAY", 500, 0, duration = 30000)
        val first = raw.calibrate(null, 1000)
        val second = raw.calibrate(first, 6000)
        assertEquals(6500L, second.position(7000))
        assertEquals(30000L, second.position(50000))
        val pause = Playback("7","PAUSE",1000,1).calibrate(second, 7500)
        assertEquals(1000L, pause.position(10000))
        assertEquals(12000L, pause.pollDelay(10000))
        val seek = Playback("7","PLAY",25000,2).calibrate(pause, 10000)
        assertEquals(26000L, seek.position(11000))
        assertEquals(2000L, seek.pollDelay(11000))
        assertNull(Playback("9","PLAY",null,3).calibrate(seek,12000).position(12500))
    }

    @Test fun lrcTimestampsOffsetRepeatedAndMissing() {
        val lyrics = parseLrc("[offset:100]\n[00:02.5][00:03.05]B\n[00:01.123]A")
        assertEquals(listOf(1023L,2400L,2950L), lyrics.map { it.ms })
        assertEquals("B", lyrics.around(2500L,0,0).single().text)
        assertEquals(3, lyrics.around(2500L,1,1).size)
        assertTrue(lyrics.around(0L,1,1).isEmpty())
        assertTrue(parseLrc("no timeline").isEmpty())
    }

    @Test fun structuredOutputAndSongVersions() {
        val p = ListenPlan(timer = true, wake = true)
        val answer = parseAnswer("""{"action":"reply","messages":["听到了","听到了"],"previousMessages":["很喜欢"],"nextWakeupSeconds":300}""",p,true)
        assertEquals(listOf("听到了"), answer.select(Trigger.Reply,5))
        assertEquals(listOf("很喜欢"), answer.select(Trigger.Song,1))
        assertTrue(answer.select(Trigger.Song,2).isEmpty())
        assertEquals(300, answer.wake)
        assertTrue(parseAnswer("""{"action":"silent","messages":[]}""",p,false).messages.isEmpty())
    }

    @Test fun rejectsRawTextAndInternalControlContent() {
        val p = ListenPlan()
        for (bad in listOf("旁白","（笑）","*nod*","<think>hi","123456789012345678901","[工具]","customTag")) {
            assertThrows(ListenError::class.java) {
                parseAnswer("""{"action":"reply","messages":["ok","$bad"]}""",p,false,listOf("customTag"))
            }
        }
        for (bad in listOf("你好","{}", """{"action":"reply","messages":[1]}""",
            """{"action":"reply","messages":["a"],"nextWakeupSeconds":2}""",
            """{"action":"reply","messages":["a"],"tools":[]}""")) {
            assertThrows(ListenError::class.java) { parseAnswer(bad,p,false) }
        }
    }

    @Test fun contextDefaultsIsolatedAndBounded() {
        val p = ListenPlan()
        assertFalse(p.ai || p.timer || p.greet || p.comment || ToolPreference().enabled)
        assertTrue(p.books.isEmpty() && p.preset.isEmpty() && p.modes.isEmpty() && p.rpMode == "不携带")
        assertEquals(listOf("abc","d"), listOf("old","abc","d").withinBudget(4) { it.length })
        assertTrue(listOf("a","b").extendsPath(listOf("a")))
        assertFalse(listOf("b","a").extendsPath(listOf("a")))
        assertEquals("正文",cleanStory("<thinking>推理</thinking>正文```状态栏```"))
        val record = ListenRecord(p.copy(model="test"),summary="摘要")
        assertEquals(record,Json.decodeFromString<ListenRecord>(Json.encodeToString(ListenRecord.serializer(),record)))
    }

    @Test fun foregroundBeatsQueuedCompanion() = runBlocking {
        val lane = ListenLane()
        val seen = mutableListOf<String>()
        val done = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { lane.secondary { done.await() } }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { lane.secondary { seen.add("queued") } }
        val main = launch(start = CoroutineStart.UNDISPATCHED) { lane.main { seen.add("main") } }
        done.complete(Unit)
        joinAll(job,queued,main)
        assertEquals(listOf("main","queued"), seen)
    }

    @Test fun foregroundPreemptsOnlyProactiveModelCall() = runBlocking {
        val lane = ListenLane()
        val background = launch(start = CoroutineStart.UNDISPATCHED) {
            lane.secondary(proactive = true) { awaitCancellation() }
        }
        withTimeout(3000) { lane.main { assertTrue(background.isCancelled) } }
        background.join()
    }

    @Test fun isolatedAssemblyPreservesRpAndIncludesIncomingExactlyOnce() {
        val model = Model(modelId = "fixture")
        val assistant = Assistant(name = "测试角色", systemPrompt = "RP_PRIVATE")
        val settings = Settings(chatModelId = model.id, providers = listOf(ProviderSetting.OpenAI(models = listOf(model))),
            assistantId = assistant.id, assistants = listOf(assistant))
        val original = "RP_RECENT```STATUS_BLOCK```"
        val chat = Conversation(assistantId = assistant.id, messageNodes = listOf(
            UIMessage.user("RP_OLD"), UIMessage.user("RP_TURN"), UIMessage.assistant(original)
        ).map { MessageNode(messages = listOf(it)) })
        val incoming = RoomLine(false,"INCOMING",1,"12",3000,"id","room","peer","self")
        val e = Moment(Trigger.Reply, Playback("12","PLAY",3000L,0L), emptyList(),listOf(incoming))
        val r = ListenRecord(summary="SUMMARY",history=listOf(incoming))
        val default = assembleRoom(settings,chat,r,e)
        val body = default.messages.joinToString { it.plain() }
        assertFalse(body.contains("RP_"))
        assertTrue(body.contains("SUMMARY"))
        assertEquals(1, Regex("INCOMING").findAll(body).count())
        assertTrue(body.contains("3000"))
        val recent = r.copy(plan=r.plan.copy(rpMode="最近轮次",rpRounds=1,summaryRounds=1))
        val preview = assembleRoom(settings,chat,recent,e).preview()
        assertTrue(preview.contains("RP_TURN") && preview.contains("RP_RECENT"))
        assertFalse(preview.contains("RP_OLD") || preview.contains("RP_PRIVATE"))
        val summary = assembleRoom(settings,chat,recent,null).preview()
        assertFalse(summary.contains("STATUS_BLOCK") || summary.contains("INCOMING"))
        assertTrue(summary.contains("RP_RECENT"))
        assertEquals(original,chat.currentMessages.last().plain())
    }

    @Test fun preparationErrorsAreActionableAndNeverEchoTheResponse() {
        val sample = "private-user-text-123"
        val failures = listOf(
            Exception("context_length_exceeded $sample") to "上下文限制",
            java.net.SocketTimeoutException(sample) to "超时",
            Exception("wrapper", java.net.UnknownHostException(sample)) to "地址",
            Exception("HTTP 403 $sample") to "授权",
            Exception("Failed to get response: 429 $sample") to "限流",
            Exception("HTTP 502 $sample") to "502",
            Exception(sample) to "模型调用"
        )
        failures.forEach { (failure, expected) ->
            val message = summaryFailure(failure, modelStage = true)
            assertTrue(message.contains(expected))
            assertFalse(message.contains(sample))
        }
        assertTrue(summaryFailure(Exception(sample)).contains("尚未调用模型"))
        assertEquals("模型不可用", summaryFailure(ListenError("模型不可用")))
    }

    @Test fun mainAccountMustDifferFromCompanionAndBeCanonical() {
        assertTrue("456".validPeer("123"))
        listOf("", "123", "0", "0012", "+42", "a1", "99999999999999999999").forEach {
            assertFalse(it.validPeer("123"))
        }
        assertFalse("456".validPeer(null))
    }

    @Test fun oldConfigurationsAndChatIsolation() {
        val original = ListenPlan(system = "custom", ai = true)
        val tool = ToolPreference(enabled = true)
        val migrated = migratedPlan(mapOf("empty" to ListenPlan(), "x" to original), tool)
        assertEquals(original, migrated.plan)
        assertEquals(tool, migrated.tool)
        val choices = migratedPlan(mapOf("x" to original, "y" to original.copy(count = 2)), tool)
        assertEquals(2, choices.alternatives.size)
        val v = Visit("c","a",listOf("root","branch"),"r","1","2",100)
        assertTrue(v.belongs(ListenKey("c","a"),v.path+"new"))
        assertFalse(v.belongs(ListenKey("c","b"),v.path))
        assertFalse(v.belongs(ListenKey("other","a"),v.path))
        assertFalse(v.belongs(ListenKey("c","a"),listOf("root")))
    }

    @Test fun visitsHaveIndependentBoundariesAndFreezeOnce() {
        val v = Visit("c","a",emptyList(),"r","1","2",100)
        val timeline = Timeline(v)
        val b = Binding("c","a","1","2")
        assertTrue(v.accepts(b,101))
        assertFalse(v.accepts(b,99))
        val all = (1..100).map { RoomLine(false,"old",100L+it,"s",0,"$it","r","2","1") }
        timeline.messages(all)
        timeline.sample(Playback("s","PLAY",0,100),100,100)
        timeline.sample(Playback("s","PAUSE",500,600),600,600)
        val frozen = timeline.finish("stop",900,900)!!
        assertEquals(500L,frozen.tracks.single().played)
        assertEquals(100,frozen.lines.size)
        assertFalse(frozen.accepts(b,1000))
        assertNull(timeline.finish("second",1000,1000))
        timeline.messages(emptyList())
        assertEquals(frozen,timeline.value)
        val newRoom = Visit("c","a",emptyList(),"r","1","2",1100)
        assertNotEquals(v.id,newRoom.id)
        assertTrue(ListenRecord(history = all).freshRoom().history.isEmpty())
    }

    @Test fun markdownSummaryIsNotAnRpStatusBlock() {
        assertEquals("# 总结\n- 正文",cleanSummary("<think>hidden</think>\n```markdown\n# 总结\n- 正文\n```"))
        assertEquals("",cleanSummary("<thinking>hidden"))
    }
}
