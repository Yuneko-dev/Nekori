package eu.kanade.tachiyomi.ui.library.sort

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.library.sort.LibrarySortScreenContent
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.setting.SettingsScreen
import tachiyomi.presentation.core.screens.LoadingScreen

/**
 * @param selectedIds the novels selected in the library, which are offered to be sorted on their own
 * @param categoryId the category open in the library
 */
class LibrarySortScreen(
    private val selectedIds: Set<Long> = emptySet(),
    private val categoryId: Long? = null,
) : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = assistedMetroViewModel<LibrarySortViewModel, LibrarySortViewModel.Factory> {
            create(selectedIds, categoryId)
        }
        val state by viewModel.state.collectAsState()
        val run by viewModel.run.collectAsState()

        LifecycleResumeEffect(viewModel) {
            viewModel.checkConfiguration()
            onPauseOrDispose {}
        }

        if (state.library == null) {
            LoadingScreen()
            return
        }

        LibrarySortScreenContent(
            state = state,
            run = run,
            navigateUp = navigator::pop,
            onChange = viewModel::update,
            onStart = viewModel::start,
            onStop = viewModel::stop,
            onReset = viewModel::reset,
            onEditPlan = viewModel::editPlan,
            onApplyPlan = viewModel::applyPlan,
            onUndo = viewModel::undo,
            onSortByRanking = {
                viewModel.sortByRanking()
                navigator.pop()
            },
            onDeleteRanking = viewModel::deleteRanking,
            onDeleteMoods = viewModel::deleteMoods,
            onOpenSettings = { navigator.push(SettingsScreen(SettingsScreen.Destination.Ai)) },
        )
    }
}
