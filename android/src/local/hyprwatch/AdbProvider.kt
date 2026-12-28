package local.hyprwatch

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * The three things the USB helper does in private storage, for `adb shell content`: read api-token, write watch.json,
 * call release. A debuggable APK let it use `run-as` instead, but debuggable apps run without ahead-of-time compiled code.
 * The manifest requires DUMP, which `pm grant` can also give an app, so only the adb shell and root uids get through.
 */
class AdbProvider : ContentProvider() {
    override fun onCreate() = true

    private fun requireAdbShell() {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID && uid != ROOT_UID) throw UnsupportedOperationException("Only adb shell can use this")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAdbShell()
        val files = context!!.filesDir
        return when {
            uri.path == "/api-token" && mode == "r" -> {
                val f = File(files, "api-token")
                if (!f.exists()) throw FileNotFoundException("Open Hypr Watch first")
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            uri.path == "/watch.json" && mode.startsWith("w") ->
                ParcelFileDescriptor.open(File(files, "watch.json"), ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
            else -> throw FileNotFoundException(uri.toString())
        }
    }

    /** What `/watch/disconnect` leaves behind, for when the app does not answer: not owned, released. */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAdbShell()
        require(method == "release") { "Unknown method" }
        val store = LinkStore(context!!)
        store.save(store.load().copy(owned = false, released = true))
        val saved = store.load()
        return Bundle().apply { putBoolean("released", saved.released && !saved.owned) }
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    private companion object {
        // android.os.Process.SHELL_UID and ROOT_UID are hidden API.
        const val SHELL_UID = 2000
        const val ROOT_UID = 0
    }
}
