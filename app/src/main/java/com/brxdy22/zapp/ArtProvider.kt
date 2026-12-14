package com.brxdy22.zapp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Read-only poster / logo files for the launcher rows (Rows.kt). Serves only cacheDir/art/<20 hex> files:
 *  no paths, no writes, no queries. The images are what the TV already shows; no token or URL inside. */
class ArtProvider : ContentProvider() {
    companion object { const val AUTHORITY = "com.brxdy22.zapp.art" }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw FileNotFoundException()
        val ctx = context ?: throw FileNotFoundException()
        if (mode != "r" || uri.pathSegments.size != 1 || !Rows.validName(name)) throw FileNotFoundException()
        val f = File(Rows.artDir(ctx), name)
        if (!f.isFile) throw FileNotFoundException()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
