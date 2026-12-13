package sk.dokladysken.app.storage

import android.content.Context
import android.net.Uri
import sk.dokladysken.app.model.DocMetadata
import java.io.File

data class QueuedDoc(
    val file: File,
    val sizeKb: Long
)

object PendingQueue {

    private fun queueDir(context: Context): File {
        val dir = File(context.filesDir, "pending_uploads")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Skopíruje PDF zo skenera alebo Share intentu do súkromnej pamäte aplikácie.
     * MediaStore tento priečinok nikdy neindexuje -> žiadne stopy v Galérii.
     */
    fun enqueuePdf(
        context: Context,
        sourceUri: Uri,
        metadata: DocMetadata,
        pageCount: Int? = null
    ): File {
        val destFile = File(queueDir(context), metadata.buildFileName(pageCount))
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Nepodarilo sa prečítať PDF súbor.")
        return destFile
    }

    fun listPending(context: Context): List<QueuedDoc> {
        return queueDir(context)
            .listFiles { f -> f.isFile && f.extension.equals("pdf", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { QueuedDoc(file = it, sizeKb = (it.length() / 1024L).coerceAtLeast(1L)) }
            ?: emptyList()
    }

    fun listPendingOldestFirst(context: Context): List<QueuedDoc> {
        return listPending(context).reversed()
    }

    fun delete(file: File): Boolean = file.delete()
}
