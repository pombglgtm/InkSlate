package com.inkslate.notes

import android.view.KeyEvent
import android.view.KeyEvent.*
import com.inkslate.canvas.*

internal fun NotebookModel.sideTools(tools: PenBox,toggle: Boolean): PenBox {
    fun select(tool: Tool) = tools.copy(tool=if (toggle && tools.tool == tool) Tool.INK else tool)
    return when (settings.side) {
        SideAction.ERASE -> select(Tool.ERASER)
        SideAction.SELECT -> select(Tool.LASSO)
        SideAction.PREVIOUS -> tools.copy(tool=Tool.INK,preset=previousBrush)
    }
}

internal fun NotebookModel.shortcut(event: KeyEvent,textFocus: Boolean): Boolean {
    if (textFocus || rich?.draft != null || event.action != ACTION_DOWN || event.isAltPressed ||
        event.isMetaPressed || busy || desk?.locked == true) return false
    val pane = active ?: return false
    val key = event.keyCode
    val ctrl = event.isCtrlPressed
    val shift = event.isShiftPressed
    val plain = !ctrl && !shift
    val pen = pane.tools
    fun brush(type: BrushType,width: Float,color: Int = if (pen.preset.brush == BrushType.HIGHLIGHTER)
        Preset().color else pen.preset.color) {
        val next = if (pen.preset.brush == type) pen.preset else Preset(type,color,width)
        setTools(pen.copy(tool=Tool.INK,preset=next))
    }
    val action: () -> Unit = when {
        ctrl && key == KEYCODE_Z && !shift -> ({ edit { undo() } })
        ctrl && (key == KEYCODE_Y && !shift || key == KEYCODE_Z && shift) -> ({ edit { redo() } })
        ctrl && !shift && key == KEYCODE_BACKSLASH && desk != null -> ({ desk?.toggle() })
        plain && key == KEYCODE_F11 || ctrl && shift && key == KEYCODE_F -> ({
            desk?.fullscreen(!immersive) ?: run { immersive = !immersive; refresh() }
        })
        !plain -> return false
        else -> when (key) {
            KEYCODE_1,KEYCODE_P -> ({ brush(BrushType.FOUNTAIN_PEN,4f) })
            KEYCODE_2,KEYCODE_B -> ({ brush(BrushType.BALLPOINT,2.5f) })
            KEYCODE_3,KEYCODE_H -> ({ brush(BrushType.HIGHLIGHTER,22f,HIGHLIGHT_YELLOW) })
            KEYCODE_4,KEYCODE_D -> ({ brush(BrushType.DASHED,3f) })
            KEYCODE_5,KEYCODE_L -> ({ brush(BrushType.LASER,4f,0xfff13355.toInt()) })
            KEYCODE_E -> ({ setTools(pen.copy(tool=Tool.ERASER)) })
            KEYCODE_S -> ({ setTools(pen.copy(tool=Tool.LASSO)) })
            KEYCODE_T -> ({ setTools(pen.copy(tool=Tool.LASSO)); rich?.placingText = true })
            KEYCODE_PAGE_UP,KEYCODE_DPAD_LEFT,KEYCODE_DPAD_UP ->
                if (infinite) return false else ({ if (index > 0) jump(index-1) })
            KEYCODE_PAGE_DOWN,KEYCODE_DPAD_RIGHT,KEYCODE_DPAD_DOWN ->
                if (infinite) return false else ({ if (index < pages.lastIndex) jump(index+1) })
            else -> return false
        }
    }
    if (event.repeatCount == 0) {
        life.finishInput()
        action()
    }
    return true
}
