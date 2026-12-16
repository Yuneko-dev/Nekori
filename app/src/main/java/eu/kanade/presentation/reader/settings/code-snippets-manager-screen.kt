@file:Suppress("ktlint:standard:filename")

package eu.kanade.presentation.reader.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import mihon.app.di.appGraph

class CodeSnippetsManagerScreen(private val isJavaScript: Boolean) : Screen {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val preferences = remember(context) { context.appGraph.readerPreferences }
        CodeSnippetsScreen(
            preference = if (isJavaScript) preferences.novelCustomJsSnippets else preferences.novelCustomCssSnippets,
            isJavaScript = isJavaScript,
            onBack = { navigator.pop() },
        )
    }
}
