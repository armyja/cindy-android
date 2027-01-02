package dev.armyja.cindylite.ui

import dev.armyja.cindylite.Page
import dev.armyja.cindylite.Tab
import org.junit.Assert.*
import org.junit.Test

class ConversationPanesTest {
    @Test fun wideRosterSurvivesBothKindsOfConversation() {
        assertTrue(splitConversation(true, Tab.PEOPLE, Page.TASKS, false, false))
        assertTrue(splitConversation(true, Tab.PEOPLE, Page.ROOM, false, false))
        assertTrue(splitConversation(true, Tab.PEOPLE, Page.CHAT, false, true))
        assertFalse(splitConversation(true, Tab.PEOPLE, Page.CHAT, false, false))
        assertTrue(splitConversation(true, Tab.TASKS, Page.CHAT, false, false))
        assertFalse(splitConversation(true, Tab.TASKS, Page.CHAT, false, true))
    }

    @Test fun narrowWindowsLinksAndOtherDestinationsStaySinglePane() {
        for (tab in Tab.entries) for (page in Page.entries) for (buddy in listOf(true, false)) {
            assertFalse(splitConversation(false, tab, page, false, buddy))
            assertFalse(splitConversation(true, tab, page, true, buddy))
            if (tab == Tab.PROFILE || page in listOf(Page.CREATE, Page.LOGIN, Page.START)) {
                assertFalse(splitConversation(true, tab, page, false, buddy))
            }
        }
    }
}
