package com.inkslate.notes

import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class)
class ImmersiveTest {
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun activityRequestsBothSystemBarsHiddenRestoresAfterFocusAndShowsOnExit() {
        // Own this window's frame clock. A paused Choreographer belonging to a
        // previous Robolectric activity must not hold the new composition.
        val frames = BroadcastFrameClock()
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate+frames)
        val recomposer = Recomposer(scope.coroutineContext)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val screen = WindowRecomposerPolicy.withFactory(WindowRecomposerFactory { recomposer }) {
            Robolectric.buildActivity(MainActivity::class.java).setup()
        }
        val activity = screen.get()
        try {
            val model = ViewModelProvider(activity)[NotebookModel::class.java]
            val controller = activity.window.decorView.windowInsetsController!!
            // Core 1.20 on API 33 stores behavior on the decor view. Visibility is requested
            // directly on the platform controller, whose own behavior getter stays unset.
            val compat = WindowCompat.getInsetsController(activity.window,activity.window.decorView)
            val state = Class.forName("android.view.InsetsState")
            fun visible(field: String): Boolean {
                val type = state.getField(field).getInt(null)
                return ReflectionHelpers.callInstanceMethod(controller,"isRequestedVisible",
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType,type))
            }
            fun verify(show: Boolean) {
                repeat(8) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(16,TimeUnit.MILLISECONDS)
                    frames.sendFrame(SystemClock.uptimeMillis()*1_000_000)
                }
                assertEquals(show,visible("ITYPE_STATUS_BAR"))
                assertEquals(show,visible("ITYPE_NAVIGATION_BAR"))
            }
            verify(true)
            model.immersive = true
            verify(false)
            assertEquals(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,compat.systemBarsBehavior)
            activity.applyBars(false,false)
            activity.onWindowFocusChanged(true)
            verify(false)
            model.immersive = false
            verify(true)
            assertEquals(WindowInsetsControllerCompat.BEHAVIOR_DEFAULT,compat.systemBarsBehavior)
        } finally {
            screen.pause().stop().destroy()
            recomposer.cancel()
            scope.cancel()
            (activity.application as InkApplication).library.close()
        }
    }
}
