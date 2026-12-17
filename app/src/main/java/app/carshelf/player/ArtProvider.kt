package app.carshelf.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only provider for album art, so the car's media screen (a separate system app)
 * can load cover images. URIs look like content://<applicationId>.art/<albumKey>.jpg
 */
class ArtProvider : ContentProvider() {

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only")
        val name = uri.lastPathSegment ?: throw FileNotFoundException()
        if (!name.matches(Regex("[0-9a-f]{16}\\.jpg"))) throw FileNotFoundException(name)
        val f = File(Library.artDir(context!!), name)
        if (!f.exists()) throw FileNotFoundException(name)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    companion object {
        fun uriFor(ctx: Context, albumKey: String): Uri? {
            if (!Library.artFileFor(ctx, albumKey).exists()) return null
            return Uri.parse("content://${ctx.packageName}.art/$albumKey.jpg")
        }
    }
}
