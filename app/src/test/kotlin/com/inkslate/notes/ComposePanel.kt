package com.inkslate.notes

import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.descendants
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/** Invoke the same Compose accessibility actions as a user, without a device or screenshot. */
internal class ComposePanel(content: @Composable () -> Unit) : AutoCloseable {
    private val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val frames = BroadcastFrameClock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + frames)
    private val recomposer = Recomposer(scope.coroutineContext)

    init {
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        screen.get().setContent(parent = recomposer) { MaterialTheme { content() } }
        idle()
    }

    fun idle() {
        // Robolectric resets the looper between activities. Drive this screen's frame clock
        // locally so a previous test's Choreographer cannot retain a pending update.
        repeat(8) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            frames.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
        }
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    val activity get() = screen.get()
    val root get() = screen.get().window.decorView as ViewGroup
    fun windowFocus(focused: Boolean) { screen.windowFocusChanged(focused); idle() }
    fun inkViews() = root.descendants.filterIsInstance<InkView>().toList()
    fun inkView() = inkViews().single()

    fun find(test: (SemanticsConfiguration) -> Boolean): SemanticsConfiguration {
        val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
        val root = (dialog?.window ?: screen.get().window).decorView as ViewGroup
        val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
        // A newly selected LazyColumn tab creates its visible items during measurement.
        host.measureAndLayoutForTest()
        host.updateSemanticsForTest()
        val configs = nodes(host.semanticsOwner.rootSemanticsNode).map { it.config }
        return configs.firstOrNull(test) ?: error("No matching control in " +
            (dialog?.javaClass?.simpleName ?: "activity") + " among " + configs.map {
                it.getOrNull(SemanticsProperties.Text) ?: it.getOrNull(SemanticsProperties.ContentDescription)
            })
    }

    fun label(text: String) = find { config ->
        config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(text) == true
    }

    fun click(text: String) {
        check(label(text)[SemanticsActions.OnClick].action!!.invoke())
        idle()
    }

    fun edit(block: () -> Boolean) {
        check(block())
        idle()
    }

    override fun close() {
        try {
            screen.pause().stop().destroy()
            idle()
        } finally {
            recomposer.cancel()
            scope.cancel()
        }
    }
}
