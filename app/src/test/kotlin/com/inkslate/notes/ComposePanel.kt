package com.inkslate.notes

import android.os.Looper
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.descendants
import java.util.concurrent.TimeUnit
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog

/** Invoke the same Compose accessibility actions as a user, without a device or screenshot. */
internal class ComposePanel(content: @Composable () -> Unit) : AutoCloseable {
    private val screen = Robolectric.buildActivity(ComponentActivity::class.java).setup()

    init {
        screen.get().setContent { MaterialTheme { content() } }
        idle()
    }

    private fun idle() {
        // Robolectric resets the looper between activities. Deliver real Compose snapshot
        // writes explicitly before advancing the paused frame clock.
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(120, TimeUnit.MILLISECONDS)
    }

    private fun nodes(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::nodes)

    fun find(test: (SemanticsConfiguration) -> Boolean): SemanticsConfiguration {
        val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
        val root = (dialog?.window ?: screen.get().window).decorView as ViewGroup
        val host = root.descendants.filterIsInstance<ViewRootForTest>().first()
        val configs = nodes(host.semanticsOwner.rootSemanticsNode).map { it.config }
        return configs.firstOrNull(test) ?: error("No matching control among ${configs.size} nodes")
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
        screen.pause().stop().destroy()
        idle()
    }
}
