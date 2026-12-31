package com.inkslate.storage

import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Fts4(notIndexed = ["documentId", "pageId", "sourcePdfPageIndex", "content"])
@Entity(tableName = "pdf_text")
data class PdfText(
    val documentId: String,
    val pageId: String,
    val sourcePdfPageIndex: Int,
    val content: String,
    val tokens: String
)

data class PageCount(val documentId: String, val total: Int)
data class SearchHit(val pageId: String, val sourcePdfPageIndex: Int, val snippet: String, val excerptId: String? = null) {
    val textIndex get() = if (sourcePdfPageIndex < 0) -1-sourcePdfPageIndex else null
}

// Safe FTS candidates even for punctuation, operators and unsegmented Chinese. SQLite
// verifies the literal contiguous substring after the token intersection.
internal fun tokens(text: String) = text.lowercase().codePoints().distinct().limit(65536)
    .toArray().joinToString(" ") { "u" + it.toString(16) }

val LIBRARY_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE VIRTUAL TABLE IF NOT EXISTS pdf_text USING FTS4(
                documentId TEXT NOT NULL, pageId TEXT NOT NULL, sourcePdfPageIndex INTEGER NOT NULL,
                content TEXT NOT NULL, tokens TEXT NOT NULL, notindexed=`documentId`, notindexed=`pageId`,
                notindexed=`sourcePdfPageIndex`, notindexed=`content`)"""
        )
    }
}
