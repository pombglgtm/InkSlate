package com.inkslate.pdf

import com.inkslate.canvas.*
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.*
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.*
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PdfIntegrationTest {
    private val samples = File("../build/reports/m2/samples", System.getProperty("inkslate.samples") ?: "local")
        .apply { mkdirs() }
    private val source = File(samples, "source.pdf")

    @Before fun create() {
        SourcePdf.initialize(RuntimeEnvironment.getApplication())
        SourcePdf.initialize(RuntimeEnvironment.getApplication())
        PDDocument().use { doc ->
            val root = PDDocumentOutline()
            doc.documentCatalog.documentOutline = root
            repeat(4) { i ->
                val page = PDPage(PDRectangle(620f, 840f)).apply {
                    cropBox = PDRectangle(10f, 20f, 590f, 790f)
                    rotation = i * 90
                }
                doc.addPage(page)
                PDPageContentStream(doc, page).use {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA, 16f)
                    it.newLineAtOffset(64f, 702f)
                    it.showText("InkSlate Vector Test Page ${i + 1}")
                    it.endText()
                    it.transform(Matrix.getTranslateInstance(40f, 30f))
                    it.addRect(5f, 5f, 10f, 10f)
                    it.clip()
                }
                val item = PDOutlineItem().apply { title = "Chapter $i"; setDestination(page) }
                if (i == 1) root.firstChild.addLast(item) else root.addLast(item)
            }
            doc.save(source)
        }
    }

    private fun ink(p: PlannedPage): PageScene {
        val points = listOf(StrokePoint(50f, 100f, .4f, 0f, 0f, 1),
            StrokePoint(110f, 99f, .7f, 0f, 0f, 2), StrokePoint(260f, 100f, .6f, 0f, 0f, 3))
        val styles = listOf(BrushType.FOUNTAIN_PEN, BrushType.BALLPOINT, BrushType.HIGHLIGHTER)
        val strokes = styles.mapIndexed { i, style ->
            StrokeElement("s$i", style, listOf(0xff234581, 0xff998822, 0xffffce22)[i].toInt(),
                listOf(4f, 2f, 18f)[i], if (i == 2) .35f else .9f,
                points.map { it.copy(y = it.y + ((i + 1) % 3) * 40f) }, i)
        }
        return PageScene(p.pageId, p.width, p.height, strokes)
    }

    @Test fun vectorStreamsSurviveReorderAndInkIsAppendedInIsolation() = runBlocking {
        val original = source.readBytes()
        val plan = PDDocument.load(source).use { pdf ->
            DocumentPagePlan(pdf.pages.mapIndexed { i, page ->
                val box = page.box()
                PlannedPage("p$i", i, box.width, box.height)
            }).move(3, 0).insert(2, PlannedPage("note", null, 610f, 810f, PageTemplate.CORNELL))
        }
        val file = File(samples, "annotated.pdf")
        val progress = mutableListOf<Int>()
        VectorExport.write(source, plan, file, ::ink) { progress.add(it) }
        assertEquals((1..5).toList(), progress)
        assertArrayEquals(original, source.readBytes())
        assertTrue(file.length() > 0)
        PDDocument.load(file).use { pdf ->
            assertEquals(5, pdf.numberOfPages)
            listOf(3, 0, null, 1, 2).forEachIndexed { i, src ->
                val page = pdf.getPage(i)
                val text = PDFTextStripper().apply {
                    sortByPosition = true
                    startPage = i+1
                    endPage = i+1
                }.getText(pdf).trim()
                val streams = page.contentStreams.asSequence().map { it.toByteArray().decodeToString() }.toList()
                val appended = streams.last()
                if (src != null) {
                    assertEquals("InkSlate Vector Test Page ${src + 1}", text)
                    assertEquals(src * 90, page.rotation)
                    assertEquals(10f, page.cropBox.lowerLeftX, 0f)
                    assertEquals(20f, page.cropBox.lowerLeftY, 0f)
                    assertEquals("q", streams.first().trim())
                    assertTrue(streams[1].contains(" cm"))
                    assertTrue(appended.trimStart().startsWith("Q"))
                    val start = listOf("60 710 m", "110 70 m", "550 120 m", "500 760 m")[src]
                    assertTrue(appended, appended.contains(start))
                } else {
                    assertEquals("", text)
                    assertTrue(appended.contains("610 810 re"))
                    assertTrue(appended.contains("164.7"))
                }
                assertFalse(page.resources.xObjectNames.any())
                assertTrue(appended.contains("h\nf"))
                assertTrue(appended.contains("1 J") && appended.contains("1 j") && appended.contains("2 w"))
                assertTrue(appended.contains("0 J") && appended.contains("18 w"))
                assertTrue(appended.indexOf("18 w") < appended.indexOf("2 w"))
                assertEquals(3, appended.lines().count { it.endsWith(" gs") })
                assertTrue(appended.lines().count { it == "S" } >= 2)
                val states = page.resources.extGStateNames.map { page.resources.getExtGState(it) }
                val marker = states.single { it.cosObject.getDictionaryObject(COSName.BM) == COSName.MULTIPLY }
                assertEquals(.35f, marker.strokingAlphaConstant, .0001f)
                assertEquals(.35f, marker.nonStrokingAlphaConstant, .0001f)
                assertTrue(states.any { it.nonStrokingAlphaConstant == .9f })
            }
        }
    }

    @Test fun notebookOnlyTemplatesAndEmptyText() = runBlocking {
        val plan = DocumentPagePlan(PageTemplate.entries.map { PlannedPage(it.name, null, 400f, 500f, it) })
        val file = File(samples, "notebook.pdf")
        VectorExport.write(null, plan, file, ::ink)
        val result = mutableListOf<String>()
        SourcePdf.extract(file, plan.pages.indices.toList()) { _, text -> result.add(text) }
        assertEquals(List(5) { "" }, result)
        PDDocument.load(file).use { pdf ->
            fun commands(i: Int) = pdf.getPage(i).contents.use { it.readBytes().decodeToString() }
            assertTrue(commands(2).contains(" c\n"))
            assertTrue(commands(3).lines().count { it == "S" } > commands(1).lines().count { it == "S" })
        }
    }

    @Test fun nestedOutlineCycleAndDepthLimit() {
        val nodes = SourcePdf.outline(source)
        assertEquals(listOf(0, 2, 3), nodes.map { it.sourcePdfPageIndex })
        assertEquals(1, nodes.first().children.single().sourcePdfPageIndex)
        PDDocument.load(source).use { pdf ->
            val first = pdf.documentCatalog.documentOutline.firstChild
            first.cosObject.setItem(COSName.NEXT, first)
            first.firstChild.cosObject.setItem(COSName.FIRST, first)
            assertEquals(1, SourcePdf.outline(pdf).single().children.size)
            var current = first
            repeat(60) {
                val child = PDOutlineItem()
                current.cosObject.setItem(COSName.FIRST, child)
                current = child
            }
            assertEquals(32, generateSequence(SourcePdf.outline(pdf).single()) { it.children.firstOrNull() }.count())
        }
    }

    @Test fun extractionUsesSourceIndexAndCanResume() = runBlocking {
        val pages = mutableMapOf<Int, String>()
        SourcePdf.extract(source, listOf(2, 0)) { i, text -> pages[i] = text }
        assertEquals(mapOf(2 to "InkSlate Vector Test Page 3", 0 to "InkSlate Vector Test Page 1"), pages)
    }

    @Test fun cancellationNeverPublishesPartialSourceAndStopsBetweenPages() = runBlocking {
        val dir = File.createTempFile("pdf", "dir", samples).apply { delete() }
        val job = launch {
            SourcePdf.import(dir, source::inputStream, {}, { _, _ ->
                currentCoroutineContext().cancel()
            }) { fail("cancelled import must never commit") }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(dir.exists())
        val seen = mutableListOf<Int>()
        val index = launch {
            SourcePdf.extract(source, listOf(0, 1, 2, 3)) { i, _ ->
                seen.add(i)
                cancel()
            }
        }
        index.join()
        assertTrue(index.isCancelled)
        assertEquals(listOf(0), seen)
    }

    @Test fun inheritedResourcesRemainSelectableWhenOriginalTreeIsReplaced() = runBlocking {
        val inherited = File(samples, "inherited.pdf")
        PDDocument.load(source).use { pdf ->
            val first = pdf.getPage(0)
            val root = pdf.documentCatalog.pages.cosObject
            root.setItem(COSName.RESOURCES, first.resources)
            root.setItem(COSName.CROP_BOX, first.cropBox)
            first.cosObject.removeItem(COSName.RESOURCES)
            first.cosObject.removeItem(COSName.CROP_BOX)
            pdf.save(inherited)
        }
        val plan = DocumentPagePlan(listOf(PlannedPage("keep", 0, 590f, 790f)))
        val file = File(samples, "inherited-out.pdf")
        VectorExport.write(inherited, plan, file, ::ink)
        PDDocument.load(file).use {
            assertEquals(1, it.numberOfPages)
            assertEquals(590f, it.getPage(0).cropBox.width, 0f)
            assertTrue(it.getPage(0).resources.fontNames.any())
            assertEquals("InkSlate Vector Test Page 1", PDFTextStripper().getText(it).trim())
        }
        val before = inherited.readBytes()
        assertTrue(runCatching { VectorExport.write(inherited, plan, inherited, ::ink) }.isFailure)
        assertArrayEquals(before, inherited.readBytes())
    }

    @Test fun atomicCopyCommitRollbackAndExistingDirectoryGuard() = runBlocking {
        val dir = File.createTempFile("pdf", "dir", samples).apply { delete() }
        suspend fun copy(fail: Boolean) = SourcePdf.import(dir, source::inputStream, {}, { f, n ->
            assertEquals(4, n)
            assertEquals("source.pdf", f.name)
            assertFalse(File(dir, "source.pdf.tmp").exists())
            assertArrayEquals(source.readBytes(), f.readBytes())
        }) {
            if (fail) throw IOException("transaction failed")
            it
        }
        try {
            assertEquals(PdfFailure.IO, (runCatching { copy(true) }.exceptionOrNull() as PdfException).failure)
            assertFalse(dir.exists())
            val sizes = copy(false)
            assertEquals(listOf(590f, 790f, 590f, 790f), sizes.map { it.width })
            assertTrue(runCatching { copy(false) }.isFailure)
            assertArrayEquals(source.readBytes(), File(dir, "source.pdf").readBytes())
        } finally { File(dir, "source.pdf").delete(); dir.delete() }
    }

    @Test fun corruptAndEncryptedAreRejectedBeforeCommit() = runBlocking {
        val encrypted = File(samples, "encrypted.pdf")
        PDDocument.load(source).use { pdf ->
            pdf.protect(StandardProtectionPolicy("owner", "password", AccessPermission()))
            pdf.save(encrypted)
        }
        for ((bytes, error) in listOf("broken".toByteArray() to PdfFailure.INVALID,
            encrypted.readBytes() to PdfFailure.ENCRYPTED)) {
            val dir = File.createTempFile("pdf", "dir", samples).apply { delete() }
            val cause = runCatching {
                SourcePdf.import(dir, bytes::inputStream, {}, { _, _ -> fail() }) { fail() }
            }.exceptionOrNull()
            assertEquals(error, (cause as PdfException).failure)
            assertFalse(dir.exists())
        }
    }
}
