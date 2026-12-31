package cx.snag.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTests {
    private fun ids(nav: SnagNavigator) = nav.stack.map { if (it is Screen.Conversation) it.id ?: "new" else it::class.simpleName }

    /** A reply notification tapped while the messenger is open goes to that thread in the same messenger. */
    @Test
    fun openingAConversationInAnOpenMessenger() {
        val nav = SnagNavigator.messenger(null, false)
        nav.open("conv_1", false)
        assertEquals(listOf("Home", "conv_1"), ids(nav))
        nav.open("conv_1", false) // already there: not stacked twice
        assertEquals(listOf("Home", "conv_1"), ids(nav))
        nav.open("conv_2", false)
        assertEquals(listOf("Home", "conv_1", "conv_2"), ids(nav))
        nav.open("conv_1", false) // further down: go back to it instead of adding a copy
        assertEquals(listOf("Home", "conv_1"), ids(nav))
    }

    @Test
    fun openingTheMessengerAgainLeavesItWhereItIs() {
        val nav = SnagNavigator.messenger("conv_1", false)
        nav.open(null, false)
        assertEquals(listOf("Home", "conv_1"), ids(nav))
    }

    @Test
    fun startingANewConversationOnce() {
        val nav = SnagNavigator.messenger(null, false)
        nav.open(null, true)
        nav.open(null, true)
        assertEquals(listOf("Home", "new"), ids(nav))
        nav.open("conv_1", false)
        assertEquals(listOf("Home", "new", "conv_1"), ids(nav))
    }

    /** A help center opened on its own has no conversations to go to. */
    @Test
    fun aStandaloneHelpCenterIsLeftAlone() {
        val nav = SnagNavigator.help()
        nav.open("conv_1", false)
        assertEquals(1, nav.stack.size)
        assertTrue(nav.top is Screen.HelpHome)
    }

    @Test
    fun notificationPicturesAreHttpsOnly() {
        assertEquals("https://cdn.example.com/a.png", SnagNotifications.pictureUrl(" https://cdn.example.com/a.png "))
        assertEquals("HTTPS://cdn.example.com/a.png", SnagNotifications.pictureUrl("HTTPS://cdn.example.com/a.png"))
        for (bad in listOf(null, "", "http://cdn.example.com/a.png", "file:///data/data/app/secret.png",
            "content://com.app.provider/1", "javascript:alert(1)", "data:image/png;base64,AAAA", "https://x/" + "a".repeat(3000))) {
            assertNull(bad, SnagNotifications.pictureUrl(bad))
        }
    }
}
