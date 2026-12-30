package com.inkslate.notes

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import com.inkslate.pdf.PdfException
import com.inkslate.pdf.PdfFailure
import java.io.File
import java.io.InputStream

internal fun Intent.sharedPdf(): Uri? {
    if (type != null && !type.equals("application/pdf",ignoreCase=true)) return null
    val uri = when (action) {
        Intent.ACTION_VIEW -> data
        Intent.ACTION_SEND -> getParcelableExtra(Intent.EXTRA_STREAM,Uri::class.java)
            ?: clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        else -> null
    } ?: return null
    if (!uri.isHierarchical) return null
    return when (uri.scheme) {
        ContentResolver.SCHEME_CONTENT -> uri.takeUnless { it.authority.isNullOrBlank() }
        ContentResolver.SCHEME_FILE -> uri.takeIf { it.authority.isNullOrEmpty() && !it.path.isNullOrEmpty() }
        else -> null
    }
}

/** Check the OS grant before even querying a provider. Intent flags alone grant nothing. */
internal fun Context.checkPdfGrant(uri: Uri) {
    if (uri.scheme == ContentResolver.SCHEME_FILE) return
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw PdfException(PdfFailure.IO)
    val grant = try {
        checkUriPermission(uri,Process.myPid(),Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: SecurityException) { throw PdfException(PdfFailure.IO,e) }
    if (grant != PackageManager.PERMISSION_GRANTED) throw PdfException(PdfFailure.IO)
}

// A file URI has no transferable grant. Accept only already-readable public
// files on a shared volume. Verify and consume the same open descriptor.
internal fun Context.openSharedPdf(uri: Uri): InputStream {
    val raw = File(requireNotNull(uri.path))
    require(raw.isAbsolute && uri.authority.isNullOrEmpty())
    val file = raw.canonicalFile
    val public = getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty().any { volume ->
        val root = volume.directory?.canonicalFile ?: return@any false
        val relative = file.toPath().takeIf { it.startsWith(root.toPath()) }?.let(root.toPath()::relativize)
        relative != null && !relative.getName(0).toString().equals("Android",ignoreCase=true)
    }
    require(public && file.isFile)
    val descriptor = ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
    try {
        val opened = Os.fstat(descriptor.fileDescriptor)
        val checked = Os.lstat(file.path)
        require(file.canonicalFile == file && OsConstants.S_ISREG(checked.st_mode) &&
            opened.st_dev == checked.st_dev && opened.st_ino == checked.st_ino)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    } catch (e: Throwable) {
        descriptor.close()
        throw e
    }
}
