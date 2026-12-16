package eu.kanade.presentation.more.settings.screen

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.tachiyomi.data.font.FontDownloadState
import eu.kanade.tachiyomi.data.font.FontInfo
import eu.kanade.tachiyomi.data.font.FontManager
import eu.kanade.tachiyomi.data.font.GoogleFontInfo
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.shouldExpandFAB
import tachiyomi.core.common.i18n.stringResource as contextStringResource

class FontManagerScreen : Screen {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val screenModel = metroViewModel<FontManagerViewModel>()
        val state by screenModel.state.collectAsState()
        val listState = rememberLazyListState()

        LaunchedEffect(screenModel) { screenModel.loadFonts() }

        val snackbarHostState = remember { SnackbarHostState() }

        var showAddFontSheet by remember { mutableStateOf(false) }
        var showGoogleFontsDialog by remember { mutableStateOf(false) }
        var fontToDelete by remember { mutableStateOf<FontInfo?>(null) }

        val fontPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            uri?.let {
                screenModel.importFont(it)
            }
        }

        LaunchedEffect(state.message) {
            state.message?.let { message ->
                snackbarHostState.showSnackbar(message)
                screenModel.clearMessage()
            }
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(TDMR.strings.settings_font_manager_title)) },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(MR.strings.action_webview_back),
                            )
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            floatingActionButton = {
                SmallExtendedFloatingActionButton(
                    expanded = listState.shouldExpandFAB(),
                    onClick = { showAddFontSheet = true },
                    icon = { Icon(Icons.Default.Add, contentDescription = null) },
                    text = { Text(stringResource(TDMR.strings.settings_font_manager_add_font)) },
                )
            },
        ) { paddingValues ->
            if (state.isLoading) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(stringResource(TDMR.strings.settings_font_manager_loading))
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                        .selectableGroup(),
                    contentPadding = PaddingValues(
                        top = 8.dp,
                        bottom = 96.dp,
                    ),
                ) {
                    if ((state.systemFonts + state.customFonts).none { it.path == state.selectedFontPath }) {
                        item(key = "unavailable-selection") {
                            ListItem(
                                headlineContent = {
                                    Text(
                                        stringResource(TDMR.strings.settings_font_manager_font_unavailable),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                },
                                supportingContent = { Text(state.selectedFontPath) },
                                trailingContent = { RadioButton(selected = true, onClick = null, enabled = false) },
                            )
                        }
                    }
                    // System Fonts Section
                    item {
                        Text(
                            text = stringResource(TDMR.strings.settings_font_manager_system_fonts),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }

                    items(state.systemFonts, key = { "system:${it.path}" }) { font ->
                        FontItem(
                            fontInfo = font,
                            isSelected = font.path == state.selectedFontPath,
                            onClick = { screenModel.selectFont(font) },
                            onDelete = null,
                        )
                    }

                    // Custom Fonts Section
                    if (state.customFonts.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = stringResource(TDMR.strings.settings_font_manager_custom_fonts),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }

                        items(state.customFonts, key = { "custom:${it.path}" }) { font ->
                            FontItem(
                                fontInfo = font,
                                isSelected = font.path == state.selectedFontPath,
                                onClick = { screenModel.selectFont(font) },
                                onDelete = { fontToDelete = font },
                            )
                        }
                    }

                    state.downloadingFont?.let { fontFamily ->
                        item {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(16.dp),
                            ) {
                                Text(
                                    text = stringResource(TDMR.strings.settings_font_manager_downloading, fontFamily),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }

        // Add Font Bottom Sheet
        if (showAddFontSheet) {
            ModalBottomSheet(
                onDismissRequest = { showAddFontSheet = false },
                sheetState = rememberModalBottomSheetState(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = stringResource(TDMR.strings.settings_font_manager_add_font),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    // Import from device
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showAddFontSheet = false
                                fontPickerLauncher.launch(
                                    arrayOf("font/*", "application/x-font-ttf", "application/x-font-opentype"),
                                )
                            },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Column {
                                Text(
                                    text = stringResource(TDMR.strings.settings_font_manager_import_from_device),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = stringResource(TDMR.strings.settings_font_manager_select_ttf_otf),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Download from Google Fonts
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showAddFontSheet = false
                                showGoogleFontsDialog = true
                            },
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Outlined.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(modifier = Modifier.width(16.dp))
                            Column {
                                Text(
                                    text = stringResource(TDMR.strings.settings_font_manager_download_google_fonts),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = stringResource(TDMR.strings.settings_font_manager_browse_free_fonts),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(32.dp))
                }
            }
        }

        // Google Fonts Dialog
        if (showGoogleFontsDialog) {
            LaunchedEffect(Unit) { screenModel.openGoogleFonts() }
            DisposableEffect(Unit) {
                onDispose { screenModel.closeGoogleFonts() }
            }
            GoogleFontsDialog(
                searchQuery = state.googleFontsQuery,
                googleFonts = state.googleFonts,
                isSearching = state.isSearchingGoogleFonts,
                searchError = state.googleFontsError,
                canDownload = state.downloadingFont == null,
                onSearch = { screenModel.searchGoogleFonts(it) },
                onRetry = { screenModel.searchGoogleFonts(state.googleFontsQuery, debounce = false) },
                onDownload = {
                    screenModel.downloadGoogleFont(it.family)
                    showGoogleFontsDialog = false
                },
                onDismiss = { showGoogleFontsDialog = false },
            )
        }

        // Delete Confirmation Dialog
        fontToDelete?.let { font ->
            AlertDialog(
                onDismissRequest = { fontToDelete = null },
                title = { Text(stringResource(TDMR.strings.settings_font_manager_delete_font_title)) },
                text = {
                    Text(
                        stringResource(TDMR.strings.settings_font_manager_delete_font_confirm, font.name),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            screenModel.deleteFont(font)
                            fontToDelete = null
                        },
                    ) {
                        Text(stringResource(MR.strings.action_delete))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { fontToDelete = null }) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                },
            )
        }
    }
}

private sealed interface FontPreview {
    data object Loading : FontPreview
    data object Unavailable : FontPreview
    data class Ready(val family: FontFamily) : FontPreview
}

@Composable
private fun FontItem(
    fontInfo: FontInfo,
    isSelected: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val context = LocalContext.current
    val fontManager = remember(context) { context.appGraph.fontManager }
    val preview by produceState<FontPreview>(FontPreview.Loading, fontInfo) {
        value = FontPreview.Loading
        value = withContext(Dispatchers.IO) {
            fontManager.getTypeface(fontInfo)?.let { FontPreview.Ready(FontFamily(it)) } ?: FontPreview.Unavailable
        }
    }
    val ready = preview as? FontPreview.Ready

    Card(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = isSelected,
                    enabled = ready != null,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f)
                    .padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = if (onDelete == null) 16.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fontInfo.name,
                        fontFamily = ready?.family,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    when {
                        preview == FontPreview.Loading -> Text(stringResource(MR.strings.loading))
                        preview == FontPreview.Unavailable -> Text(
                            text = stringResource(TDMR.strings.settings_font_manager_font_unavailable),
                            color = MaterialTheme.colorScheme.error,
                        )
                        fontInfo.path.isEmpty() -> Text(
                            text = stringResource(TDMR.strings.novel_font_default_summary),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (isSelected) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.Delete, contentDescription = stringResource(MR.strings.action_delete))
                }
            }
        }
    }
}

@Composable
private fun GoogleFontsDialog(
    searchQuery: String,
    googleFonts: List<GoogleFontInfo>,
    isSearching: Boolean,
    searchError: String?,
    canDownload: Boolean,
    onSearch: (String) -> Unit,
    onRetry: () -> Unit,
    onDownload: (GoogleFontInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Google Fonts") },
        text = {
            Column {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = onSearch,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(TDMR.strings.settings_font_manager_search_fonts_placeholder)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onRetry() }),
                )

                Spacer(modifier = Modifier.height(16.dp))

                if (isSearching) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                } else if (searchError != null) {
                    Text(
                        text = stringResource(MR.strings.chapter_error),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(text = searchError, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = onRetry) { Text(stringResource(MR.strings.action_retry)) }
                } else if (googleFonts.isEmpty()) {
                    Text(stringResource(MR.strings.no_results_found))
                } else {
                    LazyColumn(
                        modifier = Modifier.height(300.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(googleFonts, key = { it.family }) { font ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = canDownload) { onDownload(font) },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = font.family,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(
                                            text = font.category,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = stringResource(MR.strings.action_download),
                                        tint = if (canDownload) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(MR.strings.action_close))
            }
        },
    )
}

@Inject
@ViewModelKey(FontManagerViewModel::class)
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class FontManagerViewModel(
    private val fontManager: FontManager,
    private val readerPreferences: ReaderPreferences,
    private val context: Context,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State())

    data class State(
        val isLoading: Boolean = true,
        val systemFonts: List<FontInfo> = emptyList(),
        val customFonts: List<FontInfo> = emptyList(),
        val selectedFontPath: String = "",
        val googleFontsQuery: String = "",
        val googleFonts: List<GoogleFontInfo> = emptyList(),
        val isSearchingGoogleFonts: Boolean = false,
        val googleFontsError: String? = null,
        val downloadingFont: String? = null,
        val message: String? = null,
    )

    private var searchJob: Job? = null

    fun loadFonts() {
        state.update { it.copy(isLoading = true) }

        viewModelScope.launch {
            val systemFonts = fontManager.getSystemFonts()
            val customFonts = fontManager.getInstalledFonts()
            val currentFont = if (readerPreferences.novelUseOriginalFonts.get()) {
                ""
            } else {
                readerPreferences.novelFontFamily.get()
            }

            state.update {
                it.copy(
                    isLoading = false,
                    systemFonts = systemFonts,
                    customFonts = customFonts,
                    selectedFontPath = currentFont,
                )
            }
        }
    }

    fun selectFont(font: FontInfo) {
        readerPreferences.novelFontFamily.set(font.path)
        readerPreferences.novelUseOriginalFonts.set(false)
        state.update { it.copy(selectedFontPath = font.path) }
    }

    fun importFont(uri: android.net.Uri) {
        viewModelScope.launch {
            val result = fontManager.importFont(uri)
            result.fold(
                onSuccess = { font ->
                    loadFonts()
                    state.update {
                        it.copy(
                            message = context.contextStringResource(
                                TDMR.strings.settings_font_manager_import_success,
                                font.name,
                            ),
                        )
                    }
                },
                onFailure = { error ->
                    state.update {
                        it.copy(
                            message = context.contextStringResource(
                                TDMR.strings.settings_font_manager_import_failed,
                                error.message.orEmpty(),
                            ),
                        )
                    }
                },
            )
        }
    }

    fun deleteFont(font: FontInfo) {
        viewModelScope.launch {
            val success = fontManager.deleteFont(font)
            if (success) {
                loadFonts()
                // Reset to default font if deleted font was selected
                if (font.path == state.value.selectedFontPath) {
                    readerPreferences.novelFontFamily.set("")
                    state.update { it.copy(selectedFontPath = "") }
                }
                state.update {
                    it.copy(
                        message = context.contextStringResource(TDMR.strings.settings_font_manager_deleted, font.name),
                    )
                }
            } else {
                state.update {
                    it.copy(message = context.contextStringResource(TDMR.strings.settings_font_manager_delete_failed))
                }
            }
        }
    }

    fun searchGoogleFonts(query: String, debounce: Boolean = true) {
        searchJob?.cancel()
        state.update {
            it.copy(
                googleFontsQuery = query,
                googleFonts = emptyList(),
                isSearchingGoogleFonts = true,
                googleFontsError = null,
            )
        }
        searchJob = viewModelScope.launch {
            try {
                if (debounce) delay(250)
                val fonts = fontManager.searchGoogleFonts(query)
                ensureActive()
                state.update { it.copy(isSearchingGoogleFonts = false, googleFonts = fonts) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                state.update {
                    it.copy(
                        isSearchingGoogleFonts = false,
                        googleFontsError = e.message?.takeIf(String::isNotBlank)
                            ?: context.contextStringResource(MR.strings.unknown_error),
                    )
                }
            }
        }
    }

    fun openGoogleFonts() {
        searchGoogleFonts("", debounce = false)
    }

    fun closeGoogleFonts() {
        searchJob?.cancel()
        state.update { it.copy(isSearchingGoogleFonts = false) }
    }

    fun downloadGoogleFont(fontFamily: String) {
        if (state.value.downloadingFont != null) return
        state.update { it.copy(downloadingFont = fontFamily) }
        viewModelScope.launch {
            fontManager.downloadGoogleFont(fontFamily).collect { downloadState ->
                when (downloadState) {
                    is FontDownloadState.Downloading -> Unit
                    is FontDownloadState.Success -> {
                        state.update {
                            it.copy(
                                downloadingFont = null,
                                message = context.contextStringResource(
                                    TDMR.strings.settings_font_manager_downloaded,
                                    fontFamily,
                                ),
                            )
                        }
                        loadFonts()
                    }
                    is FontDownloadState.Error -> {
                        state.update {
                            it.copy(
                                downloadingFont = null,
                                message = context.contextStringResource(
                                    TDMR.strings.settings_font_manager_download_failed,
                                    downloadState.message,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    fun clearMessage() {
        state.update { it.copy(message = null) }
    }
}
