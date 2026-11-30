package app.ptgallery.common

import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.displayedAuthState
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class DisplayedAuthStateTest {
    private fun shown(live: TelegramAuthState, signedInBefore: Boolean, credentials: Boolean) =
        displayedAuthState(live, signedInBefore) { credentials }

    @Test fun `a first launch without credentials never claims they are configured`() {
        assertEquals(
            TelegramAuthState.NeedsApiCredentials,
            shown(TelegramAuthState.Initializing, signedInBefore = false, credentials = false),
        )
    }

    @Test fun `saved credentials without a session read as signed out, not connecting`() {
        assertEquals(
            TelegramAuthState.WaitingForPhoneNumber,
            shown(TelegramAuthState.Initializing, signedInBefore = false, credentials = true),
        )
    }

    @Test fun `an earlier session stays on connecting while it is restored`() {
        val result = displayedAuthState(TelegramAuthState.Initializing, signedInBefore = true) {
            fail("stored credentials should not be read")
            false
        }
        assertEquals(TelegramAuthState.Initializing, result)
    }

    @Test fun `once the client reports, its state is shown unchanged`() {
        val states = listOf(
            TelegramAuthState.NeedsApiCredentials, TelegramAuthState.WaitingForPhoneNumber,
            TelegramAuthState.Authorized(1), TelegramAuthState.SessionExpired,
        )
        states.forEach { assertEquals(it, shown(it, signedInBefore = false, credentials = false)) }
    }
}
