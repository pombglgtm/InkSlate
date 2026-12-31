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

internal data class KeyChord(val code: Int,val ctrl: Boolean = false,val shift: Boolean = false) {
    val label get() = buildString {
        if (ctrl) append("Ctrl+")
        if (shift) append("Shift+")
        append(when (code) {
            KEYCODE_BACKSLASH -> "\\"
            in KEYCODE_A..KEYCODE_Z -> ('A' + (code - KEYCODE_A)).toString()
            in KEYCODE_0..KEYCODE_9 -> (code - KEYCODE_0).toString()
            in KEYCODE_F1..KEYCODE_F12 -> "F${code - KEYCODE_F1 + 1}"
            KEYCODE_PAGE_UP -> "Page Up"
            KEYCODE_PAGE_DOWN -> "Page Down"
            KEYCODE_DPAD_LEFT -> "←"
            KEYCODE_DPAD_RIGHT -> "→"
            KEYCODE_DPAD_UP -> "↑"
            KEYCODE_DPAD_DOWN -> "↓"
            else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
        })
    }
}

/** The dispatcher and the in-app reference share the same command table, including aliases. */
internal enum class EditorShortcut(val title: String,vararg val keys: KeyChord) {
    UNDO("撤销",KeyChord(KEYCODE_Z,ctrl=true)),
    REDO("重做",KeyChord(KEYCODE_Y,ctrl=true),KeyChord(KEYCODE_Z,ctrl=true,shift=true)),
    PEN("钢笔",KeyChord(KEYCODE_1),KeyChord(KEYCODE_P)),
    BALL("圆珠笔",KeyChord(KEYCODE_2),KeyChord(KEYCODE_B)),
    MARKER("荧光笔",KeyChord(KEYCODE_3),KeyChord(KEYCODE_H)),
    DASH("虚线笔",KeyChord(KEYCODE_4),KeyChord(KEYCODE_D)),
    LASER("激光笔",KeyChord(KEYCODE_5),KeyChord(KEYCODE_L)),
    ERASE("橡皮擦",KeyChord(KEYCODE_E)),
    LASSO("自由套索",KeyChord(KEYCODE_S)),
    TEXT("放置文本框",KeyChord(KEYCODE_T)),
    PREVIOUS("上一页",KeyChord(KEYCODE_PAGE_UP),KeyChord(KEYCODE_DPAD_LEFT),KeyChord(KEYCODE_DPAD_UP)),
    NEXT("下一页",KeyChord(KEYCODE_PAGE_DOWN),KeyChord(KEYCODE_DPAD_RIGHT),KeyChord(KEYCODE_DPAD_DOWN)),
    SPLIT("切换双开",KeyChord(KEYCODE_BACKSLASH,ctrl=true)),
    FULLSCREEN("切换沉浸",KeyChord(KEYCODE_F11),KeyChord(KEYCODE_F,ctrl=true,shift=true));

    val labels get() = keys.joinToString(" / ") { it.label }
    companion object {
        private val commands = entries.flatMap { command -> command.keys.map { it to command } }.toMap()

        fun match(event: KeyEvent): EditorShortcut? {
            if (event.action != ACTION_DOWN || event.isAltPressed || event.isMetaPressed) return null
            return commands[KeyChord(event.keyCode,event.isCtrlPressed,event.isShiftPressed)]
        }
    }
}

internal fun NotebookModel.shortcut(event: KeyEvent,textFocus: Boolean): Boolean {
    if (textFocus || rich?.draft != null || rich?.noteDraft != null || rich?.pagePicker == true || rich?.exportPicker == true || busy || desk?.locked == true) return false
    val pane = active ?: return false
    val command = EditorShortcut.match(event) ?: return false
    if (command == EditorShortcut.SPLIT && desk == null) return false
    if (infinite && (command == EditorShortcut.PREVIOUS || command == EditorShortcut.NEXT)) return false
    if (event.repeatCount != 0) return true
    life.finishInput()
    when (command) {
        EditorShortcut.UNDO -> edit { undo() }
        EditorShortcut.REDO -> edit { redo() }
        EditorShortcut.SPLIT -> desk?.toggle()
        EditorShortcut.FULLSCREEN -> desk?.fullscreen(!immersive) ?: run { immersive = !immersive; refresh() }
        EditorShortcut.PEN -> selectBrush(BrushType.FOUNTAIN_PEN)
        EditorShortcut.BALL -> selectBrush(BrushType.BALLPOINT)
        EditorShortcut.MARKER -> selectBrush(BrushType.HIGHLIGHTER)
        EditorShortcut.DASH -> selectBrush(BrushType.DASHED)
        EditorShortcut.LASER -> selectBrush(BrushType.LASER)
        EditorShortcut.ERASE -> setTools(pane.tools.copy(tool=Tool.ERASER))
        EditorShortcut.LASSO -> setTools(pane.tools.copy(tool=Tool.LASSO))
        EditorShortcut.TEXT -> { setTools(pane.tools.copy(tool=Tool.LASSO)); rich?.placingText = true }
        EditorShortcut.PREVIOUS -> if (index > 0) jump(index-1)
        EditorShortcut.NEXT -> if (index < pages.lastIndex) jump(index+1)
    }
    return true
}
