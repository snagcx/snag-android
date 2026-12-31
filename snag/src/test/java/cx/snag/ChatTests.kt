package cx.snag

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTests {
    private val env = TestEnv()
    @After fun tearDown() = env.close()

    private fun msgJson(id: String, body: String, author: String = "user", clientId: String = "", conv: String = "conv_1",
                        at: String = "2026-11-23T10:00:00.123456Z") =
        """{"id":"$id","conversation_id":"$conv","author":{"type":"$author","id":null,"name":"Ana","avatar_url":""},"kind":"text","body":"$body",
           "payload":{},"attachments":[],"client_id":"$clientId","read_by_user_at":null,"read_by_agent_at":null,"created_at":"$at"}"""
    private fun convJson(id: String = "conv_1", unread: Int = 0) =
        """{"id":"$id","subject":"","status":"open","last_message_at":"2026-11-23T10:00:00Z","last_message_preview":"hi","last_message_author":"agent","unread_count":$unread,"csat_rating":null,"created_at":"2026-11-23T09:00:00Z"}"""

    private fun clientIdOfLastSend(route: String) = env.api.calls(route).last().json!!["client_id"]!!.jsonPrimitive.content

    @Test fun newConversationSendReplacesPendingWithConfirmed() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, null)
        assertTrue(store.state.value.isNew)
        store.setDraft("Hello there")
        // The POST response's message has a different client id, so only the realtime echo (below) confirms the pending send.
        env.api.always("POST /v1/sdk/conversations", env.api.json(201, """${convJson().dropLast(1)},"message":${msgJson("msg_1", "Hello there", clientId = "x")}}"""))
        store.send()
        assertEquals("", store.draft.value)
        eventually { assertTrue(env.api.calls("POST /v1/sdk/conversations").isNotEmpty()) }
        val cid = clientIdOfLastSend("POST /v1/sdk/conversations")
        // The server confirms it over realtime too (echo carries the real client id) → the pending item goes away.
        env.core.realtime.inject(SnagRealtimeEvent.MessageCreated(SnagMessage.from(SnagJson.parseToJsonElement(msgJson("msg_1", "Hello there", clientId = cid)) as JsonObject)))
        eventually {
            val s = store.state.value
            assertEquals("conv_1", s.conversationId)
            assertEquals(1, s.items.size)
            assertTrue(s.items.single() is ChatItem.Message)
        }
        assertEquals("Hello there", env.api.calls("POST /v1/sdk/conversations").last().json!!["body"]!!.jsonPrimitive.content)
    }

    @Test fun failedSendCanBeRetriedWithSameClientId() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, "conv_1")
        env.api.enqueue("POST /v1/sdk/conversations/conv_1/messages", env.api.error(503, "down"))
        store.setDraft("ping")
        store.send()
        eventually { assertTrue((store.state.value.items.single() as ChatItem.Pending).pending.state is PendingMessage.State.Failed) }
        val cid = (store.state.value.items.single() as ChatItem.Pending).pending.id
        env.api.enqueue("POST /v1/sdk/conversations/conv_1/messages", env.api.json(201, msgJson("msg_2", "ping", clientId = cid)))
        store.retry(cid)
        eventually { assertTrue(store.state.value.items.single() is ChatItem.Message) }
        assertEquals(setOf(cid), env.api.calls("POST /v1/sdk/conversations/conv_1/messages").map { it.json!!["client_id"]!!.jsonPrimitive.content }.toSet())
    }

    @Test fun realtimeEchoBeforeResponseDoesNotDuplicate() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, "conv_1")
        env.api.enqueue("POST /v1/sdk/conversations/conv_1/messages", env.api.json(201, msgJson("msg_3", "echo", clientId = "CID")).setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        store.setDraft("echo")
        store.send()
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/conversations/conv_1/messages").size) }
        val cid = clientIdOfLastSend("POST /v1/sdk/conversations/conv_1/messages")
        env.core.realtime.inject(SnagRealtimeEvent.MessageCreated(SnagMessage.from(SnagJson.parseToJsonElement(msgJson("msg_3", "echo", clientId = cid)) as JsonObject)))
        Thread.sleep(500)
        val items = store.state.value.items
        assertEquals(1, items.size)
        assertEquals("echo", (items.single() as ChatItem.Message).message.body)
    }

    @Test fun realtimeTypingAgentMessageAndReadReceipt() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, "conv_1")
        store.setVisible(true)
        // The store starts listening on a background thread: repeat until it has (an event before that is missed).
        eventually {
            env.core.realtime.inject(SnagRealtimeEvent.Typing("conv_1", true, "Ana"))
            assertEquals("Ana", store.state.value.agentTyping)
        }
        env.core.realtime.inject(SnagRealtimeEvent.Typing("conv_other", true, "Bo"))
        env.core.realtime.inject(SnagRealtimeEvent.MessageCreated(SnagMessage.from(SnagJson.parseToJsonElement(msgJson("msg_9", "Hi!", author = "agent")) as JsonObject)))
        eventually {
            assertNull(store.state.value.agentTyping)
            assertEquals(1, store.state.value.items.size)
            assertEquals(1, env.api.calls("POST /v1/sdk/conversations/conv_1/read").size)
        }
        env.core.realtime.inject(SnagRealtimeEvent.ConversationRead("conv_1", null))
        eventually { assertNotNull(store.state.value.readByAgentAt) }
    }

    private fun push(json: String) = SnagNotification.from(SnagJson.parseToJsonElement(json) as JsonObject)

    /** A reply to the thread on screen isn't also shown as a notification; the thread is loaded again instead. */
    @Test fun aReplyToTheConversationOnScreenIsNotShownAsANotification() {
        block { env.core.openSession() }
        val reply = push("""{"type":"reply","conversation_id":"conv_1","message_id":"msg_2"}""")
        assertFalse(env.core.showsInOpenConversation(reply)) // nothing open
        val store = ConversationStore(env.core, "conv_1")
        store.setVisible(true)
        val before = env.api.calls("GET /v1/sdk/conversations/conv_1/messages").size
        assertTrue(env.core.showsInOpenConversation(reply))
        eventually { assertEquals(before + 1, env.api.calls("GET /v1/sdk/conversations/conv_1/messages").size) }
        // Another conversation's reply, and a campaign push, are shown as usual.
        assertFalse(env.core.showsInOpenConversation(push("""{"type":"reply","conversation_id":"conv_2"}""")))
        assertFalse(env.core.showsInOpenConversation(push("""{"type":"broadcast","conversation_id":"conv_1"}""")))
        assertFalse(env.core.showsInOpenConversation(push("""{"type":"reply"}""")))
        // Covered by another screen, or closed: shown again.
        store.setVisible(false)
        assertFalse(env.core.showsInOpenConversation(reply))
        store.setVisible(true)
        store.close()
        assertFalse(env.core.showsInOpenConversation(reply))
    }

    @Test fun attachmentUploadsMultipartThenSendsId() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, "conv_1")
        env.api.enqueue("POST /v1/sdk/attachments", env.api.json(201, """{"id":"att_1","filename":"p.jpg","content_type":"image/jpeg","size":3,"url":"https://x"}"""))
        store.send(DraftAttachment(byteArrayOf(1, 2, 3), "p.jpg", "image/jpeg"))
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/conversations/conv_1/messages").size) }
        val up = env.api.calls("POST /v1/sdk/attachments").single()
        assertTrue(up.headers["Content-Type"]!!.startsWith("multipart/form-data; boundary="))
        assertTrue(up.body.contains("name=\"file\"; filename=\"p.jpg\""))
        val ids = env.api.calls("POST /v1/sdk/conversations/conv_1/messages").single().json!!["attachment_ids"] as JsonArray
        assertEquals(listOf("att_1"), ids.map { it.jsonPrimitive.content })
    }

    @Test fun messengerRefreshSumsUnreadAndExposesSettings() {
        block { env.core.openSession() }
        env.api.always("GET /v1/sdk/conversations", env.api.json(200, """{"data":[${convJson("conv_1", 1)},${convJson("conv_2", 1)}],"next_cursor":null}"""))
        val store = MessengerStore(env.core)
        store.refresh()
        eventually {
            assertEquals(2, store.state.value.conversations.size)
            assertEquals(2, env.core.unread)
            assertEquals("Stillwater", store.state.value.settings.teamName)
        }
    }

    @Test fun aiMessageSourcesAndCsat() {
        val m = SnagMessage.from(SnagJson.parseToJsonElement("""{"id":"m","conversation_id":"conv_1","author":{"type":"ai","name":"Snag AI"},"kind":"text","body":"See this",
            "payload":{"sources":[{"type":"article","id":"art_1","title":"Refunds"},{"type":"web","id":"x","title":"skip"}]},"attachments":[],"created_at":"2026-11-23T10:00:00Z"}""") as JsonObject)
        assertEquals(SnagAuthorType.AI, m.author.type)
        assertEquals(listOf("Refunds"), m.sources.map { it.title })
        block { env.core.openSession() }
        val store = ConversationStore(env.core, "conv_1")
        var done: Result<Unit>? = null
        store.rate(5) { done = it }
        eventually { assertNotNull(done) }
        assertEquals("5", env.api.calls("POST /v1/sdk/conversations/conv_1/csat").single().json!!["rating"]!!.jsonPrimitive.content)
    }

    /** A page of older messages that arrives after a logout belonged to the previous user. */
    @Test fun olderMessagesThatArriveAfterAUserChangeAreDropped() {
        block { env.core.openSession() }
        val page = """{"data":[${msgJson("msg_5", "five")}],"has_more":true}"""
        env.api.enqueue("GET /v1/sdk/conversations/conv_1/messages", env.api.json(200, page))
        val store = ConversationStore(env.core, "conv_1")
        store.load()
        eventually { assertEquals(1, store.state.value.items.size) }
        val older = """{"data":[${msgJson("msg_1", "one", at = "2026-11-22T10:00:00.000000Z")}],"has_more":false}"""
        env.api.enqueue("GET /v1/sdk/conversations/conv_1/messages", env.api.json(200, older).setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        store.loadOlder()
        eventually { assertEquals(2, env.api.calls("GET /v1/sdk/conversations/conv_1/messages").size) }
        env.core.retireIdentity()
        eventually { assertTrue(store.state.value.isNew) }
        Thread.sleep(600) // the page lands
        assertTrue(store.state.value.items.isEmpty())
        assertNull(store.state.value.error)
        store.close()
    }

    @Test fun realtimeFramesWithoutTheirIdsAreIgnored() {
        fun parse(type: String, data: String) = SnagRealtimeEvent.parse(type, SnagJson.parseToJsonElement(data) as JsonObject)
        assertNull(parse("message.created", """{"body":"hi"}"""))
        assertNull(parse("message.created", """{"id":"msg_1","body":"hi"}"""))
        assertNull(parse("conversation.updated", """{"subject":"x"}"""))
        assertNull(parse("conversation.read", """{"at":"2026-11-23T10:00:00Z"}"""))
        assertNull(parse("typing", """{"typing":true,"conversation_id":""}"""))
        assertNotNull(parse("message.created", msgJson("msg_1", "hi")))
        assertNotNull(parse("conversation.updated", convJson()))
        assertEquals(SnagRealtimeEvent.Typing("conv_1", true, "Ana"), parse("typing", """{"conversation_id":"conv_1","typing":true,"author":{"name":"Ana"}}"""))
        assertEquals(SnagRealtimeEvent.Ready, parse("ready", "{}"))
    }

    @Test fun missingConversationSetsErrorInsteadOfThrowing() {
        block { env.core.openSession() }
        env.api.always("GET /v1/sdk/conversations/conv_gone", env.api.error(404, "not_found"))
        val store = ConversationStore(env.core, "conv_gone")
        store.load()
        eventually { assertNotNull(store.state.value.error) }
        assertTrue(!store.state.value.isLoading)
    }

    /** A message still on its way out (here: its attachment is uploading) when the user signs out is not posted as the next user. */
    @Test fun aMessageInFlightAtLogoutIsNotPostedAsTheNextUser() {
        block { env.core.openSession() }
        val store = ConversationStore(env.core, null)
        env.api.enqueue("POST /v1/sdk/attachments", env.api.json(201, """{"id":"att_1","filename":"p.jpg","content_type":"image/jpeg","size":3,"url":"https://x"}""")
            .setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        store.setDraft("for the old user only")
        store.send(DraftAttachment(byteArrayOf(1, 2, 3), "p.jpg", "image/jpeg"))
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/attachments").size) }
        env.core.retireIdentity()
        Thread.sleep(800) // the upload finishes
        assertTrue(env.api.calls("POST /v1/sdk/conversations").isEmpty())
        assertTrue(store.state.value.items.isEmpty())
        store.close()
    }
}
