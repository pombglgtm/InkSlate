package com.inkslate.storage

import com.inkslate.canvas.*
import java.io.File
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class PageStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val store get() = AtomicPageFileStore(temp.root)
    private val main get() = File(temp.root,"documents/doc/pages/a.bin")
    private val first = PageScene("a",40f,50f)
    private val next = first.copy(width=100f)
    @Test fun cleanOverwriteAndStaleTemp() {
        assertEquals(LoadStatus.MISSING,store.read("doc","a").status)
        store.write("doc",first)
        store.write("doc",next)
        File("$main.tmp").writeBytes(PageCodec.encode(first))
        assertEquals(PageRead(next,LoadStatus.OK),store.read("doc","a"))
        assertEquals(first,PageCodec.decode(File("$main.bak").readBytes()))
        assertTrue(File(temp.root,"documents/doc/assets").isDirectory)
    }
    @Test fun truncatedOrCorruptMainNeverPoisonsBackup() {
        store.write("doc",first)
        store.write("doc",next)
        main.writeBytes(main.readBytes().take(8).toByteArray())
        assertEquals(PageRead(first,LoadStatus.RECOVERED),store.read("doc","a"))
        store.write("doc",next)
        main.writeBytes(main.readBytes().apply { this[15] = (this[15].toInt() xor 1).toByte() })
        assertEquals(PageRead(first,LoadStatus.RECOVERED),store.read("doc","a"))
        main.delete()
        assertEquals(LoadStatus.RECOVERED,store.read("doc","a").status)
    }
    @Test fun damagedWithoutBackupIsQuarantined() {
        store.write("doc",first)
        main.writeText("corrupt")
        assertEquals(PageRead(null,LoadStatus.DAMAGED),store.read("doc","a"))
        assertFails { store.write("doc",next) }
        assertEquals("corrupt",main.readText())
    }
    @Test fun rejectWrongPageAndTraversal() {
        store.write("doc",first)
        main.writeBytes(PageCodec.encode(first.copy(pageId="other")))
        assertEquals(LoadStatus.DAMAGED,store.read("doc","a").status)
        assertFails { store.read("../doc","a") }
        assertFails { store.deleteDocument("..") }
    }
    @Test fun pageDeletionRemovesAllGenerationsInOneDocumentOnly() {
        store.write("doc",first)
        store.write("doc",next)
        store.write("doc",first.copy(pageId="b"))
        store.write("other",first)
        File("$main.tmp").writeText("tmp")
        store.deletePage("doc","a")
        assertEquals(LoadStatus.MISSING,store.read("doc","a").status)
        assertFalse(File("$main.tmp").exists())
        assertEquals(LoadStatus.OK,store.read("doc","b").status)
        store.deleteDocument("doc")
        assertEquals(LoadStatus.OK,store.read("other","a").status)
    }
}
