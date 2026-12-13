package eu.kanade.tachiyomi.ui.browse.source.browse

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Autorenew
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Filter1
import androidx.compose.material.icons.outlined.Filter2
import androidx.compose.material.icons.outlined.Filter3
import androidx.compose.material.icons.outlined.Filter4
import androidx.compose.material.icons.outlined.Filter5
import androidx.compose.material.icons.outlined.Filter6
import androidx.compose.material.icons.outlined.Filter7
import androidx.compose.material.icons.outlined.Filter8
import androidx.compose.material.icons.outlined.Filter9
import androidx.compose.material.icons.outlined.Filter9Plus
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifSourcesLoaded
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.browse.BrowseSourceContent
import eu.kanade.presentation.browse.MissingSourceScreen
import eu.kanade.presentation.browse.components.BrowseSourceToolbar
import eu.kanade.presentation.browse.components.RemoveMangaDialog
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.category.visualName
import eu.kanade.presentation.library.components.MassImportDialog
import eu.kanade.presentation.manga.DuplicateMangaDialog
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.discord.DiscordRpcManager
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.isNovelSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesScreen
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.library.ImportEpubScreen
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.util.source.resolveRelativeUrl
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import mihon.feature.migration.dialog.MigrateMangaDialog
import mihon.presentation.core.util.collectAsLazyPagingItems
import mihon.presentation.source.PluginHomepageActions
import mihon.source.model.SubmittedPluginListing
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.source.local.LocalNovelSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class BrowseSourceScreen(
    val sourceId: Long,
    private val listingQuery: String?,
    val sessionId: String? = null,
) : Screen(), AssistContentScreen {

    private var assistUrl: String? = null

    override fun onProvideAssistUrl() = assistUrl

    @Composable
    override fun Content() {
        if (!ifSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val viewModel = viewModel<BrowseSourceViewModel>(
            factory = BrowseSourceViewModel.Factory,
            extras = CreationExtras {
                set(BrowseSourceViewModel.SOURCE_ID_KEY, sourceId)
                set(BrowseSourceViewModel.LISTING_QUERY_KEY, listingQuery)
                set(BrowseSourceViewModel.SESSION_ID_KEY, sessionId)
            },
        )
        val state by viewModel.state.collectAsState()
        val filterPresets by viewModel.filterPresets.collectAsState()
        val source = viewModel.foregroundSource
        val emptySuggestions =
            remember {
                kotlinx.coroutines.flow.MutableStateFlow(
                    emptyMap<String, mihon.presentation.source.PluginInputSuggestions>(),
                )
            }
        val pluginSuggestions by (viewModel.pluginSuggestions?.state ?: emptySuggestions)
            .collectAsState()
        LaunchedEffect(viewModel) {
            if (source is JsSource && viewModel.state.value.filtersInitialized) viewModel.reloadPluginInputs()
        }
        val discordRpc = remember { Injekt.get<DiscordRpcManager>() }
        val jsPluginManager = remember { Injekt.get<eu.kanade.tachiyomi.jsplugin.JsPluginManager>() }
        LaunchedEffect(source.id, source.name, viewModel.sessionId) {
            val sourceUrl = when (source) {
                is eu.kanade.tachiyomi.jsplugin.source.JsSource -> source.baseUrl
                is HttpSource -> source.baseUrl
                else -> null
            }
            discordRpc.showSource(
                sourceId = source.id,
                sourceName = source.name,
                sourceUrl = sourceUrl,
                sourceIcon = jsPluginManager.iconUrlForSource(source.id),
            )
        }

        val navigator = LocalNavigator.currentOrThrow

        // Back confirmation state
        val sourcePreferences = remember { Injekt.get<SourcePreferences>() }
        val translationPreferences = remember { Injekt.get<TranslationPreferences>() }
        val translationEnabled by translationPreferences.translationEnabled().changes()
            .collectAsState(translationPreferences.translationEnabled().get())
        val confirmBackAfterPages by sourcePreferences.confirmBackAfterPages.changes().collectAsState(initial = 0)
        val showPageNumber by sourcePreferences.showPageNumber.changes().collectAsState(initial = false)
        val skipCoverLoading by sourcePreferences.skipCoverLoading.changes().collectAsState(initial = false)
        val currentPage by viewModel.currentPage.collectAsState()
        var showBackConfirmDialog by remember { mutableStateOf(false) }

        val navigateUp: () -> Unit = {
            when {
                !state.isUserQuery && state.displayedToolbarQuery != null -> viewModel.setToolbarQuery(null)
                // Check if we should show confirmation before going back
                source.isNovelSource() && confirmBackAfterPages > 0 && currentPage > confirmBackAfterPages -> {
                    showBackConfirmDialog = true
                }
                else -> navigator.pop()
            }
        }

        // Intercept system back button with the same threshold logic
        BackHandler(enabled = true) {
            navigateUp()
        }

        if (source is StubSource) {
            MissingSourceScreen(
                source = source,
                navigateUp = navigateUp,
            )
            return
        }

        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val uriHandler = LocalUriHandler.current
        val snackbarHostState = remember { SnackbarHostState() }
        var showMassImportDialog by remember { mutableStateOf(false) }
        var lastImportResult by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }

        LaunchedEffect(state.translationError) {
            state.translationError?.let {
                snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Long)
                viewModel.clearTranslationError()
            }
        }

        val mangaList = viewModel.mangaPagerFlowFlow.collectAsLazyPagingItems()

        // Auto-load pages when page range loading is active
        val targetEndPage by viewModel.targetEndPage.collectAsState()
        LaunchedEffect(currentPage, targetEndPage, mangaList.loadState.append) {
            val endPage = targetEndPage
            if (endPage != null && currentPage < endPage) {
                // Wait for current page to finish loading
                if (mangaList.loadState.append is androidx.paging.LoadState.NotLoading) {
                    // Small delay between page loads to avoid overwhelming the source
                    kotlinx.coroutines.delay(500)
                    // Trigger next page load by accessing beyond current items
                    if (mangaList.itemCount > 0) {
                        // Access the last item to trigger append
                        mangaList[mangaList.itemCount - 1]
                    }
                }
            } else if (endPage != null && currentPage >= endPage) {
                // Range loading complete
                viewModel.clearTargetEndPage()
                snackbarHostState.showSnackbar(
                    message = context.stringResource(TDMR.strings.browse_source_page_load_finished, endPage),
                    duration = SnackbarDuration.Short,
                )
            }
        }

        // Show snackbar when import completes
        LaunchedEffect(lastImportResult) {
            lastImportResult?.let { (added, skipped, errored) ->
                snackbarHostState.showSnackbar(
                    message = context.stringResource(
                        TDMR.strings.browse_source_import_result,
                        added,
                        skipped,
                        errored,
                    ),
                    duration = SnackbarDuration.Short,
                )
            }
        }

        val onHelpClick = {
            uriHandler.openUri(LocalNovelSource.HELP_URL)
        }
        val onOpenFolderClick = {
            val localNovelSource = source as? LocalNovelSource
            val dirUri = localNovelSource?.getLocalSourceDir()
            if (dirUri != null) {
                val intent = Intent(Intent.ACTION_VIEW, dirUri).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { context.startActivity(intent) }.onFailure {
                    scope.launchIO {
                        snackbarHostState.showSnackbar(
                            context.stringResource(TDMR.strings.local_novel_source_open_folder_error),
                        )
                    }
                }
            }
        }
        val onWebViewClick = f@{
            val url: String
            val name: String
            val id: Long

            when (source) {
                is HttpSource -> {
                    url = source.baseUrl
                    name = source.name
                    id = source.id
                }
                is eu.kanade.tachiyomi.jsplugin.source.JsSource -> {
                    url = source.baseUrl
                    name = source.name
                    id = source.id
                }
                else -> return@f
            }

            navigator.push(
                WebViewScreen(
                    url = url,
                    initialTitle = name,
                    sourceId = id,
                ),
            )
        }

        LaunchedEffect(source) {
            assistUrl = (source as? HttpSource)?.getHomeUrl()
        }

        Scaffold(
            topBar = {
                Column(
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.surface)
                        .pointerInput(Unit) {},
                ) {
                    BrowseSourceToolbar(
                        searchQuery = state.displayedToolbarQuery,
                        onSearchQueryChange = viewModel::setToolbarQuery,
                        source = viewModel.source,
                        displayMode = viewModel.displayMode,
                        onDisplayModeChange = { viewModel.displayMode = it },
                        navigateUp = navigateUp,
                        onWebViewClick = onWebViewClick,
                        showPageNumber = showPageNumber,
                        currentPage = currentPage,
                        onPageJump = { targetPage ->
                            viewModel.jumpToPage(targetPage)
                            scope.launchIO {
                                snackbarHostState.showSnackbar(
                                    message = context.stringResource(
                                        TDMR.strings.browse_source_jumping_to_page,
                                        targetPage,
                                    ),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        },
                        onPageRangeLoad = { startPage, endPage ->
                            viewModel.loadPageRange(startPage, endPage)
                            scope.launchIO {
                                snackbarHostState.showSnackbar(
                                    message = context.stringResource(
                                        TDMR.strings.browse_source_loading_page_range,
                                        startPage,
                                        endPage,
                                    ),
                                    duration = SnackbarDuration.Short,
                                )
                            }
                        },
                        onHelpClick = onHelpClick,
                        onImportEpubClick = { navigator.push(ImportEpubScreen()) },
                        onSettingsClick = if (source is JsSource && viewModel.sessionId == null) {
                            null
                        } else {
                            { navigator.push(SourcePreferencesScreen(sourceId, viewModel.sessionId)) }
                        },
                        onSearch = { viewModel.search(it) },
                    )

                    val activeFilterPresetId = state.activeFilterPresetId
                    Row(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = MaterialTheme.padding.small),
                        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        if (source is JsSource) {
                            state.pluginBrowse?.let { plugin ->
                                PluginHomepageActions(
                                    plugin.homepage,
                                    (plugin.request as? SubmittedPluginListing.Homepage)?.action,
                                    !state.pluginLoading && !state.pluginLoadError,
                                    viewModel::selectPluginHomepage,
                                )
                            }
                        } else {
                            FilterChip(
                                selected = state.listing == Listing.Popular,
                                onClick = {
                                    viewModel.resetFilters()
                                    viewModel.setListing(Listing.Popular)
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Favorite,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(FilterChipDefaults.IconSize),
                                    )
                                },
                                label = {
                                    Text(text = stringResource(MR.strings.popular))
                                },
                            )
                            if (viewModel.source.supportsLatest) {
                                FilterChip(
                                    selected = state.listing == Listing.Latest,
                                    onClick = {
                                        viewModel.resetFilters()
                                        viewModel.setListing(Listing.Latest)
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.NewReleases,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                    label = {
                                        Text(text = stringResource(MR.strings.latest))
                                    },
                                )
                            }
                        }
                        val filtersLoading = state.pluginFiltersLoading
                        val retryFilters = state.pluginFilterError
                        val hasFilters = state.pluginBrowse?.inputs?.definitions?.isNotEmpty() == true ||
                            state.filters.isNotEmpty() ||
                            (source is JsSource && state.pluginInputsReady && filterPresets.isNotEmpty())
                        if (filtersLoading || retryFilters || hasFilters) {
                            val applied = state.pluginBrowse?.let { it.request?.filters != null }
                                ?: (state.listing is Listing.Search)
                            FilterChip(
                                enabled = !filtersLoading && !state.pluginLoadError,
                                selected = !retryFilters && applied && activeFilterPresetId == null,
                                onClick = {
                                    if (retryFilters) {
                                        viewModel.reloadPluginInputs(retryFilters = true)
                                    } else {
                                        viewModel.openFilterSheet()
                                    }
                                },
                                leadingIcon = {
                                    val iconSize = Modifier.size(FilterChipDefaults.IconSize)
                                    if (filtersLoading) {
                                        CircularProgressIndicator(modifier = iconSize, strokeWidth = 2.dp)
                                    } else {
                                        Icon(
                                            if (retryFilters) Icons.Outlined.Refresh else Icons.Outlined.FilterList,
                                            contentDescription = null,
                                            modifier = iconSize,
                                        )
                                    }
                                },
                                label = {
                                    val filter = stringResource(MR.strings.action_filter)
                                    val label = if (retryFilters) {
                                        "$filter: ${stringResource(MR.strings.action_retry)}"
                                    } else {
                                        filter
                                    }
                                    Text(label)
                                },
                            )
                        }
                        filterPresets.forEachIndexed { index, preset ->
                            FilterChip(
                                selected = activeFilterPresetId == preset.id,
                                enabled = source !is JsSource || state.pluginInputsReady,
                                onClick = { viewModel.applyFilterPreset(preset.id) },
                                modifier = Modifier.widthIn(max = 240.dp),
                                leadingIcon = {
                                    Icon(
                                        imageVector = filterPresetIcons.getOrElse(index) { Icons.Outlined.Filter9Plus },
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                    )
                                },
                                label = { Text(preset.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                        // Translation chip
                        FilterChip(
                            selected = state.translateTitles,
                            onClick = viewModel::toggleTranslateTitles,
                            enabled = translationEnabled,
                            leadingIcon = {
                                if (state.translatingTitles) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.Translate,
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                    )
                                }
                            },
                            label = {
                                Text(text = stringResource(TDMR.strings.action_translate))
                            },
                        )
                        // Multi-select chip for mass import
                        FilterChip(
                            selected = state.selectionMode,
                            onClick = viewModel::toggleSelectionMode,
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Checklist,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(FilterChipDefaults.IconSize),
                                )
                            },
                            label = {
                                Text(
                                    text = if (state.selectionMode && state.selection.isNotEmpty()) {
                                        stringResource(
                                            TDMR.strings.browse_source_selection_count,
                                            state.selection.size,
                                        )
                                    } else {
                                        stringResource(TDMR.strings.browse_source_select_label)
                                    },
                                )
                            },
                        )
                        // Select All chip (only visible in selection mode)
                        if (state.selectionMode) {
                            FilterChip(
                                selected = false,
                                onClick = {
                                    viewModel.selectAll(mangaList.itemSnapshotList.items.mapNotNull { it.value })
                                },
                                label = {
                                    Text(text = stringResource(MR.strings.action_select_all))
                                },
                            )
                        }
                        if (state.selectionMode && state.selection.isNotEmpty()) {
                            if (source is LocalNovelSource) {
                                FilterChip(
                                    selected = true,
                                    onClick = { viewModel.showBulkAddLocalNovelsDialog() },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Favorite,
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                    label = {
                                        Text(text = stringResource(MR.strings.add_to_library))
                                    },
                                )
                                FilterChip(
                                    selected = true,
                                    onClick = {
                                        viewModel.refreshLocalNovelCovers(state.selection) { count ->
                                            scope.launchIO {
                                                snackbarHostState.showSnackbar(
                                                    context.stringResource(
                                                        TDMR.strings.local_novel_source_covers_refreshed,
                                                        count,
                                                    ),
                                                    duration = SnackbarDuration.Short,
                                                )
                                            }
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Autorenew,
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                    label = {
                                        Text(text = stringResource(TDMR.strings.local_novel_source_refresh_covers))
                                    },
                                )
                                FilterChip(
                                    selected = true,
                                    onClick = {
                                        if (!viewModel.showDeleteLocalNovelsDialog()) {
                                            scope.launchIO {
                                                snackbarHostState.showSnackbar(
                                                    context.stringResource(
                                                        TDMR.strings.local_novel_source_delete_selection_stale,
                                                    ),
                                                    duration = SnackbarDuration.Long,
                                                )
                                            }
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Delete,
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                    label = { Text(text = stringResource(MR.strings.action_delete)) },
                                )
                            } else {
                                FilterChip(
                                    selected = true,
                                    onClick = { showMassImportDialog = true },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Favorite,
                                            contentDescription = null,
                                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                                        )
                                    },
                                    label = { Text(text = stringResource(MR.strings.add_to_library)) },
                                )
                            }
                        }
                    }

                    HorizontalDivider()
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        ) { paddingValues ->
            val waitingForListing = state.pluginFiltersLoading && state.pluginBrowse?.request == null
            if (source is JsSource && (state.pluginLoading || waitingForListing)) {
                LoadingScreen(Modifier.padding(paddingValues))
            } else if (source is JsSource && state.pluginBrowse?.filtersNeedReview == true &&
                !state.pluginLoadError && !state.pluginFilterError
            ) {
                EmptyScreen(
                    message = stringResource(TDMR.strings.plugin_filters_changed),
                    modifier = Modifier.padding(paddingValues),
                    actions = listOf(
                        EmptyScreenAction(MR.strings.action_filter_empty, Icons.Outlined.FilterList) {
                            viewModel.search(state.pluginBrowse?.committedQuery.orEmpty())
                        },
                    ),
                )
            } else if (source is JsSource && (state.pluginLoadError || state.blockedByPluginFilters)) {
                EmptyScreen(
                    message = stringResource(MR.strings.chapter_error),
                    modifier = Modifier.padding(paddingValues),
                    actions = listOf(
                        EmptyScreenAction(MR.strings.action_retry, Icons.Outlined.Refresh) {
                            viewModel.reloadPluginInputs(retryFilters = state.pluginFilterError)
                        },
                    ),
                )
            } else if (source is JsSource && state.pluginBrowse?.request == null) {
                EmptyScreen(MR.strings.no_results_found, Modifier.padding(paddingValues))
            } else {
                BrowseSourceContent(
                    source = viewModel.source,
                    mangaList = mangaList,
                    columns = viewModel.getColumnsPreference(LocalConfiguration.current.orientation),
                    displayMode = viewModel.displayMode,
                    snackbarHostState = snackbarHostState,
                    contentPadding = paddingValues,
                    onWebViewClick = onWebViewClick,
                    onHelpClick = { uriHandler.openUri(Constants.URL_HELP) },
                    onLocalSourceHelpClick = onHelpClick,
                    onOpenFolderClick = onOpenFolderClick,
                    selectionMode = state.selectionMode,
                    selection = state.selection,
                    translateTitles = state.translateTitles,
                    translatedTitles = state.translatedTitles,
                    onTranslateManga = viewModel::translateManga,
                    onMangaClick = { manga ->
                        if (state.selectionMode) {
                            viewModel.toggleSelection(manga)
                        } else {
                            navigator.push(MangaScreen(manga.id, true, pluginSessionId = viewModel.sessionId))
                        }
                    },
                    titleMaxLines = viewModel.titleMaxLines,
                    skipCoverLoading = skipCoverLoading,
                    onMangaLongClick = { manga ->
                        if (state.selectionMode) {
                            viewModel.toggleSelection(manga)
                        } else {
                            scope.launchIO {
                                val duplicates = viewModel.getDuplicateLibraryManga(manga)
                                when {
                                    manga.favorite -> viewModel.setDialog(
                                        BrowseSourceViewModel.Dialog.RemoveManga(manga),
                                    )
                                    duplicates.isNotEmpty() -> viewModel.setDialog(
                                        BrowseSourceViewModel.Dialog.AddDuplicateManga(manga, duplicates),
                                    )
                                    else -> viewModel.addFavorite(manga)
                                }
                            }
                        }
                    },
                )
            }
        }

        val onDismissRequest = { viewModel.setDialog(null) }
        when (val dialog = state.dialog) {
            is BrowseSourceViewModel.Dialog.Filter -> {
                if (source is JsSource) {
                    state.pluginBrowse?.let { plugin ->
                        PluginFilterDialog(
                            state = plugin, suggestions = pluginSuggestions,
                            uncommittedText = state.pluginUncommittedText,
                            canSubmit = state.pluginInputsReady && state.pluginUncommittedText.isEmpty(),
                            error = state.pluginFormError,
                            onDismiss = viewModel::dismissFilterDialog,
                            onReset = {
                                viewModel.resetFilters()
                                !viewModel.state.value.pluginFormError
                            },
                            onApply = viewModel::applyFilters, onChange = viewModel::updatePluginDraft,
                            onUncommittedTextChange = viewModel::setPluginUncommittedText,
                            onSuggestionQuery = viewModel::queryPluginSuggestions,
                            onOpenPresets = viewModel::openPresetSheet, onSavePreset = viewModel::saveFilterPreset,
                        )
                    }
                } else {
                    SourceFilterDialog(
                        onDismissRequest = viewModel::dismissFilterDialog,
                        filters = state.pendingFilters, // Use pendingFilters for editing
                        onReset = viewModel::resetFilters,
                        onFilter = viewModel::applyFilters,
                        onUpdate = viewModel::setFilters,
                        onOpenPresets = viewModel::openPresetSheet,
                        currentSearchQuery = state.pendingQuery,
                        onSavePreset = viewModel::saveFilterPreset,
                        onFetchFilterSuggestions = viewModel::fetchFilterSuggestions,
                    )
                }
            }
            is BrowseSourceViewModel.Dialog.FilterPresets -> {
                val presets by viewModel.filterPresets.collectAsState()
                val autoApplyEnabled by viewModel.autoApplyFilterPresets.collectAsState()
                FilterPresetsDialog(
                    onDismissRequest = viewModel::closePresetSheet,
                    presets = presets,
                    currentSearchQuery = state.pendingQuery,
                    autoApplyEnabled = autoApplyEnabled,
                    canSave =
                    source !is JsSource || (
                        state.pluginInputsReady && state.pluginUncommittedText.isEmpty() &&
                            state.pluginBrowse?.inputs?.values?.isNotEmpty() == true
                        ),
                    onSavePreset = viewModel::saveFilterPreset,
                    onLoadPreset = { presetId ->
                        viewModel.loadFilterPreset(presetId)
                        // loadFilterPreset now opens the filter dialog automatically
                    },
                    onDeletePreset = viewModel::deleteFilterPreset,
                    onSetDefaultPreset = viewModel::setDefaultFilterPreset,
                    onToggleAutoApply = viewModel::setAutoApplyPresets,
                )
            }
            is BrowseSourceViewModel.Dialog.AddDuplicateManga -> {
                DuplicateMangaDialog(
                    duplicates = dialog.duplicates,
                    onDismissRequest = onDismissRequest,
                    onConfirm = { viewModel.addFavorite(dialog.manga) },
                    onOpenManga = { navigator.push(MangaScreen(it.id, pluginSessionId = viewModel.sessionId)) },
                    onMigrate = { viewModel.setDialog(BrowseSourceViewModel.Dialog.Migrate(dialog.manga, it)) },
                )
            }

            is BrowseSourceViewModel.Dialog.Migrate -> {
                MigrateMangaDialog(
                    current = dialog.current,
                    target = dialog.target,
                    // Initiated from the context of [dialog.target] so we show [dialog.current].
                    onClickTitle = {
                        navigator.push(MangaScreen(dialog.current.id, pluginSessionId = viewModel.sessionId))
                    },
                    onDismissRequest = onDismissRequest,
                )
            }
            is BrowseSourceViewModel.Dialog.RemoveManga -> {
                RemoveMangaDialog(
                    onDismissRequest = onDismissRequest,
                    onConfirm = {
                        viewModel.changeMangaFavorite(dialog.manga)
                    },
                    mangaToRemove = dialog.manga,
                )
            }
            is BrowseSourceViewModel.Dialog.ChangeMangaCategory -> {
                ChangeCategoryDialog(
                    initialSelection = dialog.initialSelection,
                    onDismissRequest = onDismissRequest,
                    onEditCategories = { navigator.push(CategoryScreen()) },
                    onConfirm = { include, _ ->
                        viewModel.changeMangaFavorite(dialog.manga)
                        viewModel.moveMangaToCategories(dialog.manga, include)
                        // Remember selected categories for next selection
                        viewModel.rememberCategorySelection(include)
                    },
                )
            }
            is BrowseSourceViewModel.Dialog.ConfirmDeleteLocalNovels -> {
                AlertDialog(
                    onDismissRequest = onDismissRequest,
                    title = { Text(text = stringResource(TDMR.strings.local_novel_source_delete_title)) },
                    text = { Text(text = stringResource(TDMR.strings.local_novel_source_delete_message)) },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                viewModel.deleteLocalNovels(dialog.selection) { result ->
                                    if (result.failed > 0 || result.cleanupFailed > 0) {
                                        scope.launchIO {
                                            val messages = buildList {
                                                if (result.failed > 0) {
                                                    add(
                                                        context.stringResource(
                                                            TDMR.strings.local_novel_source_delete_failed,
                                                            result.failed,
                                                        ),
                                                    )
                                                }
                                                if (result.cleanupFailed > 0) {
                                                    add(
                                                        context.stringResource(
                                                            TDMR.strings.local_novel_source_delete_cleanup_failed,
                                                            result.cleanupFailed,
                                                        ),
                                                    )
                                                }
                                            }
                                            snackbarHostState.showSnackbar(
                                                messages.joinToString("\n"),
                                                duration = SnackbarDuration.Long,
                                            )
                                        }
                                    }
                                }
                            },
                        ) {
                            Text(text = stringResource(MR.strings.action_delete))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = onDismissRequest) {
                            Text(text = stringResource(MR.strings.action_cancel))
                        }
                    },
                )
            }
            is BrowseSourceViewModel.Dialog.BulkAddLocalNovels -> {
                LocalNovelsAddToCategoryDialog(
                    categories = dialog.categories,
                    onDismissRequest = onDismissRequest,
                    onConfirm = { categoryId ->
                        viewModel.massImportToCategory(categoryId)
                    },
                )
            }
            else -> {}
        }

        // Show the library's comprehensive mass import dialog for URL-based imports
        if (showMassImportDialog) {
            // Prefill dialog with selected novels' URLs (one per line)
            val selected = viewModel.state.value.selection
            val initialText = selected.joinToString("\n") { manga ->
                when (val resolvedSource = viewModel.source) {
                    is eu.kanade.tachiyomi.jsplugin.source.JsSource -> resolveRelativeUrl(
                        resolvedSource.baseUrl,
                        manga.url,
                    )
                    is HttpSource -> resolveRelativeUrl(resolvedSource.baseUrl, manga.url)
                    else -> manga.url
                }
            }

            MassImportDialog(
                onDismissRequest = {
                    showMassImportDialog = false
                    viewModel.clearSelection()
                },
                initialText = initialText,
                isNovelMode = viewModel.source.isNovelSource(),
                preferredSourceId = viewModel.source.id,
            )
        }

        // Back confirmation dialog when many pages loaded
        if (showBackConfirmDialog) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showBackConfirmDialog = false },
                title = { Text(text = stringResource(TDMR.strings.browse_source_leave_confirm_title)) },
                text = {
                    Text(
                        text = stringResource(
                            TDMR.strings.browse_source_leave_confirm_message,
                            currentPage,
                        ),
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            showBackConfirmDialog = false
                            navigator.pop()
                        },
                    ) {
                        Text(text = stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(
                        onClick = { showBackConfirmDialog = false },
                    ) {
                        Text(text = stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }

        LaunchedEffect(Unit) {
            queryEvent.receiveAsFlow()
                .collectLatest {
                    when (it) {
                        is SearchType.Genre -> viewModel.searchGenre(it.txt)
                        is SearchType.Text -> viewModel.search(it.txt)
                    }
                }
        }
    }

    suspend fun search(query: String) = queryEvent.send(SearchType.Text(query))
    suspend fun searchGenre(name: String) = queryEvent.send(SearchType.Genre(name))

    companion object {
        private val queryEvent = Channel<SearchType>()
    }

    sealed class SearchType(val txt: String) {
        class Text(txt: String) : SearchType(txt)
        class Genre(txt: String) : SearchType(txt)
    }
}

private val filterPresetIcons = listOf(
    Icons.Outlined.Filter1,
    Icons.Outlined.Filter2,
    Icons.Outlined.Filter3,
    Icons.Outlined.Filter4,
    Icons.Outlined.Filter5,
    Icons.Outlined.Filter6,
    Icons.Outlined.Filter7,
    Icons.Outlined.Filter8,
    Icons.Outlined.Filter9,
)

@Composable
private fun LocalNovelsAddToCategoryDialog(
    categories: List<Category>,
    onDismissRequest: () -> Unit,
    onConfirm: (Long?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf<Category?>(null) }
    val noCategoryLabel = stringResource(MR.strings.label_default)

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = stringResource(MR.strings.add_to_library)) },
        text = {
            ExposedDropdownMenuBox(
                expanded = expanded,
                onExpandedChange = { expanded = it },
            ) {
                OutlinedTextField(
                    value = selectedCategory?.name ?: noCategoryLabel,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(text = stringResource(TDMR.strings.local_novel_source_select_category)) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                )
                ExposedDropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(text = noCategoryLabel) },
                        onClick = {
                            selectedCategory = null
                            expanded = false
                        },
                    )
                    categories.forEach { category ->
                        DropdownMenuItem(
                            text = { Text(text = category.visualName) },
                            onClick = {
                                selectedCategory = category
                                expanded = false
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selectedCategory?.id) }) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}
