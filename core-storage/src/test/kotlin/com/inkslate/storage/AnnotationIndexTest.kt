package com.inkslate.storage

import com.inkslate.canvas.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class AnnotationIndexTest {
    @get:Rule val root = TemporaryFolder()
    private val files by lazy { AtomicPageFileStore(root.root) }
    private fun path(id: String) = File(root.root,"documents/book/pages/$id.bin")
    private val frame = Bounds(5f,10f,90f,55f)

    @Test fun tenThousandPagesProbeOnlyPresentFilesAndRecognizeEveryKindIncludingRescueCopies() = runBlocking {
        val elements = listOf(
            StrokeElement("s",BrushType.BALLPOINT,-1,2f,1f,listOf(StrokePoint(10f,15f,.6f,0f,0f,10)),0),
            ShapeElement("shape",frame,-1,0),
            TextElement("note",frame,-1,0,"水位"),
            ImageElement("img",frame,-1,0,"paper.png"),
            ExcerptCardElement("card",frame,-1,0,"excerpt",assetName="card.png",sourceDocId="source"),
            TapeElement("tape",frame,-1,0,revealed=true)
        )
        val hits = elements.mapIndexed { i,element ->
            val id = "p${1000*i+1}"
            val scene = PageScene(id,600f,800f,listOf(element))
            files.write("book",scene)
            if (i == 1) assertTrue(path(id).renameTo(File("${path(id)}.bak")))
            if (i == 2) assertTrue(path(id).renameTo(File("${path(id)}.recovery.bin")))
            id
        }.toSet()
        files.write("book",PageScene("p9998",600f,800f,elements))
        files.write("book",PageScene("p9998",600f,800f)) // prior .bak has ink, current is blank
        files.write("book",PageScene("deleted",600f,800f,elements))
        files.write("other",PageScene("p23",600f,800f,elements))
        val checked = mutableListOf<String>()
        val store = PageFiles(files) { doc,page ->
            assertEquals("book",doc)
            checked += page
            true
        }
        val ids = (0 until 10000).mapTo(hashSetOf()) { "p$it" }
        assertEquals(hits,store.annotatedPages(0L,"book",ids))
        assertEquals(hits+"p9998",checked.toSet())
        assertEquals(7,checked.size)
        println("SPARSE rows=${ids.size} membershipReads=${checked.size} annotations=${hits.size}")
    }

    @Test fun corruptFileIsNotSilentlyClassifiedAsBlankAndOldEpochCannotPublish() = runBlocking {
        val page = PageScene("p1",600f,800f,listOf(TapeElement("tape",frame,-1,0)))
        files.write("book",page)
        val store = PageFiles(files) { _,_ -> true }
        val good = path("p1").readBytes()
        path("p1").writeText("damaged")
        val first = runCatching { store.annotatedPages(0L,"book",setOf("p1")) }.exceptionOrNull()
        assertTrue(first is IllegalStateException && first.message!!.contains("损坏"))
        path("p1").writeBytes(good)
        store.replaced(null)
        assertTrue(runCatching { store.annotatedPages(0L,"book",setOf("p1")) }.isFailure)
        assertEquals(setOf("p1"),store.annotatedPages(store.generation,"book",setOf("p1")))
    }
}
