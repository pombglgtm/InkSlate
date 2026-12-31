package com.inkslate.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.inkslate.canvas.*
import com.inkslate.pdf.*
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = InkApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorExportTest {
    private val pane = DocumentPaneSession("test", PageScene("page", 384f, 144f))
    private val inks = listOf("#082B58", "#A14274", "#93D733").map { requireNotNull(parseRgb(it)) }

    @Test fun archivedMarkersRetainOpaqueRgbLayerAndSeparateOpacity() {
        // Synthetic ColorExportTest pages generated on the M2 and M4 branches.
        for (version in listOf("m2","m4")) {
            val bytes = requireNotNull(javaClass.getResourceAsStream("/$version-marker.cbor")).use { it.readBytes() }
            val old = PageCodec.decode(bytes)
            val marker = old.elements.filterIsInstance<StrokeElement>().single { it.brushType == BrushType.HIGHLIGHTER }
            assertEquals(0xff93d733.toInt(),marker.colorArgb)
            assertEquals(.38f,marker.alpha,0f)
            assertTrue(marker.underlay)
            val encoded = PageCodec.encode(old)
            // M3 added an explicit underlay field to every stroke, including the default value.
            if (version == "m4") assertArrayEquals(bytes,encoded)
            else assertEquals(bytes.size+10*old.elements.size,encoded.size)
            assertEquals(old,PageCodec.decode(encoded))
            val reader = DocumentPaneSession("legacy",old)
            reader.tools = PenBox(preset=Preset(BrushType.HIGHLIGHTER,Color.BLACK,48f,.65f))
            val image = Bitmap.createBitmap(384,144,Bitmap.Config.ARGB_8888)
            val sheet = Sheet(reader,ViewportTransform(),384f,144f,PageTemplate.BLANK,null,false)
            InkRenderer().drawScene(Canvas(image),384,144,Frame(listOf(sheet),false,1))
            val pixel = image.getPixel(192,120)
            assertTrue(Color.red(pixel) in 212..216)
            assertTrue(Color.green(pixel) in 237..241)
            assertTrue(Color.blue(pixel) in 168..173)
        }
    }

    @Test fun markerOpacityIsAppliedOnceInFrontSceneShapeCborVectorAndPng() = runBlocking {
        val opacities = listOf(.15f,.38f,.65f)
        val renderer = InkRenderer(failed = { _, error -> throw error })
        val sheet = Sheet(pane,ViewportTransform(),384f,144f,PageTemplate.BLANK,null,false)
        fun bitmap() = Bitmap.createBitmap(384,144,Bitmap.Config.ARGB_8888)
        fun near(expected: Int,actual: Int) = assertEquals(expected.toDouble(),actual.toDouble(),1.0)
        val overlay = GestureOverlay(RuntimeEnvironment.getApplication(),{}, { fail() })
        overlay.layout(0,0,384,144)
        for ((i,alpha) in opacities.withIndex()) {
            val y = 24f+48*i
            val pen = Preset(BrushType.HIGHLIGHTER,Color.BLACK,12f,alpha)
            pane.tools = PenBox(preset=pen)
            // Exercise the freehand front-buffer path, including repeated passes over the same pixels.
            val input = InkGesture(pane,Tool.INK,Vec2(48f,y),1f,1f,writing=WritingOptions(highlighterStraighten=false))
            for ((n,x) in listOf(48f,200f,320f,320f,200f,48f).withIndex())
                input.append(StrokePoint(x,y,1f,0f,0f,500L+n))
            val preview = input.preview(null) as Preview.Trace
            assertEquals(alpha,preview.style.alpha,0f)
            for (dark in listOf(false,true)) {
                val front = bitmap()
                val id = (2*i+if (dark) 1 else 0).toLong()
                renderer.front.begin(id)
                val packet = Segment(id,ViewportTransform(),384f,144f,preview,dark)
                renderer.onDrawFrontBufferedLayer(Canvas(front),384,144,packet)
                near((255*alpha).roundToInt(),Color.alpha(front.getPixel(192,y.toInt())))
                val figure = ShapeElement("shape",Bounds(48f,y,320f,y+15),Color.BLACK,1,
                    brushType=pen.brush,lineWidth=pen.width,alpha=preview.style.alpha)
                overlay.show(pane,packet.copy(preview=Preview.Object(figure,1,false)))
                val held = bitmap()
                overlay.draw(Canvas(held))
                near((255*alpha).roundToInt(),Color.alpha(held.getPixel(192,y.toInt())))
                overlay.clear()
            }
            assertTrue(input.finish())
        }
        val stored = PageCodec.encode(pane.scene)
        val scene = PageCodec.decode(stored)
        val strokes = scene.elements.filterIsInstance<StrokeElement>()
        assertEquals(opacities,strokes.map { it.alpha })
        assertTrue(strokes.all { it.colorArgb == Color.BLACK })
        assertArrayEquals(stored,PageCodec.encode(scene))
        for (dark in listOf(false,true)) {
            val image = bitmap()
            renderer.frame = Frame(listOf(sheet),dark,1)
            renderer.onDrawMultiBufferedLayer(Canvas(image),384,144,emptyList())
            for ((i,alpha) in opacities.withIndex()) {
                val expected = if (dark) 34+(148-34)*alpha else 255*(1-alpha)
                near(expected.roundToInt(),Color.red(image.getPixel(192,24+48*i)))
            }
        }
        val folder = RuntimeEnvironment.getApplication().cacheDir
        val pdf = File(folder,"markers.pdf")
        val png = File(folder,"markers.png")
        val plan = DocumentPagePlan(listOf(PlannedPage("page",null,384f,144f)))
        VectorExport.write(null,plan,pdf,{ scene })
        PDDocument.load(pdf).use {
            val page = it.getPage(0)
            assertFalse(page.resources.xObjectNames.iterator().hasNext())
            val states = page.resources.extGStateNames.map { name -> page.resources.getExtGState(name) }
            assertEquals(opacities,states.map { state -> state.strokingAlphaConstant }.sorted())
            assertEquals(opacities,states.map { state -> state.nonStrokingAlphaConstant }.sorted())
        }
        PngExport.write(null,plan,png,{ scene })
        val pngImage = BitmapFactory.decodeFile(png.absolutePath)
        for ((i,alpha) in opacities.withIndex())
            near((255*(1-alpha)).roundToInt(),Color.red(pngImage.getPixel(1536,(24+48*i)*8)))
    }

    @Test fun straightMarkersUseTheSameSingleOpacityFromMovingOverlayToVeilAndExport() = runBlocking {
        val dir = File("../build/reports/v1.1-wave-b/samples/ink").apply { mkdirs() }
        val alpha = listOf(.15f,.38f,.65f)
        val color = inks[1]
        fun bitmap() = Bitmap.createBitmap(384,144,Bitmap.Config.ARGB_8888)
        fun expected(a: Float) = (255f+(Color.red(color)-255f)*a).roundToInt()
        val app = RuntimeEnvironment.getApplication()
        val overlay = GestureOverlay(app,{}, { fail() }).apply { layout(0,0,384,144) }
        for ((i,a) in alpha.withIndex()) {
            val y = 24f+i*48f
            pane.tools = PenBox(preset=Preset(BrushType.HIGHLIGHTER,color,18f,a))
            val input = InkGesture(pane,Tool.INK,Vec2(48f,y),1f,1f)
            input.append(StrokePoint(48f,y,.2f,0f,0f,0L))
            for ((n,x) in listOf(275f,320f,245f,288f,320f).withIndex()) {
                input.append(StrokePoint(x,y+if (n%2==0) 9f else -8f,.7f,0f,0f,10L+n))
                val strip = input.preview(null) as Preview.Strip
                assertFalse(input.frontInk)
                for (dark in listOf(false,true)) {
                    overlay.show(pane,Segment(i.toLong(),ViewportTransform(),384f,144f,strip,dark))
                    val front = bitmap()
                    overlay.draw(Canvas(front))
                    assertEquals((255*a).roundToInt(),Color.alpha(front.getPixel(192,y.toInt())))
                    assertEquals(0,Color.alpha(front.getPixel(192,y.toInt()+10)))
                    if (x<300) assertEquals(0,Color.alpha(front.getPixel(304,y.toInt())))
                }
            }
            assertTrue(input.finish())
            overlay.clear()
        }
        val bytes = PageCodec.encode(pane.scene)
        dir.resolve("straight.bin").writeBytes(bytes)
        val scene = PageCodec.decode(bytes)
        val markers = scene.elements.filterIsInstance<StrokeElement>()
        assertEquals(alpha,markers.map { it.alpha })
        assertTrue(markers.all { it.points.size==2 && it.points[0].y==it.points[1].y &&
            it.brushType==BrushType.HIGHLIGHTER && it.underlay && it.colorArgb==color && it.baseWidth==18f })
        val sheet = Sheet(pane,ViewportTransform(),384f,144f,PageTemplate.BLANK,null,false)
        for (dark in listOf(false,true)) {
            val frame = Frame(listOf(sheet),dark,1)
            val display = bitmap()
            InkRenderer().drawScene(Canvas(display),384,144,frame)
            val veil = ResizeVeil(app)
            veil.cover(frame,384,144,1L,1L)
            assertTrue(display.sameAs(requireNotNull(veil.snapshot)))
            veil.clear()
            dir.resolve("straight-dark-$dark.png").outputStream().use {
                assertTrue(display.compress(Bitmap.CompressFormat.PNG,100,it))
            }
            for ((i,a) in alpha.withIndex()) {
                val red = Color.red(display.getPixel(192,24+48*i))
                if (dark) assertTrue(red>34) else assertTrue(red in expected(a)-1..expected(a)+1)
            }
        }
        val plan = DocumentPagePlan(listOf(PlannedPage("page",null,384f,144f)))
        val pdf = dir.resolve("straight.pdf")
        VectorExport.write(null,plan,pdf,{ scene })
        PDDocument.load(pdf).use { doc ->
            val resources = doc.getPage(0).resources
            assertFalse(resources.xObjectNames.iterator().hasNext())
            val states = resources.extGStateNames.map { resources.getExtGState(it) }
            assertEquals(alpha,states.map { it.strokingAlphaConstant }.sorted())
            assertEquals(alpha,states.map { it.nonStrokingAlphaConstant }.sorted())
            assertTrue(states.all { it.cosObject.getDictionaryObject(COSName.BM)==COSName.MULTIPLY })
        }
        val png = dir.resolve("straight.png")
        PngExport.write(null,plan,png,{ scene })
        val image = BitmapFactory.decodeFile(png.path)
        for ((i,a) in alpha.withIndex()) {
            val red = Color.red(image.getPixel(1536,(24+48*i)*8))
            println("auto-straight alpha=$a PDF Multiply PNG red=$red expected=${expected(a)}")
            assertTrue(red in expected(a)-1..expected(a)+1)
        }
    }

    @Test fun coveredAndRevealedMaskMatchOverlayAndVeilInBothThemes() {
        val dir = File("../build/reports/v1.1-wave-b/samples/ink").apply { mkdirs() }
        val app = RuntimeEnvironment.getApplication()
        val overlay = GestureOverlay(app,{}, { fail() }).apply { layout(0,0,384,144) }
        val sheet = Sheet(pane,ViewportTransform(),384f,144f,PageTemplate.BLANK,null,false)
        val ink = StrokeElement("answer",BrushType.BALLPOINT,Color.BLACK,14f,1f,
            listOf(StrokePoint(24f,72f,.5f,0f,0f,0),StrokePoint(360f,72f,.5f,0f,0f,10)),0)
        val strip = TapeElement("quiz",Bounds(72f,49f,312f,95f),0xff51bbae.toInt(),1)
        pane.add(ink)
        pane.add(strip)
        fun bitmap() = Bitmap.createBitmap(384,144,Bitmap.Config.ARGB_8888)
        for (dark in listOf(false,true)) for (open in listOf(false,true)) {
            val tape = strip.copy(revealed=open)
            pane.updateElement(tape)
            val frame = Frame(listOf(sheet),dark,1)
            val preview = bitmap()
            overlay.show(pane,Segment(10,ViewportTransform(),384f,144f,Preview.Strip(tape),dark))
            overlay.draw(Canvas(preview))
            assertEquals(if (open) 35 else 255,Color.alpha(preview.getPixel(192,72)))
            if (open) {
                val edge = (90..290).map { x -> Color.alpha(preview.getPixel(x,49)) }
                assertTrue(edge.any { it>=230 } && edge.any { it==35 })
            }
            overlay.clear()
            val image = bitmap()
            InkRenderer().drawScene(Canvas(image),384,144,frame)
            val veil = ResizeVeil(app)
            veil.cover(frame,384,144,1,1)
            assertTrue(image.sameAs(requireNotNull(veil.snapshot)))
            veil.clear()
            val center = image.getPixel(192,72)
            if (!open) assertEquals(strip.colorArgb,center)
            else {
                assertNotEquals(strip.colorArgb,center)
                assertNotEquals(image.getPixel(192,60),center)
            }
            dir.resolve("tape-dark-$dark-revealed-$open.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it))
            }
        }
    }

    private fun stroke(brush: BrushType, index: Int) {
        val y = 24f + 48f * index
        pane.tools = PenBox(preset = Preset(brush, -1, 12f)).withInkColor(inks[index])
        val input = InkGesture(pane, Tool.INK, Vec2(48f, y), 1f, 1f)
        input.append(StrokePoint(48f, y, 1f, 0f, 0f, 500))
        input.append(StrokePoint(320f, y, 1f, 0f, 0f, 600))
        assertTrue(input.finish())
    }

    @Test fun customInksSurviveLassoUndoDarkDisplayCborAndVectorAndPngExport() = runBlocking {
        stroke(BrushType.FOUNTAIN_PEN, 0)
        stroke(BrushType.BALLPOINT, 1)
        stroke(BrushType.HIGHLIGHTER, 2)
        pane.tools = pane.tools.copy(tool = Tool.LASSO)
        pane.lasso(Bounds(10f, 50f, 360f, 93f).corners)
        assertEquals(1, pane.selected.size)
        assertEquals(inks[1], pane.selectedInkColor())
        val changed = requireNotNull(parseRgb("#007BD2"))
        pane.transform(color = changed)
        assertEquals(changed, pane.selectedInkColor())
        pane.undo()
        assertEquals(inks[1], (pane.scene.elements[1] as StrokeElement).colorArgb)
        pane.redo()
        val expected = listOf(inks[0], changed, inks[2])
        val stored = PageCodec.encode(pane.scene)
        val image = Bitmap.createBitmap(384, 144, Bitmap.Config.ARGB_8888)
        val renderer = InkRenderer(failed = { _, error -> throw error })
        val sheet = Sheet(pane, ViewportTransform(), 384f, 144f, PageTemplate.BLANK, null, false)
        renderer.frame = Frame(listOf(sheet), true, 1)
        renderer.onDrawMultiBufferedLayer(Canvas(image), 384, 144, emptyList())
        assertTrue(Color.luminance(image.getPixel(192, 24)) > Color.luminance(inks[0]))
        assertArrayEquals(stored, PageCodec.encode(pane.scene))
        val scene = PageCodec.decode(stored)
        assertEquals(expected, scene.elements.filterIsInstance<StrokeElement>().map { it.colorArgb })
        assertEquals(.38f, (scene.elements.last() as StrokeElement).alpha, 0f)

        val folder = File("../build/reports/m2/feedback/color-samples").apply { mkdirs() }
        File(folder, "page.bin").writeBytes(stored)
        val source = File(folder, "source.pdf")
        val target = File(folder, "ink.pdf")
        val png = File(folder, "ink.png")
        PDDocument().use { pdf ->
            pdf.addPage(PDPage(PDRectangle(384f, 144f)))
            pdf.save(source)
        }
        val original = source.readBytes()
        val plan = PlannedPage("page", 0, 384f, 144f)
        VectorExport.write(source, DocumentPagePlan(listOf(plan)), target, { scene })
        assertArrayEquals(original, source.readBytes())
        PDDocument.load(target).use { pdf ->
            val content = pdf.getPage(0).contents.bufferedReader(Charsets.US_ASCII).use { it.readText() }
            File(folder, "content.txt").writeText(content)
            for (operator in listOf("rg", "RG")) {
                val colors = content.lineSequence().filter { it.endsWith(" $operator") }.map { line ->
                    val (r, g, b) = line.substringBeforeLast(' ').split(' ').map { (it.toFloat() * 255).roundToInt() }
                    Color.rgb(r, g, b)
                }.toList()
                assertEquals(listOf(inks[2], inks[0], changed), colors)
            }
        }
        PngExport.write(null, DocumentPagePlan(listOf(plan.copy(sourcePdfPageIndex = null))), png, { scene })
        val bitmap = BitmapFactory.decodeFile(png.absolutePath)
        assertEquals(3072, bitmap.width)
        assertEquals(1152, bitmap.height)
        assertEquals(inks[0], bitmap.getPixel(1536, 192))
        assertEquals(changed, bitmap.getPixel(1536, 576))
        val marker = bitmap.getPixel(1536, 960)
        assertTrue(Color.red(marker) in 212..216)
        assertTrue(Color.green(marker) in 237..241)
        assertTrue(Color.blue(marker) in 172..176)
    }
}
