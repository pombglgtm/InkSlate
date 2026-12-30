package com.inkslate.notes

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal const val MAX_TEXT_LENGTH = 32_768

internal enum class MarkdownInsert(val label: String,val marker: String,val placeholder: String) {
    HEADING("# 标题","# ","标题"),
    BOLD("加粗","**","重点"),
    ITALIC("斜体","*","斜体"),
    BULLET("列表","- ","列表项"),
    TASK("待办","- [ ] ","待办事项");

    fun apply(value: TextFieldValue): TextFieldValue {
        val text = value.text
        fun splitsPair(at: Int) = at in 1 until text.length &&
            text[at-1].isHighSurrogate() && text[at].isLowSurrogate()
        val end = value.selection.max.let { if (splitsPair(it)) it+1 else it }
        val start = if (value.selection.collapsed) end else
            value.selection.min.let { if (splitsPair(it)) it-1 else it }
        // Resolve the selection before building a replacement. Never trim a
        // surrogate pair or truncate a template to fit the UTF-16 size guard.
        if (this == BOLD || this == ITALIC) {
            val selected = if (start == end) placeholder else text.substring(start,end)
            val wrapped = selected.split('\n').joinToString("\n") {
                if (it.isEmpty()) it else marker+it+marker
            }
            val first = start+if (selected.startsWith('\n')) 0 else marker.length
            val last = start+wrapped.length-if (selected.endsWith('\n')) 0 else marker.length
            return TextFieldValue(text.replaceRange(start,end,wrapped),TextRange(first,last))
        }
        // A block marker is meaningful only at the start of a line. Apply it to
        // all touched lines and avoid adding a new row when the selection ends at LF.
        val from = text.lastIndexOf('\n',start-1)+1
        val last = if (end > start && text[end-1]=='\n') end-1 else end
        val until = text.indexOf('\n',last).takeIf { it >= 0 } ?: text.length
        val block = text.substring(from,until)
        if (block.isEmpty()) {
            val cursor = from+marker.length
            return TextFieldValue(text.replaceRange(from,until,marker+placeholder),
                TextRange(cursor,cursor+placeholder.length))
        }
        val result = block.split('\n').joinToString("\n") { marker+it.removePrefix(linePrefix.find(it)?.value.orEmpty()) }
        val cursor = from+marker.length
        val selection = if (start != end) TextRange(cursor,from+result.length)
            else TextRange((start+result.length-block.length).coerceAtLeast(cursor))
        return TextFieldValue(text.replaceRange(from,until,result),selection)
    }

    private companion object {
        val linePrefix = Regex("""^(?:#{1,3} |[-*] (?:\[[xX ]\] )?)""")
    }
}
