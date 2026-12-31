package com.inkslate.notes

import android.content.*
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.os.storage.StorageManager
import android.view.MotionEvent.*
import com.inkslate.canvas.*
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.lifecycle.ViewModelProvider
import com.inkslate.storage.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.robolectric.shadows.StorageVolumeBuilder
import com.tom_roush.pdfbox.pdmodel.encryption.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContextImpl

// Model the system grant independently of the sender's flags. The test provider
// would serve every URI, so an ungranted open or query is observable.
@Implements(className="android.app.ContextImpl",isInAndroidSdk=false)
class ReaderGrants : ShadowContextImpl() {
    @Implementation fun checkUriPermission(uri: Uri,pid: Int,uid: Int,mode: Int): Int =
        if (uri.authority=="reader.test" && uri.lastPathSegment!="ungranted" &&
            pid==Process.myPid() && uid==Process.myUid() && mode==Intent.FLAG_GRANT_READ_URI_PERMISSION)
            PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
}

internal class LoanProvider : ContentProvider() {
    lateinit var file: File
    val queries = AtomicInteger()
    val opens = AtomicInteger()
    var beforeOpen: () -> Unit = {}
    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/pdf"
    override fun query(uri: Uri,projection: Array<out String>?,selection: String?,selectionArgs: Array<out String>?,
                       sortOrder: String?): MatrixCursor {
        queries.incrementAndGet()
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf("课件.pdf")) }
    }
    override fun openFile(uri: Uri,mode: String): ParcelFileDescriptor {
        opens.incrementAndGet()
        beforeOpen()
        if (uri.lastPathSegment=="denied") throw SecurityException("private provider detail")
        return ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun insert(uri: Uri,values: ContentValues?) = error("read only")
    override fun delete(uri: Uri,selection: String?,args: Array<out String>?) = error("read only")
    override fun update(uri: Uri,values: ContentValues?,selection: String?,args: Array<out String>?) = error("read only")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33],application=InkApplication::class,shadows=[ReaderGrants::class,SoftwarePdf::class,SoftwarePage::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class IncomingPdfTest {
    private val app get() = RuntimeEnvironment.getApplication() as InkApplication
    private val dao get() = app.library.dao()
    private lateinit var screen: ActivityController<MainActivity>
    private val home get() = ViewModelProvider(screen.get())[NotebookModel::class.java]
    private val space get() = checkNotNull(home.desk)
    private val uri = Uri.parse("content://reader.test/lecture")
    private val source get() = File(app.cacheDir,"loan.pdf")
    private lateinit var provider: LoanProvider

    // Robolectric reuses the sandbox but creates a new Application for each
    // method. AndroidX otherwise retains the previous (closed) Room owner.
    private fun resetFactory() = org.robolectric.util.ReflectionHelpers.setStaticField(
        ViewModelProvider.AndroidViewModelFactory::class.java,"_instance",null)

    @Before fun prepare() {
        resetFactory()
        PDDocument().use { pdf ->
            repeat(3) { pdf.addPage(PDPage(PDRectangle(600f+it,800f))) }
            pdf.save(source)
        }
        provider = Robolectric.buildContentProvider(LoanProvider::class.java).create("reader.test").get()
        provider.file = source
        assertEquals(PackageManager.PERMISSION_GRANTED,app.checkUriPermission(uri,Process.myPid(),
            Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    @After fun close() {
        if (::screen.isInitialized) screen.pause().stop().destroy()
        app.library.close()
        resetFactory()
    }

    private fun view(value: Uri=uri) = Intent(Intent.ACTION_VIEW).setDataAndType(value,"application/pdf")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    private fun send(value: Uri=uri) = Intent(Intent.ACTION_SEND).setType("application/pdf")
        .putExtra(Intent.EXTRA_STREAM,value).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    // Exercise lazy parcel unparcelling and typed API 33 Uri extraction as well
    // as the in-process Intent cases.
    private fun Intent.delivered(): Intent {
        val parcel = Parcel.obtain()
        return try {
            writeToParcel(parcel,0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally { parcel.recycle() }
    }

    private fun start(intent: Intent) {
        screen = Robolectric.buildActivity(MainActivity::class.java,intent).create().start().resume()
    }
    // recreate() makes the window visible. Supply a bounded test frame clock:
    // the paused platform Choreographer can otherwise loop on an animated dialog.
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun recreate() {
        val frames = BroadcastFrameClock()
        WindowRecomposerPolicy.withFactory(WindowRecomposerFactory { view ->
            view.createLifecycleAwareWindowRecomposer(Dispatchers.Main.immediate + frames)
        }) {
            screen.recreate()
            repeat(3) {
                shadowOf(Looper.getMainLooper()).idleFor(16,TimeUnit.MILLISECONDS)
                frames.sendFrame(SystemClock.uptimeMillis()*1_000_000)
            }
        }
    }

    private fun await(done: () -> Boolean) {
        val end = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime()>end) fail("timeout ${home.notice}")
            Thread.yield()
        }
    }

    private fun settle() {
        val end = System.nanoTime()+TimeUnit.SECONDS.toNanos(12)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() > end) fail("timeout ${home.notice}")
            Thread.yield()
        } while (home.busy || home.desk?.visible.orEmpty().any { it.busy || it.active==null })
    }
    private fun checkOpened(count: Int) {
        settle()
        val docs = runBlocking { dao.allDocs() }
        assertEquals("${home.notice} queries=${provider.queries} opens=${provider.opens}",count,docs.size)
        val editor = space.current!!
        val doc = editor.book!!
        assertEquals("课件",doc.title)
        assertEquals(PDF_DOCUMENT,doc.type)
        assertEquals(listOf(0,1,2),editor.pages.map { it.sourcePdfPageIndex })
        assertEquals(listOf(600f,601f,602f),editor.pages.map { it.width })
        assertArrayEquals(source.readBytes(),app.filesDir.resolve("documents/${doc.id}/source.pdf").readBytes())
        assertEquals(count,provider.opens.get())
        assertNull(screen.get().intent.data)
        assertNull(screen.get().intent.clipData)
        assertFalse(screen.get().intent.hasExtra(Intent.EXTRA_STREAM))
    }

    @Test fun restoreConfirmationNeverConsumesASharedStreamOrHidesItsRetryMessage() {
        start(Intent(Intent.ACTION_MAIN))
        screen.get().onWindowFocusChanged(true)
        home.create("原笔记",PaperSize.A4,600f,800f,PageTemplate.BLANK)
        settle()
        val owner = home
        val current = space.current!!
        val zip = File(app.cacheDir,"test-restore.zip")
        runBlocking { LibraryBackup(app.filesDir,app.library,app.store,::extractArchivePdf).export(zip) }
        space.restore(Uri.fromFile(zip))
        await { space.confirmRestore != null }
        val decision = space.confirmRestore!!
        screen.newIntent(send())
        assertTrue(owner.notice.orEmpty().contains("重新打开"))
        recreate()
        assertSame(owner,home)
        assertSame(decision,space.confirmRestore)
        decision.complete(false)
        settle()
        assertSame(current,space.current)
        assertEquals(0,provider.queries.get())
        assertEquals(0,provider.opens.get())
        assertEquals(1,runBlocking { dao.allDocs().size })
        assertTrue(home.notice,home.notice.orEmpty().contains("重新打开"))
        home.dismissNotice()
        assertTrue(home.notice.orEmpty().contains("取消"))
        screen.newIntent(view())
        settle()
        assertEquals(1,provider.opens.get())
        assertEquals(2,runBlocking { dao.allDocs().size })
        assertEquals(PDF_DOCUMENT,space.current!!.book!!.type)
    }

    @Test fun rejectedRoomInsertReleasesPrivatePdfAndDoesNotReplayOnRestore() {
        start(Intent(Intent.ACTION_MAIN))
        screen.get().onWindowFocusChanged(true)
        home.folder = "deleted-folder"
        screen.newIntent(send())
        settle()
        assertEquals(1,provider.opens.get())
        assertNotNull(home.notice)
        assertTrue(runBlocking { dao.allDocs().isEmpty() })
        assertTrue(app.filesDir.resolve("documents").listFiles().orEmpty().isEmpty())
        assertNull(space.current)
        // Android may retain the original launch payload separately from setIntent().
        screen.get().intent = send()
        recreate()
        settle()
        assertEquals(Intent.ACTION_MAIN,screen.get().intent.action)
        assertEquals(1,provider.opens.get())
        assertTrue(runBlocking { dao.allDocs().isEmpty() })
        assertFalse(screen.get().intent.hasExtra(Intent.EXTRA_STREAM))
    }

    @Test fun warmShareWaitsForBothInkViewsToSaveBeforeOpeningStream() = shareWhileWriting(false)

    @Test fun warmShareOnSaveFailureKeepsBothViewsAndOnlyImportsOnExplicitRetry() = shareWhileWriting(true)

    private fun shareWhileWriting(failSave: Boolean) {
        start(Intent(Intent.ACTION_MAIN))
        screen.get().onWindowFocusChanged(true)
        for (title in listOf("左页","右页")) {
            home.create(title,PaperSize.A4,600f,800f,PageTemplate.BLANK)
            settle()
        }
        space.toggle()
        settle()
        val (a,b) = space.visible
        val panes = listOf(a.active!!,b.active!!)
        val right = panes.last()
        val blocked = app.filesDir.resolve("documents/${right.documentId}/pages/${right.pageId}.bin.tmp")
        if (failSave) assertTrue(blocked.mkdirs())
        var savedBeforeOpen = listOf<Int>()
        provider.beforeOpen = {
            savedBeforeOpen = runBlocking {
                panes.map { app.store.read(it.documentId,it.pageId).scene?.elements?.size ?: 0 }
            }
        }
        InkViewHarness(a,lifecycle=a.life).use { leftView ->
            InkViewHarness(b,lifecycle=b.life).use { rightView ->
                leftView.stroke(100)
                rightView.event(1000,ACTION_DOWN,true,160f to 180f)
                rightView.event(1010,ACTION_MOVE,true,174f to 195f)
                assertTrue(b.life.writing)
                assertTrue(right.scene.elements.isEmpty())
                screen.newIntent(send())
                settle()
                assertFalse(b.life.writing)
                assertEquals(2,(right.scene.elements.single() as StrokeElement).points.size)
                if (failSave) {
                    assertTrue(home.notice.orEmpty().contains("保存"))
                    assertEquals(0,provider.queries.get())
                    assertEquals(0,provider.opens.get())
                    assertEquals(listOf(a,b),space.visible)
                    assertSame(b,space.current)
                    assertSame(right,b.active)
                    assertEquals(2,runBlocking { dao.allDocs().size })
                    val left = panes.first()
                    assertEquals(left.scene,runBlocking { app.store.read(left.documentId,left.pageId).scene })
                    assertTrue(blocked.delete())
                    recreate()
                    settle()
                    assertEquals(0,provider.opens.get())
                    screen.newIntent(send())
                    settle()
                }
                assertEquals(listOf(1,1),savedBeforeOpen)
                assertEquals(1,provider.opens.get())
                assertEquals(3,runBlocking { dao.allDocs().size })
                assertEquals(PDF_DOCUMENT,space.current!!.book!!.type)
                assertTrue(space.paired)
                for (pane in panes) {
                    assertSame(pane,space.opened(pane.documentId)?.active)
                    assertEquals(pane.scene,runBlocking { app.store.read(pane.documentId,pane.pageId).scene })
                }
            }
        }
    }

    @Test fun clipFallbackSurvivesRecreationDuringCopyAndBusyDeliveryIsConsumedOnce() {
        val release = CountDownLatch(1)
        provider.beforeOpen = { check(release.await(12,TimeUnit.SECONDS)) }
        try {
            start(Intent(Intent.ACTION_SEND).setType("application/pdf").apply {
                clipData = ClipData.newRawUri("共享 PDF",uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.delivered())
            await { provider.opens.get()==1 }
            val owner = home
            assertTrue(owner.busy)
            screen.newIntent(send())
            assertTrue(owner.notice.orEmpty().contains("重新打开"))
            recreate()
            assertSame(owner,home)
            assertTrue(owner.busy)
        } finally { release.countDown() }
        checkOpened(1)
        recreate()
        checkOpened(1)
    }

    @Test fun coldSendWarmViewAndMalformedOrUntrustedRequestsKeepPrivateFilesUntouched() {
        start(send().delivered())
        checkOpened(1)
        screen.newIntent(view().delivered())
        checkOpened(2)
        val original = space.current
        val dir = app.filesDir.resolve("documents")
        val before = dir.walkTopDown().map { it.relativeTo(dir).path }.toSet()
        val docs = runBlocking { dao.allDocs().toSet() }
        val queries = provider.queries.get()
        val privatePdf = dir.resolve("${original!!.book!!.id}/source.pdf")
        fun reject(request: Intent) {
            home.dismissNotice()
            screen.newIntent(request)
            settle()
            assertFalse(home.notice.isNullOrEmpty())
            assertFalse(home.notice!!.contains("private provider detail"))
            assertSame(original,space.current)
            assertEquals(docs,runBlocking { dao.allDocs().toSet() })
            assertEquals(before,dir.walkTopDown().map { it.relativeTo(dir).path }.toSet())
            assertNull(screen.get().intent.clipData)
            assertNull(screen.get().intent.data)
        }
        for (request in listOf(
            Intent(Intent.ACTION_VIEW).setType("application/pdf"),
            Intent(Intent.ACTION_SEND).setType("application/pdf"),
            Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM,"untyped"),
            view(Uri.parse("content:///empty-authority")),
            view(Uri.parse("content://reader.test/ungranted")),
            send(Uri.parse("https://reader.invalid/lecture.pdf")),
            send(Uri.parse("android.resource://com.inkslate.notes/raw/asset")),
            send(Uri.fromFile(privatePdf)),
            view(Uri.fromFile(source)),
            view(Uri.fromFile(dir.resolve("arbitrary/../${original.book!!.id}/source.pdf"))),
            view(Uri.parse("file://remote/loan.pdf")),
            view().setDataAndType(uri,"image/png"),
            send().setType("text/plain")
        )) reject(request)
        assertEquals(queries,provider.queries.get())
        assertEquals(2,provider.opens.get())
        assertArrayEquals(source.readBytes(),privatePdf.readBytes())
        reject(send(Uri.parse("content://reader.test/denied")))
        assertEquals(3,provider.opens.get())
        for (content in listOf("","not a PDF","%PDF-1.6\ntruncated")) {
            source.writeText(content)
            reject(view())
        }
        PDDocument().use { pdf ->
            pdf.addPage(PDPage())
            pdf.protect(StandardProtectionPolicy("owner","secret",AccessPermission()))
            pdf.save(source)
        }
        reject(send())
        assertTrue(home.notice.orEmpty().contains("加密"))
        recreate()
        settle()
        assertEquals(7,provider.opens.get())
        assertEquals(2,runBlocking { dao.allDocs().size })
    }

    @Test fun publicVolumeFileIsReadableButAppSpecificDirectoryIsNot() {
        val root = org.junit.rules.TemporaryFolder()
        root.create()
        try {
            val manager = shadowOf(app.getSystemService(StorageManager::class.java)!!)
            manager.addStorageVolume(StorageVolumeBuilder("sample",root.root,
                "Shared",Process.myUserHandle(),Environment.MEDIA_MOUNTED).build())
            val file = root.newFolder("Download").resolve("class.pdf")
            source.copyTo(file)
            start(view(Uri.fromFile(file)))
            settle()
            assertEquals(home.notice,1,runBlocking { dao.allDocs().size })
            val doc = space.current!!.book!!
            assertEquals("class",doc.title)
            assertArrayEquals(file.readBytes(),app.filesDir.resolve("documents/${doc.id}/source.pdf").readBytes())
            val reserved = root.newFolder("Android","data","reader.test").resolve("hidden.pdf")
            source.copyTo(reserved)
            screen.newIntent(view(Uri.fromFile(reserved)))
            settle()
            assertNotNull(home.notice)
            assertEquals(1,runBlocking { dao.allDocs().size })
            assertEquals(0,provider.opens.get())
        } finally { root.delete() }
    }

    @Test fun coldViewAndWarmSendAreConsumedOnceAndHistoryIsNeverReplayed() {
        start(view().delivered())
        checkOpened(1)
        recreate()
        checkOpened(1)
        screen.newIntent(send().delivered())
        checkOpened(2)
        recreate()
        checkOpened(2)
        screen.newIntent(view().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        checkOpened(2)
    }
}
