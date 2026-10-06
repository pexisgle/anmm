package dev.pexisgle.anmm.ui

import androidx.compose.runtime.Composable
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import kotlinx.serialization.Serializable

sealed interface ScreenRoute {
    @Serializable data object Task : ScreenRoute

    @Serializable data object Memo : ScreenRoute

    @Serializable data object Question : ScreenRoute

    @Serializable data object Report : ScreenRoute

    @Serializable data object Notification : ScreenRoute

    @Serializable data object Alarm : ScreenRoute

    @Serializable data object Location : ScreenRoute

    @Serializable data object Settings : ScreenRoute
}

val Destination.route: ScreenRoute
    get() =
        when (this) {
            Destination.TASK -> ScreenRoute.Task
            Destination.MEMO -> ScreenRoute.Memo
            Destination.QUESTION -> ScreenRoute.Question
            Destination.REPORT -> ScreenRoute.Report
            Destination.NOTIFICATION -> ScreenRoute.Notification
            Destination.ALARM -> ScreenRoute.Alarm
            Destination.LOCATION -> ScreenRoute.Location
            Destination.SETTINGS -> ScreenRoute.Settings
        }

fun NavDestination.screen(): Destination = Destination.entries.first { hasRoute(it.route::class) }

fun NavGraphBuilder.screenDestinations(content: @Composable (Destination) -> Unit) {
    composable<ScreenRoute.Task> { content(Destination.TASK) }
    composable<ScreenRoute.Memo> { content(Destination.MEMO) }
    composable<ScreenRoute.Question> { content(Destination.QUESTION) }
    composable<ScreenRoute.Report> { content(Destination.REPORT) }
    composable<ScreenRoute.Notification> { content(Destination.NOTIFICATION) }
    composable<ScreenRoute.Alarm> { content(Destination.ALARM) }
    composable<ScreenRoute.Location> { content(Destination.LOCATION) }
    composable<ScreenRoute.Settings> { content(Destination.SETTINGS) }
}
