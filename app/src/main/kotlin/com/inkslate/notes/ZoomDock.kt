package com.inkslate.notes

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

@Composable internal fun ZoomDock(model: NotebookModel,lifecycle: EditorLifecycle,modifier: Modifier) {
    val camera = model.rich?.zoom ?: return
    val revision = model.revision
    val dark = model.dark
    fun advance(direction: Int) {
        lifecycle.finishInput()
        model.stepZoom(direction)
    }
    fun magnify(delta: Float) {
        lifecycle.finishInput()
        camera.resize(camera.factor+delta)
        model.refresh()
    }
    Layout(modifier=modifier.background(MaterialTheme.colorScheme.surfaceContainerLow),content={
        HorizontalDivider(color=MaterialTheme.colorScheme.primary)
        Row(Modifier.fillMaxWidth().height(44.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
            Action(Icons.Default.ChevronLeft,"向左步进",enabled=!model.busy) { advance(-1) }
            Action(Icons.Default.ChevronRight,"向右步进",enabled=!model.busy) { advance(1) }
            Action(Icons.AutoMirrored.Filled.KeyboardReturn,"换行",enabled=!model.busy,caption="换行") { advance(0) }
            VerticalDivider(Modifier.height(22.dp))
            Action(Icons.Default.Remove,"缩小取景内容",enabled=camera.factor>2.5f) { magnify(-.25f) }
            Text("%.2f×".format(camera.factor),style=MaterialTheme.typography.labelLarge)
            Action(Icons.Default.Add,"放大取景内容",enabled=camera.factor<4f) { magnify(.25f) }
            VerticalDivider(Modifier.height(22.dp))
            Action(Icons.Default.Close,"关闭放大窗") { lifecycle.finishInput(); model.toggleZoom() }
            Text("拖动蓝框定位，拖动右下角缩放",Modifier.padding(horizontal=8.dp),
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AndroidView(factory={ InkView(it).apply { bind(model,lifecycle,dock=true) } },
            modifier=Modifier.fillMaxSize(),
            update={ it.update(revision,dark,model.settings.showHover,model.settings.pdfQuality,model.settings.pdfNight,model.settings.showExcerptFrames) })
    }) { children,bounds ->
        val width = bounds.maxWidth
        val height = bounds.maxHeight
        val line = children[0].measure(Constraints.fixed(width,minOf(height,1.dp.roundToPx())))
        val room = height-line.height
        // A quarter-height comparison pane can be shorter than the controls.
        // Lay them beside the same AndroidView instead of squeezing it to zero.
        val beside = room < 100.dp.roundToPx()
        val toolsWidth = if (beside) minOf(width/2,390.dp.roundToPx()) else width
        val tools = children[1].measure(Constraints.fixed(toolsWidth,minOf(room,44.dp.roundToPx())))
        val left = if (beside) toolsWidth else 0
        val top = if (beside) 0 else tools.height
        val ink = children[2].measure(Constraints.fixed(width-left,room-top))
        layout(width,height) {
            line.place(0,0)
            tools.place(0,line.height + if (beside) (room-tools.height)/2 else 0)
            ink.place(left,line.height+top)
        }
    }
}
