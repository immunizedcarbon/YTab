package de.ytab.app

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationTest {
    @Test
    fun tabsShareOneRootWhileDetailsKeepTheActualReturnPath() {
        val history = mutableListOf<Route>()
        val tab = Route(Page.SUBSCRIPTIONS)
        val channel = Route(Page.CHANNEL, "public")
        val playlist = Route(Page.PLAYLIST, "queue")
        history.recordDeparture(Route(Page.LIVE), Route(Page.FEED))
        history.recordDeparture(Route(Page.FEED), tab)
        assertTrue(history.isEmpty())
        history.recordDeparture(tab, channel)
        history.recordDeparture(channel, channel)
        history.recordDeparture(channel, playlist)
        assertEquals(channel, history.removeLastOrNull())
        assertEquals(tab, history.removeLastOrNull())
        assertTrue(history.isEmpty())
    }

    @Test
    fun openingAMainTabFromADetailPageStartsAtThatRoot() {
        val history = mutableListOf(Route(Page.LISTS), Route(Page.PLAYLIST))
        history.recordDeparture(Route(Page.CHANNEL), Route(Page.SAVED))
        assertTrue(history.isEmpty())
    }

    @Test
    fun longChainsRetainTheSelectedRootAndTheMostRecentDetails() {
        val history = mutableListOf<Route>()
        val tab = Route(Page.SAVED)
        var route = tab
        repeat(2 * HISTORY_LIMIT) {
            val channel = Route(Page.CHANNEL, it.toString())
            history.recordDeparture(route, channel)
            route = channel
        }
        assertEquals(HISTORY_LIMIT, history.size)
        assertEquals(tab, history.first())
        assertEquals((2 * HISTORY_LIMIT - 2).toString(), history.last().key)
    }
}
