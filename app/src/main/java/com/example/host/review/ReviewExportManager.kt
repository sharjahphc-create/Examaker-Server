package com.example.host.review

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.exammaker.engine.teacher.ReviewDocumentBuilder
import com.exammaker.engine.teacher.ReviewPdfRenderer
import com.exammaker.engine.teacher.StudentReview
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class SkippedReviewStudent(
  val studentId: String,
  val displayName: String,
  val reason: String,
)

data class SectionZipExportResult(
  val sectionLabel: String,
  val exportedCount: Int,
  val skippedStudents: List<SkippedReviewStudent>,
  val totalBytes: Long,
)

/**
 * Manages temporary PDF creation in app cache, FileProvider sharing, automatic cache cleanup,
 * and streaming section-wide `.zip` export with bounded memory (one student PDF rendered at a time).
 */
object ReviewExportManager {
  const val REVIEW_CACHE_SUBDIR = "review_pdfs"

  fun reviewCacheDir(context: Context): File {
    val dir = File(context.cacheDir, REVIEW_CACHE_SUBDIR)
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir
  }

  fun createCachedReviewPdf(
    context: Context,
    review: StudentReview,
    renderer: ReviewPdfRenderer,
  ): File {
    val dir = reviewCacheDir(context)
    val safeId = sanitizeFilenamePart(review.studentId, fallback = "student")
    val file = File(dir, "review_${safeId}_${System.currentTimeMillis()}.pdf")
    val doc = ReviewDocumentBuilder.build(review)
    val bytes = renderer.renderToPdfBytes(doc)
    file.writeBytes(bytes)
    return file
  }

  fun buildShareIntent(
    context: Context,
    pdfFile: File,
    review: StudentReview,
    chooserTitle: String,
  ): Intent {
    val authority = "${context.packageName}.fileprovider"
    val contentUri = FileProvider.getUriForFile(context, authority, pdfFile)
    val subject = "${review.examTitle} - ${review.displayName} (${review.studentId})"
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
      type = "application/pdf"
      putExtra(Intent.EXTRA_STREAM, contentUri)
      putExtra(Intent.EXTRA_SUBJECT, subject)
      clipData = ClipData.newRawUri(pdfFile.name, contentUri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(sendIntent, chooserTitle)
  }

  fun cleanupCachedReviewPdfs(context: Context): Int {
    val dir = File(context.cacheDir, REVIEW_CACHE_SUBDIR)
    if (!dir.exists() || !dir.isDirectory) return 0
    var deleted = 0
    dir.listFiles()?.forEach { file ->
      if (file.isFile && file.delete()) {
        deleted++
      }
    }
    return deleted
  }

  /**
   * Streams one PDF per submitted student in [students] directly into [outputStream] as a `.zip`
   * archive so memory stays bounded even for 200+ students.
   */
  fun exportSectionZipToStream(
    outputStream: OutputStream,
    sectionLabel: String,
    students: List<Pair<String, String>>,
    reviewProvider: (studentId: String) -> StudentReview?,
    renderer: ReviewPdfRenderer,
    onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> },
  ): SectionZipExportResult {
    var exportedCount = 0
    var totalUncompressedBytes = 0L
    val skipped = mutableListOf<SkippedReviewStudent>()
    val usedEntryNames = HashSet<String>()
    val total = students.size

    ZipOutputStream(BufferedOutputStream(outputStream)).use { zip ->
      students.forEachIndexed { index, (studentId, displayName) ->
        val review = reviewProvider(studentId)
        if (review == null) {
          skipped.add(
            SkippedReviewStudent(
              studentId = studentId,
              displayName = displayName,
              reason = "No submission",
            ),
          )
        } else {
          val pdfBytes = renderer.renderToPdfBytes(ReviewDocumentBuilder.build(review))
          totalUncompressedBytes += pdfBytes.size.toLong()
          val baseName = buildUniqueZipEntryName(
            sectionLabel = sectionLabel,
            studentId = studentId,
            displayName = displayName,
            used = usedEntryNames,
          )
          zip.putNextEntry(ZipEntry(baseName))
          zip.write(pdfBytes)
          zip.closeEntry()
          zip.flush()
          exportedCount++
        }
        onProgress(index + 1, total)
      }
    }

    return SectionZipExportResult(
      sectionLabel = sectionLabel,
      exportedCount = exportedCount,
      skippedStudents = skipped,
      totalBytes = totalUncompressedBytes,
    )
  }

  fun exportSectionZipToUri(
    context: Context,
    destinationUri: Uri,
    sectionLabel: String,
    students: List<Pair<String, String>>,
    reviewProvider: (studentId: String) -> StudentReview?,
    renderer: ReviewPdfRenderer,
    onProgress: (processed: Int, total: Int) -> Unit = { _, _ -> },
  ): SectionZipExportResult {
    val stream = context.contentResolver.openOutputStream(destinationUri)
      ?: error("Unable to open destination file for ZIP export.")
    return stream.use { out ->
      exportSectionZipToStream(
        outputStream = out,
        sectionLabel = sectionLabel,
        students = students,
        reviewProvider = reviewProvider,
        renderer = renderer,
        onProgress = onProgress,
      )
    }
  }

  private fun buildUniqueZipEntryName(
    sectionLabel: String,
    studentId: String,
    displayName: String,
    used: MutableSet<String>,
  ): String {
    val sec = sanitizeFilenamePart(sectionLabel, fallback = "section")
    val sid = sanitizeFilenamePart(studentId, fallback = "student")
    val name = sanitizeFilenamePart(displayName, fallback = "review").take(32)
    var candidate = "${sec}_${sid}_${name}.pdf"
    var counter = 2
    while (!used.add(candidate)) {
      candidate = "${sec}_${sid}_${name}_${counter}.pdf"
      counter++
    }
    return candidate
  }

  private fun sanitizeFilenamePart(raw: String, fallback: String): String {
    val cleaned = raw.trim()
      .replace(Regex("[^A-Za-z0-9._-]+"), "_")
      .trim('_')
    return cleaned.ifBlank { fallback }
  }
}
