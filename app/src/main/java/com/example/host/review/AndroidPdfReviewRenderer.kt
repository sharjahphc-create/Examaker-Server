package com.example.host.review

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.exammaker.engine.teacher.ReviewDocument
import com.exammaker.engine.teacher.ReviewDocumentBlock
import com.exammaker.engine.teacher.ReviewDocumentHeader
import com.exammaker.engine.teacher.ReviewPdfRenderer
import com.exammaker.engine.teacher.StudentReviewBuilder
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Renders a layout-neutral [ReviewDocument] into standard A4 PDF pages using Android's
 * built-in [PdfDocument] and [StaticLayout] (zero third-party PDF libraries).
 *
 * - Supports LTR and RTL scripts (including Arabic) via [TextDirectionHeuristics.FIRSTSTRONG_LTR].
 * - Wraps and paginates arbitrarily long short answers across pages without clipping or dropping text.
 * - Includes header metadata, per-question blocks, and a privacy footer with page numbers,
 *   receipt ID, and answers SHA-256 hash.
 * - Never writes PINs, tokens, password hashes, or private keys.
 */
class AndroidPdfReviewRenderer : ReviewPdfRenderer {

  private data class RenderPaints(
    val bodyPaint: TextPaint,
    val boldPaint: TextPaint,
    val titlePaint: TextPaint,
    val metaPaint: TextPaint,
    val accentPaint: TextPaint,
    val mutedPaint: TextPaint,
    val dividerPaint: Paint,
  )

  private fun createPaints(): RenderPaints = RenderPaints(
    bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(30, 34, 40)
      textSize = 10.5f
      typeface = Typeface.SANS_SERIF
    },
    boldPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(18, 22, 28)
      textSize = 11f
      typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    },
    titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(15, 23, 42)
      textSize = 15f
      typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    },
    metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(71, 85, 105)
      textSize = 9.5f
      typeface = Typeface.SANS_SERIF
    },
    accentPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(13, 92, 99)
      textSize = 10f
      typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    },
    mutedPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(100, 116, 139)
      textSize = 8.2f
      typeface = Typeface.SANS_SERIF
    },
    dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(203, 213, 225)
      strokeWidth = 0.8f
    },
  )

  override fun renderToPdfBytes(document: ReviewDocument): ByteArray {
    val paints = createPaints()
    val paginatedSegments = computePaginatedSegments(
      document = document,
      titlePaint = paints.titlePaint,
      metaPaint = paints.metaPaint,
      bodyPaint = paints.bodyPaint,
      boldPaint = paints.boldPaint,
      accentPaint = paints.accentPaint,
    )

    val totalPages = paginatedSegments.size.coerceAtLeast(1)
    val pdf = PdfDocument()
    try {
      paginatedSegments.forEachIndexed { idx, pageSegments ->
        val pageNumber = idx + 1
        val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, pageNumber).create()
        val page = pdf.startPage(pageInfo)
        val canvas = page.canvas
        canvas.drawColor(Color.WHITE)

        val isFirst = pageNumber == 1
        var y = drawHeader(
          canvas = canvas,
          header = document.header,
          isFirstPage = isFirst,
          titlePaint = paints.titlePaint,
          metaPaint = paints.metaPaint,
          accentPaint = paints.accentPaint,
          dividerPaint = paints.dividerPaint,
        )
        y += SECTION_GAP

        for (seg in pageSegments) {
          if (seg.drawDividerAbove) {
            canvas.drawLine(LEFT_MARGIN, y, RIGHT_X, y, paints.dividerPaint)
            y += 6f
          }
          canvas.save()
          canvas.translate(LEFT_MARGIN + seg.indentX, y)
          seg.layout.draw(canvas)
          canvas.restore()
          y += seg.layout.height + seg.spaceAfter
        }

        drawFooter(
          canvas = canvas,
          pageNumber = pageNumber,
          totalPages = totalPages,
          receiptId = document.review.receiptId,
          answersSha256Hex = document.review.answersSha256Hex,
          mutedPaint = paints.mutedPaint,
          dividerPaint = paints.dividerPaint,
        )
        pdf.finishPage(page)
      }

      val out = ByteArrayOutputStream()
      pdf.writeTo(out)
      return out.toByteArray()
    } finally {
      pdf.close()
    }
  }

  /**
   * Executes the exact same [StaticLayout] wrapping, RTL direction handling, and A4 pagination
   * pipeline used by [renderToPdfBytes] and returns the laid-out text per page so Robolectric
   * JVM tests can verify multi-page pagination and zero dropped characters without native Skia PDF.
   */
  internal fun layoutPageTextsForTest(document: ReviewDocument): List<String> {
    val paints = createPaints()
    val pages = computePaginatedSegments(
      document = document,
      titlePaint = paints.titlePaint,
      metaPaint = paints.metaPaint,
      bodyPaint = paints.bodyPaint,
      boldPaint = paints.boldPaint,
      accentPaint = paints.accentPaint,
    )
    return pages.map { pageSegments ->
      pageSegments.joinToString("\n") { it.layout.text.toString() }
    }
  }

  private fun computePaginatedSegments(
    document: ReviewDocument,
    titlePaint: TextPaint,
    metaPaint: TextPaint,
    bodyPaint: TextPaint,
    boldPaint: TextPaint,
    accentPaint: TextPaint,
  ): List<List<DrawableSegment>> {
    val segments = buildDrawableSegments(
      blocks = document.pages.flatMap { it.blocks },
      contentWidth = CONTENT_WIDTH,
      bodyPaint = bodyPaint,
      boldPaint = boldPaint,
      accentPaint = accentPaint,
      metaPaint = metaPaint,
    )
    val firstHeaderHeight = measureHeaderHeight(
      header = document.header,
      isFirstPage = true,
      titlePaint = titlePaint,
      metaPaint = metaPaint,
      accentPaint = accentPaint,
    )
    val otherHeaderHeight = measureHeaderHeight(
      header = document.header,
      isFirstPage = false,
      titlePaint = titlePaint,
      metaPaint = metaPaint,
      accentPaint = accentPaint,
    )
    val firstPageMaxHeight = (FOOTER_TOP_Y - TOP_MARGIN - firstHeaderHeight - SECTION_GAP - 8f)
      .coerceAtLeast(120f)
    val otherPageMaxHeight = (FOOTER_TOP_Y - TOP_MARGIN - otherHeaderHeight - SECTION_GAP - 8f)
      .coerceAtLeast(120f)
    return paginateSegments(
      segments = segments,
      firstPageMaxHeight = firstPageMaxHeight,
      otherPageMaxHeight = otherPageMaxHeight,
    )
  }

  private data class DrawableSegment(
    val layout: StaticLayout,
    val measuredHeight: Float,
    val indentX: Float = 0f,
    val spaceAfter: Float = 4f,
    val drawDividerAbove: Boolean = false,
  ) {
    val totalHeight: Float
      get() = (if (drawDividerAbove) 6f else 0f) + measuredHeight + spaceAfter
  }

  private fun effectiveHeight(
    layout: StaticLayout,
    paint: TextPaint,
    fallbackLines: Int = 1,
  ): Float {
    val raw = layout.height.toFloat()
    val unwrappedHeadless = layout.lineCount <= 1 && fallbackLines > 1 && layout.text.length > 160
    if (raw >= paint.textSize && !unwrappedHeadless) return raw
    return maxOf(layout.lineCount, fallbackLines).coerceAtLeast(1) * (paint.textSize * 1.35f)
  }

  private fun buildDrawableSegments(
    blocks: List<ReviewDocumentBlock>,
    contentWidth: Int,
    bodyPaint: TextPaint,
    boldPaint: TextPaint,
    accentPaint: TextPaint,
    metaPaint: TextPaint,
  ): List<DrawableSegment> {
    val segments = mutableListOf<DrawableSegment>()
    var isFirstQuestion = true

    for (block in blocks) {
      when (block) {
        is ReviewDocumentBlock.QuestionPromptBlock -> {
          val heading = "Q${block.questionNumber} (${block.type.name.replace('_', ' ')})"
          val headingLayout = makeLayout(heading, boldPaint, contentWidth)
          segments.add(
            DrawableSegment(
              layout = headingLayout,
              measuredHeight = effectiveHeight(headingLayout, boldPaint, fallbackLines = 1),
              spaceAfter = 2f,
              drawDividerAbove = !isFirstQuestion,
            ),
          )
          isFirstQuestion = false
          segments.addAll(
            splitOversizedText(
              text = block.prompt,
              paint = bodyPaint,
              width = contentWidth,
              indentX = 0f,
              spaceAfter = 4f,
              fallbackLines = (block.estimatedLines - 1).coerceAtLeast(1),
            ),
          )
        }

        is ReviewDocumentBlock.OptionsBlock -> {
          for (opt in block.options) {
            segments.addAll(
              splitOversizedText(
                text = "${opt.optionId}) ${opt.text}",
                paint = metaPaint,
                width = contentWidth - 14,
                indentX = 14f,
                spaceAfter = 2f,
              ),
            )
          }
        }

        is ReviewDocumentBlock.StudentAnswerChunk -> {
          val label = block.label
          if (!label.isNullOrBlank()) {
            val labelLayout = makeLayout(label, boldPaint, contentWidth)
            segments.add(
              DrawableSegment(
                layout = labelLayout,
                measuredHeight = effectiveHeight(labelLayout, boldPaint, fallbackLines = 1),
                spaceAfter = 2f,
              ),
            )
          }
          val answerPaint = if (block.unanswered) metaPaint else bodyPaint
          segments.addAll(
            splitOversizedText(
              text = block.text,
              paint = answerPaint,
              width = contentWidth - 10,
              indentX = 10f,
              spaceAfter = 5f,
              fallbackLines = block.estimatedLines,
            ),
          )
        }

        is ReviewDocumentBlock.CorrectAnswerBlock -> {
          segments.addAll(
            splitOversizedText(
              text = "Correct answer: ${block.text}",
              paint = accentPaint,
              width = contentWidth - 10,
              indentX = 10f,
              spaceAfter = 4f,
              fallbackLines = block.estimatedLines,
            ),
          )
        }

        is ReviewDocumentBlock.ScoreBlock -> {
          val scoreLayout = makeLayout(
            "Result: ${block.resultLabel} (${block.pointsLabel})",
            metaPaint,
            contentWidth - 10,
          )
          segments.add(
            DrawableSegment(
              layout = scoreLayout,
              measuredHeight = effectiveHeight(scoreLayout, metaPaint, fallbackLines = 1),
              indentX = 10f,
              spaceAfter = 6f,
            ),
          )
        }
      }
    }

    if (segments.isEmpty()) {
      val emptyLayout = makeLayout("No questions recorded for this review.", metaPaint, contentWidth)
      segments.add(
        DrawableSegment(
          layout = emptyLayout,
          measuredHeight = effectiveHeight(emptyLayout, metaPaint, fallbackLines = 1),
          spaceAfter = 4f,
        ),
      )
    }
    return segments
  }

  /**
   * Splits a text block into multiple [DrawableSegment]s if its measured height exceeds
   * [MAX_SINGLE_SEGMENT_HEIGHT], slicing cleanly at line boundaries so zero characters are lost.
   */
  private fun splitOversizedText(
    text: String,
    paint: TextPaint,
    width: Int,
    indentX: Float,
    spaceAfter: Float,
    fallbackLines: Int = 1,
  ): List<DrawableSegment> {
    val fullLayout = makeLayout(text, paint, width)
    if (fullLayout.height <= MAX_SINGLE_SEGMENT_HEIGHT || fullLayout.lineCount <= 1) {
      return listOf(
        DrawableSegment(
          layout = fullLayout,
          measuredHeight = effectiveHeight(fullLayout, paint, fallbackLines = fallbackLines),
          indentX = indentX,
          spaceAfter = spaceAfter,
        ),
      )
    }

    val results = mutableListOf<DrawableSegment>()
    var startLine = 0
    while (startLine < fullLayout.lineCount) {
      val topOfSlice = fullLayout.getLineTop(startLine)
      var endLine = startLine + 1
      while (endLine < fullLayout.lineCount &&
        fullLayout.getLineBottom(endLine) - topOfSlice <= MAX_SINGLE_SEGMENT_HEIGHT
      ) {
        endLine++
      }
      val startChar = fullLayout.getLineStart(startLine)
      val endChar = fullLayout.getLineEnd(endLine - 1).coerceAtMost(text.length)
      val sliceText = text.substring(startChar, endChar)
      if (sliceText.isNotEmpty()) {
        val sliceLayout = makeLayout(sliceText, paint, width)
        results.add(
          DrawableSegment(
            layout = sliceLayout,
            measuredHeight = effectiveHeight(sliceLayout, paint, fallbackLines = (endLine - startLine).coerceAtLeast(1)),
            indentX = indentX,
            spaceAfter = if (endLine >= fullLayout.lineCount) spaceAfter else 2f,
          ),
        )
      }
      startLine = endLine
    }
    return results
  }

  private fun paginateSegments(
    segments: List<DrawableSegment>,
    firstPageMaxHeight: Float,
    otherPageMaxHeight: Float,
  ): List<List<DrawableSegment>> {
    val pages = mutableListOf<MutableList<DrawableSegment>>()
    var current = mutableListOf<DrawableSegment>()
    var usedHeight = 0f
    var maxForPage = firstPageMaxHeight

    for (seg in segments) {
      if (current.isNotEmpty() && usedHeight + seg.totalHeight > maxForPage) {
        pages.add(current)
        current = mutableListOf()
        usedHeight = 0f
        maxForPage = otherPageMaxHeight
      }
      current.add(seg)
      usedHeight += seg.totalHeight
    }
    if (current.isNotEmpty() || pages.isEmpty()) {
      pages.add(current)
    }
    return pages
  }

  private fun measureHeaderHeight(
    header: ReviewDocumentHeader,
    isFirstPage: Boolean,
    titlePaint: TextPaint,
    metaPaint: TextPaint,
    accentPaint: TextPaint,
  ): Float {
    val titleLayout = makeLayout(header.examTitle, titlePaint, CONTENT_WIDTH)
    var h = titleLayout.height.toFloat() + 4f
    val studentLine = buildStudentMetaLine(header)
    h += makeLayout(studentLine, metaPaint, CONTENT_WIDTH).height + 3f
    if (isFirstPage) {
      val statusLine = buildSubmissionMetaLine(header)
      h += makeLayout(statusLine, metaPaint, CONTENT_WIDTH).height + 3f
      val scoreSummary = header.scoreSummary
      if (!scoreSummary.isNullOrBlank()) {
        h += makeLayout(scoreSummary, accentPaint, CONTENT_WIDTH).height + 3f
      }
    }
    return h + 8f
  }

  private fun drawHeader(
    canvas: Canvas,
    header: ReviewDocumentHeader,
    isFirstPage: Boolean,
    titlePaint: TextPaint,
    metaPaint: TextPaint,
    accentPaint: TextPaint,
    dividerPaint: Paint,
  ): Float {
    var y = TOP_MARGIN
    val titleLayout = makeLayout(header.examTitle, titlePaint, CONTENT_WIDTH)
    canvas.save()
    canvas.translate(LEFT_MARGIN, y)
    titleLayout.draw(canvas)
    canvas.restore()
    y += titleLayout.height + 4f

    val studentLayout = makeLayout(buildStudentMetaLine(header), metaPaint, CONTENT_WIDTH)
    canvas.save()
    canvas.translate(LEFT_MARGIN, y)
    studentLayout.draw(canvas)
    canvas.restore()
    y += studentLayout.height + 3f

    if (isFirstPage) {
      val subLayout = makeLayout(buildSubmissionMetaLine(header), metaPaint, CONTENT_WIDTH)
      canvas.save()
      canvas.translate(LEFT_MARGIN, y)
      subLayout.draw(canvas)
      canvas.restore()
      y += subLayout.height + 3f

      val score = header.scoreSummary
      if (!score.isNullOrBlank()) {
        val scoreLayout = makeLayout(score, accentPaint, CONTENT_WIDTH)
        canvas.save()
        canvas.translate(LEFT_MARGIN, y)
        scoreLayout.draw(canvas)
        canvas.restore()
        y += scoreLayout.height + 3f
      }
    }

    y += 4f
    canvas.drawLine(LEFT_MARGIN, y, RIGHT_X, y, dividerPaint)
    return y + 4f
  }

  private fun drawFooter(
    canvas: Canvas,
    pageNumber: Int,
    totalPages: Int,
    receiptId: String?,
    answersSha256Hex: String?,
    mutedPaint: TextPaint,
    dividerPaint: Paint,
  ) {
    val lineY = FOOTER_TOP_Y
    canvas.drawLine(LEFT_MARGIN, lineY, RIGHT_X, lineY, dividerPaint)

    val shortHash = answersSha256Hex?.take(16)?.let { "${it}…" } ?: "n/a"
    val metaFooter = "Page $pageNumber of $totalPages  |  Receipt: ${receiptId ?: "n/a"}  |  Answers SHA-256: $shortHash"
    val metaLayout = makeLayout(metaFooter, mutedPaint, CONTENT_WIDTH)
    canvas.save()
    canvas.translate(LEFT_MARGIN, lineY + 4f)
    metaLayout.draw(canvas)
    canvas.restore()

    val privacyLayout = makeLayout(
      StudentReviewBuilder.PRIVACY_FOOTER_NOTICE,
      mutedPaint,
      CONTENT_WIDTH,
    )
    canvas.save()
    canvas.translate(LEFT_MARGIN, lineY + 4f + metaLayout.height + 2f)
    privacyLayout.draw(canvas)
    canvas.restore()
  }

  private fun buildStudentMetaLine(header: ReviewDocumentHeader): String {
    val sectionPart = if (header.section.isNotBlank()) "  |  Section: ${header.section}" else ""
    return "Student: ${header.studentName} (${header.studentId})$sectionPart"
  }

  private fun buildSubmissionMetaLine(header: ReviewDocumentHeader): String {
    val timeText = header.submittedAtMs?.let { formatTimestamp(it) } ?: "Not recorded"
    return "Status: ${header.submissionStatus}  |  Submitted: $timeText"
  }

  private fun formatTimestamp(epochMs: Long): String {
    val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }
    return formatter.format(Date(epochMs))
  }

  private fun makeLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
    val safeWidth = width.coerceAtLeast(100)
    return StaticLayout.Builder
      .obtain(text, 0, text.length, paint, safeWidth)
      .setAlignment(Layout.Alignment.ALIGN_NORMAL)
      .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
      .setLineSpacing(2f, 1.05f)
      .setIncludePad(false)
      .build()
  }

  companion object {
    const val A4_WIDTH_PT = 595
    const val A4_HEIGHT_PT = 842
    private const val LEFT_MARGIN = 40f
    private const val RIGHT_MARGIN = 40f
    private const val TOP_MARGIN = 34f
    private const val RIGHT_X = A4_WIDTH_PT - RIGHT_MARGIN
    private const val CONTENT_WIDTH = (A4_WIDTH_PT - LEFT_MARGIN - RIGHT_MARGIN).toInt()
    private const val FOOTER_TOP_Y = A4_HEIGHT_PT - 58f
    private const val SECTION_GAP = 10f
    private const val MAX_SINGLE_SEGMENT_HEIGHT = 600f
  }
}
