package com.theveloper.pixelplay.data.telegram

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * Utilities for resolving and displaying the user's custom Deezload download folder
 * (Storage Access Framework tree URI) and mapping it back to real paths when possible
 * so Android's MediaScanner indexes downloaded songs immediately.
 */
object DeezloadDownloadPathHelper {

    const val DEFAULT_SUBFOLDER_NAME = "PixelPlayer Downloads"
    const val DEFAULT_DISPLAY_LABEL = "Music/$DEFAULT_SUBFOLDER_NAME"

    /**
     * Converts a persisted SAF tree URI string into a clean, human-readable folder path.
     * Example: "content://.../tree/primary%3AMusic%2FJoselito" -> "Music/Joselito"
     */
    fun formatDisplayPath(treeUriString: String?): String {
        if (treeUriString.isNullOrBlank()) return DEFAULT_DISPLAY_LABEL

        return runCatching {
            val uri = Uri.parse(treeUriString)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2) {
                val volume = parts[0]
                val relativePath = parts[1].trim('/')
                when {
                    volume.equals("primary", ignoreCase = true) -> {
                        if (relativePath.isBlank()) "Almacenamiento interno" else relativePath
                    }
                    relativePath.isBlank() -> "SD ($volume)"
                    else -> "SD/$relativePath"
                }
            } else {
                docId.ifBlank { DEFAULT_DISPLAY_LABEL }
            }
        }.getOrElse { DEFAULT_DISPLAY_LABEL }
    }

    /**
     * Resolves a SAF tree URI on primary external storage to a real filesystem directory
     * so we can notify MediaScannerConnection after writing via DocumentFile.
     * Returns null for non-primary/cloud SAF providers.
     */
    fun resolvePrimaryStorageDirectory(treeUri: Uri): File? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":", limit = 2)
            if (parts.size == 2 && parts[0].equals("primary", ignoreCase = true)) {
                val relativePath = parts[1].trim('/')
                val root = Environment.getExternalStorageDirectory()
                if (relativePath.isBlank()) root else File(root, relativePath)
            } else {
                null
            }
        }.getOrNull()
    }
}
