package io.github.kotoriinsky.tsuzuri.ui.state

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileNotFoundException

/**
 * 向 `system_server` 只读提供模块内手动更新后的海外地铁离线索引文件。
 *
 * 安全约束：
 *  - 仅实现 `openFile(uri, "r")`，其余写/查接口一律拒绝；
 *  - 调用方仅允许 `uid == 0` (root)、`uid == 1000` (`system_server`) 或模块自身进程。
 */
class OverseasMetroProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only provider")
        val callingUid = Binder.getCallingUid()
        if (callingUid != 0 && callingUid != Process.SYSTEM_UID && callingUid != Process.myUid()) {
            throw SecurityException("unauthorized uid=$callingUid")
        }
        val ctx = context ?: throw FileNotFoundException("no context")
        val file = OverseasMetroStore.localFile(ctx)
        if (!file.isFile) throw FileNotFoundException("no updated overseas metro file")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String = "application/json"
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
