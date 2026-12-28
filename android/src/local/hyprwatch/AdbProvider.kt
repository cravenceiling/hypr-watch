package local.hyprwatch

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * The three things the USB helper does in private storage, for `adb shell content`: read api-token, call watch-key,
 * call release. A debuggable APK let it use `run-as` instead, but debuggable apps run without ahead-of-time compiled code.
 * The manifest requires DUMP, which `pm grant` can also give an app, so only the adb shell and root uids get through.
 * The key goes through `call`, not `content write`, because Android 8 has no `content write`.
 */
class AdbProvider : ContentProvider() {
    override fun onCreate() = true

    private fun requireAdbShell() {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID && uid != ROOT_UID) throw UnsupportedOperationException("Only adb shell can use this")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAdbShell()
        if (uri.path != "/api-token" || mode != "r") throw FileNotFoundException(uri.toString())
        val f = File(context!!.filesDir, "api-token")
        if (!f.exists()) throw FileNotFoundException("Open Hypr Watch first")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAdbShell()
        val c = context!!
        return when (method) {
            // What `/watch/disconnect` leaves behind, for when the app does not answer: not owned, released.
            "release" -> {
                val store = LinkStore(c)
                store.save(store.load().copy(owned = false, released = true))
                val saved = store.load()
                Bundle().apply { putBoolean("released", saved.released && !saved.owned) }
            }
            // The message never quotes arg: it is the watch key.
            "watch-key" -> {
                val hex = arg?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: ""
                require(hex.matches(Regex("[0-9a-fA-F]{32}"))) { "The watch key must be 32 hex digits" }
                File(c.filesDir, "watch.json").writeText(JSONObject().put("auth_key", hex).toString())
                Bundle().apply { putBoolean("saved", true) }
            }
            else -> throw IllegalArgumentException("Unknown method")
        }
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
