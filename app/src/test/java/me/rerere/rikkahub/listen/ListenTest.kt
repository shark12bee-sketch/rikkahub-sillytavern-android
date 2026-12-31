package me.rerere.rikkahub.listen

import java.net.URLEncoder
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ListenTest {
    private val now = 1_000_000L
    private fun invite(sender: String = "12", inviter: String = sender, time: Long = now, type: Int = 23) =
        buildJsonObject {
            put("time", time)
            putJsonObject("fromUser") { put("userId", sender) }
            val url = "orpheus://listenTogether?roomId=r-1&inviterId=" + inviter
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
}
