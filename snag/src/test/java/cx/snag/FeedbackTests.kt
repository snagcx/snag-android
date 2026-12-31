package cx.snag

import cx.snag.ui.FeedbackModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FeedbackTests {
    private val env = TestEnv(options = SnagOptions(flushIntervalSeconds = 3600))
    private val models = mutableListOf<FeedbackModel>()

    @After fun tearDown() { models.forEach { it.close() }; env.close() }

    private fun obj(s: String) = SnagJson.parseToJsonElement(s) as JsonObject

    private fun item(id: String, title: String, status: String = "open", votes: Int? = 0, voted: Boolean = false, mine: Boolean = false,
                     day: Int = 1, kind: String = "idea", body: String = "", note: String = "") =
        FeedbackItem(id, kind, title, body, status, note, votes, voted, mine, Instant.parse("2026-12-%02dT10:00:00Z".format(day)))

    private val BOARD = """{"enabled":true,"show_votes":true,"future_field":{"a":[1,2]},
        "ideas":[
          {"id":"fb_1","kind":"idea","title":"Offline lessons","body":"","status":"planned","note":"","votes":12,"voted":false,"mine":false,
           "created_at":"2026-12-01T10:00:00Z","merged_into":null,"tags":["x"]},
          {"id":"fb_2","kind":"idea","title":"Dark mode","body":"For night owls","status":"open","note":"","votes":7,"voted":true,"mine":false,"created_at":"2026-12-05T10:00:00.123456Z"},
          {"id":"fb_3","kind":"idea","title":"Apple Watch app","body":"","status":"pending","note":"","votes":1,"voted":true,"mine":true,"created_at":"2026-12-09T10:00:00Z"},
          {"id":"fb_4","kind":"idea","title":"Widgets","status":"some_new_status","votes":null},
          {"kind":"idea","title":"No id"},
          "not an object"
        ],
        "issues":[
          {"id":"fb_9","kind":"issue","title":"Recording stops early","body":"","status":"fix_coming","note":"Fix coming in 3.2.2","votes":23,"voted":false,"mine":false,"created_at":"2026-12-10T10:00:00Z"}
        ]}"""

    private fun board() = env.api.always("GET /v1/sdk/feedback", env.api.json(200, BOARD))
    private fun model() = FeedbackModel(env.core).also { models += it }
    private fun loaded(): FeedbackModel = model().also { m -> eventually { assertTrue(m.state.value.board != null) } }

    // --- parsing ---------------------------------------------------------------------------------------------

    @Test fun boardParsesAndIgnoresUnknownFields() {
        val b = FeedbackBoard.from(obj(BOARD))
        assertTrue(b.enabled); assertTrue(b.showVotes)
        assertEquals(listOf("fb_1", "fb_2", "fb_3", "fb_4"), b.ideas.map { it.id }) // no id, or not an object → dropped
        val first = b.ideas[0]
        assertEquals("idea", first.kind); assertEquals("Offline lessons", first.title); assertEquals("planned", first.status)
        assertEquals(12, first.votes); assertFalse(first.voted); assertFalse(first.mine)
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), first.createdAt)
        assertEquals("For night owls", b.ideas[1].body)
        assertEquals(Instant.parse("2026-12-05T10:00:00.123456Z"), b.ideas[1].createdAt)
        assertTrue(b.ideas[2].isPending); assertTrue(b.ideas[2].mine)
        // Missing fields get defaults; an unknown status is kept as is and gets no tag.
        val sparse = b.ideas[3]
        assertNull(sparse.votes); assertEquals("", sparse.body); assertEquals("", sparse.note); assertFalse(sparse.voted)
        assertEquals(Instant.EPOCH, sparse.createdAt); assertEquals("some_new_status", sparse.status)
        assertNull(FeedbackLogic.statusLabel(sparse))
        val issue = b.issues.single()
        assertEquals("issue", issue.kind); assertEquals("Fix coming in 3.2.2", issue.note); assertEquals(23, issue.votes)
        assertEquals("Fix coming", FeedbackLogic.statusLabel(issue))
        assertEquals("23 people affected", FeedbackLogic.affected(issue.votes))
        assertEquals("1 person affected", FeedbackLogic.affected(1))
        assertEquals("0 people affected", FeedbackLogic.affected(null))
    }

    @Test fun nullVotesParseWhenCountsAreHidden() {
        val b = FeedbackBoard.from(obj("""{"enabled":true,"show_votes":false,"ideas":[
            {"id":"fb_1","kind":"idea","title":"Offline lessons","status":"open","votes":null,"voted":true,"created_at":"2026-12-01T10:00:00Z"}],
            "issues":[{"id":"fb_9","kind":"issue","title":"Crash","status":"investigating","votes":4}]}"""))
        assertFalse(b.showVotes)
        assertNull(b.ideas.single().votes); assertTrue(b.ideas.single().voted)
        assertEquals(4, b.issues.single().votes) // issues always carry their count
    }

    @Test fun offAndEmptyBoardsParse() {
        val off = FeedbackBoard.from(obj("""{"enabled":false,"show_votes":true,"ideas":[],"issues":[]}"""))
        assertFalse(off.enabled); assertTrue(off.ideas.isEmpty()); assertTrue(off.issues.isEmpty())
        assertFalse(FeedbackBoard.from(obj("{}")).enabled)
        val bare = FeedbackBoard.from(obj("""{"enabled":true}"""))
        assertTrue(bare.enabled); assertTrue(bare.showVotes); assertTrue(bare.ideas.isEmpty())
        // Hidden statuses never show, even if the server sends them.
        val hidden = FeedbackBoard.from(obj("""{"enabled":true,"ideas":[{"id":"a","status":"declined"}],"issues":[{"id":"b","status":"fixed"}]}"""))
        assertTrue(hidden.ideas.isEmpty()); assertTrue(hidden.issues.isEmpty())
    }

    // --- similar ideas ---------------------------------------------------------------------------------------

    @Test fun similarIdeasShareAWordOfFourLetters() {
        val ideas = listOf(item("a", "Offline lessons"), item("b", "Dark mode"), item("c", "Download lessons for offline use"),
            item("d", "Lessons, in Spanish!"), item("e", "More lesson types"), item("f", "Mode for kids"))
        assertEquals(setOf("offline", "lessons"), FeedbackLogic.words("Offline  LESSONS, to go"))
        assertEquals(setOf("café", "über"), FeedbackLogic.words("Café-über a b cd"))
        // Most shared words first, then the board's order; at most three.
        assertEquals(listOf("a", "c", "d"), FeedbackLogic.similar("offline lessons please", ideas).map { it.id })
        assertEquals(listOf("a", "c", "d"), FeedbackLogic.similar("LESSONS", ideas).map { it.id })
        assertEquals(listOf("b", "f"), FeedbackLogic.similar("a dark mode", ideas).map { it.id }) // "dark" and "mode"
        // Whole words only, and never words under four letters.
        assertTrue(FeedbackLogic.similar("less", ideas).isEmpty())
        assertTrue(FeedbackLogic.similar("for use in", ideas).isEmpty())
        assertTrue(FeedbackLogic.similar("", ideas).isEmpty())
        assertTrue(FeedbackLogic.similar("offline", emptyList()).isEmpty())
        assertEquals(1, FeedbackLogic.similar("offline lessons", ideas, limit = 1).size)
    }

    // --- chips and search ------------------------------------------------------------------------------------

    private val IDEAS = listOf(
        item("a", "Offline lessons", "planned", votes = 12, day = 1),
        item("b", "Dark mode", "open", votes = 7, voted = true, day = 5, body = "For night owls"),
        item("c", "Streaks", "shipped", votes = 30, voted = true, day = 2),
        item("d", "Apple Watch app", "in_progress", votes = 9, day = 8),
        item("e", "Family plan", "pending", votes = 1, voted = true, mine = true, day = 9),
        item("f", "Widgets", "open", votes = 20, day = 3),
    )

    private fun ids(f: FeedbackFilter, q: String = "") = FeedbackLogic.ideas(IDEAS, f, q).map { it.id }

    @Test fun topIsNotShippedByVotes() = assertEquals(listOf("e", "f", "a", "d", "b"), ids(FeedbackFilter.TOP)) // own waiting idea first
    @Test fun newIsByDate() = assertEquals(listOf("e", "d", "b", "f", "c", "a"), ids(FeedbackFilter.NEW))
    @Test fun plannedChip() = assertEquals(listOf("a"), ids(FeedbackFilter.PLANNED))
    @Test fun inProgressChip() = assertEquals(listOf("d"), ids(FeedbackFilter.IN_PROGRESS))
    @Test fun shippedChip() = assertEquals(listOf("c"), ids(FeedbackFilter.SHIPPED))
    @Test fun myVotesChip() = assertEquals(listOf("b", "c", "e"), ids(FeedbackFilter.MY_VOTES))

    @Test fun searchNarrowsEveryChip() {
        assertEquals(listOf("a"), ids(FeedbackFilter.TOP, "  LESSON "))
        assertEquals(listOf("b"), ids(FeedbackFilter.NEW, "night")) // the details are searched too
        assertTrue(ids(FeedbackFilter.PLANNED, "dark").isEmpty())
        assertTrue(ids(FeedbackFilter.TOP, "streaks").isEmpty()) // shipped: not in Top
        assertEquals(listOf("c"), ids(FeedbackFilter.SHIPPED, "streaks"))
    }

    @Test fun topKeepsTheServerOrderWhenCountsAreHidden() {
        val hidden = IDEAS.map { it.copy(votes = null) }
        assertEquals(listOf("e", "a", "b", "d", "f"), FeedbackLogic.ideas(hidden, FeedbackFilter.TOP).map { it.id })
    }

    @Test fun labelsAndLimits() {
        assertEquals(listOf("Top", "New", "Planned", "In progress", "Shipped", "My votes"), FeedbackFilter.entries.map { it.label })
        assertEquals(listOf("Ideas", "Problems"), FeedbackModel.Tab.entries.map { it.label })
        assertEquals("Waiting for review", FeedbackLogic.statusLabel(IDEAS[4]))
        assertNull(FeedbackLogic.statusLabel(IDEAS[1])) // an open idea has no tag
        assertFalse(FeedbackLogic.titleOk("abcd")); assertTrue(FeedbackLogic.titleOk(" abcde ")); assertFalse(FeedbackLogic.titleOk("a".repeat(141)))
        assertFalse(FeedbackLogic.reportOk("too short")); assertTrue(FeedbackLogic.reportOk("long enough")); assertFalse(FeedbackLogic.reportOk("a".repeat(4001)))
    }

    // --- the four calls ---------------------------------------------------------------------------------------

    @Test fun fetchesTheBoardAsTheUser() {
        board()
        val b = block { env.core.feedback.board() }
        assertTrue(b.enabled); assertEquals(4, b.ideas.size)
        val call = env.api.calls("GET /v1/sdk/feedback").single()
        assertEquals("pk_test_abcdefghijkl", call.headers["X-Snag-App-Key"])
        assertEquals("tok_1", call.token)
    }

    @Test fun feedbackOffIsABoardNotAnError() {
        env.api.enqueue("GET /v1/sdk/feedback", env.api.error(404, "feedback_off"))
        assertFalse(block { env.core.feedback.board() }.enabled)
    }

    @Test fun submitsAnIdea() {
        env.api.enqueue("POST /v1/sdk/feedback/ideas", env.api.json(201, """{"id":"fb_7","kind":"idea","title":"Sleep timer","body":"Stop after 20 min",
            "status":"pending","note":"","votes":1,"voted":true,"mine":true,"created_at":"2026-12-31T10:00:00Z","extra":true}"""))
        val made = block { env.core.feedback.submitIdea("  Sleep timer ", " Stop after 20 min ") }
        assertEquals("fb_7", made.id); assertTrue(made.isPending); assertTrue(made.voted); assertEquals(1, made.votes)
        val call = env.api.calls("POST /v1/sdk/feedback/ideas").single()
        assertEquals(obj("""{"title":"Sleep timer","body":"Stop after 20 min"}"""), call.json)
        assertEquals("tok_1", call.token)
        // No details: the optional field is left out.
        env.api.enqueue("POST /v1/sdk/feedback/ideas", env.api.json(201, """{"id":"fb_8","status":"open"}"""))
        block { env.core.feedback.submitIdea("Sleep timer", "  ") }
        assertEquals(obj("""{"title":"Sleep timer"}"""), env.api.calls("POST /v1/sdk/feedback/ideas").last().json)
    }

    @Test fun votesAndUnvotes() {
        env.api.enqueue("POST /v1/sdk/feedback/fb_1/vote", env.api.json(200, """{"id":"fb_1","votes":13,"voted":true}"""))
        env.api.enqueue("DELETE /v1/sdk/feedback/fb_1/vote", env.api.json(200, """{"id":"fb_1","votes":null,"voted":false,"x":1}"""))
        assertEquals(FeedbackVote("fb_1", 13, true), block { env.core.feedback.vote("fb_1", true) })
        assertEquals(FeedbackVote("fb_1", null, false), block { env.core.feedback.vote("fb_1", false) })
        assertEquals("tok_1", env.api.calls("POST /v1/sdk/feedback/fb_1/vote").single().token)
        assertEquals(1, env.api.calls("DELETE /v1/sdk/feedback/fb_1/vote").size)
        // An id is one path segment, whatever it contains.
        env.api.handler = { r -> if (r.method == "POST" && "/vote" in r.path) env.api.json(200, """{"votes":1,"voted":true}""") else null }
        assertEquals(FeedbackVote("a/b c", 1, true), block { env.core.feedback.vote("a/b c", true) })
        assertEquals("/v1/sdk/feedback/a%2Fb%20c/vote", env.api.requests.last().path)
    }

    @Test fun reportsAProblem() {
        env.api.enqueue("POST /v1/sdk/feedback/problems", env.api.json(201, """{"conversation_id":"conv_5","more":1}"""))
        val context = FeedbackContext("3.2.1", "Android 15", "Google Pixel 8", "Lesson", "en-US")
        val id = block { env.core.feedback.reportProblem(" The recording stops early ", listOf("att_1"), "c1d2", context) }
        assertEquals("conv_5", id)
        val call = env.api.calls("POST /v1/sdk/feedback/problems").single()
        assertEquals(obj("""{"body":"The recording stops early","attachment_ids":["att_1"],"client_id":"c1d2",
            "context":{"app_version":"3.2.1","os":"Android 15","device":"Google Pixel 8","screen":"Lesson","locale":"en-US"}}"""), call.json)
        assertEquals("tok_1", call.token)
    }

    @Test fun contextComesFromTheDeviceAndLeavesOutWhatIsUnknown() {
        val device = buildJsonObject { put("model", "Google Pixel 8"); put("os_version", "Android 15"); put("locale", "en-US"); put("app_version", "3.2.1 (45)") }
        val c = FeedbackContext.from("3.2.1", device)
        assertEquals(FeedbackContext("3.2.1", "Android 15", "Google Pixel 8", "", "en-US"), c)
        assertEquals(obj("""{"app_version":"3.2.1","os":"Android 15","device":"Google Pixel 8","locale":"en-US"}"""), c.json())
        assertEquals(listOf("App version" to "3.2.1", "OS" to "Android 15", "Device" to "Google Pixel 8"), c.lines())
        assertEquals(listOf("Screen" to "Lesson"), FeedbackContext("", "", "", "Lesson", "").lines())
        // The test core knows only the app version.
        assertEquals(obj("""{"app_version":"2.4.0"}"""), env.core.feedback.context().json())
    }

    // --- screen logic -----------------------------------------------------------------------------------------

    @Test fun modelLoadsTheBoard() {
        board()
        val m = loaded()
        val s = m.state.value
        assertFalse(s.loading); assertNull(s.loadError)
        assertEquals(FeedbackModel.Page.BOARD, s.page); assertEquals(FeedbackModel.Tab.IDEAS, s.tab); assertEquals(FeedbackFilter.TOP, s.filter)
        assertEquals(listOf("fb_3", "fb_1", "fb_2", "fb_4"), s.ideas.map { it.id }) // own waiting idea first
        m.selectFilter(FeedbackFilter.MY_VOTES)
        assertEquals(listOf("fb_2", "fb_3"), m.state.value.ideas.map { it.id })
        m.search("watch")
        assertEquals(listOf("fb_3"), m.state.value.ideas.map { it.id })
        m.selectTab(FeedbackModel.Tab.PROBLEMS)
        assertEquals(listOf("fb_9"), m.state.value.issues.map { it.id })
    }

    @Test fun modelShowsALoadErrorAndRetries() {
        env.api.enqueue("GET /v1/sdk/feedback", env.api.error(500, "server_error"))
        val m = model()
        eventually { assertEquals("Couldn’t load feedback. Please try again.", m.state.value.loadError) }
        assertNull(m.state.value.board)
        board()
        m.load()
        eventually { assertEquals(4, m.state.value.ideas.size) }
        assertNull(m.state.value.loadError)
    }

    @Test fun voteShowsAtOnceThenTakesTheServersCount() {
        board()
        val m = loaded()
        env.api.enqueue("POST /v1/sdk/feedback/fb_1/vote", env.api.json(200, """{"id":"fb_1","votes":15,"voted":true}""").setBodyDelay(400, TimeUnit.MILLISECONDS))
        m.toggleVote("fb_1")
        // Before the server answers.
        val now = m.state.value.board!!.find("fb_1")!!
        assertTrue(now.voted); assertEquals(13, now.votes); assertEquals(setOf("fb_1"), m.state.value.voting)
        m.toggleVote("fb_1") // a second tap while the first is on its way is ignored
        eventually { assertTrue(m.state.value.voting.isEmpty()) }
        val after = m.state.value.board!!.find("fb_1")!!
        assertTrue(after.voted); assertEquals(15, after.votes)
        assertEquals(1, env.api.calls("POST /v1/sdk/feedback/fb_1/vote").size)
        assertEquals(0, env.api.calls("DELETE /v1/sdk/feedback/fb_1/vote").size)
    }

    @Test fun failedVoteGoesBackToWhatItWas() {
        board()
        val m = loaded()
        env.api.enqueue("POST /v1/sdk/feedback/fb_1/vote", env.api.error(404, "not_found").setBodyDelay(300, TimeUnit.MILLISECONDS))
        m.toggleVote("fb_1")
        assertTrue(m.state.value.board!!.find("fb_1")!!.voted)
        eventually { assertEquals("Couldn’t save your vote. Please try again.", m.state.value.voteError) }
        val back = m.state.value.board!!.find("fb_1")!!
        assertFalse(back.voted); assertEquals(12, back.votes); assertTrue(m.state.value.voting.isEmpty())

        // Taking a vote back that fails: voted again, with the count it had.
        env.api.enqueue("DELETE /v1/sdk/feedback/fb_2/vote", env.api.error(500, "server_error").setBodyDelay(300, TimeUnit.MILLISECONDS))
        m.toggleVote("fb_2")
        val optimistic = m.state.value.board!!.find("fb_2")!!
        assertFalse(optimistic.voted); assertEquals(6, optimistic.votes); assertNull(m.state.value.voteError)
        eventually { assertTrue(m.state.value.voting.isEmpty()) }
        val restored = m.state.value.board!!.find("fb_2")!!
        assertTrue(restored.voted); assertEquals(7, restored.votes)
    }

    @Test fun iHaveThisTooVotesOnTheIssue() {
        board()
        val m = loaded()
        env.api.enqueue("POST /v1/sdk/feedback/fb_9/vote", env.api.json(200, """{"id":"fb_9","votes":24,"voted":true}"""))
        m.toggleVote("fb_9")
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/feedback/fb_9/vote").size); assertTrue(m.state.value.voting.isEmpty()) }
        val issue = m.state.value.issues.single()
        assertTrue(issue.voted); assertEquals(24, issue.votes)
    }

    @Test fun hiddenCountsStayHiddenAfterAVote() {
        env.api.always("GET /v1/sdk/feedback", env.api.json(200, """{"enabled":true,"show_votes":false,
            "ideas":[{"id":"fb_1","title":"Offline lessons","status":"open","votes":null,"voted":false}],"issues":[]}"""))
        val m = loaded()
        env.api.enqueue("POST /v1/sdk/feedback/fb_1/vote", env.api.json(200, """{"id":"fb_1","votes":null,"voted":true}"""))
        m.toggleVote("fb_1")
        assertNull(m.state.value.board!!.find("fb_1")!!.votes)
        eventually { assertTrue(m.state.value.voting.isEmpty()) }
        val idea = m.state.value.board!!.find("fb_1")!!
        assertTrue(idea.voted); assertNull(idea.votes)
    }

    @Test fun suggestFormOffersExistingIdeasAndVotesForOne() {
        board()
        val m = loaded()
        m.openSuggest()
        assertEquals(FeedbackModel.Page.SUGGEST, m.state.value.page)
        m.titleChanged("Lessons without internet (offline)")
        assertEquals(listOf("fb_1"), m.state.value.similar.map { it.id })
        env.api.enqueue("POST /v1/sdk/feedback/fb_1/vote", env.api.json(200, """{"id":"fb_1","votes":13,"voted":true}"""))
        m.voteInstead("fb_1")
        eventually { assertEquals(1, env.api.calls("POST /v1/sdk/feedback/fb_1/vote").size); assertTrue(m.state.value.voting.isEmpty()) }
        assertTrue(m.state.value.similar.single().voted)
        m.voteInstead("fb_1") // already voted: tapping again never takes the vote back
        Thread.sleep(150)
        assertEquals(0, env.api.calls("DELETE /v1/sdk/feedback/fb_1/vote").size)
        assertTrue(m.back()); assertEquals(FeedbackModel.Page.BOARD, m.state.value.page); assertFalse(m.back())
    }

    @Test fun sendingAnIdeaAddsItAndSaysItWaitsForReview() {
        board()
        val m = loaded()
        m.openSuggest()
        m.submitIdea("abc", "") // too short: nothing is sent
        env.api.enqueue("POST /v1/sdk/feedback/ideas", env.api.json(201, """{"id":"fb_7","kind":"idea","title":"Sleep timer","body":"",
            "status":"pending","note":"","votes":1,"voted":true,"mine":true,"created_at":"2026-12-31T10:00:00Z"}"""))
        m.submitIdea("Sleep timer", "")
        eventually { assertEquals(FeedbackModel.Page.SUGGEST_SENT, m.state.value.page) }
        assertEquals("Sent. It appears for everyone once it is reviewed.", m.state.value.sentMessage)
        assertEquals(1, env.api.calls("POST /v1/sdk/feedback/ideas").size)
        m.back()
        m.selectFilter(FeedbackFilter.NEW)
        val mine = m.state.value.ideas.first()
        assertEquals("fb_7", mine.id); assertTrue(mine.isPending); assertTrue(mine.mine)

        // No approval needed: it is already open.
        env.api.enqueue("POST /v1/sdk/feedback/ideas", env.api.json(201, """{"id":"fb_8","title":"Lock screen controls","status":"open","votes":1,"voted":true,"mine":true}"""))
        m.openSuggest()
        m.submitIdea("Lock screen controls", "")
        eventually { assertEquals("Sent.", m.state.value.sentMessage) }
    }

    @Test fun tooManyPendingIdeasIsExplained() {
        board()
        val m = loaded()
        m.openSuggest()
        env.api.enqueue("POST /v1/sdk/feedback/ideas", env.api.error(429, "too_many_pending"))
        m.submitIdea("Sleep timer", "")
        eventually { assertEquals("You already have 5 ideas waiting for review. Try again once they are reviewed.", m.state.value.sendError) }
        assertEquals(FeedbackModel.Page.SUGGEST, m.state.value.page); assertFalse(m.state.value.sending)
    }

    @Test fun reportUploadsTheScreenshotFirstAndRetriesAsTheSameReport() {
        board()
        val m = loaded()
        m.openReport()
        m.reportProblem("too short") // under 10 characters: nothing is sent
        val shot = DraftAttachment(byteArrayOf(1, 2, 3), "photo-1.jpg", "image/jpeg")
        env.api.enqueue("POST /v1/sdk/attachments", env.api.json(201, """{"id":"att_1","filename":"photo-1.jpg","content_type":"image/jpeg","size":3,"url":"https://x"}"""))
        env.api.enqueue("POST /v1/sdk/feedback/problems", env.api.error(500, "server_error"), env.api.json(201, """{"conversation_id":"conv_5"}"""))
        m.reportProblem("The recording stops after a minute", shot)
        eventually { assertEquals("Couldn’t send. Please try again.", m.state.value.sendError) }
        assertEquals(FeedbackModel.Page.REPORT, m.state.value.page)
        m.reportProblem("The recording stops after a minute", shot)
        eventually { assertEquals(FeedbackModel.Page.REPORT_SENT, m.state.value.page) }
        assertEquals("Report sent. We'll reply in Messages.", m.state.value.sentMessage)

        val upload = env.api.calls("POST /v1/sdk/attachments").single() // uploaded once, with the upload chat uses
        assertTrue(upload.headers["Content-Type"]!!.startsWith("multipart/form-data"))
        val sent = env.api.calls("POST /v1/sdk/feedback/problems")
        assertEquals(2, sent.size)
        val body = sent[1].json!!
        assertEquals("The recording stops after a minute", body["body"]!!.jsonPrimitive.content)
        assertEquals(listOf("att_1"), body["attachment_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("2.4.0", body["context"]!!.jsonObject["app_version"]!!.jsonPrimitive.content)
        val clientId = body["client_id"]!!.jsonPrimitive.content
        assertEquals(36, clientId.length)
        assertEquals(clientId, sent[0].json!!["client_id"]!!.jsonPrimitive.content) // the retry is the same report
        assertTrue(env.api.requests.indexOf(upload) < env.api.requests.indexOf(sent[0]))

        // A different report gets its own id, and no attachment unless one is picked.
        env.api.enqueue("POST /v1/sdk/feedback/problems", env.api.json(201, """{"conversation_id":"conv_6"}"""))
        m.back(); m.openReport()
        m.reportProblem("Another thing is broken too")
        eventually { assertEquals(3, env.api.calls("POST /v1/sdk/feedback/problems").size); assertEquals(FeedbackModel.Page.REPORT_SENT, m.state.value.page) }
        val other = env.api.calls("POST /v1/sdk/feedback/problems").last().json!!
        assertNotEquals(clientId, other["client_id"]!!.jsonPrimitive.content)
        assertTrue(other["attachment_ids"]!!.jsonArray.isEmpty())
    }

    // --- identity ---------------------------------------------------------------------------------------------

    /** A vote still waiting for its turn when the user signs out is not sent as the next user. */
    @Test fun aVoteIsNeverSentAsTheNextUser() {
        board()
        val m = loaded()
        val g = env.core.session.generation
        env.core.logout(null)
        eventually { assertNotEquals(g, env.core.session.generation) }
        val failed = runCatching { block { env.core.feedback.vote("fb_1", true, g) } }
        assertTrue(failed.isFailure)
        assertEquals(0, env.api.calls("POST /v1/sdk/feedback/fb_1/vote").size)
        // The screen starts over for the new user.
        eventually { assertTrue(env.api.calls("GET /v1/sdk/feedback").size >= 2); assertTrue(m.state.value.board != null) }
        assertNotEquals("tok_1", env.api.calls("GET /v1/sdk/feedback").last().token)
    }

    // --- presentFeedback and the messenger entry ------------------------------------------------------------------

    @Test fun presentDoesNothingWhenFeedbackIsOff() {
        env.api.always("GET /v1/sdk/feedback", env.api.json(200, """{"enabled":false,"show_votes":true,"ideas":[],"issues":[]}"""))
        val shown = AtomicInteger()
        env.core.feedback.present { shown.incrementAndGet() }
        eventually { assertEquals(1, env.api.calls("GET /v1/sdk/feedback").size) }
        Thread.sleep(200)
        assertEquals(0, shown.get())
        assertNull(env.core.feedback.takeFetched(env.core.session.generation))
    }

    @Test fun presentShowsOnceAndHandsTheBoardToTheScreen() {
        env.api.always("GET /v1/sdk/feedback", env.api.json(200, BOARD).setBodyDelay(200, TimeUnit.MILLISECONDS))
        val shown = AtomicInteger()
        env.core.feedback.present { shown.incrementAndGet() }
        env.core.feedback.present { shown.incrementAndGet() } // a double tap
        eventually { assertEquals(1, shown.get()) }
        Thread.sleep(300)
        assertEquals(1, shown.get())
        assertEquals(1, env.api.calls("GET /v1/sdk/feedback").size)
        assertNull(env.core.feedback.takeFetched(env.core.session.generation + 1)) // fetched for another identity: not used
    }

    @Test fun presentedScreenStartsWithTheFetchedBoard() {
        board()
        val shown = AtomicInteger()
        env.core.feedback.present { shown.incrementAndGet() }
        eventually { assertEquals(1, shown.get()) }
        val fetched = env.core.feedback.takeFetched(env.core.session.generation)!!
        assertNull(env.core.feedback.takeFetched(env.core.session.generation)) // handed over once
        val m = FeedbackModel(env.core, fetched).also { models += it }
        assertFalse(m.state.value.loading); assertEquals(4, m.state.value.ideas.size)
        Thread.sleep(150)
        assertEquals(1, env.api.calls("GET /v1/sdk/feedback").size) // no second fetch
    }

    @Test fun presentDoesNothingWhenTheBoardCannotBeFetchedAndWasNeverOn() {
        env.api.always("GET /v1/sdk/feedback", env.api.error(500, "server_error"))
        val shown = AtomicInteger()
        env.core.feedback.present { shown.incrementAndGet() }
        eventually { assertEquals(1, env.api.calls("GET /v1/sdk/feedback").size) }
        Thread.sleep(200)
        assertEquals(0, shown.get())
    }

    @Test fun enabledIsFetchedLazilyAndRemembered() {
        board()
        env.core.start(foreground = true)
        eventually { assertTrue(env.api.calls("POST /v1/sdk/session").isNotEmpty()) }
        Thread.sleep(300)
        assertEquals(0, env.api.calls("GET /v1/sdk/feedback").size) // nothing at SDK start
        assertTrue(block { env.core.feedback.isEnabled() })
        assertTrue(block { env.core.feedback.isEnabled() })
        assertEquals(1, env.api.calls("GET /v1/sdk/feedback").size)
        // Asked again once the answer is old.
        val now = System.currentTimeMillis()
        env.core.api.clock = { now + FeedbackManager.ENABLED_TTL_MS + 1 }
        env.api.always("GET /v1/sdk/feedback", env.api.json(200, """{"enabled":false}"""))
        assertFalse(block { env.core.feedback.isEnabled() })
        assertEquals(2, env.api.calls("GET /v1/sdk/feedback").size)
    }

    @Test fun enabledIsFalseWhenItCannotBeFetched() {
        env.api.always("GET /v1/sdk/feedback", env.api.error(500, "server_error"))
        assertFalse(block { env.core.feedback.isEnabled() })
    }
}
