package tachiyomi.presentation.widget

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.testing.unit.isIndeterminateCircularProgressIndicator
import androidx.glance.appwidget.testing.unit.runGlanceAppWidgetUnitTest
import androidx.glance.testing.unit.hasClickAction
import androidx.glance.testing.unit.hasTextEqualTo
import androidx.glance.unit.ColorProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.components.LockedWidget
import tachiyomi.presentation.widget.components.UpdatesWidget

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WidgetHostTest {
    private val color = ColorProvider(Color.Black)

    @Test
    fun loading() = runGlanceAppWidgetUnitTest {
        provideComposable { UpdatesWidget(null, color, 0.dp, 0.dp) }
        onNode(isIndeterminateCircularProgressIndicator()).assertExists()
    }

    @Test
    fun empty() = runGlanceAppWidgetUnitTest {
        val context = RuntimeEnvironment.getApplication()
        setContext(context)
        provideComposable {
            CompositionLocalProvider(LocalContext provides context) { UpdatesWidget(emptyList(), color, 0.dp, 0.dp) }
        }
        onNode(hasTextEqualTo(context.stringResource(MR.strings.information_no_recent))).assertExists()
    }

    @Test
    fun locked() = runGlanceAppWidgetUnitTest {
        val context = RuntimeEnvironment.getApplication()
        setContext(context)
        provideComposable {
            CompositionLocalProvider(LocalContext provides context) { LockedWidget(color) }
        }
        onNode(hasTextEqualTo(context.stringResource(MR.strings.appwidget_unavailable_locked))).assertExists()
        onNode(hasClickAction()).assertExists()
    }

    @Test
    fun sparseGrid() = runGlanceAppWidgetUnitTest {
        setContext(RuntimeEnvironment.getApplication())
        setAppWidgetSize(DpSize(192.dp, 190.dp))
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        provideComposable { UpdatesWidget(listOf(1L to bitmap, 2L to null), color, 0.dp, 0.dp) }
        onAllNodes(hasClickAction()).assertCountEquals(2)
    }
}
