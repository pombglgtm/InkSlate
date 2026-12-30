package com.inkslate.storage

import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import com.inkslate.canvas.*
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperBackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(app,Library::class.java).allowMainThreadQueries().build()
    private val dao = db.dao()
    private val root = app.filesDir
    private val store = PageFiles(AtomicPageFileStore(root),dao)
    private val evidence = File("../build/reports/polish-w3/samples/archives").apply { mkdirs() }
    private fun archive(checkpoint: (String)->Unit = {}) =
        LibraryBackup(root,db,store,{ _,_,_ -> error("unexpected PDF") },checkpoint=checkpoint)
    private val assets = ImageAssets(root,"doc")
    private val photo = Bitmap.createBitmap(64,32,Bitmap.Config.ARGB_8888)
    private lateinit var doc: DocumentEntity
    private lateinit var first: PageEntity
    private lateinit var orphan: String
    private val full = File(app.cacheDir,"all.zip")
    private val single = File(app.cacheDir,"single.zip")
    private fun path(name: String,id: String="doc") = "documents/$id/assets/$name"

    @Before fun fill() = runBlocking {
        val blue = assets.store(photo.apply { eraseColor(Color.BLUE) }).name
        val red = assets.store(photo.apply { eraseColor(Color.RED) }).name
        orphan = assets.store(photo.apply { eraseColor(Color.GREEN) }).name
        doc = DocumentEntity("doc",null,"自定义","A4",600f,800f,"BLANK",
            defaultBackgroundAsset=blue,defaultBackgroundMode=BackgroundMode.FIT)
        first = PageEntity("p","doc",0,600f,800f,"BLANK",backgroundAssetName=red)
        dao.create(doc,first)
        dao.insertPage(first.copy(id="q",pageIndex=1))
        store.save("doc",PageScene("p",600f,800f,listOf(TextElement("t",Bounds(1f,2f,50f,50f),1,0,"保留"))))
        doc = checkNotNull(dao.document("doc"))
        archive().export(full)
        archive().export(single,"doc")
    }
    @After fun close() = db.close()

    private fun entries(file: File) = ZipFile(file).use { zip ->
        zip.entries().asSequence().associate { it.name to zip.getInputStream(it).readBytes() }.toMutableMap()
    }
    private fun manifest(data: Map<String,ByteArray>) =
        archiveJson.decodeFromString<BackupManifest>(data.getValue("manifest.json").decodeToString())
    private fun pack(data: Map<String,ByteArray>,manifest: BackupManifest): ByteArray {
        val out=ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name,body) in data + ("manifest.json" to archiveJson.encodeToString(manifest).encodeToByteArray())) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun defaultsAndRepeatedPageReferencesAreSelfContainedUnderFullAndSingleRestore() = runBlocking {
        val names = listOf(doc.defaultBackgroundAsset!!,first.backgroundAssetName!!)
        val wanted = names.associateWith { root.resolve(path(it)).readBytes() }
        for (file in listOf(full,single)) {
            val data=entries(file)
            val m=manifest(data)
            assertEquals(1,m.version)
            assertEquals(names.map { path(it) }.toSet(),data.keys.filter { "/assets/" in it }.toSet())
            assertFalse(path(orphan) in data)
            for (name in names) {
                assertEquals(root.resolve(path(name)).sha(),m.sha256[path(name)])
                assertArrayEquals(wanted[name],data[path(name)])
            }
            file.copyTo(evidence.resolve("background-"+file.name),overwrite=true)
        }
        assertTrue(root.resolve(path(names[0])).delete())
        full.inputStream().use { assertEquals(BackupType.FULL_LIBRARY,archive().restore(it,true)) }
        assertEquals(doc,dao.document("doc"))
        assertEquals(first,dao.firstPage("doc"))
        single.inputStream().use { assertEquals(BackupType.SINGLE_DOCUMENT,archive().restore(it,false)) }
        val imported=dao.allDocs().single { it.id!="doc" }
        assertEquals(doc.copy(id=imported.id),imported)
        assertNotEquals(first.id,dao.firstPage(imported.id)!!.id)
        for (id in listOf(doc.id,imported.id)) {
            assertEquals(2,dao.pages(id).size)
            assertTrue(dao.pages(id).all { it.backgroundAssetName==names[1] && it.backgroundMode==BackgroundMode.FILL })
            assertEquals(BackgroundMode.FIT,dao.document(id)!!.defaultBackgroundMode)
            for (name in names) assertArrayEquals(wanted[name],root.resolve(path(name,id)).readBytes())
            assertEquals(Color.RED,ImageAssets(root,id).read(names[1]).getPixel(0,0))
            assertEquals(Color.BLUE,ImageAssets(root,id).read(names[0]).getPixel(0,0))
            println("RESTORED $id ${dao.document(id)} ${dao.pages(id)}")
        }
        assertEquals(2,dao.global("保留").size)
        archive().export(evidence.resolve("background-readback.zip"))
    }

    @Test fun invalidReferenceOrMissingAssetIsRejectedBeforeTheSwitchEvenWithAMatchingInventory() = runBlocking {
        val payload=entries(full)
        val m=manifest(payload)
        val goodName=path(first.backgroundAssetName!!)
        val sentinel=root.resolve(path(orphan)).readBytes()
        val samples = evidence.resolve("rejected").apply { mkdirs() }
        var number = 0
        suspend fun refuse(label: String,body: ByteArray) {
            var entered=false
            val result=runCatching { archive().restore(body.inputStream(),true) { entered=true } }
            assertTrue(label,result.isFailure)
            assertFalse(label,entered)
            assertEquals(listOf(doc),dao.allDocs())
            assertArrayEquals(sentinel,root.resolve(path(orphan)).readBytes())
            assertFalse(root.resolve("restore.journal").exists())
            assertEquals(first,dao.firstPage(doc.id))
            val sample = samples.resolve("case-${++number}.zip")
            sample.writeBytes(body)
            println("REJECT ${sample.name} $label ${result.exceptionOrNull()?.javaClass?.simpleName}")
        }
        for (name in listOf("../evil.png","a/b.png","a\\b.png","C:/bad.png","A".repeat(121)+".png","x.jpg","missing.png")) {
            refuse("page $name",pack(payload,m.copy(pages=listOf(first.copy(backgroundAssetName=name),m.pages[1]))))
            refuse("default $name",pack(payload,m.copy(documents=listOf(doc.copy(defaultBackgroundAsset=name)))))
        }
        refuse("stripped-page",pack(payload-goodName,m.copy(sha256=m.sha256-goodName)))
        val default=path(doc.defaultBackgroundAsset!!)
        refuse("stripped-default",pack(payload-default,m.copy(sha256=m.sha256-default)))
        refuse("bad-hash",pack(payload+(goodName to sentinel),m))
        val corrupt=app.cacheDir.resolve("bad.png").apply { writeText("not a PNG") }
        refuse("undecodable",pack(payload+(goodName to corrupt.readBytes()),m.copy(sha256=m.sha256+(goodName to corrupt.sha()))))
        val oversized = app.cacheDir.resolve("oversized.png")
        oversized.outputStream().use {
            val wide = Bitmap.createBitmap(2049,1,Bitmap.Config.ARGB_8888)
            assertTrue(wide.compress(Bitmap.CompressFormat.PNG,100,it))
        }
        refuse("oversized",pack(payload+(goodName to oversized.readBytes()),
            m.copy(sha256=m.sha256+(goodName to oversized.sha()))))
        refuse("single-missing",pack(payload-goodName,
            m.copy(type=BackupType.SINGLE_DOCUMENT,sha256=m.sha256-goodName)))
        refuse("infinite",pack(payload,m.copy(documents=listOf(doc.copy(type="INFINITE_CANVAS")),
            pages=listOf(first))))
        refuse("pdf-origin",pack(payload,m.copy(documents=listOf(doc.copy(type="PDF_DOCUMENT",paperSize="PDF")),
            pages=listOf(first.copy(sourcePdfPageIndex=0),m.pages[1]))))
    }

    @Test fun swapFailureRecoversBothOldAssetCopiesAndMetadata() = runBlocking {
        val original=dao.pages(doc.id)
        val oldFiles=listOf(orphan,doc.defaultBackgroundAsset!!,first.backgroundAssetName!!)
            .associateWith { root.resolve(path(it)).readBytes() }
        dao.renameDocument(doc.id,"原库")
        val protected=dao.document(doc.id)
        for (phase in listOf("retired","swapped")) {
            var reached=false
            val result=runCatching { full.inputStream().use { input ->
                archive { if(it==phase) { reached=true; throw IOException("fault") } }.restore(input,true)
            } }
            assertTrue(reached && result.exceptionOrNull() is IOException)
            assertEquals(protected,dao.document(doc.id))
            assertEquals(original,dao.pages(doc.id))
            for ((name,bytes) in oldFiles) assertArrayEquals(bytes,root.resolve(path(name)).readBytes())
            assertFalse(root.resolve("restore.journal").exists())
            println("PAPER_ROLLBACK $phase oldFiles=${oldFiles.size}")
        }
    }
}
