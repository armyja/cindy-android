package dev.armyja.cindylite.ui

import dev.armyja.cindylite.Page
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.auth.AccountPortrait
import org.junit.Assert.*
import org.junit.Test

class HomeAccountTest {
    @Test fun onlyTheIdleProfileRootCanSwitchAccounts() {
        for (tab in Tab.entries) for (page in Page.entries) for (section in ProfilePage.entries) {
            assertEquals(tab == Tab.PROFILE && page == Page.TASKS && section == ProfilePage.HOME,
                accountSwitchAllowed(page, tab, section, sending = false, signingOut = false))
            assertFalse(accountSwitchAllowed(page, tab, section, sending = true, signingOut = false))
            assertFalse(accountSwitchAllowed(page, tab, section, sending = false, signingOut = true))
        }
    }

    @Test fun emailIsNotRepeatedAsTheTitleWhenThereIsNoNickname() {
        val email = "sample@example.org"
        val person = AccountPortrait("member", email, null, email)
        assertEquals("Cindy Global", person.profileName("Cindy Global"))
        assertEquals("Lab", person.copy(organization = "Lab").profileName("Cindy Global"))
        assertEquals("Alex · Chen", person.copy(name = "Alex · Chen").profileName("Cindy Global"))
        assertFalse(person.toString().contains(email))
    }
}
