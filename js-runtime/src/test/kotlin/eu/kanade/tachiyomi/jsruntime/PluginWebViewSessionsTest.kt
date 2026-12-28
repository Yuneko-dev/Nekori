package eu.kanade.tachiyomi.jsruntime

import android.app.Activity
import android.content.MutableContextWrapper
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.widget.FrameLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowWebViewFeature::class, ShadowWebViewCompat::class])
class PluginWebViewSessionsTest {
    private val application = RuntimeEnvironment.getApplication()
    private val activityController = Robolectric.buildActivity(Activity::class.java).setup().visible()
    private val activity = activityController.get()
    private val container = FrameLayout(activity).also(activity::setContentView)
    private var limit = 4
    private val events = mutableListOf<String>()
    private val backend = PluginWebViewBackend(application, { "TestUA" }, { limit }) { id, code, _ ->
        events += "$id:$code"
    }

    init {
        PluginWebViewActivities.onActivityResumed(activity)
    }

    @After
    fun tearDown() {
        listOf("one", "two", "hidden").forEach(backend::close)
        PluginWebViewActivities.onActivityPaused(activity)
        activityController.pause().stop().destroy()
        ShadowWebViewCompat.view = null
        ShadowWebViewCompat.listener = null
        ShadowWebViewCompat.rules.clear()
    }

    @Test
    fun `runtime identity is listed while internal reads only count toward limit`() {
        open("one")
        open("hidden", interactive = false)
        val session = PluginWebViewSessions.sessions.value.single()
        assertEquals("source-one", session.pluginId)
        assertEquals("Source one", session.pluginName)
        assertNull(session.url)
        assertFalse(session.visible)
        limit = 1
        assertTrue(runCatching { open("two") }.exceptionOrNull()?.message.orEmpty().contains("WEBVIEW_LIMIT"))
        assertEquals(1, PluginWebViewSessions.sessions.value.size)
        backend.close("one")
        assertTrue(runCatching { open("two") }.isFailure)
        backend.close("hidden")
        open("two")
    }

    @Test
    fun `show requests share one decision and await actual view attachment`() = sessionTest {
        open("one")
        val first = show("one")
        val token = checkNotNull(session("one").showRequestToken)
        val second = show("one")
        assertEquals(token, session("one").showRequestToken)
        val view = checkNotNull(PluginWebViewSessions.attach("one", activity, token))
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        container.addView(view)
        assertTrue(first.await().isSuccess)
        assertTrue(second.await().isSuccess)
        assertTrue(session("one").visible)
        assertNull(session("one").showRequestToken)
        assertNull(PluginWebViewSessions.attach("one", activity, token))
        assertTrue(show("one").await().isSuccess)
    }

    @Test
    fun `hide cancels pending show and stale open without closing the run`() = sessionTest {
        open("one")
        val first = show("one")
        val token = checkNotNull(session("one").showRequestToken)
        backend.command("one", JSONObject().put("kind", "hide"))
        assertTrue(first.await().exceptionOrNull()?.message.orEmpty().contains("WEBVIEW_HIDDEN"))
        assertNull(PluginWebViewSessions.attach("one", activity, token))
        val view = checkNotNull(PluginWebViewSessions.attach("one", activity))
        container.addView(view)
        backend.command("one", JSONObject().put("kind", "hide"))
        assertNull(view.parent)
        assertFalse(view.isFocusable)
        assertEquals(View.INVISIBLE, view.visibility)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, view.importantForAccessibility)
        assertEquals(application, (view.context as MutableContextWrapper).baseContext)
        assertFalse(session("one").presentationRequested)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `pending pages can be opened in reverse order and only one is interactive`() = sessionTest {
        open("one")
        open("two")
        val first = show("one")
        val second = show("two")
        assertNotEquals(session("one").showRequestToken, session("two").showRequestToken)
        val secondView = checkNotNull(PluginWebViewSessions.attach("two", activity))
        container.addView(secondView)
        assertTrue(second.await().isSuccess)
        assertFalse(first.isCompleted)
        container.addView(checkNotNull(PluginWebViewSessions.attach("one", activity)))
        assertTrue(first.await().isSuccess)
        assertNull(secondView.parent)
        assertFalse(session("two").visible)
    }

    @Test
    fun `leaving browser releases Activity and an old container cannot detach a replacement`() {
        open("one")
        val view = checkNotNull(PluginWebViewSessions.attach("one", activity))
        container.addView(view)
        PluginWebViewSessions.detach("one", container)
        assertEquals(application, (view.context as MutableContextWrapper).baseContext)
        val replacement = FrameLayout(activity)
        activity.setContentView(replacement)
        replacement.addView(checkNotNull(PluginWebViewSessions.attach("one", activity)))
        PluginWebViewSessions.detach("one", container)
        assertEquals(replacement, view.parent)
        PluginWebViewActivities.onActivityPaused(activity)
        assertNull(view.parent)
        assertNotNull(session("one"))
        assertTrue(events.isEmpty())
    }

    @Test
    fun `user close emits cancellation once while runtime close drains pending requests`() = sessionTest {
        open("one")
        val first = show("one")
        PluginWebViewSessions.close("one")
        PluginWebViewSessions.close("one")
        assertTrue(first.await().isFailure)
        assertEquals(listOf("one:WEBVIEW_USER_CANCELLED"), events)
        open("two")
        val second = show("two")
        backend.close("two")
        assertTrue(second.await().isFailure)
        assertTrue(PluginWebViewSessions.sessions.value.isEmpty())
        assertEquals(1, events.size)
    }

    @Test
    fun `show still requires a foreground Activity`() = sessionTest {
        open("one")
        PluginWebViewActivities.onActivityPaused(activity)
        val result = show("one").await()
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("WEBVIEW_NO_ACTIVITY"))
        assertNull(session("one").showRequestToken)
    }

    @Test
    fun `renderer failure withdraws the request and sends exactly one closed event`() = sessionTest {
        open("one")
        val pending = show("one")
        val token = session("one").showRequestToken
        val view = checkNotNull(ShadowWebViewCompat.view)
        val client = Shadows.shadowOf(view).webViewClient
        val detail = object : RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = 0
        }
        repeat(2) { client.onRenderProcessGone(view, detail) }
        assertTrue(pending.await().isFailure)
        assertEquals(listOf("one:WEBVIEW_RENDERER_GONE"), events)
        assertNull(PluginWebViewSessions.attach("one", activity, token))
    }

    private fun open(id: String, interactive: Boolean = true) = backend.open(
        id,
        JSONObject().put("bootstrap", "boot()").put("navigationOrigin", JSONObject.NULL)
            .put("pluginId", "source-$id").put("pluginName", "Source $id").put("interactive", interactive),
    )

    private fun session(id: String) = PluginWebViewSessions.sessions.value.single { it.id == id }

    private fun sessionTest(test: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(5_000, test) }

    private fun CoroutineScope.show(id: String) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { backend.command(id, JSONObject().put("kind", "show")) }
    }
}
