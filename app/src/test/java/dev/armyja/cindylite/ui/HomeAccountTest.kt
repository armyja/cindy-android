package dev.armyja.cindylite.ui

import dev.armyja.cindylite.Page
import dev.armyja.cindylite.Tab
import org.junit.Assert.*
import org.junit.Test

class HomeAccountTest {
    @Test fun accountButtonOnlyAppearsOnTheThreeRootPages() {
        for (tab in Tab.entries) {
            assertTrue(homeAccountVisible(Page.TASKS, tab, DrawerDestination.PROFILE))
            for (page in Page.entries - Page.TASKS) {
                assertFalse(homeAccountVisible(page, tab, DrawerDestination.PROFILE))
            }
        }
        for (screen in DrawerDestination.entries - DrawerDestination.PROFILE)
            assertFalse(homeAccountVisible(Page.TASKS, Tab.PROFILE, screen))
    }
}
