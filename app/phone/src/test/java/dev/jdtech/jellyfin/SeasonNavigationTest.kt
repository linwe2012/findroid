package dev.jdtech.jellyfin

import androidx.compose.runtime.mutableStateOf
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeasonNavigationTest {
    private val home = NavBackStack<NavKey>(HomeRoute)
    private val media = NavBackStack<NavKey>(MediaRoute)
    private val navigator =
        Navigator(
            NavigationState(
                startRoute = HomeRoute,
                topLevelRoute = mutableStateOf<NavKey>(HomeRoute),
                backStacks = mapOf(HomeRoute to home, MediaRoute to media),
            ),
        )

    @Test
    fun enteringFromHomeKeepsEpisodeOnBackStackAndConsumesJumpOnlyOnce() {
        navigator.navigate(EpisodeRoute("e2"))
        navigator.openSeasonAtEpisode("s1", "e2")
        val request = home.last() as SeasonRoute
        assertEquals("e2", request.targetEpisodeId)
        navigator.consumeSeasonJump(request)
        navigator.consumeSeasonJump(request)
        assertEquals(SeasonRoute("s1"), home.last())
        assertEquals(request.contentKey, (home.last() as SeasonRoute).contentKey)
        navigator.goBack()
        assertEquals(EpisodeRoute("e2"), home.last())
        navigator.openSeasonAtEpisode("s1", "e2")
        assertEquals(request, home.last())
    }

    @Test
    fun sameSeasonReusesExistingEntryWithoutDuplicatingTheBackStack() {
        navigator.navigate(ShowRoute("show"))
        navigator.navigate(SeasonRoute("specials"))
        navigator.navigate(EpisodeRoute("special"))
        navigator.openSeasonAtEpisode("specials", "special")
        assertEquals(
            listOf(HomeRoute, ShowRoute("show"), SeasonRoute("specials", "special")),
            home.toList(),
        )
        navigator.consumeSeasonJump(home.last() as SeasonRoute)
        navigator.goBack()
        assertEquals(ShowRoute("show"), home.last())
    }

    @Test
    fun lateConsumptionDoesNotEraseANewerJumpOrChangeAnotherTab() {
        navigator.openSeasonAtEpisode("s1", "e1")
        val first = home.last() as SeasonRoute
        navigator.navigate(MediaRoute)
        navigator.openSeasonAtEpisode("s1", "e1")
        navigator.consumeSeasonJump(first)
        assertEquals(SeasonRoute("s1", "e1"), media.last())
        assertEquals(first, home.last())
        navigator.navigate(HomeRoute)
        navigator.openSeasonAtEpisode("s1", "e3")
        navigator.consumeSeasonJump(first)
        assertEquals(SeasonRoute("s1", "e3"), home.last())
    }

    @Test
    fun restorableJumpAndLegacySeasonLinksHaveCompatibleKeys() {
        val legacy = Json.decodeFromString<SeasonRoute>("""{"seasonId":"s1"}""")
        val request = SeasonRoute("s1", "e1")
        assertNull(legacy.targetEpisodeId)
        assertEquals(legacy.contentKey, request.contentKey)
        assertEquals(request, Json.decodeFromString<SeasonRoute>(Json.encodeToString(request)))
    }
}
