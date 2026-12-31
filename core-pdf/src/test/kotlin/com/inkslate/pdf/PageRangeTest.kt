package com.inkslate.pdf

import org.junit.Assert.*
import org.junit.Test

class PageRangeTest {
    private fun parse(text: String,n: Int = 25): List<Int> {
        val range = PageRange.parse(text,n)
        return (1..n).filter { it in range }.also { assertEquals(it.size,range.count) }
    }

    @Test fun oneBasedNumbersAreDeduplicatedInLogicalOrder() {
        assertEquals(listOf(1),parse("1",1))
        assertEquals(listOf(2,3,4),parse(" 2 - 4 "))
        assertEquals(listOf(10,11,12,180),parse("180, 10-12，10",180))
        assertEquals(listOf(1,2,3,4,5,12)+(18..25),parse("1-5, 12, 18-25"))
        assertEquals((1..9).toList(),parse("7  3 - 6，\t1-3, 6 - 8 9-9"))
        assertEquals(listOf(1,2,3,25),parse(" 25，03, 1-2, 02 "))
    }

    @Test fun rejectsTheWholeExpressionWithActionableMessages() {
        for (input in listOf("","   ",",1","1,","1，,2","1,   ,2","1…2","2/3","一","3a",
            "1.2","1-","1 - - 3","--1","1-2-3","0","-1","5-2","26","1-26","99999999999999")) {
            val error = runCatching { parse(input) }.exceptionOrNull()
            assertTrue("accepted '$input'",error is IllegalArgumentException)
            assertTrue("missing hint '$input'",error!!.message.orEmpty().any { it in '一'..'龥' })
        }
        assertTrue(runCatching { parse("1",0) }.isFailure)
    }

    @Test fun veryLargeOverlapsUseIntervalsWithoutExpandingEachPage() {
        val all = PageRange.parse("1-2147483647,7-9，2147483647",Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE,all.count)
        assertTrue(1 in all && Int.MAX_VALUE in all)
        assertFalse(0 in all)
    }
}
