package eu.kanade.presentation.browse.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.AppBarTitle
import eu.kanade.presentation.components.DropdownMenu
import eu.kanade.presentation.components.RadioMenuItem
import eu.kanade.presentation.components.SearchToolbar
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.source.local.LocalNovelSource

@Composable
fun BrowseSourceToolbar(
    searchQuery: String?,
    onSearchQueryChange: (String?) -> Unit,
    source: Source?,
    displayMode: LibraryDisplayMode?,
    onDisplayModeChange: (LibraryDisplayMode) -> Unit,
    navigateUp: () -> Unit,
    onWebViewClick: () -> Unit,
    onHelpClick: () -> Unit,
    onImportEpubClick: () -> Unit,
    onSettingsClick: (() -> Unit)?,
    onSearch: (String) -> Unit,
    overflowActions: List<AppBar.OverflowAction> = emptyList(),
    scrollBehavior: TopAppBarScrollBehavior? = null,
    showPageNumber: Boolean = false,
    currentPage: Int = 1,
    onPageJump: ((Int) -> Unit)? = null,
    onPageRangeLoad: ((startPage: Int, endPage: Int) -> Unit)? = null,
) {
    // Avoid capturing unstable source in actions lambda
    val title = source?.name
    val isLocalSource = source is LocalNovelSource
    val isConfigurableSource = source is ConfigurableSource
    val canOpenPageDialog = onPageJump != null || onPageRangeLoad != null

    var selectingDisplayMode by remember { mutableStateOf(false) }
    var showPageJumpDialog by remember { mutableStateOf(false) }

    SearchToolbar(
        navigateUp = navigateUp,
        titleContent = { AppBarTitle(title) },
        searchQuery = searchQuery,
        onChangeSearchQuery = onSearchQueryChange,
        onSearch = onSearch,
        onClickCloseSearch = navigateUp,
        actions = {
            // Page number indicator (clickable to jump to page)
            if (showPageNumber && canOpenPageDialog) {
                TextButton(
                    onClick = { showPageJumpDialog = true },
                ) {
                    Text(
                        text = "P.$currentPage",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            AppBarActions(
                actions = buildList {
                    add(
                        AppBar.Action(
                            title = stringResource(MR.strings.action_display_mode),
                            icon = if (displayMode == LibraryDisplayMode.List) {
                                Icons.AutoMirrored.Filled.ViewList
                            } else {
                                Icons.Filled.ViewModule
                            },
                            onClick = { selectingDisplayMode = true },
                        ),
                    )
                    addAll(overflowActions)
                    if (isLocalSource) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(TDMR.strings.epub_import_title),
                                onClick = onImportEpubClick,
                            ),
                        )
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.label_help),
                                onClick = onHelpClick,
                            ),
                        )
                    } else {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_open_in_web_view),
                                onClick = onWebViewClick,
                            ),
                        )
                    }
                    if (isConfigurableSource && onSettingsClick != null) {
                        add(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_settings),
                                onClick = onSettingsClick,
                            ),
                        )
                    }
                },
            )

            DropdownMenu(
                expanded = selectingDisplayMode,
                onDismissRequest = { selectingDisplayMode = false },
            ) {
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_comfortable_grid)) },
                    isChecked = displayMode == LibraryDisplayMode.ComfortableGrid || displayMode == null,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.ComfortableGrid)
                }
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_grid)) },
                    isChecked = displayMode == LibraryDisplayMode.CompactGrid,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.CompactGrid)
                }
                RadioMenuItem(
                    text = { Text(text = stringResource(MR.strings.action_display_list)) },
                    isChecked = displayMode == LibraryDisplayMode.List,
                ) {
                    selectingDisplayMode = false
                    onDisplayModeChange(LibraryDisplayMode.List)
                }
            }
        },
        scrollBehavior = scrollBehavior,
    )

    if (showPageJumpDialog && canOpenPageDialog) {
        var pageInput by remember(showPageJumpDialog, currentPage) { mutableStateOf(currentPage.toString()) }
        var endPageInput by remember(showPageJumpDialog) { mutableStateOf("") }
        var showRangeMode by remember { mutableStateOf(false) }

        fun submitPageJump() {
            val start = pageInput.toIntOrNull()?.takeIf { it > 0 } ?: return
            if (showRangeMode) {
                val end = endPageInput.toIntOrNull()?.takeIf { it >= start } ?: return
                onPageRangeLoad?.invoke(start, end) ?: onPageJump?.invoke(start)
            } else {
                onPageJump?.invoke(start) ?: onPageRangeLoad?.invoke(start, start)
            }
            showPageJumpDialog = false
        }

        AlertDialog(
            onDismissRequest = { showPageJumpDialog = false },
            title = {
                Text(
                    if (showRangeMode) {
                        stringResource(TDMR.strings.browse_page_jump_title_range)
                    } else {
                        stringResource(TDMR.strings.browse_page_jump_title_single)
                    },
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(TDMR.strings.browse_page_jump_loaded_up_to, currentPage),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = pageInput,
                        onValueChange = { pageInput = it.filter { char -> char.isDigit() } },
                        label = {
                            Text(
                                if (showRangeMode) {
                                    stringResource(TDMR.strings.browse_page_jump_start_page)
                                } else {
                                    stringResource(TDMR.strings.browse_page_jump_page_number)
                                },
                            )
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = if (showRangeMode) ImeAction.Next else ImeAction.Go,
                        ),
                        keyboardActions = KeyboardActions(onGo = { if (!showRangeMode) submitPageJump() }),
                        singleLine = true,
                    )

                    if (showRangeMode) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = endPageInput,
                            onValueChange = { endPageInput = it.filter { char -> char.isDigit() } },
                            label = { Text(stringResource(TDMR.strings.browse_page_jump_end_page)) },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Go,
                            ),
                            keyboardActions = KeyboardActions(onGo = { submitPageJump() }),
                            singleLine = true,
                        )
                    }

                    TextButton(
                        onClick = { showRangeMode = !showRangeMode },
                    ) {
                        Text(
                            if (showRangeMode) {
                                stringResource(TDMR.strings.browse_page_jump_single_mode)
                            } else {
                                stringResource(TDMR.strings.browse_page_jump_range_mode)
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { submitPageJump() }) {
                    Text(
                        if (showRangeMode) {
                            stringResource(TDMR.strings.browse_page_jump_load_range)
                        } else {
                            stringResource(TDMR.strings.browse_page_jump_action)
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showPageJumpDialog = false }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}
