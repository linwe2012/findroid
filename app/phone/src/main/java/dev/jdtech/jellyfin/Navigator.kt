package dev.jdtech.jellyfin

import androidx.navigation3.runtime.NavKey
import dev.jdtech.jellyfin.navigation.navigateOrReuse
import dev.jdtech.jellyfin.navigation.truncateTo

/** Handles navigation events (forward and back) by updating the [NavigationState]. */
class Navigator(private val state: NavigationState) {
    /**
     * Navigates to [route]. If [route] is a top level route, the active back stack is switched to
     * its stack (state is retained). Otherwise, [route] is pushed onto the active back stack.
     */
    fun navigate(route: NavKey) {
        if (route in state.backStacks.keys) {
            state.topLevelRoute = route
        } else {
            state.backStacks[state.topLevelRoute]?.add(route)
        }
    }

    /**
     * Navigates back. If the active back stack is at its base (a top level route), switches to the
     * start route's stack instead.
     */
    fun goBack() {
        val currentStack =
            state.backStacks[state.topLevelRoute]
                ?: error("Stack for ${state.topLevelRoute} not found")
        val currentRoute = currentStack.last()

        if (currentRoute == state.topLevelRoute) {
            state.topLevelRoute = state.startRoute
        } else {
            currentStack.removeLastOrNull()
        }
    }

    /** Reuse this season in the active tab, but still deliver a fresh jump to the exact row. */
    fun openSeasonAtEpisode(seasonId: String, episodeId: String) {
        val stack = state.currentBackStack()
        val index = stack.indexOfLast { it is SeasonRoute && it.seasonId == seasonId }
        val destination = SeasonRoute(seasonId, targetEpisodeId = episodeId)
        if (index < 0) {
            stack.add(destination)
        } else {
            stack.truncateTo(index + 1)
            stack[index] = destination
        }
    }

    fun consumeSeasonJump(request: SeasonRoute) {
        val stack = state.currentBackStack()
        // An identical season and episode in another tab is still a different request.
        if (request.targetEpisodeId != null && stack.lastOrNull() === request) {
            stack[stack.lastIndex] = request.copy(targetEpisodeId = null)
        }
    }

    /** Resets all back stacks to their roots and switches to the start route. */
    fun navigateHome() {
        state.backStacks.values.forEach { stack -> stack.truncateTo(1) }
        state.topLevelRoute = state.startRoute
    }

    /**
     * Navigates to [route], reusing an existing instance on the active back stack if present
     * (everything above it is popped). Otherwise, a new instance is pushed.
     */
    fun navigateOrReuse(route: NavKey) {
        val currentStack =
            state.backStacks[state.topLevelRoute]
                ?: error("Stack for ${state.topLevelRoute} not found")
        currentStack.navigateOrReuse(route)
    }
}
