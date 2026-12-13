package com.zidhuxd.medialicker

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/** Where downloads go: Download/Licker, or a folder the user picked in Settings. */
object Folder {
    const val DEFAULT = "Licker"
    private const val GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    private fun prefs(context: Context) = context.getSharedPreferences("folder", Context.MODE_PRIVATE)

    fun choose(context: Context, tree: Uri) {
        // Earlier folders keep their permission, so files saved there still open from the Files page.
        context.contentResolver.takePersistableUriPermission(tree, GRANT)
        prefs(context).edit().putString("tree", tree.toString()).apply()
    }

    fun reset(context: Context) = prefs(context).edit().remove("tree").apply()

    /** The picked folder, or null when there is none or it can no longer be written to. */
    fun tree(context: Context): Uri? {
        val tree = prefs(context).getString("tree", null)?.let(Uri::parse) ?: return null
        val usable = context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission } &&
            query(context, root(tree), Document.COLUMN_MIME_TYPE) == Document.MIME_TYPE_DIR
        return tree.takeIf { usable }
    }

    /** What Settings shows, such as "Movies/Clips". */
    fun label(context: Context): String {
        val tree = tree(context) ?: return "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT"
        if (tree.authority != "com.android.externalstorage.documents") {
            return query(context, root(tree), Document.COLUMN_DISPLAY_NAME) ?: "Chosen folder"
        }
        val (volume, path) = DocumentsContract.getTreeDocumentId(tree).split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val start = when (volume) {
            "primary" -> ""
            "home" -> "Documents"
            else -> "SD card"
        }
        return listOf(start, path).filter { it.isNotEmpty() }.joinToString("/").ifEmpty { "Internal storage" }
    }

    /** A new, empty file in the picked folder, inside [subfolder] when one is named. */
    fun create(context: Context, tree: Uri, subfolder: String, name: String, mime: String): Uri {
        val parent = if (subfolder.isEmpty()) root(tree) else child(context, tree, subfolder)
        return DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
            ?: throw java.io.IOException("Could not create the file in the chosen folder.")
    }

    private fun root(tree: Uri) =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    // One at a time, or two downloads of a playlist would each make the folder.
    @Synchronized
    private fun child(context: Context, tree: Uri, name: String): Uri {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        context.contentResolver.query(children, columns, null, null, null)?.use {
            while (it.moveToNext()) {
                if (it.getString(1) == name && it.getString(2) == Document.MIME_TYPE_DIR) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))
                }
            }
        }
        return DocumentsContract.createDocument(context.contentResolver, root(tree), Document.MIME_TYPE_DIR, name)
            ?: throw java.io.IOException("Could not create the folder.")
    }

    private fun query(context: Context, uri: Uri, column: String): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()
}
