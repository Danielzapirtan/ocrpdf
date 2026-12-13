package com.example.searchablepdf

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizerDelegate = lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val recognizer by recognizerDelegate

    private lateinit var chooseButton: Button
    private lateinit var saveButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private var pageResults: List<OcrPage>? = null
    private var workingDirectory: File? = null
    private var isWorking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        buildScreen()
    }

    private fun buildScreen() {
        val padding = (24 * resources.displayMetrics.density).roundToInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 26f
        }
        content.addView(title)

        val description = TextView(this).apply {
            text = "Turn scanned books with Latin-script text into searchable PDFs. Pages are processed on this device; original page artwork is kept as a high-resolution background."
            textSize = 16f
            setPadding(0, padding / 2, 0, padding)
        }
        content.addView(description)

        chooseButton = Button(this).apply {
            text = "Choose PDF"
            setOnClickListener { choosePdf() }
        }
        content.addView(chooseButton)

        saveButton = Button(this).apply {
            text = "Save searchable PDF"
            visibility = View.GONE
            setOnClickListener { chooseSaveLocation() }
        }
        content.addView(saveButton)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        content.addView(progressBar)

        statusText = TextView(this).apply {
            text = "Choose a PDF to begin."
            textSize = 14f
            setPadding(0, padding / 2, 0, 0)
        }
        content.addView(statusText)

        val scrollView = ScrollView(this).apply {
            addView(content)
        }
        if (Build.VERSION.SDK_INT >= 35) {
            scrollView.setOnApplyWindowInsetsListener { view, insets ->
                val systemBars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
                insets
            }
        }
        setContentView(scrollView)
    }

    private fun choosePdf() {
        if (isWorking) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
        }
        startActivityForResult(intent, REQUEST_OPEN_PDF)
    }

    private fun chooseSaveLocation() {
        if (isWorking || pageResults.isNullOrEmpty()) return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            putExtra(Intent.EXTRA_TITLE, "searchable.pdf")
        }
        startActivityForResult(intent, REQUEST_SAVE_PDF)
    }

    @Deprecated("Use of the platform document picker keeps this app free of UI dependencies.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_OPEN_PDF -> processPdf(uri)
            REQUEST_SAVE_PDF -> exportPdf(uri)
        }
    }

    private fun processPdf(uri: Uri) {
        if (isWorking) return
        clearWorkingDirectory()
        setWorking(true)
        saveButton.visibility = View.GONE
        statusText.text = "Opening PDF…"

        worker.execute {
            val pageDirectory = File(cacheDir, "ocr-${System.currentTimeMillis()}")
            workingDirectory = pageDirectory
            try {
                check(pageDirectory.mkdirs()) { "Could not create temporary storage for this PDF." }
                val results = ArrayList<OcrPage>()
                val descriptor = contentResolver.openFileDescriptor(uri, "r")
                    ?: error("Could not open the selected PDF.")
                descriptor.use { fileDescriptor ->
                    PdfRenderer(fileDescriptor).use { renderer ->
                        val pageCount = renderer.pageCount
                        check(pageCount > 0) { "The selected PDF has no pages." }
                        for (pageIndex in 0 until pageCount) {
                            val pageResult = renderer.openPage(pageIndex).use { page ->
                                val scale = minOf(2f, MAX_RENDER_EDGE.toFloat() / max(page.width, page.height))
                                val width = max(1, (page.width * scale).roundToInt())
                                val height = max(1, (page.height * scale).roundToInt())
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                try {
                                    Canvas(bitmap).drawColor(Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val text = Tasks.await(
                                        recognizer.process(InputImage.fromBitmap(bitmap, 0))
                                    )
                                    val imageFile = File(pageDirectory, "page-$pageIndex.png")
                                    imageFile.outputStream().use { output ->
                                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                                            "Could not store rendered page ${pageIndex + 1}."
                                        }
                                    }
                                    OcrPage(
                                        imageFile = imageFile,
                                        pageWidth = page.width.toFloat(),
                                        pageHeight = page.height.toFloat(),
                                        bitmapWidth = width,
                                        bitmapHeight = height,
                                        lines = text.textBlocks.flatMap { block ->
                                            block.lines.mapNotNull { line ->
                                                val bounds = line.boundingBox ?: return@mapNotNull null
                                                OcrLine(
                                                    text = line.text,
                                                    left = bounds.left,
                                                    top = bounds.top,
                                                    bottom = bounds.bottom
                                                )
                                            }
                                        }
                                    )
                                } finally {
                                    bitmap.recycle()
                                }
                            }
                            results.add(pageResult)
                            updateOnMain {
                                statusText.text = "Recognized page ${pageIndex + 1} of $pageCount…"
                            }
                        }
                    }
                }
                pageResults = results
                workingDirectory = pageDirectory
                updateOnMain {
                    statusText.text = "OCR complete: ${results.size} pages ready to export."
                    saveButton.visibility = View.VISIBLE
                    setWorking(false)
                }
            } catch (error: Exception) {
                pageDirectory.deleteRecursively()
                updateOnMain {
                    statusText.text = "Could not process PDF: ${error.message ?: "Unknown error"}"
                    setWorking(false)
                }
            }
        }
    }

    private fun exportPdf(destination: Uri) {
        val pages = pageResults ?: return
        if (isWorking) return
        setWorking(true)
        statusText.text = "Building searchable PDF…"

        worker.execute {
            try {
                contentResolver.openOutputStream(destination, "w")
                    ?.use { output ->
                        PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { document ->
                            val fontFile = File("/system/fonts/Roboto-Regular.ttf")
                            check(fontFile.isFile) { "The system font needed to export text was not found." }
                            val font = FileInputStream(fontFile).use { input ->
                                PDType0Font.load(document, input)
                            }

                            pages.forEachIndexed { index, ocrPage ->
                                val bitmap = BitmapFactory.decodeFile(ocrPage.imageFile.absolutePath)
                                    ?: error("Could not read rendered page ${index + 1}.")
                                try {
                                    val page = PDPage(PDRectangle(ocrPage.pageWidth, ocrPage.pageHeight))
                                    document.addPage(page)
                                    PDPageContentStream(document, page).use { content ->
                                        val image = LosslessFactory.createFromImage(document, bitmap)
                                        content.drawImage(image, 0f, 0f, ocrPage.pageWidth, ocrPage.pageHeight)
                                        content.beginText()
                                        content.setFont(font, 10f)
                                        content.setRenderingMode(RenderingMode.NEITHER)
                                        ocrPage.lines.forEach { line ->
                                            val xScale = ocrPage.pageWidth / ocrPage.bitmapWidth
                                            val yScale = ocrPage.pageHeight / ocrPage.bitmapHeight
                                            val fontSize = max(3f, (line.bottom - line.top) * yScale * 0.8f)
                                            val x = line.left * xScale
                                            val y = ocrPage.pageHeight - line.bottom * yScale + fontSize * 0.15f
                                            content.setFont(font, fontSize)
                                            content.newLineAtOffset(x, y)
                                            content.showText(line.text.replace('\n', ' ').replace('\r', ' '))
                                            content.newLineAtOffset(-x, -y)
                                        }
                                        content.endText()
                                    }
                                } finally {
                                    bitmap.recycle()
                                }
                                updateOnMain {
                                    statusText.text = "Preparing page ${index + 1} of ${pages.size}…"
                                }
                            }
                            document.save(output)
                        }
                    } ?: error("Could not open the destination file for writing.")
                clearWorkingDirectory()
                pageResults = null
                updateOnMain {
                    statusText.text = "Searchable PDF saved."
                    saveButton.visibility = View.GONE
                    setWorking(false)
                }
            } catch (error: Exception) {
                updateOnMain {
                    statusText.text = "Could not export PDF: ${error.message ?: "Unknown error"}"
                    setWorking(false)
                }
            }
        }
    }

    private fun setWorking(working: Boolean) {
        isWorking = working
        chooseButton.isEnabled = !working
        saveButton.isEnabled = !working
        progressBar.visibility = if (working) View.VISIBLE else View.GONE
    }

    private fun updateOnMain(action: () -> Unit) {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) action()
        }
    }

    private fun clearWorkingDirectory() {
        workingDirectory?.deleteRecursively()
        workingDirectory = null
        pageResults = null
    }

    override fun onDestroy() {
        worker.shutdownNow()
        if (recognizerDelegate.isInitialized()) recognizer.close()
        if (!isWorking) clearWorkingDirectory()
        super.onDestroy()
    }

    private data class OcrPage(
        val imageFile: File,
        val pageWidth: Float,
        val pageHeight: Float,
        val bitmapWidth: Int,
        val bitmapHeight: Int,
        val lines: List<OcrLine>
    )

    private data class OcrLine(
        val text: String,
        val left: Int,
        val top: Int,
        val bottom: Int
    )

    companion object {
        private const val REQUEST_OPEN_PDF = 100
        private const val REQUEST_SAVE_PDF = 101
        private const val MAX_RENDER_EDGE = 2500
    }
}
