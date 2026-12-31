package com.inkslate.pdf

/** Validated 1-based logical page ordinals. Keep disjoint ranges rather than expanding
 * repeated spans. A caller can walk its own ordered page list exactly once. */
class PageRange private constructor(private val spans: List<IntRange>) {
    val count = spans.sumOf { it.last - it.first + 1 }

    operator fun contains(number: Int) = spans.binarySearch {
        when {
            it.last < number -> -1
            it.first > number -> 1
            else -> 0
        }
    } >= 0

    companion object {
        fun parse(input: String,total: Int): PageRange {
            require(total > 0) { "没有可导出的页面" }
            require(input.isNotBlank()) { "请输入页码，例如 1-5, 12, 18-25" }
            var pos = 0
            fun spaces() {
                while (pos < input.length && input[pos].isWhitespace()) pos++
            }
            fun number(): Int {
                val start = pos
                while (pos < input.length && input[pos] in '0'..'9') pos++
                require(pos > start) { "请用数字、短横线、空格或逗号填写页码" }
                val value = input.substring(start,pos).toIntOrNull()
                require(value != null && value in 1..total) { "页码须在 1 到 $total 之间" }
                return value
            }
            val ranges = mutableListOf<IntRange>()
            while (true) {
                spaces()
                val first = number()
                spaces()
                val last = if (input.getOrNull(pos) == '-') {
                    pos++
                    spaces()
                    number().also { spaces() }
                } else first
                require(last >= first) { "起始页不能大于结束页（$first-$last）" }
                ranges.add(first..last)
                if (pos == input.length) break
                if (input[pos] == ',' || input[pos] == '，') pos++
                else require(input[pos-1].isWhitespace()) { "多组页码请用空格或逗号隔开" }
            }
            val merged = mutableListOf<IntRange>()
            for (range in ranges.sortedBy { it.first }) {
                val prior = merged.lastOrNull()
                if (prior == null || range.first-1 > prior.last) merged.add(range)
                else merged[merged.lastIndex] = prior.first..maxOf(prior.last,range.last)
            }
            return PageRange(merged)
        }
    }
}
