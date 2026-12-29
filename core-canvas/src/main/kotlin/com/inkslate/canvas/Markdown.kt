package com.inkslate.canvas

data class TextRun(val text: String, val bold: Boolean = false, val italic: Boolean = false)
data class MarkdownLine(val runs: List<TextRun>, val heading: Int, val bullet: Boolean, val checked: Boolean?)

object Markdown {
    private val emphasis = Regex("""\*\*([^*]+)\*\*|\*([^*]+)\*""")

    fun parse(source: String) = source.split('\n').map { row ->
        val line = row.removeSuffix("\r")
        val heading = (1..3).firstOrNull { line.startsWith("#".repeat(it)+" ") } ?: 0
        val list = line.startsWith("- ") || line.startsWith("* ")
        val checked = when {
            !list || line.length>5 && line[5]!=' ' -> null
            line.startsWith("[ ]",2) -> false
            line.startsWith("[x]",2,ignoreCase=true) -> true
            else -> null
        }
        val body = line.drop(when {
            heading != 0 -> heading+1
            checked != null -> 6
            list -> 2
            else -> 0
        })
        val runs = buildList {
            var offset = 0
            for (match in emphasis.findAll(body)) {
                if (match.range.first > offset) add(TextRun(body.substring(offset,match.range.first)))
                val bold = match.groups[1] != null
                add(TextRun(match.groupValues[if (bold) 1 else 2],bold,!bold))
                offset = match.range.last+1
            }
            if (offset < body.length) add(TextRun(body.substring(offset)))
        }
        MarkdownLine(runs,heading,list && checked == null,checked)
    }
}

fun TextElement.toggle(line: Int): TextElement {
    val lines = markdownText.split('\n').toMutableList()
    val state = Markdown.parse(markdownText).getOrNull(line)?.checked ?: return this
    lines[line] = lines[line].replaceRange(3,4,if (state) " " else "x")
    return copy(markdownText=lines.joinToString("\n"))
}
