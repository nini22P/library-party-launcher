package nini22p.libraryparty_launcher.provider

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import nini22p.libraryparty_launcher.LauncherPaths
import nini22p.libraryparty_launcher.R
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class LauncherDocumentsProvider : DocumentsProvider() {
  companion object {
    private const val ROOT_ID = "root"

    private val DEFAULT_ROOT_PROJECTION = arrayOf(
      Root.COLUMN_ROOT_ID,
      Root.COLUMN_MIME_TYPES,
      Root.COLUMN_FLAGS,
      Root.COLUMN_ICON,
      Root.COLUMN_TITLE,
      Root.COLUMN_SUMMARY,
      Root.COLUMN_DOCUMENT_ID,
      Root.COLUMN_AVAILABLE_BYTES,
    )

    private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
      Document.COLUMN_DOCUMENT_ID,
      Document.COLUMN_DISPLAY_NAME,
      Document.COLUMN_MIME_TYPE,
      Document.COLUMN_LAST_MODIFIED,
      Document.COLUMN_FLAGS,
      Document.COLUMN_SIZE,
    )
  }

  private fun requireAppContext(): Context = context!!

  private fun baseDirectory(): File = LauncherPaths.dataDir(requireAppContext())

  private fun getDocumentId(file: File): String {
    val basePath = baseDirectory().absolutePath
    val fullPath = file.absolutePath
    return (ROOT_ID + "/" + fullPath.substring(basePath.length)).replace("//", "/")
  }

  private fun getFile(documentId: String): File {
    require(documentId.startsWith(ROOT_ID)) { "Invalid document id: $documentId" }
    val base = baseDirectory()
    val target = File(base, documentId.substring(ROOT_ID.length))
    val baseCanonical = base.canonicalPath
    val targetCanonical = target.canonicalPath
    require(targetCanonical == baseCanonical || targetCanonical.startsWith(baseCanonical + File.separator)) {
      "Invalid document path: $documentId"
    }
    return target
  }

  private fun getMimeType(file: File): String {
    if (file.isDirectory) return Document.MIME_TYPE_DIR
    return when (file.extension.lowercase()) {
      "txt", "log", "ini" -> "text/plain"
      "csv" -> "text/csv"
      "xml" -> "application/xml"
      "json" -> "application/json"
      "jpg", "jpeg" -> "image/jpeg"
      "png" -> "image/png"
      "webp" -> "image/webp"
      "mp4" -> "video/mp4"
      "webm" -> "video/webm"
      "zip" -> "application/zip"
      else -> "application/octet-stream"
    }
  }

  private fun includeFile(cursor: MatrixCursor, file: File) {
    val flags = if (file.isDirectory) {
      Document.FLAG_DIR_SUPPORTS_CREATE or
        Document.FLAG_SUPPORTS_REMOVE or
        Document.FLAG_SUPPORTS_DELETE or
        Document.FLAG_SUPPORTS_RENAME
    } else {
      Document.FLAG_SUPPORTS_WRITE or
        Document.FLAG_SUPPORTS_REMOVE or
        Document.FLAG_SUPPORTS_DELETE or
        Document.FLAG_SUPPORTS_RENAME
    }

    cursor.newRow()
      .add(Document.COLUMN_DOCUMENT_ID, getDocumentId(file))
      .add(Document.COLUMN_MIME_TYPE, getMimeType(file))
      .add(Document.COLUMN_FLAGS, flags)
      .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
      .add(Document.COLUMN_DISPLAY_NAME, file.name)
      .add(Document.COLUMN_SIZE, file.length())
  }

  override fun onCreate(): Boolean = true

  override fun queryRoots(projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
    cursor.newRow()
      .add(Root.COLUMN_ROOT_ID, ROOT_ID)
      .add(Root.COLUMN_SUMMARY, null)
      .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_SUPPORTS_CREATE)
      .add(Root.COLUMN_DOCUMENT_ID, "$ROOT_ID/")
      .add(Root.COLUMN_AVAILABLE_BYTES, baseDirectory().freeSpace)
      .add(Root.COLUMN_TITLE, requireAppContext().getString(R.string.app_name))
      .add(Root.COLUMN_MIME_TYPES, "*/*")
      .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
    return cursor
  }

  override fun queryChildDocuments(
    parentDocumentId: String,
    projection: Array<out String>?,
    sortOrder: String?,
  ): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    getFile(parentDocumentId).listFiles()?.forEach { includeFile(cursor, it) }
    return cursor
  }

  override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    includeFile(cursor, getFile(documentId))
    return cursor
  }

  override fun createDocument(
    parentDocumentId: String,
    mimeType: String,
    displayName: String,
  ): String {
    val parent = getFile(parentDocumentId)
    val file = File(parent, displayName)
    if (!parent.exists()) throw FileNotFoundException("Parent doesn't exist")

    if (mimeType == Document.MIME_TYPE_DIR) {
      if (!file.mkdirs()) throw FileNotFoundException("Error while creating directory")
    } else {
      if (!file.createNewFile()) throw FileNotFoundException("Error while creating file")
    }
    return getDocumentId(file)
  }

  override fun openDocument(
    documentId: String,
    mode: String,
    signal: CancellationSignal?,
  ): ParcelFileDescriptor {
    return ParcelFileDescriptor.open(
      getFile(documentId),
      ParcelFileDescriptor.parseMode(mode),
    )
  }

  override fun deleteDocument(documentId: String) {
    val file = getFile(documentId)
    if (file.exists()) {
      file.deleteRecursively()
    } else {
      throw FileNotFoundException("File not exists")
    }
  }

  override fun removeDocument(documentId: String, parentDocumentId: String) {
    deleteDocument(documentId)
  }

  override fun renameDocument(documentId: String?, displayName: String?): String {
    if (documentId == null || displayName == null) {
      throw IllegalArgumentException("Document ID and display name must not be null")
    }
    val file = getFile(documentId)
    if (!file.exists()) throw FileNotFoundException("File not found: $documentId")

    val newFile = File(file.parentFile, displayName)
    if (newFile.exists()) throw FileAlreadyExistsException(newFile)
    if (!file.renameTo(newFile)) {
      throw IOException("Failed to rename file: ${file.absolutePath} to ${newFile.absolutePath}")
    }
    return getDocumentId(newFile)
  }

  override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
    return documentId.startsWith(parentDocumentId)
  }
}
