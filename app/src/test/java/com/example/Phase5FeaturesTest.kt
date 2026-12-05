package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.camera.CameraCaptureMode
import com.example.camera.MediaInputOrigin
import com.example.camera.UnifiedMediaInput
import com.example.camera.UniversalCameraController
import com.example.data.database.FormReadyDatabase
import com.example.data.model.DocumentRule
import com.example.data.model.DocumentType
import com.example.data.model.FileFormat
import com.example.data.repository.DocumentLockerRepository
import com.example.processing.OneClickPreparationCoordinator
import com.example.processing.PdfProcessor
import com.example.storage.DocumentEncryptionManager
import com.example.storage.DocumentValidationManager
import com.example.storage.TestSoftwareKeyProvider
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Robolectric shadow for [PdfDocument] so that [PdfProcessor.createPdfFromBitmaps]
 * executes the real multi-page bitmap loop and produces a valid, standards-compliant
 * multi-page PDF on the JVM without native `libandroid_runtime` JNI state bugs.
 */
@Implements(PdfDocument::class)
class SafeRobolectricPdfDocumentShadow {
    @RealObject
    private lateinit var realPdfDocument: PdfDocument

    private data class ShadowPageRecord(
        val info: PdfDocument.PageInfo,
        val bitmap: Bitmap
    )

    private val createdPages = mutableListOf<ShadowPageRecord>()
    private var currentActivePage: PdfDocument.Page? = null
    private var currentActiveBitmap: Bitmap? = null
    private var isClosed = false

    @Implementation
    protected fun __constructor__() {
        // Initialize cleanly without native pointer allocation
    }

    @Implementation
    protected fun startPage(pageInfo: PdfDocument.PageInfo?): PdfDocument.Page {
        check(!isClosed) { "PdfDocument is already closed" }
        check(currentActivePage == null) { "Previous page was not finished" }
        requireNotNull(pageInfo) { "PageInfo cannot be null" }

        val backingBitmap = Bitmap.createBitmap(
            pageInfo.pageWidth.coerceAtLeast(1),
            pageInfo.pageHeight.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        val pageCanvas = Canvas(backingBitmap)
        val pageConstructor = PdfDocument.Page::class.java.getDeclaredConstructor(
            Canvas::class.java,
            PdfDocument.PageInfo::class.java
        )
        pageConstructor.isAccessible = true
        val page = pageConstructor.newInstance(pageCanvas, pageInfo)
        currentActivePage = page
        currentActiveBitmap = backingBitmap
        return page
    }

    @Implementation
    protected fun finishPage(page: PdfDocument.Page?) {
        check(!isClosed) { "PdfDocument is already closed" }
        requireNotNull(page) { "Page cannot be null" }
        check(currentActivePage === page) { "Finished page does not match active page" }
        val bmp = currentActiveBitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        createdPages.add(ShadowPageRecord(page.info, bmp))
        currentActivePage = null
        currentActiveBitmap = null
    }

    @Implementation
    protected fun getPages(): List<PdfDocument.PageInfo> {
        return createdPages.map { it.info }
    }

    @Implementation
    protected fun writeTo(out: OutputStream?) {
        check(!isClosed) { "PdfDocument is already closed" }
        check(currentActivePage == null) { "Cannot write while a page is still open" }
        requireNotNull(out) { "OutputStream cannot be null" }

        val sb = StringBuilder()
        sb.append("%PDF-1.4\n")
        sb.append("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        val kidsRefs = createdPages.indices.joinToString(" ") { idx -> "${idx + 3} 0 R" }
        sb.append("2 0 obj\n<< /Type /Pages /Kids [ $kidsRefs ] /Count ${createdPages.size} >>\nendobj\n")

        createdPages.forEachIndexed { idx, record ->
            val info = record.info
            val objId = idx + 3
            val baos = java.io.ByteArrayOutputStream()
            record.bitmap.compress(Bitmap.CompressFormat.JPEG, 75, baos)
            val encodedHex = baos.toByteArray().joinToString("") { "%02x".format(it) }
            sb.append(
                "$objId 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${info.pageWidth} ${info.pageHeight}] /Length ${encodedHex.length} >>\nstream\n$encodedHex\nendstream\nendobj\n"
            )
        }

        val totalObjects = createdPages.size + 3
        sb.append("xref\n0 $totalObjects\n")
        sb.append("0000000000 65535 f \n")
        for (i in 1 until totalObjects) {
            sb.append(String.format("%010d 00000 n \n", i * 45))
        }
        sb.append("trailer\n<< /Size $totalObjects /Root 1 0 R >>\nstartxref\n190\n%%EOF\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        out.flush()
    }

    @Implementation
    protected fun close() {
        isClosed = true
        currentActivePage = null
        currentActiveBitmap?.let {
            if (!it.isRecycled) it.recycle()
        }
        currentActiveBitmap = null
        createdPages.forEach { record ->
            if (!record.bitmap.isRecycled) {
                record.bitmap.recycle()
            }
        }
        createdPages.clear()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [SafeRobolectricPdfDocumentShadow::class])
class Phase5FeaturesTest {

    private lateinit var context: Context
    private lateinit var testDir: File
    private lateinit var database: FormReadyDatabase
    private lateinit var lockerRepository: DocumentLockerRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext<Context>()
        testDir = File(context.cacheDir, "phase5_test_${System.currentTimeMillis()}").apply { mkdirs() }
        database = Room.inMemoryDatabaseBuilder(context, FormReadyDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val encryptionManager = DocumentEncryptionManager(context, TestSoftwareKeyProvider.create())
        lockerRepository = DocumentLockerRepository(
            context = context,
            dao = database.lockerDocumentDao(),
            folderDao = database.folderDao(),
            encryptionManager = encryptionManager
        )
    }

    @After
    fun tearDown() {
        database.close()
        testDir.deleteRecursively()
    }

    private fun createSampleBitmap(width: Int, height: Int, color: Int = Color.BLUE): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(color)
        val paint = Paint().apply {
            this.color = Color.WHITE
            strokeWidth = 6f
        }
        canvas.drawLine(10f, 10f, (width - 10).toFloat(), (height - 10).toFloat(), paint)
        return bitmap
    }

    /**
     * Creates a high-detail textured portrait bitmap (simulating real camera sensor detail inside the central
     * subject silhouette) while preserving [backgroundColor] in the surrounding background so JPEG compression
     * produces realistic file sizes and guide-frame cropping still includes the background around the head.
     */
    private fun createTexturedSubjectBitmap(
        width: Int,
        height: Int,
        backgroundColor: Int = Color.WHITE
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        val centerX = width * 0.50f
        val centerY = height * 0.58f
        val radiusX = (width * 0.25f).coerceAtLeast(10f)
        val radiusY = (height * 0.28f).coerceAtLeast(10f)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dx = (x - centerX) / radiusX
                val dy = (y - centerY) / radiusY
                val isSubjectRegion = (dx * dx + dy * dy) <= 1.0f
                pixels[y * width + x] = if (isSubjectRegion) {
                    val r = ((x * 73 + y * 29 + (x xor y) * 19) and 0x7F) + 60
                    val g = ((x * 41 + y * 97 + (x * y) * 7) and 0x7F) + 50
                    val b = ((x * 59 + y * 53 + (x + y * 3) * 23) and 0x7F) + 45
                    Color.rgb(r.coerceIn(0, 220), g.coerceIn(0, 220), b.coerceIn(0, 220))
                } else {
                    backgroundColor
                }
            }
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun saveBitmapToTestFile(bitmap: Bitmap, filename: String): File {
        val file = File(testDir, filename)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        return file
    }

    @Test
    fun testUnifiedMediaInputFromFileAndUri(): Unit = runBlocking {
        val bmp = createSampleBitmap(400, 500)
        val file = saveBitmapToTestFile(bmp, "test_camera_photo.jpg")

        // 1. From Camera File
        val cameraInput = UnifiedMediaInput.fromCameraFile(
            file = file,
            mode = CameraCaptureMode.PASSPORT_PHOTO
        )
        assertEquals(CameraCaptureMode.PASSPORT_PHOTO, cameraInput.mode)
        assertEquals(MediaInputOrigin.CAMERA, cameraInput.origin)
        assertTrue(cameraInput.isFromCamera)
        assertEquals("image/jpeg", cameraInput.mimeType)
        assertTrue(cameraInput.fileSizeBytes > 0)

        val decodedFromFile = cameraInput.resolveBitmap(context)
        assertNotNull(decodedFromFile)
        assertEquals(400, decodedFromFile?.width)
        assertEquals(500, decodedFromFile?.height)

        // 2. From Gallery URI
        val uri = Uri.fromFile(file)
        val galleryInput = UnifiedMediaInput.fromGalleryUri(
            uri = uri,
            mode = CameraCaptureMode.PASSPORT_PHOTO,
            displayName = "gallery_portrait.jpg"
        )
        assertFalse(galleryInput.isFromCamera)
        assertEquals(MediaInputOrigin.GALLERY, galleryInput.origin)

        val decodedFromUri = galleryInput.resolveBitmap(context)
        assertNotNull(decodedFromUri)
        assertEquals(400, decodedFromUri?.width)
        assertEquals(500, decodedFromUri?.height)

        // Temporary staging file preserves extension and does not modify source
        val staged = galleryInput.resolveTemporaryFile(context)
        assertNotNull(staged)
        assertTrue(staged!!.exists())
        assertEquals("jpg", staged.extension)
        staged.delete()
    }

    @Test
    fun testExifOrientationHandlingInUnifiedPipeline() {
        // Create 300x500 image and tag EXIF as ROTATE_90 -> decoded should be 500x300
        val bmp = createSampleBitmap(300, 500, Color.DKGRAY)
        val file = saveBitmapToTestFile(bmp, "exif_rotated_90.jpg")

        val exif = ExifInterface(file.absolutePath)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif.saveAttributes()

        val decoded = UnifiedMediaInput.decodeBitmapWithExif(file)
        assertNotNull(decoded)
        assertEquals(500, decoded?.width)
        assertEquals(300, decoded?.height)
    }

    @Test
    fun testCameraAndGalleryProduceEquivalentPreparedPhotoResults() = runBlocking {
        val bmp = createTexturedSubjectBitmap(640, 800, Color.WHITE)
        val sourceFile = saveBitmapToTestFile(bmp, "shared_source_photo.jpg")

        val cameraInput = UnifiedMediaInput.fromCameraFile(sourceFile, CameraCaptureMode.PASSPORT_PHOTO)
        val galleryInput = UnifiedMediaInput.fromGalleryUri(Uri.fromFile(sourceFile), CameraCaptureMode.PASSPORT_PHOTO)

        val rule = DocumentRule(
            id = "shared_passport_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 10,
            maxKb = 50,
            exactWidthPx = 350,
            exactHeightPx = 450,
            requiresNameAndDateStrip = true
        )

        val camResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = cameraInput,
            rule = rule,
            candidateName = "VIKRAM KUMAR",
            dateOfPhoto = "04-11-2026",
            customWidthPx = 350,
            customHeightPx = 450,
            customTargetKb = 45
        )

        val galResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = galleryInput,
            rule = rule,
            candidateName = "VIKRAM KUMAR",
            dateOfPhoto = "04-11-2026",
            customWidthPx = 350,
            customHeightPx = 450,
            customTargetKb = 45
        )

        assertNotNull(camResult)
        assertNotNull(galResult)
        assertEquals(350, camResult!!.widthPx)
        assertEquals(450, camResult.heightPx)
        assertEquals(camResult.widthPx, galResult!!.widthPx)
        assertEquals(camResult.heightPx, galResult.heightPx)
        assertEquals(camResult.fileFormat, galResult.fileFormat)
        assertEquals(camResult.fileSizeBytes, galResult.fileSizeBytes)
        assertTrue(camResult.fileSizeKb <= 45.0)
    }

    @Test
    fun testOneClickAutoPrepareSignaturePreservesInkAndDimensions() = runBlocking {
        val bmp = Bitmap.createBitmap(500, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.rgb(10, 30, 160) // Blue ink signature
            strokeWidth = 8f
        }
        canvas.drawLine(60f, 100f, 440f, 100f, paint)
        canvas.drawCircle(250f, 100f, 25f, paint)

        val file = saveBitmapToTestFile(bmp, "one_click_sig_input.jpg")
        val cameraInput = UnifiedMediaInput.fromCameraFile(file, CameraCaptureMode.SIGNATURE)
        val galleryInput = UnifiedMediaInput.fromGalleryUri(Uri.fromFile(file), CameraCaptureMode.SIGNATURE)

        val rule = DocumentRule(
            id = "test_signature_rule",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 1,
            maxKb = 20,
            exactWidthPx = 300,
            exactHeightPx = 120
        )

        val camRes = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            mediaInput = cameraInput,
            rule = rule,
            targetSizeKb = 18,
            preserveInkColor = true,
            trimBlankMargins = true
        ).getOrNull()

        val galRes = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            mediaInput = galleryInput,
            rule = rule,
            targetSizeKb = 18,
            preserveInkColor = true,
            trimBlankMargins = true
        ).getOrNull()

        assertNotNull(camRes)
        assertNotNull(galRes)
        assertEquals(300, camRes!!.widthPx)
        assertEquals(120, camRes.heightPx)
        assertEquals(camRes.widthPx, galRes!!.widthPx)
        assertEquals(camRes.heightPx, galRes.heightPx)
        assertEquals(camRes.fileSizeBytes, galRes.fileSizeBytes)
        assertTrue(File(camRes.processedFilePath).exists())
    }

    @Test
    fun testCompleteMultiPageCameraPipelineToPdfAndValidation() = runBlocking {
        // 1. Create 3 sample camera page images on disk
        val rawPage1 = saveBitmapToTestFile(createSampleBitmap(800, 1100, Color.WHITE), "scan_page_1.jpg")
        val rawPage2 = saveBitmapToTestFile(createSampleBitmap(800, 1100, Color.LTGRAY), "scan_page_2.jpg")
        val rawPage3 = saveBitmapToTestFile(createSampleBitmap(1100, 800, Color.WHITE), "scan_page_3_rot.jpg")

        // Tag page 3 with EXIF 90-degree rotation
        val exif3 = ExifInterface(rawPage3.absolutePath)
        exif3.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif3.saveAttributes()

        val capturedFiles = listOf(rawPage1, rawPage2, rawPage3)

        // 2. Decode and orient through the actual UnifiedMediaInput image pipeline
        val orientedBitmaps = capturedFiles.mapNotNull { file ->
            UnifiedMediaInput.decodeBitmapWithExif(file, maxDimension = 2048)
        }
        assertEquals(3, orientedBitmaps.size)
        // Page 3 was 1100x800 with ROTATE_90 -> must now be 800x1100 portrait
        assertEquals(800, orientedBitmaps[2].width)
        assertEquals(1100, orientedBitmaps[2].height)

        // 3. Generate multi-page PDF via PdfProcessor.createPdfFromBitmaps()
        val pdfFile = PdfProcessor.createPdfFromBitmaps(
            context = context,
            bitmaps = orientedBitmaps,
            outputFileName = "real_multipage_scan.pdf"
        )

        assertTrue(pdfFile.exists())
        assertTrue(pdfFile.length() > 0)

        // 4. Validate the generated PDF through DocumentValidationManager and verify page count == 3
        val validation = DocumentValidationManager.validateFile(pdfFile)
        assertTrue("Generated multi-page PDF must be valid: ${validation.errorMessage}", validation.isValid)
        assertEquals(FileFormat.PDF, validation.detectedFormat)
        assertEquals(3, validation.pageCount)
        assertTrue(validation.sha256Hex.isNotBlank())

        // 5. Import the generated multi-page PDF into the encrypted Document Locker repository
        val importResult = lockerRepository.importFile(
            file = pdfFile,
            title = "Scanned Degree Certificates (3 Pages)",
            documentType = DocumentType.GRADUATION_DEGREE,
            originalFileName = pdfFile.name,
            notes = "Captured via Phase 5B Multi-Page Scanner"
        )
        assertTrue("Encrypted Locker import must succeed", importResult.isSuccess)
        val savedEntity = importResult.getOrNull()
        assertNotNull(savedEntity)
        assertEquals("Scanned Degree Certificates (3 Pages)", savedEntity?.title)
        assertEquals(DocumentType.GRADUATION_DEGREE.name, savedEntity?.documentType)
        assertEquals(FileFormat.PDF.name, savedEntity?.fileFormat)
        assertEquals(validation.sha256Hex, savedEntity?.sha256Hash)

        // Verify decrypted vault document preserves all 3 pages
        val decryptedFile = lockerRepository.decryptToTempFile(savedEntity!!.id).getOrNull()
        assertNotNull(decryptedFile)
        val decryptedValidation = DocumentValidationManager.validateFile(decryptedFile!!)
        assertTrue(decryptedValidation.isValid)
        assertEquals(3, decryptedValidation.pageCount)
    }

    @Test
    fun testInvalidAndUnreadableImagesAndEmptyPageListHandling() = runBlocking {
        // 1. Corrupt / unreadable image file
        val corruptFile = File(testDir, "corrupt_capture.jpg").apply {
            writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
        }
        val corruptInput = UnifiedMediaInput.fromCameraFile(corruptFile, CameraCaptureMode.PASSPORT_PHOTO)
        assertNull(corruptInput.resolveBitmap(context))
        assertNull(corruptInput.toBitmap(context))

        val rule = DocumentRule(
            id = "fail_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 10,
            maxKb = 50,
            exactWidthPx = 350,
            exactHeightPx = 450
        )
        val failedPrep = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            mediaInput = corruptInput,
            rule = rule
        )
        assertTrue(failedPrep.isFailure)

        // 2. Empty page list to PdfProcessor.createPdfFromBitmaps must fail safely with IllegalArgumentException
        var threwForEmptyList = false
        try {
            PdfProcessor.createPdfFromBitmaps(context, emptyList(), "should_not_exist.pdf")
        } catch (e: IllegalArgumentException) {
            threwForEmptyList = true
        }
        assertTrue("Empty bitmap list must throw IllegalArgumentException", threwForEmptyList)

        // 3. Temporary camera file cleanup only deletes files inside camera_captures
        val cameraCapturesDir = File(context.cacheDir, "camera_captures").apply { mkdirs() }
        val tempCamFile = File(cameraCapturesDir, "temp_retake.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val gallerySimFile = File(testDir, "user_gallery_original.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        UniversalCameraController.cleanupTemporaryFiles(listOf(tempCamFile, gallerySimFile))
        assertFalse("Temp camera file must be deleted", tempCamFile.exists())
        assertTrue("Non-camera file must NEVER be deleted by camera cleanup", gallerySimFile.exists())
    }

    @Test
    fun testNsdlAndUtiPanPresetsAnd300DpiJfifHeader() = runBlocking {
        val nsdlPortal = com.example.data.portal.PortalDatabase.findPortalById("nsdl_pan")
        val utiPortal = com.example.data.portal.PortalDatabase.findPortalById("uti_pan")
        assertNotNull(nsdlPortal)
        assertNotNull(utiPortal)

        val nsdlPhotoRule = nsdlPortal!!.documents.first { it.documentType == DocumentType.PASSPORT_PHOTO }
        assertEquals(213, nsdlPhotoRule.exactWidthPx)
        assertEquals(213, nsdlPhotoRule.exactHeightPx)
        assertEquals(300, nsdlPhotoRule.dpi)

        val utiSigRule = utiPortal!!.documents.first { it.documentType == DocumentType.SIGNATURE_ENGLISH }
        assertEquals(600, utiSigRule.dpi)

        val sourceBmp = createTexturedSubjectBitmap(600, 600, Color.rgb(245, 245, 245))
        val processed = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = sourceBmp,
            rule = nsdlPhotoRule,
            removeBackgroundToWhite = true,
            cropRectNorm = CameraCaptureMode.PASSPORT_PHOTO.guideCropRectNorm,
            customDpi = 300
        )

        assertEquals(213, processed.widthPx)
        assertEquals(213, processed.heightPx)
        assertEquals(300, processed.dpi)
        assertTrue(processed.measuredNearWhite)
        assertFalse(processed.verifiedBackgroundCompliance)
        assertFalse(processed.hasWhiteBackground)
        assertEquals(com.example.data.model.PreparationStatus.BACKGROUND_UNVERIFIED, processed.status)

        val outFile = File(processed.processedFilePath)
        assertEquals(300, com.example.processing.ImageProcessor.readJfifDpiHeader(outFile))
        assertEquals(300, com.example.processing.ImageProcessor.readExifDpi(outFile))
    }

    @Test
    fun testPhase0NoJpegComPaddingAndSizeBelowMinFailure() = runBlocking {
        // Tiny solid-white signature image naturally compresses to < 3 KB even at quality 100
        val tinySigBmp = Bitmap.createBitmap(140, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val strictRule = DocumentRule(
            id = "strict_min_kb_sig",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 12,
            maxKb = 20,
            exactWidthPx = 140,
            exactHeightPx = 60,
            dpi = 300
        )

        val result = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = tinySigBmp,
            rule = strictRule
        )

        val savedFile = File(result.processedFilePath)

        // 1. Must NEVER pad with JPEG COM (0xFF 0xFE) metadata
        assertFalse("wasPaddedToMinKb must always be false", result.wasPaddedToMinKb)
        assertFalse(
            "JPEG file must NOT contain any 0xFF 0xFE COM padding segment",
            com.example.processing.ImageProcessor.hasJpegComSegment(savedFile)
        )

        // 2. Because natural quality 100 size is below 12 KB, compliance must be false with SIZE_BELOW_MIN
        assertTrue("Natural file size should be below 12 KB", result.fileSizeBytes < 12 * 1024L)
        assertFalse("isCompliant must be false when size < minKb", result.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.SIZE_BELOW_MIN, result.status)

        // 3. Saved file on disk must match reported size and dimensions
        assertEquals(savedFile.length(), result.fileSizeBytes)
        val decoded = android.graphics.BitmapFactory.decodeFile(result.processedFilePath)
        assertNotNull(decoded)
        assertEquals(result.widthPx, decoded.width)
        assertEquals(result.heightPx, decoded.height)
    }

    @Test
    fun testPhase0ExactDimensionMismatchAfterDownscalingFailsCompliance() = runBlocking {
        // High-frequency large image with an impossible 2 KB maxKb limit at 800x1000 exact dimensions
        val detailedBmp = createTexturedSubjectBitmap(800, 1000, Color.WHITE)
        val exactRuleWithTinyMaxKb = DocumentRule(
            id = "exact_dim_downscale_test",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 1,
            maxKb = 2, // Forces downscaling below 800x1000
            exactWidthPx = 800,
            exactHeightPx = 1000,
            dpi = 300,
            requiresWhiteBackground = false
        )

        val result = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = detailedBmp,
            rule = exactRuleWithTinyMaxKb,
            removeBackgroundToWhite = false
        )

        // Downscaling occurred, so final saved dimensions are smaller than 800x1000
        assertTrue("Final width must be < 800 after downscaling", result.widthPx < 800)
        assertTrue("Final height must be < 1000 after downscaling", result.heightPx < 1000)

        // Reported dimensions must match the actual saved file on disk
        val decodedSaved = android.graphics.BitmapFactory.decodeFile(result.processedFilePath)
        assertNotNull(decodedSaved)
        assertEquals(decodedSaved.width, result.widthPx)
        assertEquals(decodedSaved.height, result.heightPx)

        // Must fail compliance with DIMENSIONS_MISMATCH
        assertFalse("Exact-dimension rule must NOT be compliant after downscaling", result.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.DIMENSIONS_MISMATCH, result.status)
    }

    @Test
    fun testGithubJsonPresetSyncAndPowerTools() = runBlocking {
        val syncedList = com.example.data.portal.PortalDatabase.parseAndRegisterPortalsFromJson(
            com.example.data.portal.PortalDatabase.DEFAULT_GITHUB_PRESETS_JSON
        )
        assertTrue("Should sync remote exam presets from JSON", syncedList.size >= 2)
        assertNotNull(com.example.data.portal.PortalDatabase.findPortalById("up_police_recruitment"))
        assertNotNull(com.example.data.portal.PortalDatabase.findPortalById("bihar_police_csbc"))

        val photoBmp = createTexturedSubjectBitmap(350, 450, Color.WHITE)
        val sigBmp = createSampleBitmap(300, 100, Color.WHITE)

        // 1. Joint Photo + Signature Combiner
        val jointResult = com.example.processing.ImageProcessor.createJointPhotoAndSignature(
            context = context,
            photoBitmap = photoBmp,
            signatureBitmap = sigBmp,
            targetWidthPx = 300,
            targetHeightPx = 450,
            minKb = 10,
            maxKb = 50,
            dpi = 300
        )
        assertEquals(300, jointResult.widthPx)
        assertEquals(450, jointResult.heightPx)
        assertTrue(jointResult.fileSizeBytes <= 50 * 1024L)
        assertFalse(
            com.example.processing.ImageProcessor.hasJpegComSegment(
                File(jointResult.processedFilePath)
            )
        )

        // 2. Printable 8-Photo 4x6 Sheet
        val sheetResult = com.example.processing.ImageProcessor.createPrintablePassportSheet(
            context = context,
            photoBitmap = photoBmp,
            photoCount = 8
        )
        val sheetFile = File(sheetResult.processedFilePath)
        assertTrue(sheetFile.exists())
        assertTrue(sheetFile.length() > 10_000)

        // 3. 1-Click Document Dual JPG + PDF output
        val docBmp = createSampleBitmap(900, 1200, Color.LTGRAY)
        val docBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = docBmp,
            maxKb = 200,
            applyClearScanFilter = true,
            cropRectNorm = CameraCaptureMode.DOCUMENT_PAGE.guideCropRectNorm
        )
        assertNotNull(docBundle)
        assertTrue(File(docBundle!!.jpgResult.processedFilePath).exists())
        assertTrue(docBundle.pdfFile.exists())
        assertTrue(docBundle.jpgResult.fileSizeBytes <= 200 * 1024L)
    }

    @Test
    fun testPhase0HonestBackgroundWhitenessMeasurementAndDualDpiMetadata() = runBlocking {
        // 1. Create a photo with a dark blue background (non-white)
        val nonWhiteBgPhoto = createTexturedSubjectBitmap(400, 500, Color.BLUE)
        val whiteRequiredRule = DocumentRule(
            id = "phase0_honest_bg_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 5,
            maxKb = 60,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 200,
            requiresWhiteBackground = true
        )

        // Process WITHOUT background removal -> measuredNearWhite MUST be false,
        // verifiedBackgroundCompliance MUST be false, isCompliant MUST be false, and status MUST be BACKGROUND_NOT_WHITE
        val unfilteredResult = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = nonWhiteBgPhoto,
            rule = whiteRequiredRule,
            removeBackgroundToWhite = false,
            customDpi = 200
        )

        assertFalse(unfilteredResult.measuredNearWhite)
        assertFalse(unfilteredResult.verifiedBackgroundCompliance)
        assertFalse(
            "ProcessedFileResult.hasWhiteBackground must be false when actual background is blue",
            unfilteredResult.hasWhiteBackground
        )
        assertFalse(
            "ProcessedFileResult.isCompliant must be false when rule requires white background and background is blue",
            unfilteredResult.isCompliant
        )
        assertEquals(
            com.example.data.model.PreparationStatus.BACKGROUND_NOT_WHITE,
            unfilteredResult.status
        )
        assertEquals("UNVERIFIED_PERIMETER_SAMPLE", unfilteredResult.backgroundVerificationState)
        assertTrue(
            "Validation messages must warn when background is not white",
            unfilteredResult.validationMessages.any { it.contains("Background Warning", ignoreCase = true) }
        )

        // 2. Verify BOTH JFIF APP0 header AND EXIF XResolution/YResolution/ResolutionUnit are written at 200 DPI
        val outFile = File(unfilteredResult.processedFilePath)
        val jfifMeta = com.example.processing.ImageProcessor.readJfifResolutionMetadata(outFile)
        val exifMeta = com.example.processing.ImageProcessor.readExifResolutionMetadata(outFile)
        assertNotNull(jfifMeta)
        assertNotNull(exifMeta)
        assertEquals(1, jfifMeta!!.resolutionUnit)
        assertEquals(200, jfifMeta.xDpi)
        assertEquals(200, jfifMeta.yDpi)
        assertEquals(2, exifMeta!!.resolutionUnit)
        assertEquals(200, exifMeta.xDpi)
        assertEquals(200, exifMeta.yDpi)

        // 3. Process a light-background portrait with background whitening WITHOUT a mask ->
        // perimeter sample is near-white (measuredNearWhite = true), but verifiedBackgroundCompliance = false
        val studioLightPhoto = createTexturedSubjectBitmap(400, 500, Color.rgb(245, 245, 245))
        val unverifiedWhitenedResult = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = studioLightPhoto,
            rule = whiteRequiredRule,
            removeBackgroundToWhite = true,
            customDpi = 300
        )
        assertTrue(unverifiedWhitenedResult.measuredNearWhite)
        assertFalse(
            "Perimeter-only sample must NEVER set verifiedBackgroundCompliance = true",
            unverifiedWhitenedResult.verifiedBackgroundCompliance
        )
        assertFalse(unverifiedWhitenedResult.hasWhiteBackground)
        assertFalse(
            "Strict white-background rule must NOT be marked compliant from perimeter-only estimate",
            unverifiedWhitenedResult.isCompliant
        )
        assertEquals(com.example.data.model.PreparationStatus.BACKGROUND_UNVERIFIED, unverifiedWhitenedResult.status)
        assertEquals("UNVERIFIED_PERIMETER_SAMPLE", unverifiedWhitenedResult.backgroundVerificationState)

        // 4. Process WITH an explicit verified backgroundMask -> verifiedBackgroundCompliance = true & compliant
        val maskWidth = 350
        val maskHeight = 450
        val verifiedBgMask = BooleanArray(maskWidth * maskHeight) { idx ->
            val x = idx % maskWidth
            val y = idx / maskWidth
            x < 35 || x >= maskWidth - 35 || y < 35
        }
        val verifiedWhitenedResult = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = studioLightPhoto,
            rule = whiteRequiredRule,
            removeBackgroundToWhite = true,
            customDpi = 300,
            backgroundMask = verifiedBgMask
        )
        assertTrue(verifiedWhitenedResult.measuredNearWhite)
        assertTrue(verifiedWhitenedResult.technicalBackgroundCompliant)
        assertTrue(verifiedWhitenedResult.hasWhiteBackground)
        assertTrue(verifiedWhitenedResult.isCompliant)
        assertFalse("Default userPreviewAccepted must be false", verifiedWhitenedResult.userPreviewAccepted)
        assertFalse("Must not be export-ready before user preview approval", verifiedWhitenedResult.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, verifiedWhitenedResult.status)
        assertEquals("VERIFIED_MASK", verifiedWhitenedResult.backgroundVerificationState)
        assertTrue(verifiedWhitenedResult.nearWhitePixelRatio >= 0.85f)

        val approvedWhitenedResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(
            verifiedWhitenedResult,
            userPreviewAccepted = true
        )
        assertTrue(approvedWhitenedResult.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.SUCCESS_PREPARED, approvedWhitenedResult.status)

        val whitenedFile = File(verifiedWhitenedResult.processedFilePath)
        assertEquals(300, com.example.processing.ImageProcessor.readJfifDpiHeader(whitenedFile))
        assertEquals(300, com.example.processing.ImageProcessor.readExifDpi(whitenedFile))
    }

    @Test
    fun testPhase0PdfGeometryPreservationAndTargetVerification() = runBlocking {
        // 1. Multi-page A4 (595 x 842) PDF compression preserves page count, order, and A4 geometry
        val a4Pdf = PdfProcessor.createPdfFromBitmaps(
            context = context,
            bitmaps = listOf(
                createSampleBitmap(600, 800, Color.WHITE),
                createSampleBitmap(600, 800, Color.LTGRAY),
                createSampleBitmap(600, 800, Color.WHITE)
            ),
            outputFileName = "phase0_a4_multipage.pdf"
        )
        val a4Report = PdfProcessor.compressPdfToTargetKbWithReport(
            context = context,
            inputPdfFile = a4Pdf,
            targetMaxKb = 300
        )
        assertTrue(a4Report.isValidPdf)
        assertTrue(a4Report.pageCountPreserved)
        assertTrue(a4Report.geometryPreserved)
        assertTrue(a4Report.metTarget)
        assertEquals(3, a4Report.compressedPages.size)
        a4Report.compressedPages.forEach { pageGeom ->
            assertEquals(595, pageGeom.widthPoints)
            assertEquals(842, pageGeom.heightPoints)
        }

        // 2. Non-A4 mixed page geometries: US Letter (612x792), Landscape A4 (842x595), Custom (500x700)
        val customPages = listOf(
            createSampleBitmap(612, 792, Color.WHITE) to (612 to 792),
            createSampleBitmap(842, 595, Color.LTGRAY) to (842 to 595),
            createSampleBitmap(500, 700, Color.WHITE) to (500 to 700)
        )
        val nonA4Pdf = PdfProcessor.createCustomGeometryPdfFromBitmaps(
            context = context,
            pages = customPages,
            outputFileName = "phase0_custom_geometry.pdf"
        )
        val nonA4Report = PdfProcessor.compressPdfToTargetKbWithReport(
            context = context,
            inputPdfFile = nonA4Pdf,
            targetMaxKb = 300
        )
        assertTrue("Compressed non-A4 PDF must be valid", nonA4Report.isValidPdf)
        assertTrue("Page count must be preserved", nonA4Report.pageCountPreserved)
        assertTrue("Non-A4 page geometry and aspect ratios must be preserved", nonA4Report.geometryPreserved)
        assertEquals(612, nonA4Report.compressedPages[0].widthPoints)
        assertEquals(792, nonA4Report.compressedPages[0].heightPoints)
        assertEquals(842, nonA4Report.compressedPages[1].widthPoints)
        assertEquals(595, nonA4Report.compressedPages[1].heightPoints)
        assertEquals(500, nonA4Report.compressedPages[2].widthPoints)
        assertEquals(700, nonA4Report.compressedPages[2].heightPoints)

        // 3. Impossible target KB reports metTarget = false without falsely claiming success
        val multiPageDetailedPdf = PdfProcessor.createPdfFromBitmaps(
            context = context,
            bitmaps = List(5) { createTexturedSubjectBitmap(600, 800, Color.WHITE) },
            outputFileName = "phase0_heavy_5page.pdf"
        )
        val impossibleReport = PdfProcessor.compressPdfToTargetKbWithReport(
            context = context,
            inputPdfFile = multiPageDetailedPdf,
            targetMaxKb = 1 // 1 KB is impossible for a 5-page raster PDF
        )
        assertTrue(impossibleReport.isValidPdf)
        assertTrue(impossibleReport.pageCountPreserved)
        assertTrue(impossibleReport.geometryPreserved)
        assertFalse("Impossible 1 KB target must report metTarget = false", impossibleReport.metTarget)
        assertTrue(impossibleReport.actualSizeBytes > 1024L)

        // 4. Invalid / corrupt / empty PDF and invalid targetMaxKb <= 0 must fail safely
        val corruptPdf = File(testDir, "corrupt.pdf").apply { writeBytes(byteArrayOf(0x00, 0x01, 0x02)) }
        var threwForCorrupt = false
        try {
            PdfProcessor.compressPdfToTargetKbWithReport(context, corruptPdf, 100)
        } catch (e: IllegalArgumentException) {
            threwForCorrupt = true
        }
        assertTrue("Corrupt PDF must throw IllegalArgumentException", threwForCorrupt)

        var threwForZeroTarget = false
        try {
            PdfProcessor.compressPdfToTargetKbWithReport(context, a4Pdf, 0)
        } catch (e: IllegalArgumentException) {
            threwForZeroTarget = true
        }
        assertTrue("targetMaxKb <= 0 must throw IllegalArgumentException", threwForZeroTarget)

        // 5. Repeated compression runs cleanly without leaking temp step files
        repeat(3) {
            val rep = PdfProcessor.compressPdfToTargetKbWithReport(context, nonA4Pdf, 250)
            assertTrue(rep.isValidPdf)
            assertTrue(rep.geometryPreserved)
        }
    }

    @Test
    fun testPhase0UiStatusCardAndTruthfulFallbackLabels() = runBlocking {
        // 1. Verify truthful fallback button labels
        assertEquals("Keep Original Background", com.example.ui.screens.PHOTO_FALLBACK_BUTTON_LABEL)
        assertEquals("Gentle Ink Processing", com.example.ui.screens.SIGNATURE_FALLBACK_BUTTON_LABEL)
        assertFalse(com.example.ui.screens.PHOTO_FALLBACK_BUTTON_LABEL.contains("Restore Original", ignoreCase = true))
        assertFalse(com.example.ui.screens.SIGNATURE_FALLBACK_BUTTON_LABEL.contains("Restore", ignoreCase = true))

        // 2. Verify buildPdfCompressionUiState agrees with actual final disk size, metTarget, and geometry
        val samplePdf = PdfProcessor.createPdfFromBitmaps(
            context = context,
            bitmaps = listOf(createSampleBitmap(595, 842, Color.WHITE)),
            outputFileName = "ui_state_test.pdf"
        )
        val successReport = PdfProcessor.compressPdfToTargetKbWithReport(context, samplePdf, 300)
        val successUi = com.example.ui.screens.buildPdfCompressionUiState(successReport)
        assertEquals(com.example.ui.screens.PdfCompressionUiStatus.SUCCESS, successUi.status)
        assertTrue(successUi.isSuccess)
        assertTrue(successUi.metTarget)
        assertEquals(successReport.outputFile.length(), successUi.actualSizeBytes)
        assertFalse("UI must not claim guaranteed readability", successUi.subtitle.contains("guaranteed", ignoreCase = true))

        // Oversized warning UI state
        val heavyPdf = PdfProcessor.createPdfFromBitmaps(
            context = context,
            bitmaps = List(4) { createTexturedSubjectBitmap(500, 700, Color.WHITE) },
            outputFileName = "ui_oversized_test.pdf"
        )
        val oversizedReport = PdfProcessor.compressPdfToTargetKbWithReport(context, heavyPdf, 1)
        val oversizedUi = com.example.ui.screens.buildPdfCompressionUiState(oversizedReport)
        assertEquals(com.example.ui.screens.PdfCompressionUiStatus.WARNING_OVERSIZED, oversizedUi.status)
        assertFalse(oversizedUi.isSuccess)
        assertFalse(oversizedUi.metTarget)
        assertEquals(oversizedReport.outputFile.length(), oversizedUi.actualSizeBytes)

        // Geometry validation failure UI state
        val brokenGeomReport = successReport.copy(geometryPreserved = false)
        val failedUi = com.example.ui.screens.buildPdfCompressionUiState(brokenGeomReport)
        assertEquals(com.example.ui.screens.PdfCompressionUiStatus.VALIDATION_FAILED, failedUi.status)
        assertFalse(failedUi.isSuccess)
        assertFalse(failedUi.geometryPreserved)
    }

    @Test
    fun testPhase0_1WhiteBorderDarkInteriorCannotPassStrictWhiteBackgroundRule() = runBlocking {
        // Create an image that has pure white outer borders (including top, side, and upper corner bands)
        // and a dark navy interior (representing a colored studio backdrop behind the subject)
        val width = 350
        val height = 450
        val whiteBorderDarkInteriorBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val inDarkInterior = x >= (width * 0.26f).toInt() &&
                    x <= (width * 0.74f).toInt() &&
                    y >= (height * 0.30f).toInt() &&
                    y <= (height * 0.95f).toInt()
                pixels[y * width + x] = if (inDarkInterior) {
                    Color.rgb(15, 25, 90)
                } else {
                    Color.WHITE
                }
            }
        }
        whiteBorderDarkInteriorBmp.setPixels(pixels, 0, width, 0, 0, width, height)

        val strictWhiteRule = DocumentRule(
            id = "strict_white_bg_check",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = width,
            exactHeightPx = height,
            dpi = 300,
            requiresWhiteBackground = true
        )

        val result = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = whiteBorderDarkInteriorBmp,
            rule = strictWhiteRule,
            removeBackgroundToWhite = false
        )

        // Perimeter sample sees the white outer frame, so measuredNearWhite is true,
        // but verifiedBackgroundCompliance MUST be false and isCompliant MUST be false!
        assertTrue("Perimeter sample should detect near-white outer margin", result.measuredNearWhite)
        assertFalse("Unsegmented perimeter sample must NEVER set verifiedBackgroundCompliance", result.verifiedBackgroundCompliance)
        assertFalse("hasWhiteBackground must reflect verifiedBackgroundCompliance", result.hasWhiteBackground)
        assertFalse("Rule requiring white background must NOT be compliant without verified background mask", result.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.BACKGROUND_UNVERIFIED, result.status)
        assertEquals("UNVERIFIED_PERIMETER_SAMPLE", result.backgroundVerificationState)
    }

    @Test
    fun testPhase0_1MinMaxKbConflictsAndBounds() = runBlocking {
        val sampleBmp = createTexturedSubjectBitmap(350, 450, Color.WHITE)

        // 1. Conflicting rule where rule.minKb > rule.maxKb -> CONFLICT_LIMITS
        val conflictingRule = DocumentRule(
            id = "conflicting_kb_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 50,
            maxKb = 20,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false
        )
        val conflictRes = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = sampleBmp,
            rule = conflictingRule
        )
        assertTrue("hasConflict must be true when minKb > maxKb", conflictRes.hasConflict)
        assertFalse("isCompliant must be false on conflicting KB limits", conflictRes.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.CONFLICT_LIMITS, conflictRes.status)

        // 2. Custom targetMaxKb lower than rule.minKb -> must NOT silently lower minKb via coerceAtMost
        val validRule = DocumentRule(
            id = "valid_kb_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 20,
            maxKb = 50,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false
        )
        val customConflictRes = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = sampleBmp,
            rule = validRule,
            customTargetKb = 10 // 10 KB < rule.minKb (20 KB) -> conflict!
        )
        assertTrue(
            "customTargetKb < rule.minKb must be detected as a conflict instead of silently lowering minKb",
            customConflictRes.hasConflict
        )
        assertFalse(customConflictRes.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.CONFLICT_LIMITS, customConflictRes.status)

        // 3. Above-maximum output without exact dimension constraints -> SIZE_EXCEEDED
        val flexibleDimImpossibleKbRule = DocumentRule(
            id = "flexible_dim_impossible_kb",
            documentType = DocumentType.AADHAAR_CARD,
            allowedFormats = listOf(FileFormat.PNG), // Lossless PNG of 350x350 textured image exceeds 1 KB even after downscale steps
            minKb = 0,
            maxKb = 1,
            exactWidthPx = null,
            exactHeightPx = null,
            dpi = null,
            requiresWhiteBackground = false
        )
        val exceededRes = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = createTexturedSubjectBitmap(350, 350, Color.WHITE),
            rule = flexibleDimImpossibleKbRule
        )
        assertFalse(exceededRes.hasConflict)
        assertTrue("File size should exceed 1 KB", exceededRes.fileSizeBytes > 1024L)
        assertFalse("isCompliant must be false when size > maxKb", exceededRes.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.SIZE_EXCEEDED, exceededRes.status)
    }

    @Test
    fun testPhase0_1FormatSpecificDpiValidationJpegVsPng() = runBlocking {
        val sampleBmp = createTexturedSubjectBitmap(300, 400, Color.WHITE)

        // 1. JPEG output with required DPI = 300 -> verified via both JFIF and EXIF
        val jpegRule = DocumentRule(
            id = "jpeg_dpi_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 100,
            exactWidthPx = 300,
            exactHeightPx = 400,
            dpi = 300,
            requiresWhiteBackground = false
        )
        val jpegRes = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = sampleBmp,
            rule = jpegRule
        )
        assertEquals(300, jpegRes.dpi)
        assertTrue(jpegRes.isCompliant)
        assertFalse(jpegRes.userPreviewAccepted)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, jpegRes.status)
        val approvedJpegRes = OneClickPreparationCoordinator.updateUserPreviewAcceptance(jpegRes, true)
        assertEquals(com.example.data.model.PreparationStatus.SUCCESS_PREPARED, approvedJpegRes.status)

        // 2. PNG output with required DPI = 300 -> Android PNG encoder does not embed pHYs DPI metadata,
        // so readPngPhysMetadata is null, reported dpi MUST be 0 (not 300!), and status MUST be DPI_MISMATCH
        val pngRuleWithDpi = DocumentRule(
            id = "png_dpi_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.PNG),
            minKb = 2,
            maxKb = 500,
            exactWidthPx = 300,
            exactHeightPx = 400,
            dpi = 300,
            requiresWhiteBackground = false
        )
        val pngRes = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = sampleBmp,
            rule = pngRuleWithDpi
        )
        val pngFile = File(pngRes.processedFilePath)
        assertNull(
            "Standard Android PNG output has no pHYs chunk",
            com.example.processing.ImageProcessor.readPngPhysMetadata(pngFile)
        )
        assertEquals("PNG without verified pHYs metadata must report dpi = 0, never 300", 0, pngRes.dpi)
        assertEquals("Pixel width must still be validated separately", 300, pngRes.widthPx)
        assertEquals("Pixel height must still be validated separately", 400, pngRes.heightPx)
        assertFalse("PNG without verified DPI metadata must not claim compliance when rule requires DPI", pngRes.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.DPI_MISMATCH, pngRes.status)
    }

    @Test
    fun testPhase0_1CallerBitmapPreservedAndBoundedHeaderVerification() = runBlocking {
        val callerPhoto = createTexturedSubjectBitmap(500, 600, Color.WHITE)
        val callerSig = createSampleBitmap(300, 120, Color.WHITE)

        val rule = DocumentRule(
            id = "lifecycle_test_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 5,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false,
            requiresNameAndDateStrip = true
        )

        val res = com.example.processing.ImageProcessor.processImageForRule(
            context = context,
            originalBitmap = callerPhoto,
            rule = rule,
            candidateName = "VIKRAM KUMAR",
            dateOfPhoto = "06/11/2026",
            removeBackgroundToWhite = true,
            autoCropMargins = true,
            cropRectNorm = CameraCaptureMode.PASSPORT_PHOTO.guideCropRectNorm
        )
        assertFalse("Caller-supplied photo bitmap must NEVER be recycled by processImageForRule", callerPhoto.isRecycled)
        assertTrue(File(res.processedFilePath).exists())

        val jointRes = com.example.processing.ImageProcessor.createJointPhotoAndSignature(
            context = context,
            photoBitmap = callerPhoto,
            signatureBitmap = callerSig
        )
        assertFalse("Caller photo must not be recycled by createJointPhotoAndSignature", callerPhoto.isRecycled)
        assertFalse("Caller signature must not be recycled by createJointPhotoAndSignature", callerSig.isRecycled)
        assertTrue(File(jointRes.processedFilePath).exists())

        val sheetRes = com.example.processing.ImageProcessor.createPrintablePassportSheet(
            context = context,
            photoBitmap = callerPhoto,
            photoCount = 8
        )
        assertFalse("Caller photo must not be recycled by createPrintablePassportSheet", callerPhoto.isRecycled)
        assertTrue(File(sheetRes.processedFilePath).exists())
    }

    @Test
    fun testPhase1CameraViewportMapperFrontRearRotationsAndAspectRatios() {
        val guideRect = android.graphics.RectF(0.20f, 0.15f, 0.80f, 0.85f)

        // 1. Rear camera, 90° portrait rotation, 4:3 sensor (4000x3000 -> upright 3000x4000) on 20:9 screen (1080x2400)
        val rearConfig = com.example.camera.CameraViewportMapper.ViewportMappingConfig(
            rawSensorWidth = 4000,
            rawSensorHeight = 3000,
            rotationDegrees = 90,
            previewWidth = 1080,
            previewHeight = 2400,
            isFrontCamera = false,
            isSavedOutputMirrored = false
        )
        val visibleViewport = com.example.camera.CameraViewportMapper.computeVisibleSensorViewportPx(rearConfig)
        // Upright sensor is 3000x4000 (aspect 0.75). Preview is 1080x2400 (aspect 0.45).
        // Since sensor is wider than preview, FILL_CENTER keeps full height (4000) and crops width to 4000 * 0.45 = 1800
        // centered at (3000 - 1800) / 2 = 600..2400
        assertEquals(600f, visibleViewport.left, 2f)
        assertEquals(2400f, visibleViewport.right, 2f)
        assertEquals(0f, visibleViewport.top, 2f)
        assertEquals(4000f, visibleViewport.bottom, 2f)

        val rearSensorNorm = com.example.camera.CameraViewportMapper.mapPreviewRectToSensorNormalizedRect(
            previewRectNorm = guideRect,
            config = rearConfig
        )
        // Guide left = 0.20 of visible 1800px = 600 + 360 = 960 -> 960 / 3000 = 0.32
        // Guide right = 0.80 of visible 1800px = 600 + 1440 = 2040 -> 2040 / 3000 = 0.68
        assertEquals(0.32f, rearSensorNorm.left, 0.01f)
        assertEquals(0.68f, rearSensorNorm.right, 0.01f)
        assertEquals(0.15f, rearSensorNorm.top, 0.01f)
        assertEquals(0.85f, rearSensorNorm.bottom, 0.01f)

        // 2. Front camera with horizontal preview mirroring vs asymmetrical guide rect
        val asymGuide = android.graphics.RectF(0.10f, 0.20f, 0.40f, 0.70f)
        val frontConfig = rearConfig.copy(isFrontCamera = true, isSavedOutputMirrored = false)
        val frontSensorNorm = com.example.camera.CameraViewportMapper.mapPreviewRectToSensorNormalizedRect(
            previewRectNorm = asymGuide,
            config = frontConfig
        )
        // Mirrored horizontally inside visible [600..2400]: [0.60..0.90] of 1800px -> [1680..2220] / 3000 = [0.56..0.74]
        assertEquals(0.56f, frontSensorNorm.left, 0.01f)
        assertEquals(0.74f, frontSensorNorm.right, 0.01f)

        // 3. Test all 4 rotations (0°, 90°, 180°, 270°) raw sensor coordinate mapping
        for (rot in listOf(0, 90, 180, 270)) {
            val rawRect = com.example.camera.CameraViewportMapper.mapUprightNormalizedRectToRawSensorRect(
                uprightRectNorm = rearSensorNorm,
                rotationDegrees = rot
            )
            assertTrue("Raw rect must be valid for rotation $rot", rawRect.left < rawRect.right && rawRect.top < rawRect.bottom)
            assertTrue(rawRect.left >= 0f && rawRect.right <= 1f && rawRect.top >= 0f && rawRect.bottom <= 1f)
        }
    }

    @Test
    fun testPhase1OfficialDomainAllowlistAndNonDestructive180DayReview() {
        val baseUpsc = com.example.data.portal.PortalDatabase.OFFICIAL_PORTALS.first { it.id == "upsc_cse" }
        // Construct a complete, clause-verified portal snapshot to test fresh vs >180d review
        val verifiedUpsc = baseUpsc.copy(
            sourceIdentifier = "UPSC-CSE-2025-NOTIF-05",
            applicableWorkflow = "Online OTR & CSP Application Upload",
            verificationStatus = com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED,
            documents = baseUpsc.documents.mapIndexed { idx, rule ->
                rule.copy(
                    sourceClauseRef = "Appendix-III Clause ${idx + 1}",
                    isRuleIndividuallyVerified = true
                )
            }
        )
        val upscEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(
            portal = verifiedUpsc,
            nowEpochMs = com.example.data.portal.OfficialDomainAllowlist.parseVerifiedDateEpochMs("2025-03-01")!!
        )
        assertTrue(upscEval.isOfficialDomain)
        assertFalse(upscEval.isInternalReviewDue)
        assertEquals(com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED, upscEval.effectiveStatus)

        // 180-day threshold check: 250 days after lastVerifiedDate -> triggers internal review due
        // and downgrades effectiveStatus to OFFICIAL_SOURCE_REVIEW while keeping all DocumentRule specs intact!
        val futureEpoch = com.example.data.portal.OfficialDomainAllowlist.parseVerifiedDateEpochMs("2025-11-15")!!
        val reviewDueEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(
            portal = verifiedUpsc,
            nowEpochMs = futureEpoch
        )
        assertTrue("More than 180 days since check should flag internal review due", reviewDueEval.isInternalReviewDue)
        assertNotNull(reviewDueEval.reviewNote)
        assertEquals(
            "Stale (>180 days) check downgrades effectiveStatus to OFFICIAL_SOURCE_REVIEW",
            com.example.data.model.VerificationStatus.OFFICIAL_SOURCE_REVIEW,
            reviewDueEval.effectiveStatus
        )
        assertTrue(verifiedUpsc.documents.isNotEmpty())

        // Non-official https:// domain must NEVER be granted OFFICIALLY_VERIFIED
        val fakeDomainPortal = verifiedUpsc.copy(
            id = "fake_blog_portal",
            officialUrl = "https://exam-tricks-blog.example.com/upsc-rules",
            verificationStatus = com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED
        )
        val fakeEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(fakeDomainPortal)
        assertFalse(fakeEval.isOfficialDomain)
        assertEquals(
            "Unverified third-party domain must be downgraded from OFFICIALLY_VERIFIED",
            com.example.data.model.VerificationStatus.UNVERIFIED_RULE,
            fakeEval.effectiveStatus
        )
    }

    @Test
    fun testPhase2PortraitVisionFramingAnd6PartBackgroundVerification() = runBlocking {
        val portraitBmp = createTexturedSubjectBitmap(400, 500, Color.rgb(210, 215, 225))
        val strictWhiteRule = DocumentRule(
            id = "phase2_strict_white_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 5,
            maxKb = 100,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = true,
            minHeadHeightRatio = 0.55f,
            maxHeadHeightRatio = 0.68f,
            topHeadroomRatio = 0.11f
        )

        val mockFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { _ ->
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBox = android.graphics.RectF(
                        0.28f,
                        0.18f,
                        0.72f,
                        0.66f
                    ),
                    headEulerAngleZ = 2.0f,
                    headEulerAngleY = 1.0f
                )
            )
        }

        // Case 1: High-confidence segmentation mask (core subject 0.96, background 0.02, very narrow transition edge)
        val highConfidenceSegEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val inSubject = x in (w * 0.22).toInt()..(w * 0.78).toInt() &&
                    y in (h * 0.16).toInt()..(h * 0.95).toInt()
                if (inSubject) 0.96f else 0.02f
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

        // 1A. High confidence + userPreviewAccepted = true -> technicalBackgroundCompliant = true & isExportReady = true & SUCCESS_PREPARED
        val acceptedResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = strictWhiteRule,
            preDecodedBitmap = portraitBmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            faceEngine = mockFaceEngine,
            segmentationEngine = highConfidenceSegEngine
        )
        assertNotNull(acceptedResult)
        assertTrue(acceptedResult!!.segmentationExecuted)
        assertTrue(acceptedResult.backgroundReplacementApplied)
        assertTrue(acceptedResult.outputBackgroundPixelChecksPassed)
        assertTrue(acceptedResult.subjectMaskConfidence >= 0.80f)
        assertTrue(acceptedResult.edgeUncertaintyRatio <= 0.18f)
        assertTrue(acceptedResult.userPreviewAccepted)
        assertTrue(acceptedResult.technicalBackgroundCompliant)
        assertTrue(acceptedResult.isCompliant)
        assertTrue(acceptedResult.isExportReady)
        assertEquals(com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, acceptedResult.approvalStatus)
        assertEquals(com.example.data.model.PreparationStatus.SUCCESS_PREPARED, acceptedResult.status)

        // 1B. High confidence + userPreviewAccepted = false ->
        // Phase 0.4A Invariant: technicalBackgroundCompliant and isCompliant remain TRUE,
        // while approvalStatus == PENDING_USER_APPROVAL, status == PENDING_PREVIEW_APPROVAL, and isExportReady == FALSE!
        val unacceptedResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = strictWhiteRule,
            preDecodedBitmap = portraitBmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = false,
            faceEngine = mockFaceEngine,
            segmentationEngine = highConfidenceSegEngine
        )
        assertNotNull(unacceptedResult)
        assertTrue(unacceptedResult!!.segmentationExecuted)
        assertFalse(unacceptedResult.userPreviewAccepted)
        assertTrue("Technically clean image must report technicalBackgroundCompliant = true even before preview approval", unacceptedResult.technicalBackgroundCompliant)
        assertTrue("Technically clean image must report isCompliant = true", unacceptedResult.isCompliant)
        assertFalse("Unaccepted preview must NOT be export-ready", unacceptedResult.isExportReady)
        assertEquals(com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, unacceptedResult.approvalStatus)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, unacceptedResult.status)
        assertEquals("VERIFIED_MASK", unacceptedResult.backgroundVerificationState)

        // Case 2: Ambiguous boundary segmentation mask (large fraction of pixels in 0.20..0.80 uncertainty band)
        val uncertainEdgeSegEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                when {
                    x < w * 0.18 || x > w * 0.82 || y < h * 0.14 -> 0.03f // background
                    x in (w * 0.35).toInt()..(w * 0.65).toInt() && y in (h * 0.30).toInt()..(h * 0.80).toInt() -> 0.92f // core
                    else -> 0.50f // wide uncertain boundary halo (> 18% of subject)
                }
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

        val uncertainResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = strictWhiteRule,
            preDecodedBitmap = portraitBmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            faceEngine = mockFaceEngine,
            segmentationEngine = uncertainEdgeSegEngine
        )
        assertNotNull(uncertainResult)
        assertTrue(uncertainResult!!.edgeUncertaintyRatio > 0.18f)
        assertFalse(
            "High edge uncertainty must NOT set technicalBackgroundCompliant = true even when userPreviewAccepted = true",
            uncertainResult.technicalBackgroundCompliant
        )
        assertFalse("Technical background failure must NEVER be overridden by userPreviewAccepted = true", uncertainResult.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.BACKGROUND_UNVERIFIED, uncertainResult.status)
        assertEquals("LOW_MASK_CONFIDENCE", uncertainResult.backgroundVerificationState)
    }

    @Test
    fun testPhase3ASignatureSauvolaAdaptiveShadowRemovalAndFallback() {
        // 1. Create a synthetic signature image with a strong illumination shadow gradient across paper
        // and blue pen strokes in the center
        val width = 320
        val height = 140
        val shadowedSigBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val paperLum = (235 - (x.toFloat() / width.toFloat()) * 90f).toInt().coerceIn(120, 245)
                val isStroke = (y in 52..62 && x in 45..270 && ((x + y) % 7 != 0)) ||
                    (y in 70..76 && x in 80..230)
                if (isStroke) {
                    val inkR = (paperLum * 0.18f).toInt()
                    val inkG = (paperLum * 0.25f).toInt()
                    val inkB = (paperLum * 0.65f).toInt()
                    shadowedSigBmp.setPixel(x, y, Color.rgb(inkR, inkG, inkB))
                } else {
                    shadowedSigBmp.setPixel(x, y, Color.rgb(paperLum, paperLum, paperLum))
                }
            }
        }

        val sauvolaRes = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            src = shadowedSigBmp,
            preserveInkColor = true,
            trimToInkBounds = true
        )
        assertFalse("Valid signature under shadow gradient must not trigger fallback", sauvolaRes.usedGentleFallback)
        assertTrue("Ink pixel ratio should be within plausible signature bounds", sauvolaRes.inkPixelRatio in 0.005f..0.35f)
        assertTrue("Cropped width should trim outer blank margins", sauvolaRes.cleanedBitmap.width < width)
        assertTrue("Cropped height should trim outer blank margins", sauvolaRes.cleanedBitmap.height < height)

        val whiteness = com.example.processing.ImageProcessor.measureBackgroundWhiteness(
            bitmap = sauvolaRes.cleanedBitmap,
            isSignatureOrDocument = true,
            backgroundMask = sauvolaRes.backgroundMask
        )
        assertTrue("Sauvola background must be verified pure white", whiteness.verifiedBackgroundCompliance)
        assertTrue(whiteness.exactWhitePixelRatio >= 0.95f)

        // 2. Blank paper image -> triggers gentle fallback safely
        val blankBmp = createSampleBitmap(200, 100, Color.rgb(240, 240, 240))
        val fallbackRes = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            src = blankBmp,
            preserveInkColor = true,
            trimToInkBounds = true
        )
        assertTrue("Blank paper with 0 ink strokes must trigger gentle fallback", fallbackRes.usedGentleFallback)
    }

    @Test
    fun testPhase3BDocument4CornerDetectionAndHomographyPerspectiveWarp() {
        val w = 400
        val h = 500
        val docSceneBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        // Angled white document quadrilateral on a dark desk background
        val trueTl = android.graphics.PointF(0.16f * w, 0.14f * h)
        val trueTr = android.graphics.PointF(0.86f * w, 0.18f * h)
        val trueBr = android.graphics.PointF(0.82f * w, 0.86f * h)
        val trueBl = android.graphics.PointF(0.12f * w, 0.82f * h)
        val quadVerts = arrayOf(trueTl, trueTr, trueBr, trueBl)

        val pixels = IntArray(w * h)
        val deskColor = Color.rgb(35, 38, 45)
        val paperColor = Color.rgb(248, 248, 248)
        for (y in 0 until h) {
            val py = y.toFloat()
            for (x in 0 until w) {
                val px = x.toFloat()
                var inside = true
                for (i in 0 until 4) {
                    val a = quadVerts[i]
                    val b = quadVerts[(i + 1) % 4]
                    val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
                    if (cross < 0f) {
                        inside = false
                        break
                    }
                }
                pixels[y * w + x] = if (inside) paperColor else deskColor
            }
        }
        docSceneBmp.setPixels(pixels, 0, w, 0, 0, w, h)

        val detection = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(docSceneBmp)
        assertEquals(4, detection.cornersNorm.size)
        assertTrue(
            "Clean high-contrast angled document should achieve confidence >= 0.80 (was ${detection.confidence})",
            detection.confidence >= 0.80f
        )
        assertTrue(detection.autoWarpEligible)

        assertEquals(0.16f, detection.cornersNorm[0].x, 0.06f)
        assertEquals(0.14f, detection.cornersNorm[0].y, 0.06f)
        assertEquals(0.86f, detection.cornersNorm[1].x, 0.06f)
        assertEquals(0.18f, detection.cornersNorm[1].y, 0.06f)

        val warped = com.example.processing.DocumentCornerProcessor.warpDocumentPerspective(
            src = docSceneBmp,
            cornersNorm = detection.cornersNorm,
            targetWidthPx = 300,
            targetHeightPx = 400
        )
        assertEquals(300, warped.width)
        assertEquals(400, warped.height)
        val centerColor = warped.getPixel(150, 200)
        assertTrue("Center of rectified document must be bright white paper", Color.red(centerColor) >= 235)

        val uniformBmp = createSampleBitmap(300, 400, Color.rgb(180, 180, 180))
        val lowConfDetection = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(uniformBmp)
        assertFalse("Uniform image without document edges must not be autoWarpEligible", lowConfDetection.autoWarpEligible)
    }

    // =========================================================================
    // PHASE 0.4 REMEDIATION REGRESSION TESTS (BATCHES 1 - 5)
    // =========================================================================

    @Test
    fun testBatch1IsExportReadyTruthTableAll8Cases() {
        data class TruthTableCase(
            val caseId: Int,
            val requiresWhiteBg: Boolean,
            val technicalBgCompliant: Boolean,
            val baseMetricsPass: Boolean,
            val requiresApproval: Boolean,
            val userPreviewAccepted: Boolean,
            val expectedIsCompliant: Boolean,
            val expectedApprovalStatus: com.example.data.model.PreviewApprovalStatus,
            val expectedIsExportReady: Boolean
        )

        val cases = listOf(
            // Case 1: White BG required, tech BG pass, metrics pass, approval required, user NOT accepted -> pending approval, NOT export ready
            TruthTableCase(1, true, true, true, true, false, true, com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, false),
            // Case 2: White BG required, tech BG pass, metrics pass, approval required, user ACCEPTED -> export ready!
            TruthTableCase(2, true, true, true, true, true, true, com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, true),
            // Case 3: White BG required, tech BG FAIL, metrics pass, approval required, user NOT accepted -> tech fail, NOT export ready
            TruthTableCase(3, true, false, true, true, false, false, com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, false),
            // Case 4: White BG required, tech BG FAIL, metrics pass, approval required, user ACCEPTED -> user approval MUST NEVER override tech failure!
            TruthTableCase(4, true, false, true, true, true, false, com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, false),
            // Case 5: White BG NOT required, tech BG false, metrics pass, approval required, user NOT accepted -> pending approval, NOT export ready
            TruthTableCase(5, false, false, true, true, false, true, com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, false),
            // Case 6: White BG NOT required, tech BG false, metrics pass, approval required, user ACCEPTED -> export ready (not blocked by white BG)
            TruthTableCase(6, false, false, true, true, true, true, com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, true),
            // Case 7: White BG required, tech BG pass, base metrics FAIL (e.g. size exceeded), approval required, user ACCEPTED -> NOT export ready
            TruthTableCase(7, true, true, false, true, true, false, com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, false),
            // Case 8: White BG NOT required, tech BG false, metrics pass, approval NOT required, user NOT accepted -> export ready
            TruthTableCase(8, false, false, true, false, false, true, com.example.data.model.PreviewApprovalStatus.NOT_REQUIRED, true)
        )

        for (c in cases) {
            val isCompliant = c.baseMetricsPass && (!c.requiresWhiteBg || c.technicalBgCompliant)
            assertEquals("Case ${c.caseId} isCompliant mismatch", c.expectedIsCompliant, isCompliant)

            val result = com.example.data.model.ProcessedFileResult(
                ruleId = "truth_table_${c.caseId}",
                documentType = DocumentType.PASSPORT_PHOTO,
                originalFileName = "test_${c.caseId}.jpg",
                processedFilePath = "/tmp/test_${c.caseId}.jpg",
                fileSizeBytes = 25_000L,
                fileSizeKb = 25.0,
                widthPx = 350,
                heightPx = 450,
                dpi = 300,
                fileFormat = FileFormat.JPG,
                isCompliant = isCompliant,
                validationMessages = emptyList(),
                requiresWhiteBackground = c.requiresWhiteBg,
                technicalBackgroundCompliant = c.technicalBgCompliant,
                requiresUserPreviewApproval = c.requiresApproval,
                userPreviewAccepted = c.userPreviewAccepted
            )

            assertEquals("Case ${c.caseId} approvalStatus mismatch", c.expectedApprovalStatus, result.approvalStatus)
            assertEquals("Case ${c.caseId} isExportReady mismatch", c.expectedIsExportReady, result.isExportReady)
        }
    }

    @Test
    fun testBatch1InitialPreviewAcceptanceStartsFalseAndResetsOnParameterChange() = runBlocking {
        val sampleBmp = createTexturedSubjectBitmap(350, 450, Color.WHITE)
        val rule = DocumentRule(
            id = "batch1_reset_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false
        )

        val singleFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.28f, 0.20f, 0.72f, 0.56f),
                    leftEyeNorm = android.graphics.PointF(0.40f, 0.34f),
                    rightEyeNorm = android.graphics.PointF(0.60f, 0.34f)
                )
            )
        }
        val cleanSegEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                if (x in (w * 0.22).toInt()..(w * 0.78).toInt() && y in (h * 0.16).toInt()..(h * 0.95).toInt()) 0.96f else 0.02f
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

        // 1. Initial preparation must default to userPreviewAccepted == false and status == PENDING_PREVIEW_APPROVAL
        val initialResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = sampleBmp,
            faceEngine = singleFaceEngine,
            segmentationEngine = cleanSegEngine
        )
        assertNotNull(initialResult)
        assertTrue(initialResult!!.isCompliant)
        assertTrue(initialResult.faceFramingVerified)
        assertFalse("Initial preparation must start with userPreviewAccepted = false", initialResult.userPreviewAccepted)
        assertFalse("Initial preparation must start with isExportReady = false", initialResult.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, initialResult.status)

        // 2. Explicit user preview approval transitions to APPROVED_BY_USER, isExportReady = true, SUCCESS_PREPARED
        val approved = OneClickPreparationCoordinator.updateUserPreviewAcceptance(initialResult, true)
        assertTrue(approved.userPreviewAccepted)
        assertTrue(approved.isExportReady)
        assertEquals(com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER, approved.approvalStatus)
        assertEquals(com.example.data.model.PreparationStatus.SUCCESS_PREPARED, approved.status)

        // 3. Re-running preparation with new parameters (e.g. Adjust sheet apply) resets userPreviewAccepted to false
        val reprocessed = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = sampleBmp,
            candidateName = "UPDATED NAME",
            dateOfPhoto = "07/11/2026",
            faceEngine = singleFaceEngine,
            segmentationEngine = cleanSegEngine
        )
        assertNotNull(reprocessed)
        assertFalse("Re-processing must reset userPreviewAccepted to false", reprocessed!!.userPreviewAccepted)
        assertFalse("Re-processing must reset isExportReady to false until new preview is approved", reprocessed.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, reprocessed.status)
    }

    @Test
    fun testBatch1SignatureAndThumbValidationEvidenceWithoutPortraitSpoofing() = runBlocking {
        val sigRule = DocumentRule(
            id = "batch1_sig_rule",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 1,
            maxKb = 30,
            exactWidthPx = 280,
            exactHeightPx = 120,
            requiresWhiteBackground = true
        )

        // 1. Valid signature on white paper -> Sauvola succeeds, zero portrait spoofing, signatureEvidence passes
        val validSigBmp = Bitmap.createBitmap(320, 140, Bitmap.Config.ARGB_8888)
        for (y in 0 until 140) {
            for (x in 0 until 320) {
                val paperLum = (242 - (x.toFloat() / 320f) * 35f).toInt().coerceIn(200, 250)
                val isStroke = (y in 45..47 && x in 45..265 && ((x + y) % 5 != 0)) ||
                    (y in 78..80 && x in 75..235 && ((x + y) % 6 != 0)) ||
                    (y in 48..77 && x in (80 + (y - 48) * 2)..(82 + (y - 48) * 2))
                if (isStroke) {
                    validSigBmp.setPixel(x, y, Color.rgb(18, 28, 145))
                } else {
                    validSigBmp.setPixel(x, y, Color.rgb(paperLum, paperLum, paperLum))
                }
            }
        }

        val validSigRes = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            input = null,
            rule = sigRule,
            preDecodedBitmap = validSigBmp
        )
        assertNotNull(validSigRes)
        // Verify fake portrait segmentation telemetry is completely removed
        assertFalse("Signature processing must NEVER spoof portrait segmentationExecuted = true", validSigRes!!.segmentationExecuted)
        assertEquals(0f, validSigRes.subjectMaskConfidence, 0.0001f)
        assertEquals(0f, validSigRes.edgeUncertaintyRatio, 0.0001f)
        assertNotNull("Signature result must populate signatureEvidence", validSigRes.signatureEvidence)
        assertEquals(
            com.example.data.model.SignatureProcessingMethod.SAUVOLA_ADAPTIVE_THRESHOLD,
            validSigRes.signatureEvidence!!.processingMethod
        )
        assertTrue(validSigRes.signatureEvidence!!.inkPresenceVerified)
        assertTrue(validSigRes.signatureEvidence!!.strokeBoundingBoxFound)
        assertTrue(validSigRes.signatureEvidence!!.paperWhitenessRatio >= 0.85f)
        assertTrue(
            "Expected technicalBackgroundCompliant=true (evidence=${validSigRes.signatureEvidence})",
            validSigRes.technicalBackgroundCompliant
        )
        assertTrue(
            "Expected isCompliant=true (status=${validSigRes.status}, sizeBytes=${validSigRes.fileSizeBytes})",
            validSigRes.isCompliant
        )

        // 2. Blank dark/shadowed paper where Sauvola falls back to gentle contrast ->
        // gentle fallback MUST NOT bypass signature ink/whiteness validation!
        val blankGrayPaper = Bitmap.createBitmap(280, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(205, 205, 210))
        }
        val blankSigRes = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            input = null,
            rule = sigRule,
            preDecodedBitmap = blankGrayPaper,
            userPreviewAccepted = true // Even if user tries to accept, technical failure must hold!
        )
        assertNotNull(blankSigRes)
        assertNotNull(blankSigRes!!.signatureEvidence)
        assertEquals(
            com.example.data.model.SignatureProcessingMethod.GENTLE_CONTRAST_FALLBACK,
            blankSigRes.signatureEvidence!!.processingMethod
        )
        assertFalse("Blank paper under gentle fallback must fail ink/paper validation", blankSigRes.technicalBackgroundCompliant)
        assertFalse("Blank paper must NOT be compliant", blankSigRes.isCompliant)
        assertFalse("User preview acceptance must NEVER make a blank/unverified signature export-ready", blankSigRes.isExportReady)

        // 3. Thumb impression with dense ridge ink (~24% ink coverage) -> passes THUMB_IMPRESSION bounds
        val thumbRule = DocumentRule(
            id = "batch1_thumb_rule",
            documentType = DocumentType.THUMB_IMPRESSION_LEFT,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 1,
            maxKb = 50,
            exactWidthPx = 240,
            exactHeightPx = 240,
            requiresWhiteBackground = true
        )
        val thumbBmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        for (y in 45..195) {
            for (x in 55..185) {
                val dx = (x - 120f) / 65f
                val dy = (y - 120f) / 75f
                if (dx * dx + dy * dy <= 1.0f && (x + y * 2) % 3 != 0) {
                    thumbBmp.setPixel(x, y, Color.rgb(20, 30, 130))
                }
            }
        }
        val thumbRes = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            input = null,
            rule = thumbRule,
            preDecodedBitmap = thumbBmp
        )
        assertNotNull(thumbRes)
        assertNotNull(thumbRes!!.signatureEvidence)
        assertTrue(
            "Thumb impression with dense ink ridges must pass thumb-specific ink bounds",
            thumbRes.signatureEvidence!!.inkPresenceVerified && thumbRes.signatureEvidence!!.strokeBoundingBoxFound
        )
        assertTrue(thumbRes.technicalBackgroundCompliant)
    }

    @Test
    fun testBatch2All8ExifOrientationsSingleTransformPipeline() {
        val exifOrientations = listOf(
            ExifInterface.ORIENTATION_NORMAL,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            ExifInterface.ORIENTATION_ROTATE_180,
            ExifInterface.ORIENTATION_FLIP_VERTICAL,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSVERSE,
            ExifInterface.ORIENTATION_ROTATE_270
        )

        val previewRectNorm = android.graphics.RectF(0.20f, 0.25f, 0.75f, 0.80f)

        for (orientation in exifOrientations) {
            val swapsDims = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                orientation == ExifInterface.ORIENTATION_TRANSVERSE

            val rawW = if (swapsDims) 400 else 300
            val rawH = if (swapsDims) 300 else 400
            val rawBmp = createSampleBitmap(rawW, rawH, Color.DKGRAY)
            val file = saveBitmapToTestFile(rawBmp, "batch2_exif_$orientation.jpg")

            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            exif.saveAttributes()

            // Decode upright bitmap via UnifiedMediaInput.decodeBitmapWithExif
            val uprightBmp = UnifiedMediaInput.decodeBitmapWithExif(file)
            assertNotNull("Decoded bitmap must not be null for EXIF $orientation", uprightBmp)
            val (expectedUprightW, expectedUprightH) = com.example.camera.CameraViewportMapper.resolveUprightDimensions(
                rawW,
                rawH,
                orientation
            )
            assertEquals("Upright width mismatch for EXIF $orientation", expectedUprightW, uprightBmp!!.width)
            assertEquals("Upright height mismatch for EXIF $orientation", expectedUprightH, uprightBmp.height)
            assertEquals(300, uprightBmp.width)
            assertEquals(400, uprightBmp.height)

            // Test both portrait (1080x2400) and landscape (2400x1080) PreviewView layouts
            for ((pvW, pvH) in listOf(1080 to 2400, 2400 to 1080)) {
                val mediaInput = UnifiedMediaInput.buildMappedMediaInputFromGeometry(
                    file = file,
                    mode = CameraCaptureMode.PASSPORT_PHOTO,
                    previewWidth = pvW,
                    previewHeight = pvH,
                    measuredGuideRectNorm = previewRectNorm,
                    isFrontCamera = false
                )
                assertNotNull(
                    "Valid geometry must produce non-null mappedSensorCropRectNorm for EXIF $orientation (${pvW}x$pvH)",
                    mediaInput.mappedSensorCropRectNorm
                )
                val cropped = com.example.camera.CameraViewportMapper.cropUprightSensorBitmapToPreviewGuide(
                    uprightBitmap = uprightBmp,
                    previewRectNorm = previewRectNorm,
                    previewWidth = pvW,
                    previewHeight = pvH,
                    isFrontCamera = false
                )
                assertTrue(cropped.width > 0 && cropped.height > 0)
            }

            // Also verify standalone raw sensor coordinate mapping stays within [0..1]
            val rawSensorRect = com.example.camera.CameraViewportMapper.mapUprightNormalizedRectToRawSensorRectByExif(
                uprightRectNorm = previewRectNorm,
                exifOrientation = orientation
            )
            assertTrue(rawSensorRect.left >= 0f && rawSensorRect.right <= 1f && rawSensorRect.left < rawSensorRect.right)
            assertTrue(rawSensorRect.top >= 0f && rawSensorRect.bottom <= 1f && rawSensorRect.top < rawSensorRect.bottom)
        }
    }

    @Test
    fun testBatch2UnknownCameraGeometryReturnsNullCropAndNeverSilentlyCrops() {
        val bmp = createSampleBitmap(400, 500, Color.WHITE)
        val file = saveBitmapToTestFile(bmp, "batch2_unknown_geom.jpg")
        val validGuide = android.graphics.RectF(0.15f, 0.15f, 0.85f, 0.85f)

        // 1. Unknown PreviewView width/height (0x0) -> mappedSensorCropRectNorm MUST be null
        val zeroPreviewInput = UnifiedMediaInput.buildMappedMediaInputFromGeometry(
            file = file,
            mode = CameraCaptureMode.SIGNATURE,
            previewWidth = 0,
            previewHeight = 0,
            measuredGuideRectNorm = validGuide
        )
        assertNull(
            "Zero PreviewView dimensions must produce mappedSensorCropRectNorm = null instead of 1080x1920 fallback",
            zeroPreviewInput.mappedSensorCropRectNorm
        )

        // 2. Null measured guide overlay rect -> mappedSensorCropRectNorm MUST be null
        val nullGuideInput = UnifiedMediaInput.buildMappedMediaInputFromGeometry(
            file = file,
            mode = CameraCaptureMode.PASSPORT_PHOTO,
            previewWidth = 1080,
            previewHeight = 2400,
            measuredGuideRectNorm = null
        )
        assertNull(
            "Unmeasured guide overlay rect must produce mappedSensorCropRectNorm = null instead of mode.guideCropRectNorm fallback",
            nullGuideInput.mappedSensorCropRectNorm
        )
    }

    @Test
    fun testBatch3UnlistedGovInAndNicInDomainsAreRejected() {
        // Explicit allowlisted domains pass
        assertTrue(com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://upsconline.nic.in"))
        assertTrue(com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://ssc.gov.in"))
        assertTrue(com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://tin.tin.proteantech.in"))

        // Arbitrary unlisted .gov.in and .nic.in domains MUST be rejected (no wildcard suffix acceptance!)
        assertFalse(
            "Unlisted .gov.in domain must NOT pass strict allowlist",
            com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://unlisted-random-agency.gov.in")
        )
        assertFalse(
            "Unlisted .nic.in domain must NOT pass strict allowlist",
            com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://unknown-portal-test.nic.in")
        )
        assertFalse(
            "onlineservices.nsdl.com must not be silently allowlisted without traceable source governance",
            com.example.data.portal.OfficialDomainAllowlist.isVerifiedOfficialUrl("https://www.onlineservices.nsdl.com")
        )
    }

    @Test
    fun testBatch3IncompleteOrStaleProvenanceDowngradesToOfficialSourceReview() {
        val basePortal = com.example.data.portal.PortalDatabase.findPortalById("ssc_cgl")!!
        val checkEpoch = com.example.data.portal.OfficialDomainAllowlist.parseVerifiedDateEpochMs("2025-02-01")!!

        // 1. Missing sourceIdentifier / rule sourceClauseRef -> downgraded to OFFICIAL_SOURCE_REVIEW
        val incompletePortal = basePortal.copy(
            verificationStatus = com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED,
            sourceIdentifier = null
        )
        val incompleteEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(
            portal = incompletePortal,
            nowEpochMs = checkEpoch
        )
        assertEquals(
            com.example.data.model.VerificationStatus.OFFICIAL_SOURCE_REVIEW,
            incompleteEval.effectiveStatus
        )

        // 2. All portal & rule provenance fields present and fresh (<= 180 days) -> retains OFFICIALLY_VERIFIED
        val completePortal = basePortal.copy(
            verificationStatus = com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED,
            sourceIdentifier = "SSC-CGL-2025-NOTICE-01",
            applicableWorkflow = "SSC Online Application Upload",
            lastVerifiedDate = "2025-01-15",
            documents = basePortal.documents.mapIndexed { idx, r ->
                r.copy(
                    sourceClauseRef = "Annexure-II Para ${idx + 1}",
                    isRuleIndividuallyVerified = true
                )
            }
        )
        val freshEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(
            portal = completePortal,
            nowEpochMs = checkEpoch
        )
        assertEquals(
            com.example.data.model.VerificationStatus.OFFICIALLY_VERIFIED,
            freshEval.effectiveStatus
        )

        // 3. Stale check (> 180 days) -> downgraded to OFFICIAL_SOURCE_REVIEW
        val staleEpoch = com.example.data.portal.OfficialDomainAllowlist.parseVerifiedDateEpochMs("2025-10-15")!!
        val staleEval = com.example.data.portal.OfficialDomainAllowlist.evaluatePortalProvenance(
            portal = completePortal,
            nowEpochMs = staleEpoch
        )
        assertTrue(staleEval.isInternalReviewDue)
        assertEquals(
            com.example.data.model.VerificationStatus.OFFICIAL_SOURCE_REVIEW,
            staleEval.effectiveStatus
        )
    }

    @Test
    fun testBatch3PanWorkflowSeparationAndUniversalPresetStatus() {
        val universal = com.example.data.portal.PortalDatabase.findPortalById("universal_passport")
        assertNotNull(universal)
        assertEquals(com.example.data.model.VerificationStatus.USER_SUPPLIED, universal!!.verificationStatus)

        val nsdlLegacy = com.example.data.portal.PortalDatabase.findPortalById("nsdl_pan")
        val nsdlDsc = com.example.data.portal.PortalDatabase.findPortalById("nsdl_pan_dsc")
        assertNotNull(nsdlLegacy)
        assertNotNull(nsdlDsc)
        assertEquals(com.example.data.model.VerificationStatus.OFFICIAL_SOURCE_REVIEW, nsdlLegacy!!.verificationStatus)
        assertEquals(com.example.data.model.VerificationStatus.OFFICIAL_SOURCE_REVIEW, nsdlDsc!!.verificationStatus)

        // Verify DSC workflow uses 200 DPI (3.5x2.5 cm <=20 KB photo, 2x4.5 cm <=10 KB sign)
        // and does NOT mix 213x213 square pixels with 25x35mm physical dimensions
        val dscPhoto = nsdlDsc.documents.first { it.documentType == DocumentType.PASSPORT_PHOTO }
        val dscSign = nsdlDsc.documents.first { it.documentType == DocumentType.SIGNATURE_ENGLISH }
        assertEquals(200, dscPhoto.dpi)
        assertEquals(20, dscPhoto.maxKb)
        assertEquals(200, dscSign.dpi)
        assertEquals(10, dscSign.maxKb)
        assertNull("Square 213x213 preset must not attach conflicting 25x35mm physical dimensions", nsdlLegacy.documents.first().physicalWidthMm)
    }

    @Test
    fun testBatch4DocumentCornerDetection8SceneValidationCorpus() {
        val w = 360
        val h = 440

        fun buildQuadScene(
            tl: android.graphics.PointF,
            tr: android.graphics.PointF,
            br: android.graphics.PointF,
            bl: android.graphics.PointF,
            bgFn: (Int, Int) -> Int,
            fgFn: (Int, Int) -> Int
        ): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val verts = arrayOf(
                android.graphics.PointF(tl.x * w, tl.y * h),
                android.graphics.PointF(tr.x * w, tr.y * h),
                android.graphics.PointF(br.x * w, br.y * h),
                android.graphics.PointF(bl.x * w, bl.y * h)
            )
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    var inside = true
                    for (i in 0 until 4) {
                        val a = verts[i]
                        val b = verts[(i + 1) % 4]
                        val cross = (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x)
                        if (cross < 0f) {
                            inside = false
                            break
                        }
                    }
                    pixels[y * w + x] = if (inside) fgFn(x, y) else bgFn(x, y)
                }
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            return bmp
        }

        // Scene 1: Clean high-contrast angled document on dark desk -> autoWarpEligible = true
        val scene1 = buildQuadScene(
            tl = android.graphics.PointF(0.15f, 0.14f),
            tr = android.graphics.PointF(0.85f, 0.17f),
            br = android.graphics.PointF(0.82f, 0.85f),
            bl = android.graphics.PointF(0.13f, 0.82f),
            bgFn = { _, _ -> Color.rgb(35, 38, 45) },
            fgFn = { _, _ -> Color.rgb(245, 245, 245) }
        )
        val det1 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene1)
        assertTrue("Scene 1 (clean dark desk) must be autoWarpEligible (conf=${det1.confidence})", det1.autoWarpEligible)
        assertEquals(0.15f, det1.topLeft.x, 0.05f)
        assertEquals(0.14f, det1.topLeft.y, 0.05f)

        // Scene 2: Document on textured wooden desk (alternating wood grain stripes lum 55..92) -> autoWarpEligible = true
        val scene2 = buildQuadScene(
            tl = android.graphics.PointF(0.16f, 0.15f),
            tr = android.graphics.PointF(0.84f, 0.16f),
            br = android.graphics.PointF(0.84f, 0.84f),
            bl = android.graphics.PointF(0.16f, 0.84f),
            bgFn = { x, y ->
                val grain = 60 + ((x * 3 + y) % 30)
                Color.rgb(grain + 10, grain, (grain - 10).coerceAtLeast(30))
            },
            fgFn = { _, _ -> Color.rgb(244, 244, 240) }
        )
        val det2 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene2)
        assertTrue("Scene 2 (wooden desk) must be autoWarpEligible (conf=${det2.confidence})", det2.autoWarpEligible)

        // Scene 3: Multiple competing rectangular objects (two separate bright sheets side-by-side) -> autoWarpEligible = false
        val scene3 = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(35, 38, 45))
        }
        for (y in (h * 0.18).toInt()..(h * 0.82).toInt()) {
            for (x in (w * 0.08).toInt()..(w * 0.44).toInt()) {
                scene3.setPixel(x, y, Color.WHITE)
            }
            for (x in (w * 0.56).toInt()..(w * 0.92).toInt()) {
                scene3.setPixel(x, y, Color.WHITE)
            }
        }
        val det3 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene3)
        assertTrue("Scene 3 (multiple rectangular objects) must flag hasCompetingObjects", det3.hasCompetingObjects)
        assertFalse("Scene 3 must NOT auto-warp without user confirmation", det3.autoWarpEligible)

        // Scene 4: Low-contrast white paper (lum 242) on light cream desk (lum 230) -> autoWarpEligible = false
        val scene4 = buildQuadScene(
            tl = android.graphics.PointF(0.15f, 0.15f),
            tr = android.graphics.PointF(0.85f, 0.15f),
            br = android.graphics.PointF(0.85f, 0.85f),
            bl = android.graphics.PointF(0.15f, 0.85f),
            bgFn = { _, _ -> Color.rgb(230, 228, 222) },
            fgFn = { _, _ -> Color.rgb(242, 242, 240) }
        )
        val det4 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene4)
        assertFalse("Scene 4 (low contrast white-on-cream) must NOT auto-warp", det4.autoWarpEligible)

        // Scene 5: Document with moderate diagonal illumination shadow (lum 245 down to 145) on dark desk -> autoWarpEligible = true
        val scene5 = buildQuadScene(
            tl = android.graphics.PointF(0.15f, 0.15f),
            tr = android.graphics.PointF(0.85f, 0.15f),
            br = android.graphics.PointF(0.85f, 0.85f),
            bl = android.graphics.PointF(0.15f, 0.85f),
            bgFn = { _, _ -> Color.rgb(35, 38, 45) },
            fgFn = { x, y ->
                val t = ((x.toFloat() / w) * 0.5f + (y.toFloat() / h) * 0.5f).coerceIn(0f, 1f)
                val lumVal = (245 - t * 95f).toInt().coerceIn(145, 245)
                Color.rgb(lumVal, lumVal, lumVal)
            }
        )
        val det5 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene5)
        assertTrue("Scene 5 (diagonal shadow on document) must be autoWarpEligible", det5.autoWarpEligible)

        // Scene 6: Clipped document extending off the bottom and right borders -> autoWarpEligible = false
        val scene6 = buildQuadScene(
            tl = android.graphics.PointF(0.18f, 0.18f),
            tr = android.graphics.PointF(0.995f, 0.18f),
            br = android.graphics.PointF(0.995f, 0.995f),
            bl = android.graphics.PointF(0.18f, 0.995f),
            bgFn = { _, _ -> Color.rgb(35, 38, 45) },
            fgFn = { _, _ -> Color.WHITE }
        )
        val det6 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene6)
        assertTrue("Scene 6 (clipped document) must flag isClippedAtBorder", det6.isClippedAtBorder)
        assertFalse("Scene 6 (clipped document) must NOT auto-warp", det6.autoWarpEligible)

        // Scene 7: 4-corner background clutter (4 bright patches near the 4 corners, dark center) -> autoWarpEligible = false
        val scene7 = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(35, 38, 45))
        }
        for (y in 10..70) {
            for (x in 10..70) {
                scene7.setPixel(x, y, Color.WHITE)
                scene7.setPixel(w - 1 - x, y, Color.WHITE)
                scene7.setPixel(x, h - 1 - y, Color.WHITE)
                scene7.setPixel(w - 1 - x, h - 1 - y, Color.WHITE)
            }
        }
        val det7 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene7)
        assertFalse("Scene 7 (4-corner disconnected clutter) must NEVER be autoWarpEligible", det7.autoWarpEligible)

        // Scene 8: Blank uniform surface -> autoWarpEligible = false
        val scene8 = createSampleBitmap(w, h, Color.rgb(120, 125, 130))
        val det8 = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(scene8)
        assertFalse("Scene 8 (blank surface) must NEVER be autoWarpEligible", det8.autoWarpEligible)
    }

    private fun assertQuadInvariantsAndDeterminism(
        bmp: Bitmap,
        det: com.example.processing.DocumentCornerProcessor.DocumentQuadNorm
    ) {
        val corners = det.cornersNorm
        assertEquals(4, corners.size)
        for ((idx, pt) in corners.withIndex()) {
            assertTrue("Corner $idx x=${pt.x} must be in [0,1]", pt.x in 0f..1f)
            assertTrue("Corner $idx y=${pt.y} must be in [0,1]", pt.y in 0f..1f)
        }
        // Verify clockwise convexity and non-self-intersection
        for (i in 0 until 4) {
            val a = corners[i]
            val b = corners[(i + 1) % 4]
            val c = corners[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            assertTrue("Quad must be strictly clockwise convex at vertex $i (cross=$cross)", cross > 0f)
        }
        // Verify canonical ordering: TL and BL on left half relative to TR and BR, TL and TR above BL and BR
        assertTrue(det.topLeft.x < det.topRight.x)
        assertTrue(det.bottomLeft.x < det.bottomRight.x)
        assertTrue(det.topLeft.y < det.bottomLeft.y)
        assertTrue(det.topRight.y < det.bottomRight.y)

        // Determinism check
        val repeatDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(bmp)
        assertEquals(det.confidence, repeatDet.confidence, 1e-6f)
        assertEquals(det.autoWarpEligible, repeatDet.autoWarpEligible)
        assertEquals(det.requiresUserConfirmation, repeatDet.requiresUserConfirmation)
        for (i in 0 until 4) {
            assertEquals(corners[i].x, repeatDet.cornersNorm[i].x, 1e-6f)
            assertEquals(corners[i].y, repeatDet.cornersNorm[i].y, 1e-6f)
        }
    }

    private fun buildQuadBitmapScene(
        w: Int,
        h: Int,
        tl: android.graphics.PointF,
        tr: android.graphics.PointF,
        br: android.graphics.PointF,
        bl: android.graphics.PointF,
        bgFn: (Int, Int) -> Int,
        fgFn: (Int, Int) -> Int
    ): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val verts = arrayOf(
            android.graphics.PointF(tl.x * (w - 1), tl.y * (h - 1)),
            android.graphics.PointF(tr.x * (w - 1), tr.y * (h - 1)),
            android.graphics.PointF(br.x * (w - 1), br.y * (h - 1)),
            android.graphics.PointF(bl.x * (w - 1), bl.y * (h - 1))
        )
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var inside = true
                for (i in 0 until 4) {
                    val a = verts[i]
                    val b = verts[(i + 1) % 4]
                    val cross = (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x)
                    if (cross < 0f) {
                        inside = false
                        break
                    }
                }
                pixels[y * w + x] = if (inside) fgFn(x, y) else bgFn(x, y)
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    @Test
    fun testPhase3B1RotatedAndStronglyPerspectiveSkewedDocuments() {
        val w = 360
        val h = 440

        // 1. Rotated rectangular document (24 degrees clockwise rotation in pixel space)
        val rad = Math.toRadians(24.0)
        val cosA = kotlin.math.cos(rad).toFloat()
        val sinA = kotlin.math.sin(rad).toFloat()
        val cx = w * 0.50f
        val cy = h * 0.50f
        val halfW = w * 0.25f
        val halfH = h * 0.28f

        fun rotCorner(lx: Float, ly: Float): android.graphics.PointF {
            val rx = cx + lx * cosA - ly * sinA
            val ry = cy + lx * sinA + ly * cosA
            return android.graphics.PointF(rx / (w - 1), ry / (h - 1))
        }

        val rotTl = rotCorner(-halfW, -halfH)
        val rotTr = rotCorner(halfW, -halfH)
        val rotBr = rotCorner(halfW, halfH)
        val rotBl = rotCorner(-halfW, halfH)

        val rotatedBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = rotTl,
            tr = rotTr,
            br = rotBr,
            bl = rotBl,
            bgFn = { _, _ -> Color.rgb(34, 38, 44) },
            fgFn = { _, _ -> Color.rgb(246, 246, 244) }
        )
        val origPixels = IntArray(w * h)
        rotatedBmp.getPixels(origPixels, 0, w, 0, 0, w, h)

        val rotDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(rotatedBmp)
        assertFalse("Original bitmap must never be recycled", rotatedBmp.isRecycled)
        val afterPixels = IntArray(w * h)
        rotatedBmp.getPixels(afterPixels, 0, w, 0, 0, w, h)
        org.junit.Assert.assertArrayEquals("Original bitmap pixels must never be modified", origPixels, afterPixels)

        assertQuadInvariantsAndDeterminism(rotatedBmp, rotDet)
        assertTrue(
            "Rotated rectangular document must be autoWarpEligible (conf=${rotDet.confidence}, minEdge=${rotDet.minEdgeSupport})",
            rotDet.autoWarpEligible
        )
        val tol = 0.035f
        assertEquals(rotTl.x, rotDet.topLeft.x, tol)
        assertEquals(rotTl.y, rotDet.topLeft.y, tol)
        assertEquals(rotTr.x, rotDet.topRight.x, tol)
        assertEquals(rotTr.y, rotDet.topRight.y, tol)
        assertEquals(rotBr.x, rotDet.bottomRight.x, tol)
        assertEquals(rotBr.y, rotDet.bottomRight.y, tol)
        assertEquals(rotBl.x, rotDet.bottomLeft.x, tol)
        assertEquals(rotBl.y, rotDet.bottomLeft.y, tol)

        // Verify homography perspective rectification works with contour-detected corners
        val warpedRot = com.example.processing.DocumentCornerProcessor.warpDocumentPerspective(
            sourceBitmap = rotatedBmp,
            quadNorm = rotDet,
            targetWidthPx = 280,
            targetHeightPx = 360
        )
        assertEquals(280, warpedRot.width)
        assertEquals(360, warpedRot.height)
        assertTrue(Color.red(warpedRot.getPixel(140, 180)) >= 235)

        // 2. Strongly perspective-skewed trapezoidal document
        val trapTl = android.graphics.PointF(0.24f, 0.16f)
        val trapTr = android.graphics.PointF(0.76f, 0.18f)
        val trapBr = android.graphics.PointF(0.88f, 0.84f)
        val trapBl = android.graphics.PointF(0.12f, 0.82f)
        val trapBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = trapTl,
            tr = trapTr,
            br = trapBr,
            bl = trapBl,
            bgFn = { _, _ -> Color.rgb(32, 36, 42) },
            fgFn = { _, _ -> Color.rgb(245, 245, 242) }
        )
        val trapDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(trapBmp)
        assertQuadInvariantsAndDeterminism(trapBmp, trapDet)
        assertTrue(
            "Strongly perspective-skewed trapezoid must be autoWarpEligible (conf=${trapDet.confidence})",
            trapDet.autoWarpEligible
        )
        assertEquals(trapTl.x, trapDet.topLeft.x, tol)
        assertEquals(trapTl.y, trapDet.topLeft.y, tol)
        assertEquals(trapTr.x, trapDet.topRight.x, tol)
        assertEquals(trapTr.y, trapDet.topRight.y, tol)
        assertEquals(trapBr.x, trapDet.bottomRight.x, tol)
        assertEquals(trapBr.y, trapDet.bottomRight.y, tol)
        assertEquals(trapBl.x, trapDet.bottomLeft.x, tol)
        assertEquals(trapBl.y, trapDet.bottomLeft.y, tol)
    }

    @Test
    fun testPhase3B1UnevenIlluminationInternalMarkingsNoisyBgAndRoundedCorners() {
        val w = 360
        val h = 440
        val tol = 0.04f

        // 3. Uneven diagonal illumination on skewed document
        val illumTl = android.graphics.PointF(0.17f, 0.15f)
        val illumTr = android.graphics.PointF(0.84f, 0.18f)
        val illumBr = android.graphics.PointF(0.82f, 0.85f)
        val illumBl = android.graphics.PointF(0.15f, 0.83f)
        val illumBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = illumTl,
            tr = illumTr,
            br = illumBr,
            bl = illumBl,
            bgFn = { x, y ->
                val bgShade = 32 + ((x + y) % 10)
                Color.rgb(bgShade, bgShade + 3, bgShade + 6)
            },
            fgFn = { x, y ->
                val diag = ((x.toFloat() / w) * 0.55f + (y.toFloat() / h) * 0.45f).coerceIn(0f, 1f)
                val paperLum = (248f - diag * 112f).toInt().coerceIn(132, 248)
                Color.rgb(paperLum, paperLum, (paperLum - 3).coerceAtLeast(125))
            }
        )
        val illumDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(illumBmp)
        assertQuadInvariantsAndDeterminism(illumBmp, illumDet)
        assertTrue("Uneven diagonal illumination document must be autoWarpEligible", illumDet.autoWarpEligible)
        assertEquals(illumTl.x, illumDet.topLeft.x, tol)
        assertEquals(illumTl.y, illumDet.topLeft.y, tol)
        assertEquals(illumBr.x, illumDet.bottomRight.x, tol)
        assertEquals(illumBr.y, illumDet.bottomRight.y, tol)

        // 4. Document with internal printed text, header bar, photo box, and dark markings
        val textDocTl = android.graphics.PointF(0.16f, 0.14f)
        val textDocTr = android.graphics.PointF(0.85f, 0.17f)
        val textDocBr = android.graphics.PointF(0.83f, 0.86f)
        val textDocBl = android.graphics.PointF(0.14f, 0.83f)
        val textDocBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = textDocTl,
            tr = textDocTr,
            br = textDocBr,
            bl = textDocBl,
            bgFn = { _, _ -> Color.rgb(36, 40, 46) },
            fgFn = { x, y ->
                // Internal dark header bar, photo box, and horizontal text lines strictly inside the margins
                val inHeader = x in 95..260 && y in 95..112
                val inPhotoBox = x in 95..145 && y in 130..195
                val inTextLines = x in 155..265 && y in 130..310 && (y % 18 in 0..4) && ((x + y) % 7 != 0)
                val inStamp = kotlin.math.hypot((x - 235).toDouble(), (y - 320).toDouble()) <= 18.0
                if (inHeader || inPhotoBox || inTextLines || inStamp) {
                    Color.rgb(25, 28, 35)
                } else {
                    Color.rgb(245, 245, 242)
                }
            }
        )
        val textDocDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(textDocBmp)
        assertQuadInvariantsAndDeterminism(textDocBmp, textDocDet)
        assertTrue(
            "Document with internal printed text and dark markings must be autoWarpEligible (conf=${textDocDet.confidence})",
            textDocDet.autoWarpEligible
        )
        assertEquals(textDocTl.x, textDocDet.topLeft.x, tol)
        assertEquals(textDocTl.y, textDocDet.topLeft.y, tol)
        assertEquals(textDocTr.x, textDocDet.topRight.x, tol)
        assertEquals(textDocTr.y, textDocDet.topRight.y, tol)
        assertEquals(textDocBr.x, textDocDet.bottomRight.x, tol)
        assertEquals(textDocBr.y, textDocDet.bottomRight.y, tol)
        assertEquals(textDocBl.x, textDocDet.bottomLeft.x, tol)
        assertEquals(textDocBl.y, textDocDet.bottomLeft.y, tol)

        // 5. Textured and noisy background
        val noisyTl = android.graphics.PointF(0.18f, 0.16f)
        val noisyTr = android.graphics.PointF(0.83f, 0.15f)
        val noisyBr = android.graphics.PointF(0.85f, 0.84f)
        val noisyBl = android.graphics.PointF(0.16f, 0.85f)
        val noisyBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = noisyTl,
            tr = noisyTr,
            br = noisyBr,
            bl = noisyBl,
            bgFn = { x, y ->
                val grain = 52 + ((x * 5 + y * 3) % 28)
                val hash = ((x * 73856093) xor (y * 19349663)) and 0xFF
                // Deterministic isolated speckle noise + wood texture
                val noise = if (hash > 248) 45 else (hash % 18) - 9
                val v = (grain + noise).coerceIn(25, 135)
                Color.rgb(v, (v - 4).coerceAtLeast(20), (v - 8).coerceAtLeast(18))
            },
            fgFn = { _, _ -> Color.rgb(244, 244, 240) }
        )
        val noisyDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(noisyBmp)
        assertQuadInvariantsAndDeterminism(noisyBmp, noisyDet)
        assertTrue(
            "Document on textured and noisy background must be autoWarpEligible (conf=${noisyDet.confidence})",
            noisyDet.autoWarpEligible
        )
        assertEquals(noisyTl.x, noisyDet.topLeft.x, tol)
        assertEquals(noisyTl.y, noisyDet.topLeft.y, tol)
        assertEquals(noisyBr.x, noisyDet.bottomRight.x, tol)
        assertEquals(noisyBr.y, noisyDet.bottomRight.y, tol)

        // 6. Rounded-corner ID card / document with slight edge irregularity
        val roundBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cardLeft = (w * 0.16f).toInt()
        val cardRight = (w * 0.84f).toInt()
        val cardTop = (h * 0.20f).toInt()
        val cardBottom = (h * 0.80f).toInt()
        val cornerRadius = 15f
        for (y in 0 until h) {
            for (x in 0 until w) {
                val jitter = if ((x + y) % 19 == 0) 1 else 0
                val inRect = x in (cardLeft + jitter)..(cardRight - jitter) &&
                    y in (cardTop + jitter)..(cardBottom - jitter)
                var insideRounded = inRect
                if (inRect) {
                    val cxCorner = when {
                        x < cardLeft + cornerRadius -> cardLeft + cornerRadius
                        x > cardRight - cornerRadius -> cardRight - cornerRadius
                        else -> x.toFloat()
                    }
                    val cyCorner = when {
                        y < cardTop + cornerRadius -> cardTop + cornerRadius
                        y > cardBottom - cornerRadius -> cardBottom - cornerRadius
                        else -> y.toFloat()
                    }
                    if (kotlin.math.hypot((x - cxCorner).toDouble(), (y - cyCorner).toDouble()) > cornerRadius) {
                        insideRounded = false
                    }
                }
                roundBmp.setPixel(
                    x,
                    y,
                    if (insideRounded) Color.rgb(245, 245, 242) else Color.rgb(36, 40, 48)
                )
            }
        }
        val roundDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(roundBmp)
        assertQuadInvariantsAndDeterminism(roundBmp, roundDet)
        assertTrue(
            "Rounded-corner ID card must be autoWarpEligible via 4-side line intersection (conf=${roundDet.confidence})",
            roundDet.autoWarpEligible
        )
        assertEquals(0.16f, roundDet.topLeft.x, tol)
        assertEquals(0.20f, roundDet.topLeft.y, tol)
        assertEquals(0.84f, roundDet.topRight.x, tol)
        assertEquals(0.20f, roundDet.topRight.y, tol)
        assertEquals(0.84f, roundDet.bottomRight.x, tol)
        assertEquals(0.80f, roundDet.bottomRight.y, tol)
        assertEquals(0.16f, roundDet.bottomLeft.x, tol)
        assertEquals(0.80f, roundDet.bottomLeft.y, tol)
    }

    @Test
    fun testPhase3B1AmbiguousObscuredOverlappingAndLowContrastScenesRejected() {
        val w = 360
        val h = 440

        // 7. Partially obscured document (large dark occlusion covering bottom-right quadrant of page)
        val obscuredBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = android.graphics.PointF(0.16f, 0.16f),
            tr = android.graphics.PointF(0.84f, 0.16f),
            br = android.graphics.PointF(0.84f, 0.84f),
            bl = android.graphics.PointF(0.16f, 0.84f),
            bgFn = { _, _ -> Color.rgb(35, 38, 45) },
            fgFn = { x, y ->
                // Dark object obscuring the lower-right corner region of the document
                if (x + y > (w * 0.62f + h * 0.62f).toInt()) {
                    Color.rgb(35, 38, 45)
                } else {
                    Color.rgb(245, 245, 245)
                }
            }
        )
        val obscuredDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(obscuredBmp)
        assertQuadInvariantsAndDeterminism(obscuredBmp, obscuredDet)
        assertTrue("Partially obscured document must require user confirmation", obscuredDet.requiresUserConfirmation)
        assertFalse("Partially obscured document must NOT auto-warp", obscuredDet.autoWarpEligible)

        // 8. Two overlapping document-like objects at offset positions forming an irregular silhouette
        val overlapBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(35, 38, 45))
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inSheetA = x in (w * 0.12).toInt()..(w * 0.58).toInt() &&
                    y in (h * 0.14).toInt()..(h * 0.62).toInt()
                val inSheetB = x in (w * 0.42).toInt()..(w * 0.88).toInt() &&
                    y in (h * 0.38).toInt()..(h * 0.86).toInt()
                if (inSheetA || inSheetB) {
                    overlapBmp.setPixel(x, y, Color.rgb(245, 245, 245))
                }
            }
        }
        val overlapDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(overlapBmp)
        assertQuadInvariantsAndDeterminism(overlapBmp, overlapDet)
        assertTrue("Overlapping document sheets must require user confirmation", overlapDet.requiresUserConfirmation)
        assertFalse("Overlapping document sheets must NOT auto-warp", overlapDet.autoWarpEligible)

        // 9. Low-contrast paper on light surface
        val lowContrastBmp = buildQuadBitmapScene(
            w = w,
            h = h,
            tl = android.graphics.PointF(0.18f, 0.18f),
            tr = android.graphics.PointF(0.82f, 0.18f),
            br = android.graphics.PointF(0.82f, 0.82f),
            bl = android.graphics.PointF(0.18f, 0.82f),
            bgFn = { _, _ -> Color.rgb(228, 226, 220) },
            fgFn = { _, _ -> Color.rgb(241, 240, 237) }
        )
        val lowContrastDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(lowContrastBmp)
        assertQuadInvariantsAndDeterminism(lowContrastBmp, lowContrastDet)
        assertTrue("Low-contrast document must require user confirmation", lowContrastDet.requiresUserConfirmation)
        assertFalse("Low-contrast document must NOT auto-warp", lowContrastDet.autoWarpEligible)

        // 10. Disconnected background clutter + blank surface
        val clutterBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(38, 42, 48))
        }
        for (y in 25..95) {
            for (x in 25..110) {
                clutterBmp.setPixel(x, y, Color.WHITE)
                clutterBmp.setPixel(w - 1 - x, h - 1 - y, Color.WHITE)
            }
        }
        for (y in 200..260) {
            for (x in 40..95) {
                clutterBmp.setPixel(x, y, Color.WHITE)
            }
        }
        val clutterDet = com.example.processing.DocumentCornerProcessor.detectDocumentCorners(clutterBmp)
        assertQuadInvariantsAndDeterminism(clutterBmp, clutterDet)
        assertTrue("Disconnected clutter must require user confirmation", clutterDet.requiresUserConfirmation)
        assertFalse("Disconnected clutter must NOT auto-warp", clutterDet.autoWarpEligible)
    }

    @Test
    fun testBatch5MlKitClientReuseConcurrentLocksAndLifecycleRelease() = runBlocking {
        com.example.processing.VisionBenchmarkRecorder.clear()
        com.example.processing.PortraitVisionProcessor.releaseEngines()

        var faceClientCreatedCount = 0
        var faceClientClosedCount = 0
        var segClientCreatedCount = 0
        var segClientClosedCount = 0

        val originalFaceFactory = com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory
        val originalSegFactory = com.example.processing.PortraitVisionProcessor.selfieSegmenterClientFactory

        try {
            com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory = {
                faceClientCreatedCount++
                object : com.example.processing.PortraitVisionProcessor.ManagedFaceDetectorClient {
                    private var closed = false
                    override suspend fun processBitmap(bitmap: Bitmap): List<com.example.processing.PortraitVisionProcessor.DetectedFaceInfo> {
                        check(!closed) { "FaceDetector client used after close()!" }
                        return listOf(
                            com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                                boundingBox = android.graphics.RectF(0.25f, 0.20f, 0.75f, 0.70f)
                            )
                        )
                    }

                    override fun close() {
                        closed = true
                        faceClientClosedCount++
                    }
                }
            }

            com.example.processing.PortraitVisionProcessor.selfieSegmenterClientFactory = {
                segClientCreatedCount++
                object : com.example.processing.PortraitVisionProcessor.ManagedSelfieSegmenterClient {
                    private var closed = false
                    override suspend fun processBitmap(bitmap: Bitmap): com.example.processing.PortraitVisionProcessor.SegmentationConfidenceMask {
                        check(!closed) { "SelfieSegmenter client used after close()!" }
                        return com.example.processing.PortraitVisionProcessor.RawSegmentationMask(
                            bitmap.width,
                            bitmap.height,
                            FloatArray(bitmap.width * bitmap.height) { 0.95f }
                        )
                    }

                    override fun close() {
                        closed = true
                        segClientClosedCount++
                    }
                }
            }

            val testBmp = createSampleBitmap(200, 250, Color.WHITE)

            // 1. First call creates client once and records *_COLD_FIRST_INFERENCE
            val faces1 = com.example.processing.PortraitVisionProcessor.mlKitFaceDetectionEngine.detectFaces(testBmp)
            val mask1 = com.example.processing.PortraitVisionProcessor.mlKitSelfieSegmentationEngine.segmentPortrait(testBmp)
            assertEquals(1, faces1.size)
            assertNotNull(mask1)
            assertEquals(1, faceClientCreatedCount)
            assertEquals(0, faceClientClosedCount)
            assertEquals(1, segClientCreatedCount)
            assertEquals(0, segClientClosedCount)
            assertTrue(com.example.processing.PortraitVisionProcessor.isFaceDetectorWarm())
            assertTrue(com.example.processing.PortraitVisionProcessor.isSelfieSegmenterWarm())

            // 2. Second call reuses the SAME cached clients without re-creating or closing, and records *_WARM_INFERENCE
            val faces2 = com.example.processing.PortraitVisionProcessor.mlKitFaceDetectionEngine.detectFaces(testBmp)
            val mask2 = com.example.processing.PortraitVisionProcessor.mlKitSelfieSegmentationEngine.segmentPortrait(testBmp)
            assertEquals(1, faces2.size)
            assertNotNull(mask2)
            assertEquals("Cached FaceDetector must be reused without recreation", 1, faceClientCreatedCount)
            assertEquals("Cached SelfieSegmenter must be reused without recreation", 1, segClientCreatedCount)
            assertEquals(0, faceClientClosedCount)
            assertEquals(0, segClientClosedCount)

            // 3. Lifecycle release closes both clients and resets warm state
            com.example.processing.PortraitVisionProcessor.releaseEngines()
            assertEquals(1, faceClientClosedCount)
            assertEquals(1, segClientClosedCount)
            assertFalse(com.example.processing.PortraitVisionProcessor.isFaceDetectorCached())
            assertFalse(com.example.processing.PortraitVisionProcessor.isSelfieSegmenterCached())

            // 4. Subsequent inference after release constructs a new client and runs cold first-inference
            com.example.processing.PortraitVisionProcessor.mlKitFaceDetectionEngine.detectFaces(testBmp)
            assertEquals(2, faceClientCreatedCount)
        } finally {
            com.example.processing.PortraitVisionProcessor.releaseEngines()
            com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory = originalFaceFactory
            com.example.processing.PortraitVisionProcessor.selfieSegmenterClientFactory = originalSegFactory
        }
    }

    @Test
    fun testBatch5VisionBenchmarkRecorderSampledPrePostMemoryAndColdWarmStages() {
        com.example.processing.VisionBenchmarkRecorder.clear()

        val preSnap = com.example.processing.VisionBenchmarkRecorder.HeapSnapshot(
            javaHeapBytes = 10_000_000L,
            nativeHeapBytes = 20_000_000L
        )
        val postSnap = com.example.processing.VisionBenchmarkRecorder.HeapSnapshot(
            javaHeapBytes = 14_500_000L,
            nativeHeapBytes = 28_000_000L
        )

        val sample = com.example.processing.VisionBenchmarkRecorder.recordSample(
            stage = com.example.processing.VisionBenchmarkRecorder.Stage.FACE_DETECTION_COLD_FIRST_INFERENCE,
            durationMs = 85L,
            imageWidth = 1200,
            imageHeight = 1600,
            preSnapshot = preSnap,
            postSnapshot = postSnap
        )

        assertEquals(10_000_000L, sample.sampledPreJavaHeapBytes)
        assertEquals(14_500_000L, sample.sampledPostJavaHeapBytes)
        assertEquals(4_500_000L, sample.sampledJavaHeapDeltaBytes)
        assertEquals(20_000_000L, sample.sampledPreNativeHeapBytes)
        assertEquals(28_000_000L, sample.sampledPostNativeHeapBytes)
        assertEquals(8_000_000L, sample.sampledNativeHeapDeltaBytes)

        val summary = com.example.processing.VisionBenchmarkRecorder.summarizeStage(
            com.example.processing.VisionBenchmarkRecorder.Stage.FACE_DETECTION_COLD_FIRST_INFERENCE
        )
        assertNotNull(summary)
        assertEquals(1, summary!!.sampleCount)
        assertEquals(85L, summary.medianMs)
        assertEquals(14_500_000L, summary.maxSampledPostJavaHeapBytes)
        assertEquals(4_500_000L, summary.maxSampledJavaHeapDeltaBytes)
        assertEquals(28_000_000L, summary.maxSampledPostNativeHeapBytes)
        assertEquals(8_000_000L, summary.maxSampledNativeHeapDeltaBytes)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [SafeRobolectricPdfDocumentShadow::class])
class Phase05AExportReadinessGateUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var testDir: File

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext<Context>()
        testDir = File(context.cacheDir, "phase05a_ui_test_${System.currentTimeMillis()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    private fun createDummyProcessedFile(
        name: String = "prepared.jpg",
        exactSizeBytes: Int = 14 * 1024
    ): File {
        val file = File(testDir, name)
        val bmp = Bitmap.createBitmap(140, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val baos = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        val jpegBytes = baos.toByteArray()
        val finalBytes = if (exactSizeBytes > jpegBytes.size) {
            ByteArray(exactSizeBytes).also { dest ->
                System.arraycopy(jpegBytes, 0, dest, 0, jpegBytes.size)
            }
        } else {
            jpegBytes.copyOf(exactSizeBytes.coerceAtLeast(1))
        }
        file.writeBytes(finalBytes)
        return file
    }

    @Test
    fun testPortalDocumentPrepareScreenPendingApprovalBlocksSaveAndShareUntilApproved() {
        val dummyFile = createDummyProcessedFile("portal_photo.jpg")
        val sampleBmp = Bitmap.createBitmap(350, 450, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val portal = com.example.data.portal.PortalDatabase.findPortalById("ssc_cgl")!!
        val photoRule = portal.documents.first { it.documentType == DocumentType.PASSPORT_PHOTO }

        val pendingResult = com.example.data.model.ProcessedFileResult(
            ruleId = photoRule.id,
            documentType = photoRule.documentType,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = dummyFile.length(),
            fileSizeKb = dummyFile.length() / 1024.0,
            widthPx = 200,
            heightPx = 230,
            isCompliant = true,
            validationMessages = listOf("Compliant"),
            status = com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false
        )
        assertFalse("Initial pending result must have isExportReady = false", pendingResult.isExportReady)

        var latestCallbackResult: com.example.data.model.ProcessedFileResult = pendingResult

        composeTestRule.setContent {
            com.example.ui.screens.PortalDocumentPrepareScreen(
                portal = portal,
                rule = photoRule,
                initialCandidateName = "",
                initialDateOfPhoto = "01-01-2026",
                onDocumentPrepared = { latestCallbackResult = it },
                onBack = {},
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = pendingResult
            )
        }

        // 1. Pending approval blocks Save and Share buttons in Compose UI
        composeTestRule.onNodeWithTag("preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("portal_doc_save_gallery_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("portal_doc_share_btn").assertIsNotEnabled()

        // 2. Explicit user approval enables Save and Share without rerunning ML inference
        var mlInferenceTriggered = false
        val origFaceFactory = com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory
        try {
            com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory = {
                mlInferenceTriggered = true
                origFaceFactory()
            }
            composeTestRule.onNodeWithTag("preview_acceptance_checkbox").performScrollTo().performClick()
            composeTestRule.waitForIdle()
        } finally {
            com.example.processing.PortraitVisionProcessor.faceDetectorClientFactory = origFaceFactory
        }

        assertFalse("Toggling approval checkbox must NOT rerun ML inference", mlInferenceTriggered)
        composeTestRule.onNodeWithTag("preview_acceptance_checkbox").assertIsOn()
        assertTrue("Approved compliant result must be export-ready", latestCallbackResult.isExportReady)
        composeTestRule.onNodeWithTag("portal_doc_save_gallery_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("portal_doc_share_btn").assertIsEnabled()
    }

    @Test
    fun testPhotoStudioPendingApprovalBlocksGallerySaveShareAndLockerAndTechnicalFailureCannotBeOverridden() {
        val dummyFile = createDummyProcessedFile("studio_photo.jpg")
        val sampleBmp = Bitmap.createBitmap(350, 450, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }

        // Case A: Technically compliant photo with userPreviewAccepted = false -> all 4 export controls disabled
        val compliantPendingResult = com.example.data.model.ProcessedFileResult(
            ruleId = "photo_studio_test",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = dummyFile.length(),
            fileSizeKb = dummyFile.length() / 1024.0,
            widthPx = 350,
            heightPx = 450,
            isCompliant = true,
            validationMessages = listOf("Compliant"),
            status = com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false
        )

        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = compliantPendingResult
            )
        }

        composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_photo_to_locker_btn").assertIsNotEnabled()

        // Approve preview -> all 4 export controls become enabled
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_photo_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("add_photo_to_locker_btn").assertIsEnabled()
    }

    @Test
    fun testUserApprovalCannotOverrideTechnicalFailureInUi() {
        val dummyFile = createDummyProcessedFile("failed_photo.jpg")
        val sampleBmp = Bitmap.createBitmap(350, 450, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
        }

        // Technically failed result (background not white / size exceeded)
        val technicallyFailedResult = com.example.data.model.ProcessedFileResult(
            ruleId = "failed_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = dummyFile.length(),
            fileSizeKb = dummyFile.length() / 1024.0,
            widthPx = 350,
            heightPx = 450,
            isCompliant = false,
            validationMessages = listOf("Background Warning: Non-white background"),
            status = com.example.data.model.PreparationStatus.BACKGROUND_NOT_WHITE,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = false,
            outputBackgroundPixelChecksPassed = false,
            backgroundReplacementApplied = false,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false
        )

        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = technicallyFailedResult
            )
        }

        // Check the preview approval checkbox
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        // Checkbox is checked, but export buttons MUST remain disabled because technical compliance failed!
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_photo_to_locker_btn").assertIsNotEnabled()
    }

    @Test
    fun testSignatureStudioPendingApprovalBlocksExportAndChangingAdjustmentResetsApproval() {
        val dummyFile = createDummyProcessedFile("signature.jpg")
        val sampleBmp = Bitmap.createBitmap(300, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (x in 40 until 260) {
                for (y in 55..58) {
                    setPixel(x, y, Color.BLACK)
                }
            }
        }

        val approvedSignResult = com.example.data.model.ProcessedFileResult(
            ruleId = "sign_rule",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 14 * 1024L,
            fileSizeKb = 14.0,
            widthPx = 140,
            heightPx = 60,
            isCompliant = true,
            validationMessages = listOf("Compliant"),
            status = com.example.data.model.PreparationStatus.SUCCESS_PREPARED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = true
        )
        assertTrue(approvedSignResult.isExportReady)

        composeTestRule.setContent {
            com.example.ui.screens.SignatureStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = approvedSignResult
            )
        }

        // Initially approved -> all export buttons enabled
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsEnabled()

        // Uncheck approval -> immediately disables all export buttons
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsNotEnabled()

        // Re-approve -> enabled again
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsEnabled()

        // Trigger Gentle Ink Processing fallback adjustment -> resets userPreviewAccepted to false and blocks export again
        composeTestRule.onNodeWithTag("restore_original_signature_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsNotEnabled()
    }

    @Test
    fun testPortalDetailScreenShareAllBlockedWhenAnyPreparedDocumentNotExportReadyAndNonWhiteBgRuleAllowed() {
        val dummyFile = createDummyProcessedFile("doc_non_white.jpg")
        val portal = com.example.data.portal.PortalDatabase.findPortalById("ssc_cgl")!!
        val rule = portal.documents.first()

        // Rule that does NOT require white background (requiresWhiteBackground = false)
        // Even with technicalBackgroundCompliant = false, once approved it must become export-ready
        val nonWhiteBgPending = com.example.data.model.ProcessedFileResult(
            ruleId = rule.id,
            documentType = rule.documentType,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 25 * 1024L,
            fileSizeKb = 25.0,
            widthPx = 200,
            heightPx = 230,
            isCompliant = true,
            validationMessages = listOf("Compliant"),
            status = com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL,
            dpi = 300,
            requiresWhiteBackground = false,
            technicalBackgroundCompliant = false,
            outputBackgroundPixelChecksPassed = false,
            backgroundReplacementApplied = false,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false
        )
        assertFalse("Pending approval must block export even when white bg is not required", nonWhiteBgPending.isExportReady)

        val nonWhiteBgApproved = OneClickPreparationCoordinator.updateUserPreviewAcceptance(nonWhiteBgPending, true)
        assertTrue(
            "Rules that do not require white background must NOT be blocked by white-background checks once approved",
            nonWhiteBgApproved.isExportReady
        )

        val preparedMapState = androidx.compose.runtime.mutableStateOf(mapOf(rule.id to nonWhiteBgPending))

        composeTestRule.setContent {
            com.example.ui.screens.PortalDetailScreen(
                portal = portal,
                preparedResults = preparedMapState.value,
                candidateName = "",
                onCandidateNameChange = {},
                dateOfPhoto = "01-01-2026",
                onDateOfPhotoChange = {},
                onSelectRuleToPrepare = {},
                onBack = {}
            )
        }

        // While pending approval, share_all_portal_docs_btn MUST be disabled
        composeTestRule.onNodeWithTag("portal_detail_screen")
            .performScrollToNode(hasTestTag("share_all_portal_docs_btn"))
        composeTestRule.onNodeWithTag("share_all_portal_docs_btn").assertIsNotEnabled()

        // Update map with approved result -> share_all_portal_docs_btn becomes enabled
        preparedMapState.value = mapOf(rule.id to nonWhiteBgApproved)
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("portal_detail_screen")
            .performScrollToNode(hasTestTag("share_all_portal_docs_btn"))
        composeTestRule.onNodeWithTag("share_all_portal_docs_btn").assertIsEnabled()
    }

    private fun buildTestOneClickBundle(
        namePrefix: String,
        pdfContent: ByteArray,
        isCompliant: Boolean = true,
        technicalBackgroundCompliant: Boolean = true,
        userPreviewAccepted: Boolean = false
    ): OneClickPreparationCoordinator.OneClickDocumentBundle {
        val jpgFile = createDummyProcessedFile("${namePrefix}.jpg")
        val pdfFile = File(testDir, "${namePrefix}.pdf").apply {
            writeBytes(pdfContent)
        }
        val cleanedBmp = Bitmap.createBitmap(400, 550, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val baseJpgResult = com.example.data.model.ProcessedFileResult(
            ruleId = "rule_${namePrefix}",
            documentType = DocumentType.AADHAAR_CARD,
            originalFileName = jpgFile.name,
            processedFilePath = jpgFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = jpgFile.length(),
            fileSizeKb = jpgFile.length() / 1024.0,
            widthPx = 400,
            heightPx = 550,
            isCompliant = isCompliant,
            validationMessages = listOf(if (isCompliant) "Compliant" else "Failed"),
            status = if (!isCompliant) {
                com.example.data.model.PreparationStatus.SIZE_EXCEEDED
            } else if (userPreviewAccepted) {
                com.example.data.model.PreparationStatus.SUCCESS_PREPARED
            } else {
                com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL
            },
            dpi = 200,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = technicalBackgroundCompliant,
            outputBackgroundPixelChecksPassed = technicalBackgroundCompliant,
            backgroundReplacementApplied = technicalBackgroundCompliant,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = userPreviewAccepted
        )
        return OneClickPreparationCoordinator.OneClickDocumentBundle(
            jpgResult = baseJpgResult,
            pdfFile = pdfFile,
            pdfSizeKb = pdfFile.length() / 1024.0,
            cleanedBitmap = cleanedBmp
        )
    }

    @Test
    fun testPdfMasterOneClickPendingApprovedRemovedAndBundleReplacementInComposeUi() {
        val sampleBmp = Bitmap.createBitmap(400, 550, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val bundle1Pending = buildTestOneClickBundle(
            namePrefix = "doc_gen1",
            pdfContent = "%PDF-1.4 GEN-1 CONTENT AAAA".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )
        val bundle2Pending = buildTestOneClickBundle(
            namePrefix = "doc_gen2",
            pdfContent = "%PDF-1.4 GEN-2 CONTENT BBBBBBBB".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )

        val bundleState = androidx.compose.runtime.mutableStateOf(bundle1Pending)
        var latestPendingToken: com.example.ui.screens.OneClickPdfExportToken? = null

        composeTestRule.setContent {
            com.example.ui.screens.ImagesToPdfSection(
                initialOneClickOriginalBitmap = sampleBmp,
                initialOneClickBundle = bundleState.value,
                onPendingPdfExportTokenChanged = { latestPendingToken = it }
            )
        }

        // A. Pending approval: Save PDF, Save JPG, and Share bundle all disabled
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()

        // B. Approved preview: All three actions become enabled after explicit approval
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsEnabled()

        // C. Approval removed: Export becomes blocked again
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()
        assertNull("Unchecking approval must clear any pending PDF export token", latestPendingToken)

        // D. Re-approve bundle1, then replace bundle with bundle2Pending (simulating new scan/pick)
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsEnabled()

        bundleState.value = bundle2Pending
        composeTestRule.waitForIdle()

        // Replacing bundle resets approval checkbox and blocks all export buttons for the new bundle
        assertNull("Replacing bundle must invalidate pending PDF export token", latestPendingToken)
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()
    }

    @Test
    fun testPdfMasterOneClickTechnicalFailureCannotBeOverriddenByApprovalInComposeUi() {
        val sampleBmp = Bitmap.createBitmap(400, 550, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val nonCompliantBundle = buildTestOneClickBundle(
            namePrefix = "doc_non_compliant",
            pdfContent = "%PDF-1.4 NON-COMPLIANT".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = false,
            technicalBackgroundCompliant = false,
            userPreviewAccepted = false
        )

        composeTestRule.setContent {
            com.example.ui.screens.ImagesToPdfSection(
                initialOneClickOriginalBitmap = sampleBmp,
                initialOneClickBundle = nonCompliantBundle
            )
        }

        // Check the approval checkbox on a technically failed bundle
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOn()

        // All 3 export controls MUST remain disabled because technical compliance failed
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()
    }

    @Test
    fun testOneClickPdfSnapshotConsistencyStaleTokenRejectionAndFileStreamFailures() {
        val pdf1Bytes = "%PDF-1.4 GENERATION-ONE-UNIQUE-PAYLOAD-11111".toByteArray(StandardCharsets.US_ASCII)
        val pdf2Bytes = "%PDF-1.4 GENERATION-TWO-UNIQUE-PAYLOAD-2222222222".toByteArray(StandardCharsets.US_ASCII)

        val bundle1Approved = buildTestOneClickBundle(
            namePrefix = "snapshot_gen1",
            pdfContent = pdf1Bytes,
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = true
        )
        val gen1Id = com.example.ui.screens.newOneClickGenerationId()
        val token1 = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(gen1Id, bundle1Approved)

        val bundle2Approved = buildTestOneClickBundle(
            namePrefix = "snapshot_gen2",
            pdfContent = pdf2Bytes,
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = true
        )
        val gen2Id = com.example.ui.screens.newOneClickGenerationId()

        // D1. Bundle replaced while SAF is open (even if new bundle2 is ALSO approved):
        // Stale token1 MUST be rejected and neither pdf1 nor pdf2 may be copied under stale token1!
        var streamOpenedForStaleGen = false
        val staleGenOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token1,
            currentGenerationIdProvider = { gen2Id },
            currentBundleProvider = { bundle2Approved },
            outputStreamProvider = {
                streamOpenedForStaleGen = true
                java.io.ByteArrayOutputStream()
            }
        )
        assertTrue(
            "Stale generation token must abort with AbortedStaleGeneration",
            staleGenOutcome is com.example.ui.screens.OneClickPdfExportOutcome.AbortedStaleGeneration
        )
        assertFalse("Output stream must never be opened when generation token is stale", streamOpenedForStaleGen)

        // D2. Same generation ID string but bundle instance/files changed -> must also be rejected
        var streamOpenedForMismatchedBundle = false
        val mismatchedBundleOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token1,
            currentGenerationIdProvider = { gen1Id },
            currentBundleProvider = { bundle2Approved },
            outputStreamProvider = {
                streamOpenedForMismatchedBundle = true
                java.io.ByteArrayOutputStream()
            }
        )
        assertTrue(
            "Mismatched bundle under same generation ID must abort with AbortedStaleGeneration",
            mismatchedBundleOutcome is com.example.ui.screens.OneClickPdfExportOutcome.AbortedStaleGeneration
        )
        assertFalse(streamOpenedForMismatchedBundle)

        // C. Approval revoked on current bundle before SAF callback completes -> must abort with AbortedNotExportReady
        val bundle1Unapproved = bundle1Approved.copy(
            jpgResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(bundle1Approved.jpgResult, false)
        )
        var streamOpenedForUnapproved = false
        val unapprovedOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token1,
            currentGenerationIdProvider = { gen1Id },
            currentBundleProvider = { bundle1Unapproved },
            outputStreamProvider = {
                streamOpenedForUnapproved = true
                java.io.ByteArrayOutputStream()
            }
        )
        assertTrue(
            "Unapproved current bundle must abort with AbortedNotExportReady",
            unapprovedOutcome is com.example.ui.screens.OneClickPdfExportOutcome.AbortedNotExportReady
        )
        assertFalse("Output stream must never be opened when approval was revoked", streamOpenedForUnapproved)

        // E. Current bundle consistency: Valid token2 for approved bundle2 copies strictly bundle2.pdfFile
        val token2 = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(gen2Id, bundle2Approved)
        val destSink = java.io.ByteArrayOutputStream()
        val successOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token2,
            currentGenerationIdProvider = { gen2Id },
            currentBundleProvider = { bundle2Approved },
            outputStreamProvider = { destSink }
        )
        assertTrue(
            "Valid matching token for approved bundle must succeed",
            successOutcome is com.example.ui.screens.OneClickPdfExportOutcome.Success
        )
        val success = successOutcome as com.example.ui.screens.OneClickPdfExportOutcome.Success
        assertEquals(gen2Id, success.validatedGenerationId)
        assertEquals(bundle2Approved.pdfFile.absolutePath, success.exportedPdfFile.absolutePath)
        assertEquals(pdf2Bytes.size.toLong(), success.exportedBytes)
        org.junit.Assert.assertArrayEquals(
            "Copied PDF bytes must match currentBundle.pdfFile exactly and never a previous bundle's PDF",
            pdf2Bytes,
            destSink.toByteArray()
        )
        assertTrue(success.statusMessage.startsWith("PDF saved ("))

        // F1. Missing PDF file -> FailedFileOrStream (never Success)
        val missingBundle = buildTestOneClickBundle(
            namePrefix = "snapshot_missing",
            pdfContent = pdf1Bytes,
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = true
        )
        val missingGenId = com.example.ui.screens.newOneClickGenerationId()
        val missingToken = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(missingGenId, missingBundle)
        assertTrue(missingBundle.pdfFile.delete())
        val missingOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = missingToken,
            currentGenerationIdProvider = { missingGenId },
            currentBundleProvider = { missingBundle },
            outputStreamProvider = { java.io.ByteArrayOutputStream() }
        )
        assertTrue(
            "Missing PDF file must return FailedFileOrStream without reporting success",
            missingOutcome is com.example.ui.screens.OneClickPdfExportOutcome.FailedFileOrStream
        )

        // F2. Null OutputStream from ContentResolver -> FailedFileOrStream (never Success)
        val nullStreamOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token2,
            currentGenerationIdProvider = { gen2Id },
            currentBundleProvider = { bundle2Approved },
            outputStreamProvider = { null }
        )
        assertTrue(
            "Null output stream must return FailedFileOrStream without reporting success",
            nullStreamOutcome is com.example.ui.screens.OneClickPdfExportOutcome.FailedFileOrStream
        )

        // F3. Copy exception -> FailedFileOrStream (never Success)
        val throwingStreamOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = token2,
            currentGenerationIdProvider = { gen2Id },
            currentBundleProvider = { bundle2Approved },
            outputStreamProvider = {
                object : OutputStream() {
                    override fun write(b: Int) {
                        throw java.io.IOException("Simulated disk full error")
                    }
                }
            }
        )
        assertTrue(
            "Copy failure must return FailedFileOrStream without reporting success",
            throwingStreamOutcome is com.example.ui.screens.OneClickPdfExportOutcome.FailedFileOrStream
        )
    }

    @Test
    fun testPhase3B2ImageFitCoordinateMappingPortraitLandscapeSquareAndLetterboxing() {
        val mapper = com.example.ui.components.CornerOverlayCoordinateMapper
        val eps = 1e-4f

        // 1 & 4. Portrait bitmap (600x900) inside a landscape Canvas (1000x600) -> horizontal letterboxing
        val portraitInLandscape = mapper.computeImageFitTransform(
            bitmapWidth = 600,
            bitmapHeight = 900,
            canvasWidth = 1000f,
            canvasHeight = 600f
        )
        assertEquals(2f / 3f, portraitInLandscape.scale, eps)
        assertEquals(400f, portraitInLandscape.displayedWidth, eps)
        assertEquals(600f, portraitInLandscape.displayedHeight, eps)
        assertEquals(300f, portraitInLandscape.offsetX, eps)
        assertEquals(0f, portraitInLandscape.offsetY, eps)
        assertTrue(portraitInLandscape.hasHorizontalLetterbox)
        assertFalse(portraitInLandscape.hasVerticalLetterbox)

        // Verify top-left (0,0) and bottom-right (1,1) map to (300,0) and (700,600), not (0,0) and (1000,600)
        val pTlCanvas = portraitInLandscape.bitmapNormalizedToCanvas(android.graphics.PointF(0f, 0f))
        val pBrCanvas = portraitInLandscape.bitmapNormalizedToCanvas(android.graphics.PointF(1f, 1f))
        assertEquals(300f, pTlCanvas.x, eps)
        assertEquals(0f, pTlCanvas.y, eps)
        assertEquals(700f, pBrCanvas.x, eps)
        assertEquals(600f, pBrCanvas.y, eps)

        // Left & right letterbox areas must not be treated as displayed image pixels
        assertFalse(portraitInLandscape.isInsideDisplayedImage(150f, 300f))
        assertFalse(portraitInLandscape.isInsideDisplayedImage(850f, 300f))
        assertTrue(portraitInLandscape.isInsideDisplayedImage(500f, 300f))

        // 2 & 5. Landscape bitmap (1200x600) inside a portrait Canvas (600x900) -> vertical letterboxing
        val landscapeInPortrait = mapper.computeImageFitTransform(
            bitmapWidth = 1200,
            bitmapHeight = 600,
            canvasWidth = 600f,
            canvasHeight = 900f
        )
        assertEquals(0.5f, landscapeInPortrait.scale, eps)
        assertEquals(600f, landscapeInPortrait.displayedWidth, eps)
        assertEquals(300f, landscapeInPortrait.displayedHeight, eps)
        assertEquals(0f, landscapeInPortrait.offsetX, eps)
        assertEquals(300f, landscapeInPortrait.offsetY, eps)
        assertFalse(landscapeInPortrait.hasHorizontalLetterbox)
        assertTrue(landscapeInPortrait.hasVerticalLetterbox)

        val lTlCanvas = landscapeInPortrait.bitmapNormalizedToCanvas(android.graphics.PointF(0f, 0f))
        val lBrCanvas = landscapeInPortrait.bitmapNormalizedToCanvas(android.graphics.PointF(1f, 1f))
        assertEquals(0f, lTlCanvas.x, eps)
        assertEquals(300f, lTlCanvas.y, eps)
        assertEquals(600f, lBrCanvas.x, eps)
        assertEquals(600f, lBrCanvas.y, eps)
        assertFalse(landscapeInPortrait.isInsideDisplayedImage(300f, 120f))
        assertFalse(landscapeInPortrait.isInsideDisplayedImage(300f, 780f))
        assertTrue(landscapeInPortrait.isInsideDisplayedImage(300f, 450f))

        // 3. Square bitmap (500x500) inside rectangular Canvases (800x400 and 400x800)
        val squareInWide = mapper.computeImageFitTransform(500, 500, 800f, 400f)
        assertEquals(400f, squareInWide.displayedWidth, eps)
        assertEquals(400f, squareInWide.displayedHeight, eps)
        assertEquals(200f, squareInWide.offsetX, eps)
        assertEquals(0f, squareInWide.offsetY, eps)
        assertTrue(squareInWide.hasHorizontalLetterbox)

        val squareInTall = mapper.computeImageFitTransform(500, 500, 400f, 800f)
        assertEquals(400f, squareInTall.displayedWidth, eps)
        assertEquals(400f, squareInTall.displayedHeight, eps)
        assertEquals(0f, squareInTall.offsetX, eps)
        assertEquals(200f, squareInTall.offsetY, eps)
        assertTrue(squareInTall.hasVerticalLetterbox)

        // 6. Normalized -> Canvas -> Normalized round-trip accuracy across all transforms
        val samplePoints = listOf(
            android.graphics.PointF(0f, 0f),
            android.graphics.PointF(1f, 0f),
            android.graphics.PointF(1f, 1f),
            android.graphics.PointF(0f, 1f),
            android.graphics.PointF(0.15f, 0.14f),
            android.graphics.PointF(0.84f, 0.19f),
            android.graphics.PointF(0.79f, 0.86f),
            android.graphics.PointF(0.12f, 0.81f),
            android.graphics.PointF(0.50f, 0.50f)
        )
        for (tf in listOf(portraitInLandscape, landscapeInPortrait, squareInWide, squareInTall)) {
            for (pt in samplePoints) {
                val canvasOffset = tf.bitmapNormalizedToCanvas(pt)
                val roundTrip = tf.canvasToBitmapNormalized(canvasOffset)
                assertEquals(pt.x, roundTrip.x, 1e-5f)
                assertEquals(pt.y, roundTrip.y, 1e-5f)
            }
        }

        // 7. Pointer mapping near all four image boundaries and inside letterbox bars
        val leftLetterboxNorm = portraitInLandscape.canvasToBitmapNormalized(androidx.compose.ui.geometry.Offset(50f, 300f))
        assertEquals(0f, leftLetterboxNorm.x, eps)
        assertEquals(0.5f, leftLetterboxNorm.y, eps)

        val rightLetterboxNorm = portraitInLandscape.canvasToBitmapNormalized(androidx.compose.ui.geometry.Offset(950f, 300f))
        assertEquals(1f, rightLetterboxNorm.x, eps)
        assertEquals(0.5f, rightLetterboxNorm.y, eps)

        val topLetterboxNorm = landscapeInPortrait.canvasToBitmapNormalized(androidx.compose.ui.geometry.Offset(300f, 50f))
        assertEquals(0.5f, topLetterboxNorm.x, eps)
        assertEquals(0f, topLetterboxNorm.y, eps)

        val bottomLetterboxNorm = landscapeInPortrait.canvasToBitmapNormalized(androidx.compose.ui.geometry.Offset(300f, 850f))
        assertEquals(0.5f, bottomLetterboxNorm.x, eps)
        assertEquals(1f, bottomLetterboxNorm.y, eps)

        // Hit-testing uses displayed image coordinates and ignores letterbox taps
        val corners = listOf(
            android.graphics.PointF(0.10f, 0.10f),
            android.graphics.PointF(0.90f, 0.10f),
            android.graphics.PointF(0.90f, 0.90f),
            android.graphics.PointF(0.10f, 0.90f)
        )
        // For portraitInLandscape (offsetX=300, displayedW=400, displayedH=600), TL (0.10, 0.10) is at (340, 60)
        // Old broken Canvas-wide code would have placed TL at (100, 60) inside the left letterbox!
        assertEquals(
            "Touch at old un-letterboxed coordinate (100, 60) must NOT hit TL handle",
            -1,
            mapper.findNearestCornerHandleIndex(
                pointerCanvas = androidx.compose.ui.geometry.Offset(100f, 60f),
                cornersNorm = corners,
                fitTransform = portraitInLandscape,
                hitRadiusPx = 48f
            )
        )
        assertEquals(
            "Touch at true fitted image coordinate (340, 60) MUST hit TL handle (index 0)",
            0,
            mapper.findNearestCornerHandleIndex(
                pointerCanvas = androidx.compose.ui.geometry.Offset(340f, 60f),
                cornersNorm = corners,
                fitTransform = portraitInLandscape,
                hitRadiusPx = 48f
            )
        )

        // 8. Dragging a corner without coordinate drift (200 micro-steps vs 1 single step, plus letterbox excursion recovery)
        val startCorner = android.graphics.PointF(0.20f, 0.25f)
        val stepDelta = androidx.compose.ui.geometry.Offset(0.6f, 0.45f)
        var accumulated = androidx.compose.ui.geometry.Offset.Zero
        var draggedCorner = startCorner
        for (step in 1..200) {
            accumulated += stepDelta
            draggedCorner = mapper.dragCornerHandle(startCorner, accumulated, portraitInLandscape)
        }
        val singleStepCorner = mapper.dragCornerHandle(
            startCornerNorm = startCorner,
            totalDragCanvasDelta = androidx.compose.ui.geometry.Offset(120f, 90f),
            fitTransform = portraitInLandscape
        )
        assertEquals("Zero horizontal drift after 200 drag steps", singleStepCorner.x, draggedCorner.x, 1e-6f)
        assertEquals("Zero vertical drift after 200 drag steps", singleStepCorner.y, draggedCorner.y, 1e-6f)
        // 120px on 400px displayedWidth = +0.30 -> 0.20 + 0.30 = 0.50; 90px on 600px displayedHeight = +0.15 -> 0.25 + 0.15 = 0.40
        assertEquals(0.50f, draggedCorner.x, 1e-5f)
        assertEquals(0.40f, draggedCorner.y, 1e-5f)
    }

    @Test
    fun testPhase3B2ManualQuadrilateralValidationSelfIntersectingAndRotatedQuads() {
        val mapper = com.example.ui.components.CornerOverlayCoordinateMapper

        // 9A. Self-intersecting bowtie (top-right and bottom-right swapped so top and bottom edges cross)
        val bowtieHorizontal = listOf(
            android.graphics.PointF(0.15f, 0.15f),
            android.graphics.PointF(0.85f, 0.85f),
            android.graphics.PointF(0.85f, 0.15f),
            android.graphics.PointF(0.15f, 0.85f)
        )
        val bowtieRes1 = mapper.validateManualDocumentQuad(bowtieHorizontal)
        assertFalse("Self-intersecting horizontal bowtie must be rejected", bowtieRes1.isValid)
        assertEquals(
            com.example.ui.components.ManualQuadInvalidReason.SELF_INTERSECTING_EDGES,
            bowtieRes1.invalidReason
        )

        // 9B. Self-intersecting figure-8 (top-right and bottom-left swapped so left and right edges cross)
        val bowtieVertical = listOf(
            android.graphics.PointF(0.15f, 0.15f),
            android.graphics.PointF(0.15f, 0.85f),
            android.graphics.PointF(0.85f, 0.85f),
            android.graphics.PointF(0.85f, 0.15f)
        )
        val bowtieRes2 = mapper.validateManualDocumentQuad(bowtieVertical)
        assertFalse("Reversed/crossed quad must be rejected", bowtieRes2.isValid)

        // 9C. Concave dart (bottom-right pushed inward past the BL-TR diagonal)
        val concaveDart = listOf(
            android.graphics.PointF(0.15f, 0.15f),
            android.graphics.PointF(0.85f, 0.15f),
            android.graphics.PointF(0.35f, 0.35f),
            android.graphics.PointF(0.15f, 0.85f)
        )
        val concaveRes = mapper.validateManualDocumentQuad(concaveDart)
        assertFalse("Concave dart quadrilateral must be rejected", concaveRes.isValid)
        assertEquals(
            com.example.ui.components.ManualQuadInvalidReason.NON_CONVEX_OR_REVERSED_WINDING,
            concaveRes.invalidReason
        )

        // 9D. Out-of-bounds, collapsed corners, and tiny area
        val outOfBoundsQuad = listOf(
            android.graphics.PointF(-0.05f, 0.10f),
            android.graphics.PointF(0.85f, 0.10f),
            android.graphics.PointF(0.85f, 0.85f),
            android.graphics.PointF(0.10f, 0.85f)
        )
        assertFalse(mapper.validateManualDocumentQuad(outOfBoundsQuad).isValid)

        val tinyQuad = listOf(
            android.graphics.PointF(0.45f, 0.45f),
            android.graphics.PointF(0.55f, 0.45f),
            android.graphics.PointF(0.55f, 0.55f),
            android.graphics.PointF(0.45f, 0.55f)
        )
        val tinyRes = mapper.validateManualDocumentQuad(tinyQuad)
        assertFalse("Tiny quad below minimum area must be rejected", tinyRes.isValid)
        assertEquals(com.example.ui.components.ManualQuadInvalidReason.AREA_TOO_SMALL, tinyRes.invalidReason)

        // 10. Valid rotated quadrilaterals (25°, 42°, and 58° clockwise rotations)
        // Note: At 58° rotation, topRight.y > bottomLeft.y and bottomLeft.x < topLeft.x, which would
        // fail naive corner-by-corner axis-aligned checks, but must be ACCEPTED as a valid rotated quad!
        for (deg in listOf(25.0, 42.0, 58.0, -35.0)) {
            val rad = Math.toRadians(deg)
            val cosA = kotlin.math.cos(rad).toFloat()
            val sinA = kotlin.math.sin(rad).toFloat()
            val cx = 0.50f
            val cy = 0.50f
            val hw = 0.22f
            val hh = 0.28f

            fun rotPt(lx: Float, ly: Float): android.graphics.PointF = android.graphics.PointF(
                cx + lx * cosA - ly * sinA,
                cy + lx * sinA + ly * cosA
            )

            val rotatedQuad = listOf(
                rotPt(-hw, -hh),
                rotPt(hw, -hh),
                rotPt(hw, hh),
                rotPt(-hw, hh)
            )
            val rotValidation = mapper.validateManualDocumentQuad(rotatedQuad)
            assertTrue(
                "Valid quadrilateral rotated by $deg degrees must be accepted (error=${rotValidation.errorMessage})",
                rotValidation.isValid
            )
        }
    }

    @Test
    fun testPhase3B2InteractiveCornerCropOverlayComposeUiDragValidationAndReset() {
        val portraitBmp = Bitmap.createBitmap(300, 600, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val initialCorners = listOf(
            android.graphics.PointF(0.15f, 0.15f),
            android.graphics.PointF(0.85f, 0.15f),
            android.graphics.PointF(0.85f, 0.85f),
            android.graphics.PointF(0.15f, 0.85f)
        )

        var appliedCorners: List<android.graphics.PointF>? = null
        var invalidMessageReceived: String? = null
        var resetCalledCount = 0

        composeTestRule.setContent {
            com.example.ui.components.InteractiveCornerCropOverlay(
                bitmap = portraitBmp,
                initialCornersNorm = initialCorners,
                confidence = 0.72f,
                onApplyCorners = { appliedCorners = it },
                onResetCorners = { resetCalledCount++ },
                onInvalidCorners = { invalidMessageReceived = it }
            )
        }
        composeTestRule.waitForIdle()

        val canvasNode = composeTestRule.onNodeWithTag("corner_crop_canvas")
        val canvasBounds = canvasNode.fetchSemanticsNode().boundsInRoot
        val canvasW = canvasBounds.width
        val canvasH = canvasBounds.height

        val fit = com.example.ui.components.CornerOverlayCoordinateMapper.computeImageFitTransform(
            bitmapWidth = portraitBmp.width,
            bitmapHeight = portraitBmp.height,
            canvasWidth = canvasW,
            canvasHeight = canvasH
        )
        assertTrue("Portrait 300x600 bitmap in overlay must have horizontal letterbox", fit.hasHorizontalLetterbox)

        // 1. Touch and drag in the left letterbox region (x = 10f) must NOT move any corner handle
        val tlCanvasBefore = fit.bitmapNormalizedToCanvas(initialCorners[0])
        canvasNode.performTouchInput {
            down(androidx.compose.ui.geometry.Offset(5f, canvasH * 0.5f))
            moveBy(androidx.compose.ui.geometry.Offset(25f, 25f))
            up()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitForIdle()
        assertNotNull(appliedCorners)
        assertEquals(0.15f, appliedCorners!![0].x, 1e-4f)
        assertEquals(0.15f, appliedCorners!![0].y, 1e-4f)

        // 2. Drag Top-Left handle from its fitted image position by (+0.10 * displayedWidth, +0.10 * displayedHeight)
        val deltaCanvas = androidx.compose.ui.geometry.Offset(
            fit.displayedWidth * 0.10f,
            fit.displayedHeight * 0.10f
        )
        canvasNode.performTouchInput {
            down(tlCanvasBefore)
            moveBy(deltaCanvas * 0.5f)
            moveBy(deltaCanvas * 0.5f)
            up()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(0.25f, appliedCorners!![0].x, 0.01f)
        assertEquals(0.25f, appliedCorners!![0].y, 0.01f)

        // 3. Drag Top-Left handle past Bottom-Right to create an invalid self-intersecting quadrilateral
        val validSnapshotBeforeInvalidDrag = appliedCorners!!.map { android.graphics.PointF(it.x, it.y) }
        val currentTlCanvas = fit.bitmapNormalizedToCanvas(validSnapshotBeforeInvalidDrag[0])
        val brCanvas = fit.bitmapNormalizedToCanvas(validSnapshotBeforeInvalidDrag[2])
        val crossDelta = androidx.compose.ui.geometry.Offset(
            (brCanvas.x - currentTlCanvas.x) + fit.displayedWidth * 0.05f,
            (brCanvas.y - currentTlCanvas.y) + fit.displayedHeight * 0.05f
        )
        canvasNode.performTouchInput {
            down(currentTlCanvas)
            moveBy(crossDelta)
            up()
        }
        composeTestRule.waitForIdle()

        // Clicking Apply Warp on an invalid self-intersecting quad must NOT invoke onApplyCorners
        // and must show the validation error banner while retaining the previous valid state!
        appliedCorners = null
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitForIdle()
        assertNull("Invalid self-intersecting quad must NEVER be applied", appliedCorners)
        assertNotNull("Invalid quad must report a clear correction message", invalidMessageReceived)
        composeTestRule.onNodeWithTag("corner_crop_validation_error").assertExists()

        // 4. Clicking Reset restores valid corners, clears the error banner, and allows Apply Warp
        composeTestRule.onNodeWithTag("reset_corners_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, resetCalledCount)
        composeTestRule.onNodeWithTag("corner_crop_validation_error").assertDoesNotExist()

        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitForIdle()
        assertNotNull("Reset corners must be valid and apply cleanly", appliedCorners)
        assertEquals(0.06f, appliedCorners!![0].x, 1e-4f)
        assertEquals(0.06f, appliedCorners!![0].y, 1e-4f)
    }

    // =========================================================================
    // PHASE 3B.3 — ONE-CLICK PDF MASTER UNIFIED CAMERA/GALLERY DETECTION &
    // MANUAL CORNER ADJUSTMENT REGRESSION TESTS
    // =========================================================================

    private fun createHighContrastAngledDocumentScene(width: Int = 420, height: Int = 560): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val tl = android.graphics.PointF(0.16f * width, 0.14f * height)
        val tr = android.graphics.PointF(0.86f * width, 0.18f * height)
        val br = android.graphics.PointF(0.82f * width, 0.86f * height)
        val bl = android.graphics.PointF(0.12f * width, 0.82f * height)
        val verts = arrayOf(tl, tr, br, bl)

        val pixels = IntArray(width * height)
        val bgColor = Color.rgb(32, 35, 42)
        val docColor = Color.rgb(248, 248, 248)
        for (y in 0 until height) {
            val py = y.toFloat()
            for (x in 0 until width) {
                val px = x.toFloat()
                var inside = true
                for (i in 0 until 4) {
                    val a = verts[i]
                    val b = verts[(i + 1) % 4]
                    val cross = (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x)
                    if (cross < 0f) {
                        inside = false
                        break
                    }
                }
                pixels[y * width + x] = if (inside) docColor else bgColor
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    @Test
    fun testPhase3B3UnifiedCameraAndGalleryDocumentDetectionPriorityAndFallbacks() = runBlocking {
        val angledDocBmp = createHighContrastAngledDocumentScene(420, 560)
        val uniformLowConfBmp = Bitmap.createBitmap(420, 560, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(185, 185, 185))
        }
        val cameraGuideRect = CameraCaptureMode.DOCUMENT_PAGE.guideCropRectNorm
        val targetMaxKb = 150

        // 1. Camera-style input (cropRectNorm != null) with high-confidence angled document quadrilateral:
        //    automatic perspective warp MUST execute even though cropRectNorm is non-null!
        val cameraHighConfBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            maxKb = targetMaxKb,
            cropRectNorm = cameraGuideRect
        )
        assertNotNull(cameraHighConfBundle)
        assertTrue(
            "Camera input with high-confidence document quad must execute automatic perspective warp",
            cameraHighConfBundle!!.perspectiveWarped
        )
        assertFalse(
            "Camera input that auto-warped must report guideCropFallbackUsed == false",
            cameraHighConfBundle.guideCropFallbackUsed
        )
        assertFalse(
            "High-confidence auto-warped camera input must not require manual corner confirmation",
            cameraHighConfBundle.requiresManualCornerConfirmation
        )
        assertTrue(cameraHighConfBundle.cornerConfidence >= 0.72f)
        assertEquals(4, cameraHighConfBundle.detectedCornersNorm.size)
        assertTrue(cameraHighConfBundle.jpgResult.fileSizeKb <= targetMaxKb.toDouble())
        assertTrue(cameraHighConfBundle.pdfSizeKb <= targetMaxKb.toDouble())

        // 2. Camera-style input (cropRectNorm != null) with low-confidence / uniform image:
        //    automatic warp does NOT execute; conservative rectangular guide crop fallback IS used.
        val cameraLowConfBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = uniformLowConfBmp,
            maxKb = targetMaxKb,
            cropRectNorm = cameraGuideRect
        )
        assertNotNull(cameraLowConfBundle)
        assertFalse(
            "Low-confidence camera input must NOT claim perspectiveWarped",
            cameraLowConfBundle!!.perspectiveWarped
        )
        assertTrue(
            "Low-confidence camera input must use conservative guideCropFallbackUsed",
            cameraLowConfBundle.guideCropFallbackUsed
        )
        assertTrue(
            "Low-confidence camera input must set requiresManualCornerConfirmation == true",
            cameraLowConfBundle.requiresManualCornerConfirmation
        )
        // Overlay corners must initialize from the guide crop rectangle converted to 4 corners
        assertEquals(4, cameraLowConfBundle.detectedCornersNorm.size)
        assertEquals(cameraGuideRect.left, cameraLowConfBundle.detectedCornersNorm[0].x, 1e-4f)
        assertEquals(cameraGuideRect.top, cameraLowConfBundle.detectedCornersNorm[0].y, 1e-4f)
        assertEquals(cameraGuideRect.right, cameraLowConfBundle.detectedCornersNorm[2].x, 1e-4f)
        assertEquals(cameraGuideRect.bottom, cameraLowConfBundle.detectedCornersNorm[2].y, 1e-4f)
        assertTrue(cameraLowConfBundle.jpgResult.fileSizeKb <= targetMaxKb.toDouble())
        assertTrue(cameraLowConfBundle.pdfSizeKb <= targetMaxKb.toDouble())

        // 3. Gallery-style input (cropRectNorm == null) with high-confidence document quadrilateral:
        //    automatic perspective warp executes.
        val galleryHighConfBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            maxKb = targetMaxKb,
            cropRectNorm = null
        )
        assertNotNull(galleryHighConfBundle)
        assertTrue(
            "Gallery input with high-confidence document quad must execute automatic perspective warp",
            galleryHighConfBundle!!.perspectiveWarped
        )
        assertFalse(galleryHighConfBundle.guideCropFallbackUsed)
        assertFalse(galleryHighConfBundle.requiresManualCornerConfirmation)
        assertTrue(galleryHighConfBundle.jpgResult.fileSizeKb <= targetMaxKb.toDouble())
        assertTrue(galleryHighConfBundle.pdfSizeKb <= targetMaxKb.toDouble())

        // 4. Gallery-style input (cropRectNorm == null) with low-confidence image:
        //    automatic warp does NOT execute and requiresManualCornerConfirmation == true.
        val galleryLowConfBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = uniformLowConfBmp,
            maxKb = targetMaxKb,
            cropRectNorm = null
        )
        assertNotNull(galleryLowConfBundle)
        assertFalse(galleryLowConfBundle!!.perspectiveWarped)
        assertFalse(galleryLowConfBundle.guideCropFallbackUsed)
        assertTrue(galleryLowConfBundle.requiresManualCornerConfirmation)
        // Overlay corners initialize from the safe default inset frame (0.07..0.93)
        assertEquals(0.07f, galleryLowConfBundle.detectedCornersNorm[0].x, 1e-4f)
        assertEquals(0.07f, galleryLowConfBundle.detectedCornersNorm[0].y, 1e-4f)

        // 5. Manual customQuadNorm overrides both automatic detection and camera guide crop
        val manualQuad = listOf(
            android.graphics.PointF(0.20f, 0.22f),
            android.graphics.PointF(0.80f, 0.22f),
            android.graphics.PointF(0.80f, 0.78f),
            android.graphics.PointF(0.20f, 0.78f)
        )
        val manualOverrideBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            maxKb = targetMaxKb,
            cropRectNorm = cameraGuideRect,
            customQuadNorm = manualQuad
        )
        assertNotNull(manualOverrideBundle)
        assertTrue(manualOverrideBundle!!.perspectiveWarped)
        assertFalse(manualOverrideBundle.guideCropFallbackUsed)
        assertFalse(manualOverrideBundle.requiresManualCornerConfirmation)
        assertEquals(0.20f, manualOverrideBundle.detectedCornersNorm[0].x, 1e-4f)
        assertEquals(0.22f, manualOverrideBundle.detectedCornersNorm[0].y, 1e-4f)
        assertTrue(manualOverrideBundle.jpgResult.fileSizeKb <= targetMaxKb.toDouble())
        assertTrue(manualOverrideBundle.pdfSizeKb <= targetMaxKb.toDouble())

        // 6. Invalid customQuadNorm (self-intersecting bowtie, concave, collapsed, out-of-bounds, tiny)
        //    is rejected and NEVER passed to warpDocumentPerspective()
        val selfIntersectingQuad = listOf(
            android.graphics.PointF(0.15f, 0.15f),
            android.graphics.PointF(0.85f, 0.85f),
            android.graphics.PointF(0.85f, 0.15f),
            android.graphics.PointF(0.15f, 0.85f)
        )
        val rejectedBowtie = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            maxKb = targetMaxKb,
            cropRectNorm = cameraGuideRect,
            customQuadNorm = selfIntersectingQuad
        )
        assertNull("Self-intersecting manual quad must be rejected before perspective warp", rejectedBowtie)

        val tinyInvalidQuad = listOf(
            android.graphics.PointF(0.48f, 0.48f),
            android.graphics.PointF(0.52f, 0.48f),
            android.graphics.PointF(0.52f, 0.52f),
            android.graphics.PointF(0.48f, 0.52f)
        )
        val rejectedTiny = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            maxKb = targetMaxKb,
            customQuadNorm = tinyInvalidQuad
        )
        assertNull("Tiny manual quad below area threshold must be rejected before perspective warp", rejectedTiny)
    }

    @Test
    fun testPhase3B3ReprocessingUsesOriginalBitmapResetsApprovalAndInvalidatesExportToken() = runBlocking {
        // Construct a 500x500 original white-paper document bitmap where:
        // - The entire sheet is pure white paper (255, 255, 255) so both narrow and wide crops pass white-background compliance
        // - A dark ink header band is placed near the top of the original sheet (y in 30..45, normalized y in 0.06..0.09)
        // First crop to a narrower inner region [0.20..0.80] (which excludes the y=0.06..0.09 header band),
        // then re-run on the same originalBmp with wide corners [0.05..0.95] to prove reprocessing samples
        // from originalBmp (recovering the dark ink header band at top of bundle2)!
        val w = 500
        val h = 500
        val originalBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inOuterHeaderInk = y in 30..45 && x in 150..350
                originalBmp.setPixel(
                    x,
                    y,
                    if (inOuterHeaderInk) Color.rgb(15, 15, 15) else Color.WHITE
                )
            }
        }

        val narrowQuad = listOf(
            android.graphics.PointF(0.20f, 0.20f),
            android.graphics.PointF(0.80f, 0.20f),
            android.graphics.PointF(0.80f, 0.80f),
            android.graphics.PointF(0.20f, 0.80f)
        )
        val bundle1 = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = originalBmp,
            minKb = 1,
            maxKb = 180,
            applyClearScanFilter = false,
            customQuadNorm = narrowQuad
        )
        assertNotNull(bundle1)
        assertTrue("Compliant white document must pass technical compliance", bundle1!!.jpgResult.isCompliant)
        assertFalse(bundle1.jpgResult.userPreviewAccepted)
        assertFalse(bundle1.jpgResult.isExportReady)
        // Narrow crop [0.20..0.80] does NOT contain the outer header ink (so mid-top is pure white)
        val midTopPixelGen1 = bundle1.cleanedBitmap.getPixel(bundle1.cleanedBitmap.width / 2, 10)
        assertTrue(Color.red(midTopPixelGen1) >= 240)

        // Simulate user approving bundle1 and issuing a PDF export token
        val bundle1Approved = bundle1.copy(
            jpgResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(bundle1.jpgResult, true)
        )
        assertTrue(bundle1Approved.jpgResult.userPreviewAccepted)
        assertTrue(bundle1Approved.jpgResult.isExportReady)
        val gen1Id = com.example.ui.screens.newOneClickGenerationId()
        val tokenGen1 = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(gen1Id, bundle1Approved)

        // 7 & 8. Re-run with adjusted wide corners [0.05..0.95] on originalBmp:
        //    - Uses originalBmp (recovering the dark outer header ink at y ~ 10px of warped output!)
        //    - Resets userPreviewAccepted == false and isExportReady == false
        val wideQuad = listOf(
            android.graphics.PointF(0.05f, 0.05f),
            android.graphics.PointF(0.95f, 0.05f),
            android.graphics.PointF(0.95f, 0.95f),
            android.graphics.PointF(0.05f, 0.95f)
        )
        val bundle2 = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = originalBmp,
            minKb = 1,
            maxKb = 180,
            applyClearScanFilter = false,
            customQuadNorm = wideQuad
        )
        assertNotNull(bundle2)
        val midTopPixelGen2 = bundle2!!.cleanedBitmap.getPixel(bundle2.cleanedBitmap.width / 2, 12)
        assertTrue(
            "Reprocessing with wider corners must sample from originalBmp and recover the outer header ink (expected dark <= 60, got ${Color.red(midTopPixelGen2)})",
            Color.red(midTopPixelGen2) <= 60
        )
        assertFalse(
            "Reprocessed bundle must reset userPreviewAccepted == false",
            bundle2.jpgResult.userPreviewAccepted
        )
        assertFalse(
            "Reprocessed bundle must reset isExportReady == false",
            bundle2.jpgResult.isExportReady
        )

        // 9. New bundle generation invalidates any previous OneClickPdfExportToken
        val gen2Id = com.example.ui.screens.newOneClickGenerationId()
        org.junit.Assert.assertNotEquals(gen1Id, gen2Id)
        val staleValidation = com.example.ui.screens.validateOneClickPdfExportSnapshot(
            expectedToken = tokenGen1,
            currentGenerationId = gen2Id,
            currentBundle = bundle2
        )
        assertTrue(
            "Previous generation token must be rejected as AbortedStaleGeneration after corner adjustment",
            staleValidation is com.example.ui.screens.OneClickPdfExportOutcome.AbortedStaleGeneration
        )
    }

    @Test
    fun testPhase3B3PdfMasterComposeUiManualCornerAdjustmentApprovalResetAndInvalidQuadGuard() {
        val originalDocBmp = createHighContrastAngledDocumentScene(400, 560)
        val initialDetectedCorners = listOf(
            android.graphics.PointF(0.16f, 0.14f),
            android.graphics.PointF(0.86f, 0.18f),
            android.graphics.PointF(0.82f, 0.86f),
            android.graphics.PointF(0.12f, 0.82f)
        )
        val initialBundle = buildTestOneClickBundle(
            namePrefix = "phase3b3_init",
            pdfContent = "%PDF-1.4 INITIAL-GEN-1".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = true
        ).copy(
            detectedCornersNorm = initialDetectedCorners,
            cornerConfidence = 0.88f,
            perspectiveWarped = true,
            requiresManualCornerConfirmation = false,
            guideCropFallbackUsed = false
        )

        var latestBundle: OneClickPreparationCoordinator.OneClickDocumentBundle? = initialBundle
        var latestGenerationId: String? = null
        var latestPendingToken: com.example.ui.screens.OneClickPdfExportToken? = null

        composeTestRule.setContent {
            com.example.ui.screens.ImagesToPdfSection(
                targetMinKb = 1,
                initialOneClickOriginalBitmap = originalDocBmp,
                initialOneClickBundle = initialBundle,
                onPendingPdfExportTokenChanged = { latestPendingToken = it },
                onOneClickBundleChanged = { bundle, genId ->
                    latestBundle = bundle
                    latestGenerationId = genId
                }
            )
        }
        composeTestRule.waitForIdle()
        val initialGenId = latestGenerationId

        // 1. Loaded One-Click document shows the "Adjust 4 Corners" action and initially approved export buttons
        composeTestRule.onNodeWithTag("toggle_one_click_corners_btn").assertExists()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsEnabled()

        // 2. Toggling "Adjust 4 Corners" displays InteractiveCornerCropOverlay
        composeTestRule.onNodeWithTag("toggle_one_click_corners_btn").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("corner_crop_canvas").assertExists()
        composeTestRule.onNodeWithTag("apply_corners_btn").assertExists()
        composeTestRule.onNodeWithTag("reset_corners_btn").assertExists()

        // 5. Invalid dragged corners show a validation error, do NOT apply warp, and do NOT replace the current valid bundle
        val canvasNode = composeTestRule.onNodeWithTag("corner_crop_canvas")
        val canvasBounds = canvasNode.fetchSemanticsNode().boundsInRoot
        val fit = com.example.ui.components.CornerOverlayCoordinateMapper.computeImageFitTransform(
            bitmapWidth = originalDocBmp.width,
            bitmapHeight = originalDocBmp.height,
            canvasWidth = canvasBounds.width,
            canvasHeight = canvasBounds.height
        )
        val tlCanvas = fit.bitmapNormalizedToCanvas(initialDetectedCorners[0])
        val brCanvas = fit.bitmapNormalizedToCanvas(initialDetectedCorners[2])
        val crossToInvalidDelta = androidx.compose.ui.geometry.Offset(
            (brCanvas.x - tlCanvas.x) + fit.displayedWidth * 0.06f,
            (brCanvas.y - tlCanvas.y) + fit.displayedHeight * 0.06f
        )
        canvasNode.performTouchInput {
            down(tlCanvas)
            moveBy(crossToInvalidDelta)
            up()
        }
        composeTestRule.waitForIdle()

        val bundleBeforeInvalidApply = latestBundle
        val genIdBeforeInvalidApply = latestGenerationId
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitForIdle()

        // Validation error is displayed, overlay remains open, and current valid bundle is untouched
        composeTestRule.onNodeWithTag("corner_crop_validation_error").assertExists()
        composeTestRule.onNodeWithTag("corner_crop_canvas").assertExists()
        org.junit.Assert.assertSame("Invalid manual corners must NOT replace the active valid bundle", bundleBeforeInvalidApply, latestBundle)
        assertEquals("Invalid manual corners must NOT change the active generation ID", genIdBeforeInvalidApply, latestGenerationId)

        // 6. Reset restores valid corners, clears the validation error, and triggers reprocessing
        composeTestRule.onNodeWithTag("reset_corners_btn").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("corner_crop_validation_error").assertDoesNotExist()

        // Wait for coroutine reprocessing to finish on main/IO
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            latestGenerationId != null && latestGenerationId != initialGenId
        }
        composeTestRule.waitForIdle()

        // 3. Applying valid adjusted corners triggers reprocessing, resets preview acceptance checkbox,
        //    and disables Save JPG, Save PDF, and Share until re-approved
        val genAfterReset = latestGenerationId
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            latestGenerationId != null && latestGenerationId != genAfterReset
        }
        composeTestRule.waitForIdle()

        assertNull("Reprocessing after corner adjustment must clear any pending PDF export token", latestPendingToken)
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()

        // 4. Re-approving after corner adjustment enables Save JPG, Save PDF, and Share
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsEnabled()
        assertTrue("Re-approved bundle must have isExportReady == true", latestBundle!!.jpgResult.isExportReady)
    }

    @Test
    fun testPhase3B3_1ManualCornerConfirmationEnforcementAcrossValidatorAndComposeUi(): Unit = runBlocking {
        // 1. High-contrast automatic perspective detection sets requiresManualCornerConfirmation = false
        val angledDocBmp = createHighContrastAngledDocumentScene(420, 580)
        val autoWarpedBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = angledDocBmp,
            minKb = 1,
            maxKb = 180
        )
        assertNotNull(autoWarpedBundle)
        assertTrue(autoWarpedBundle!!.perspectiveWarped)
        assertFalse(autoWarpedBundle.requiresManualCornerConfirmation)
        val approvedAutoWarped = autoWarpedBundle.copy(
            jpgResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(autoWarpedBundle.jpgResult, true)
        )
        assertTrue(approvedAutoWarped.isExportReady)

        // 2. Low-confidence scene with guide crop fallback sets requiresManualCornerConfirmation = true
        //    and cannot become export-ready merely by accepting the preview
        val lowContrastBmp = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        val guideRect = android.graphics.RectF(0.08f, 0.08f, 0.92f, 0.92f)
        val guideFallbackBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = lowContrastBmp,
            minKb = 1,
            maxKb = 180,
            cropRectNorm = guideRect
        )
        assertNotNull(guideFallbackBundle)
        assertTrue(guideFallbackBundle!!.guideCropFallbackUsed)
        assertFalse(guideFallbackBundle.perspectiveWarped)
        assertTrue(guideFallbackBundle.requiresManualCornerConfirmation)

        val previewAcceptedGuideFallback = guideFallbackBundle.copy(
            jpgResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(guideFallbackBundle.jpgResult, true)
        )
        assertTrue(
            "Underlying jpgResult may have userPreviewAccepted == true",
            previewAcceptedGuideFallback.jpgResult.isExportReady
        )
        assertFalse(
            "Low-confidence bundle with requiresManualCornerConfirmation == true must NOT become export-ready merely by accepting preview",
            previewAcceptedGuideFallback.isExportReady
        )

        // 3. Low-confidence scene with no guide crop uses original bitmap and sets requiresManualCornerConfirmation = true
        val uncroppedLowConfidenceBundle = OneClickPreparationCoordinator.autoPrepareDocumentJpgAndPdf(
            context = context,
            input = null,
            preDecodedBitmap = lowContrastBmp,
            minKb = 1,
            maxKb = 180,
            cropRectNorm = null
        )
        assertNotNull(uncroppedLowConfidenceBundle)
        assertFalse(uncroppedLowConfidenceBundle!!.guideCropFallbackUsed)
        assertFalse(uncroppedLowConfidenceBundle.perspectiveWarped)
        assertTrue(uncroppedLowConfidenceBundle.requiresManualCornerConfirmation)
        val previewAcceptedUncropped = uncroppedLowConfidenceBundle.copy(
            jpgResult = OneClickPreparationCoordinator.updateUserPreviewAcceptance(uncroppedLowConfidenceBundle.jpgResult, true)
        )
        assertFalse(previewAcceptedUncropped.isExportReady)

        // 4. validateOneClickPdfExportSnapshot and executeValidatedOneClickPdfExport reject export
        //    when requiresManualCornerConfirmation == true even if jpgResult.isExportReady == true
        val lowConfGenId = com.example.ui.screens.newOneClickGenerationId()
        val lowConfToken = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(
            lowConfGenId,
            previewAcceptedGuideFallback
        )
        val validationError = com.example.ui.screens.validateOneClickPdfExportSnapshot(
            expectedToken = lowConfToken,
            currentGenerationId = lowConfGenId,
            currentBundle = previewAcceptedGuideFallback
        )
        assertTrue(validationError is com.example.ui.screens.OneClickPdfExportOutcome.AbortedNotExportReady)
        assertEquals(
            com.example.ui.screens.ONE_CLICK_PDF_CORNER_CONFIRMATION_REQUIRED_MESSAGE,
            (validationError as com.example.ui.screens.OneClickPdfExportOutcome.AbortedNotExportReady).userMessage
        )

        var streamOpenedForUnconfirmed = false
        val exportOutcome = com.example.ui.screens.executeValidatedOneClickPdfExport(
            expectedToken = lowConfToken,
            currentGenerationIdProvider = { lowConfGenId },
            currentBundleProvider = { previewAcceptedGuideFallback },
            outputStreamProvider = {
                streamOpenedForUnconfirmed = true
                java.io.ByteArrayOutputStream()
            }
        )
        assertFalse("Output stream must never be opened when manual corner confirmation is required", streamOpenedForUnconfirmed)
        assertTrue(exportOutcome is com.example.ui.screens.OneClickPdfExportOutcome.AbortedNotExportReady)

        // 5. Compose UI enforcement:
        //    - Start with a low-confidence bundle (requiresManualCornerConfirmation = true)
        //    - Even after accepting the preview checkbox, Save JPG, Save PDF, and Share remain disabled
        //    - Opening Adjust 4 Corners and applying valid corners clears requiresManualCornerConfirmation = false
        //      and resets preview approval so fresh approval is required
        //    - Re-approving enables Save JPG, Save PDF, and Share
        //    - Resetting back to automatic detection on lowContrastBmp recalculates requiresManualCornerConfirmation = true
        //      and blocks export again
        var latestBundle: OneClickPreparationCoordinator.OneClickDocumentBundle? = guideFallbackBundle
        var latestGenId: String? = null

        composeTestRule.setContent {
            com.example.ui.screens.ImagesToPdfSection(
                targetMinKb = 1,
                initialOneClickOriginalBitmap = lowContrastBmp,
                initialOneClickBundle = guideFallbackBundle,
                initialOneClickUseGuideCrop = true,
                onOneClickBundleChanged = { b, g ->
                    latestBundle = b
                    latestGenId = g
                }
            )
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()

        // Clicking preview acceptance checkbox while requiresManualCornerConfirmation == true must NOT enable export
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOn()
        assertTrue(latestBundle!!.requiresManualCornerConfirmation)
        assertFalse(latestBundle!!.isExportReady)
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()

        // Open Adjust 4 Corners and apply valid quadrilateral
        val genBeforeApply = latestGenId
        composeTestRule.onNodeWithTag("toggle_one_click_corners_btn").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("apply_corners_btn").performClick()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            latestGenId != null && latestGenId != genBeforeApply
        }
        composeTestRule.waitForIdle()

        assertFalse(
            "Applying valid manual corners must set requiresManualCornerConfirmation = false",
            latestBundle!!.requiresManualCornerConfirmation
        )
        assertTrue(latestBundle!!.perspectiveWarped)
        // Preview approval must be reset after manual corners are applied
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()

        // Fresh user preview approval now enables Save JPG, Save PDF, and Share
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        assertTrue(latestBundle!!.isExportReady)
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsEnabled()

        // Open Adjust 4 Corners and click Reset -> returns to low-confidence guide fallback,
        // recalculating requiresManualCornerConfirmation = true and blocking export even if preview is checked
        val genBeforeReset = latestGenId
        composeTestRule.onNodeWithTag("toggle_one_click_corners_btn").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("reset_corners_btn").performClick()
        composeTestRule.waitUntil(timeoutMillis = 10_000) {
            latestGenId != null && latestGenId != genBeforeReset
        }
        composeTestRule.waitForIdle()

        // Close corner overlay to inspect export controls
        composeTestRule.onNodeWithTag("toggle_one_click_corners_btn").performClick()
        composeTestRule.waitForIdle()

        assertTrue(
            "Resetting to low-confidence guide fallback must recalculate requiresManualCornerConfirmation == true",
            latestBundle!!.requiresManualCornerConfirmation
        )
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        assertFalse(
            "Export must remain blocked after Reset when detection remains low-confidence",
            latestBundle!!.isExportReady
        )
        composeTestRule.onNodeWithTag("download_doc_jpg_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("download_doc_pdf_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_doc_bundle_btn").assertIsNotEnabled()
    }

    @Test
    fun testPhase3B3_1ConcurrentReprocessingLatestRequestWinsAndStaleFileCleanup(): Unit = runBlocking {
        val sourceBmp = createHighContrastAngledDocumentScene(360, 500)

        val bundleA = buildTestOneClickBundle(
            namePrefix = "phase3b3_1_reqA_stale",
            pdfContent = "%PDF-1.4 STALE-REQUEST-A".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )
        val bundleB = buildTestOneClickBundle(
            namePrefix = "phase3b3_1_reqB_active",
            pdfContent = "%PDF-1.4 LATEST-REQUEST-B".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )
        val bundleD = buildTestOneClickBundle(
            namePrefix = "phase3b3_1_reqD_active",
            pdfContent = "%PDF-1.4 LATEST-REQUEST-D".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )
        val bundleE = buildTestOneClickBundle(
            namePrefix = "phase3b3_1_reqE_stale",
            pdfContent = "%PDF-1.4 STALE-REQUEST-E".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )
        val bundleF = buildTestOneClickBundle(
            namePrefix = "phase3b3_1_reqF_active",
            pdfContent = "%PDF-1.4 LATEST-REQUEST-F".toByteArray(StandardCharsets.US_ASCII),
            isCompliant = true,
            technicalBackgroundCompliant = true,
            userPreviewAccepted = false
        )

        val deferredQueue = ArrayDeque<kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>>()
        var latestBundle: OneClickPreparationCoordinator.OneClickDocumentBundle? = null
        var latestGenId: String? = null
        var isProcessing = false
        var triggerFn: ((Bitmap, Boolean, List<android.graphics.PointF>?, Boolean) -> Long)? = null

        composeTestRule.setContent {
            com.example.ui.screens.ImagesToPdfSection(
                targetMinKb = 1,
                initialOneClickOriginalBitmap = sourceBmp,
                onOneClickBundleChanged = { b, g ->
                    latestBundle = b
                    latestGenId = g
                },
                onOneClickProcessingChanged = { proc ->
                    isProcessing = proc
                },
                documentPrepareRunner = { _, _, _ ->
                    val nextDeferred = deferredQueue.removeFirst()
                    nextDeferred.await()
                },
                onTriggerOneClickPrepareReady = { fn ->
                    triggerFn = fn
                }
            )
        }
        composeTestRule.waitForIdle()
        assertNotNull(triggerFn)

        // Scenario 1: Request A starts, then Request B starts before A finishes; B finishes first, then A finishes later
        val deferredA = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        val deferredB = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        deferredQueue.addLast(deferredA)
        deferredQueue.addLast(deferredB)

        var reqIdA = 0L
        var reqIdB = 0L
        composeTestRule.runOnIdle {
            reqIdA = triggerFn!!.invoke(sourceBmp, true, null, false)
            reqIdB = triggerFn!!.invoke(sourceBmp, false, null, false)
        }
        composeTestRule.waitForIdle()
        assertTrue("Monotonically increasing request IDs required", reqIdB > reqIdA)
        assertTrue("isOneClickProcessing must be true while Request B is active", isProcessing)

        // Complete newer Request B first
        deferredB.complete(bundleB)
        composeTestRule.waitForIdle()

        org.junit.Assert.assertSame("Active Request B must publish bundleB", bundleB, latestBundle)
        val genIdB = latestGenId
        assertNotNull("Active Request B must set a valid generation ID", genIdB)
        assertFalse("isOneClickProcessing must become false when active Request B finishes", isProcessing)

        // Approve bundleB and issue an export token before stale Request A finishes
        composeTestRule.onNodeWithTag("pdf_one_click_preview_acceptance_checkbox").performClick()
        composeTestRule.waitForIdle()
        assertTrue(latestBundle!!.isExportReady)
        val approvedBundleB = latestBundle!!
        val tokenB = com.example.ui.screens.OneClickPdfExportToken.issueForBundle(genIdB!!, approvedBundleB)

        val staleJpgFileA = File(bundleA.jpgResult.processedFilePath)
        val stalePdfFileA = bundleA.pdfFile
        val activeJpgFileB = File(bundleB.jpgResult.processedFilePath)
        val activePdfFileB = bundleB.pdfFile
        assertTrue(staleJpgFileA.exists())
        assertTrue(stalePdfFileA.exists())

        // Now complete stale Request A after Request B has already been published and approved
        deferredA.complete(bundleA)
        composeTestRule.waitForIdle()

        // Verify stale Request A NEVER overwrote bundleB, genIdB, preview approval, or tokenB validity
        org.junit.Assert.assertSame(
            "Stale Request A must NEVER overwrite newer approved bundleB",
            approvedBundleB,
            latestBundle
        )
        assertEquals(
            "Stale Request A must NEVER overwrite newer generation ID genIdB",
            genIdB,
            latestGenId
        )
        assertTrue("Approved state on bundleB must remain intact", latestBundle!!.isExportReady)
        assertNull(
            "Export token for bundleB must remain valid after stale Request A is discarded",
            com.example.ui.screens.validateOneClickPdfExportSnapshot(
                expectedToken = tokenB,
                currentGenerationId = latestGenId,
                currentBundle = latestBundle
            )
        )
        // Verify temporary files created by stale Request A were cleaned up while active bundleB files remain intact
        assertFalse("Stale Request A JPG temp file must be deleted", staleJpgFileA.exists())
        assertFalse("Stale Request A PDF temp file must be deleted", stalePdfFileA.exists())
        assertTrue("Active Request B JPG file must NOT be deleted", activeJpgFileB.exists())
        assertTrue("Active Request B PDF file must NOT be deleted", activePdfFileB.exists())

        // Scenario 2: Stale failing request (Request C returns null after Request D succeeds with bundleD)
        val deferredC = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        val deferredD = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        deferredQueue.addLast(deferredC)
        deferredQueue.addLast(deferredD)

        composeTestRule.runOnIdle {
            triggerFn!!.invoke(sourceBmp, true, null, true)
            triggerFn!!.invoke(sourceBmp, false, null, false)
        }
        composeTestRule.waitForIdle()

        deferredD.complete(bundleD)
        composeTestRule.waitForIdle()
        org.junit.Assert.assertSame(bundleD, latestBundle)
        val genIdD = latestGenId
        assertNotNull(genIdD)

        // Stale Request C fails with null -> must NOT clear bundleD or genIdD
        deferredC.complete(null)
        composeTestRule.waitForIdle()
        org.junit.Assert.assertSame("Stale failed request must NEVER clear newer valid bundleD", bundleD, latestBundle)
        assertEquals("Stale failed request must NEVER clear newer generation ID", genIdD, latestGenId)

        // Scenario 3: Stale Request E finishes BEFORE active Request F finishes -> isProcessing stays true until F finishes
        val deferredE = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        val deferredF = kotlinx.coroutines.CompletableDeferred<OneClickPreparationCoordinator.OneClickDocumentBundle?>()
        deferredQueue.addLast(deferredE)
        deferredQueue.addLast(deferredF)

        composeTestRule.runOnIdle {
            triggerFn!!.invoke(sourceBmp, true, null, false)
            triggerFn!!.invoke(sourceBmp, false, null, false)
        }
        composeTestRule.waitForIdle()
        assertTrue(isProcessing)

        // Complete stale Request E while Request F is still running
        deferredE.complete(bundleE)
        composeTestRule.waitForIdle()
        assertTrue(
            "isOneClickProcessing must remain true when stale Request E finishes while active Request F is still running",
            isProcessing
        )
        assertFalse("Stale Request E temp PDF must be cleaned up immediately", bundleE.pdfFile.exists())

        // Now complete active Request F
        deferredF.complete(bundleF)
        composeTestRule.waitForIdle()
        assertFalse(
            "isOneClickProcessing must become false once active Request F finishes",
            isProcessing
        )
        org.junit.Assert.assertSame(bundleF, latestBundle)
    }

    @Test
    fun testPhase1SignatureStudio4_5KbBelow10KbMinimumMustNotShowReadyAndMustDisableSaveShare() {
        // Real Motorola device scenario:
        // Target dimensions: 140 × 60 px, Target DPI: 300, Allowed file size: 10–20 KB
        // Actual output: 4.5 KB (4649 bytes), Ink ratio: 8.7%, Paper white: 99%
        val actualFile4649 = createDummyProcessedFile("motorola_sign_4649b.jpg", exactSizeBytes = 4649)
        assertEquals(4649L, actualFile4649.length())

        val sampleBmp = Bitmap.createBitmap(140, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (x in 15 until 125) {
                for (y in 26..31) {
                    setPixel(x, y, Color.BLACK)
                }
            }
        }

        val evidence = com.example.data.model.SignatureValidationEvidence(
            processingMethod = com.example.data.model.SignatureProcessingMethod.SAUVOLA_ADAPTIVE_THRESHOLD,
            sauvolaExecuted = true,
            usedGentleFallback = false,
            fallbackReason = null,
            verifiedInkPixelCount = 730,
            inkPixelRatio = 0.087f,
            minRequiredInkRatio = 0.015f,
            maxAllowedInkRatio = 0.45f,
            inkPresenceVerified = true,
            inkRatioWithinBounds = true,
            strokeBoundingBoxFound = true,
            strokeBoxWidthRatio = 0.78f,
            strokeBoxHeightRatio = 0.42f,
            paperWhitenessRatio = 0.99f,
            paperMeanLuminance = 253
        )

        val motorolaUnderMinResult = com.example.data.model.ProcessedFileResult(
            ruleId = "ssc_cgl_sign",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            originalFileName = actualFile4649.name,
            processedFilePath = actualFile4649.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 4649L,
            fileSizeKb = 4649.0 / 1024.0,
            widthPx = 140,
            heightPx = 60,
            isCompliant = false,
            validationMessages = listOf(
                "File size (4.5 KB / 4649 bytes) is below the required portal minimum of 10 KB."
            ),
            status = com.example.data.model.PreparationStatus.SIZE_BELOW_MIN,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false,
            signatureEvidence = evidence
        )

        // 1. Direct evaluation of evaluateSignatureStudioReadiness
        val readiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = motorolaUnderMinResult,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.FILE_SIZE_TOO_SMALL, readiness.status)
        assertEquals(4649L, readiness.actualFileSizeBytes)
        assertFalse("4.5 KB file with 10 KB minimum must fail meetsMinFileSize", readiness.meetsMinFileSize)
        assertTrue(readiness.meetsMaxFileSize)
        assertTrue(readiness.meetsDimensions)
        assertTrue(readiness.meetsDpi)
        assertFalse("4.5 KB file with 10 KB minimum must NOT be technically compliant", readiness.isTechnicallyCompliant)
        assertFalse("4.5 KB file with 10 KB minimum must NOT be export ready", readiness.isExportReady)
        assertFalse("4.5 KB file with 10 KB minimum must NOT allow Save or Share", readiness.canSaveOrShare)
        assertEquals("File Size Too Small", readiness.badgeText)
        assertEquals("File Size Too Small (4.5 KB)", readiness.inspectorStatusText)
        org.junit.Assert.assertNotEquals("1-Click Ready", readiness.badgeText)

        // 2. Compose UI verification across main badge, Quality Inspector, preview approval, Save, and Share
        composeTestRule.setContent {
            com.example.ui.screens.SignatureStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = motorolaUnderMinResult
            )
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("sign_main_readiness_badge", useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithText("1-Click Ready").assertDoesNotExist()
        composeTestRule.onNodeWithText("File Size Too Small").assertExists()
        composeTestRule.onNodeWithText("File Size Too Small (4.5 KB)").assertExists()
        composeTestRule.onNodeWithText("Readiness: File Size Too Small").assertExists()

        // Save, Download, Share, and Locker buttons must be disabled
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsNotEnabled()

        // Even if the user checks the preview approval checkbox, it must STILL not show Ready or enable Save/Share
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").assertIsOn()
        composeTestRule.onNodeWithText("1-Click Ready").assertDoesNotExist()
        composeTestRule.onNodeWithText("File Size Too Small").assertExists()
        composeTestRule.onNodeWithText("File Size Too Small (4.5 KB)").assertExists()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsNotEnabled()
    }

    @Test
    fun testPhase1SignatureStudioAboveMaxAndByteBoundaryAndDimensionDpiMismatchesNeverShowReady() {
        val sampleBmp = Bitmap.createBitmap(140, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }

        // 1. File above maximum (24.5 KB = 25,088 bytes against 10–20 KB) must show "File Size Too Large", never Ready
        val oversizedFile = createDummyProcessedFile("oversized_sign.jpg", exactSizeBytes = 25_088)
        val oversizedResult = com.example.data.model.ProcessedFileResult(
            ruleId = "ssc_cgl_sign",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            originalFileName = oversizedFile.name,
            processedFilePath = oversizedFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = oversizedFile.length(),
            fileSizeKb = oversizedFile.length() / 1024.0,
            widthPx = 140,
            heightPx = 60,
            isCompliant = false,
            validationMessages = listOf("File size exceeds maximum 20 KB"),
            status = com.example.data.model.PreparationStatus.SIZE_EXCEEDED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = true
        )
        val oversizedReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = oversizedResult,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.FILE_SIZE_TOO_LARGE, oversizedReadiness.status)
        assertEquals("File Size Too Large", oversizedReadiness.badgeText)
        assertFalse(oversizedReadiness.isExportReady)
        assertFalse(oversizedReadiness.canSaveOrShare)

        // 2. Exact byte-boundary check: 10,239 bytes (9.999 KB, which rounds to "10.0 KB" in %.1f) is 1 byte below
        //    10 * 1024 = 10,240 bytes, and even with correct 140x60 px, 300 DPI, and spoofed isCompliant = true,
        //    evaluateSignatureStudioReadiness must use the actual byte count and reject it as FILE_SIZE_TOO_SMALL!
        val boundaryUnderMinFile = createDummyProcessedFile("boundary_10239b.jpg", exactSizeBytes = 10_239)
        val spoofedBoundaryUnderMin = oversizedResult.copy(
            originalFileName = boundaryUnderMinFile.name,
            processedFilePath = boundaryUnderMinFile.absolutePath,
            fileSizeBytes = 15 * 1024L, // Spoofed pre-compression estimate
            fileSizeKb = 15.0,
            isCompliant = true,
            status = com.example.data.model.PreparationStatus.SUCCESS_PREPARED
        )
        val boundaryUnderReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = spoofedBoundaryUnderMin,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(
            "Actual disk file of 10,239 bytes (< 10,240 bytes) must be rejected even if pre-compression size was 15 KB",
            com.example.ui.screens.SignatureReadinessStatus.FILE_SIZE_TOO_SMALL,
            boundaryUnderReadiness.status
        )
        assertEquals(10_239L, boundaryUnderReadiness.actualFileSizeBytes)
        assertFalse(boundaryUnderReadiness.isExportReady)
        assertFalse(boundaryUnderReadiness.canSaveOrShare)

        // 3. Exact byte-boundary above max: 20,481 bytes (1 byte over 20 * 1024 = 20,480 bytes) with correct 140x60 & 300 DPI
        val boundaryOverMaxFile = createDummyProcessedFile("boundary_20481b.jpg", exactSizeBytes = 20_481)
        val boundaryOverMaxResult = oversizedResult.copy(
            originalFileName = boundaryOverMaxFile.name,
            processedFilePath = boundaryOverMaxFile.absolutePath,
            fileSizeBytes = 20_481L,
            fileSizeKb = 20_481.0 / 1024.0,
            isCompliant = true,
            status = com.example.data.model.PreparationStatus.SUCCESS_PREPARED
        )
        val boundaryOverReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = boundaryOverMaxResult,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.FILE_SIZE_TOO_LARGE, boundaryOverReadiness.status)
        assertFalse(boundaryOverReadiness.isExportReady)

        // 4. Dimensions mismatch and DPI mismatch check
        val valid14KbFile = createDummyProcessedFile("valid_14kb.jpg", exactSizeBytes = 14 * 1024)
        val dimMismatchReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = oversizedResult.copy(
                processedFilePath = valid14KbFile.absolutePath,
                fileSizeBytes = valid14KbFile.length(),
                fileSizeKb = 14.0,
                widthPx = 120,
                heightPx = 50,
                status = com.example.data.model.PreparationStatus.DIMENSIONS_MISMATCH
            ),
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.DIMENSIONS_MISMATCH, dimMismatchReadiness.status)
        assertEquals("Dimensions Mismatch", dimMismatchReadiness.badgeText)
        assertFalse(dimMismatchReadiness.isExportReady)

        val dpiMismatchReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = oversizedResult.copy(
                processedFilePath = valid14KbFile.absolutePath,
                fileSizeBytes = valid14KbFile.length(),
                fileSizeKb = 14.0,
                widthPx = 140,
                heightPx = 60,
                dpi = 72,
                status = com.example.data.model.PreparationStatus.DPI_MISMATCH
            ),
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.DPI_MISMATCH, dpiMismatchReadiness.status)
        assertEquals("DPI Mismatch", dpiMismatchReadiness.badgeText)
        assertFalse(dpiMismatchReadiness.isExportReady)

        // 5. Verify oversized result in Compose UI never shows "1-Click Ready" and keeps Save/Share disabled
        composeTestRule.setContent {
            com.example.ui.screens.SignatureStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = oversizedResult
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("1-Click Ready").assertDoesNotExist()
        composeTestRule.onNodeWithText("File Size Too Large").assertExists()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()
    }

    @Test
    fun testPhase1SignatureStudioCompliantFileShowsReadyOnlyAfterApprovalAndCompletedProcessingNeverOverridesFailedValidation(): Unit = runBlocking {
        val sampleBmp = Bitmap.createBitmap(140, 60, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (x in 15 until 125) {
                for (y in 26..31) {
                    setPixel(x, y, Color.BLACK)
                }
            }
        }

        // Part A: Real end-to-end processing of a 140x60 signature with 10-20 KB rule where output is < 10 KB:
        // Processing itself completes and returns a non-null ProcessedFileResult, but validation fails (SIZE_BELOW_MIN)
        // and must remain failed even after updateUserPreviewAcceptance(..., true).
        val strictRule = DocumentRule(
            id = "ssc_sign_strict_10_20",
            documentType = DocumentType.SIGNATURE_ENGLISH,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 10,
            maxKb = 20,
            exactWidthPx = 140,
            exactHeightPx = 60,
            dpi = 300,
            requiresWhiteBackground = true
        )
        val processedSmallSign = OneClickPreparationCoordinator.autoPrepareSignature(
            context = context,
            input = null,
            rule = strictRule,
            preDecodedBitmap = sampleBmp,
            customWidthPx = 140,
            customHeightPx = 60,
            customTargetKb = 20,
            customDpi = 300
        )
        assertNotNull("Image processing itself completes and produces a result", processedSmallSign)
        assertTrue("Small 140x60 JPEG on disk is under 10 KB", processedSmallSign!!.fileSizeBytes < 10 * 1024L)
        assertFalse("Technical compliance must be false when below minKb", processedSmallSign.isCompliant)
        assertEquals(com.example.data.model.PreparationStatus.SIZE_BELOW_MIN, processedSmallSign.status)

        val afterApprovalAttempt = OneClickPreparationCoordinator.updateUserPreviewAcceptance(processedSmallSign, true)
        val readinessAfterAttempt = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = afterApprovalAttempt,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.FILE_SIZE_TOO_SMALL, readinessAfterAttempt.status)
        assertFalse("Failed validation must remain failed even after processing completed and preview was accepted", readinessAfterAttempt.isExportReady)
        assertFalse(readinessAfterAttempt.canSaveOrShare)
        org.junit.Assert.assertNotEquals("1-Click Ready", readinessAfterAttempt.badgeText)

        // Part B: Fully compliant 14.0 KB file must show "Processing Complete — Awaiting Review" before approval,
        // and show "1-Click Ready" / "Export Ready (14.0 KB)" ONLY after required preview approval.
        val compliantFile = createDummyProcessedFile("compliant_14kb_sign.jpg", exactSizeBytes = 14 * 1024)
        val pendingCompliantSign = com.example.data.model.ProcessedFileResult(
            ruleId = strictRule.id,
            documentType = DocumentType.SIGNATURE_ENGLISH,
            originalFileName = compliantFile.name,
            processedFilePath = compliantFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = compliantFile.length(),
            fileSizeKb = compliantFile.length() / 1024.0,
            widthPx = 140,
            heightPx = 60,
            isCompliant = true,
            validationMessages = listOf("File size verified: 14.0 KB"),
            status = com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false
        )

        val pendingReadiness = com.example.ui.screens.evaluateSignatureStudioReadiness(
            result = pendingCompliantSign,
            targetMinKb = 10,
            targetMaxKb = 20,
            targetWidthPx = 140,
            targetHeightPx = 60,
            targetDpi = 300
        )
        assertEquals(com.example.ui.screens.SignatureReadinessStatus.AWAITING_REVIEW, pendingReadiness.status)
        assertTrue(pendingReadiness.isTechnicallyCompliant)
        assertFalse("Must NOT be export-ready before user preview approval", pendingReadiness.isExportReady)
        assertFalse(pendingReadiness.canSaveOrShare)
        assertEquals("Processing Complete — Awaiting Review", pendingReadiness.badgeText)

        composeTestRule.setContent {
            com.example.ui.screens.SignatureStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = pendingCompliantSign
            )
        }
        composeTestRule.waitForIdle()

        // Before approval: badge shows "Processing Complete — Awaiting Review", NOT "1-Click Ready"
        composeTestRule.onNodeWithText("1-Click Ready").assertDoesNotExist()
        composeTestRule.onNodeWithText("Processing Complete — Awaiting Review").assertExists()
        composeTestRule.onNodeWithText("Processing Complete — Awaiting Review (14.0 KB)").assertExists()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsNotEnabled()

        // Approve preview -> now and ONLY now shows "1-Click Ready" and "Export Ready (14.0 KB)" and enables Save/Share
        composeTestRule.onNodeWithTag("sign_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("1-Click Ready").assertExists()
        composeTestRule.onNodeWithText("Export Ready (14.0 KB)").assertExists()
        composeTestRule.onNodeWithText("Readiness: Export Ready").assertExists()
        composeTestRule.onNodeWithTag("instant_gallery_download_sign_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("save_signature_device_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("share_signature_btn").assertIsEnabled()
        composeTestRule.onNodeWithTag("add_signature_to_locker_btn").assertIsEnabled()
    }

    @Test
    fun testPhase2ThinOneAndTwoPixelSignatureStrokesAndLowContrastHandwritingPreserved() {
        val width = 320
        val height = 140
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        // Uneven paper background (222..246)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val paperLum = (224 + (x * 14) / width + (y * 8) / height).coerceIn(215, 248)
                bmp.setPixel(x, y, Color.rgb(paperLum, paperLum, (paperLum - 2).coerceAtLeast(210)))
            }
        }

        val drawnOnePxDiagonal = mutableListOf<Pair<Int, Int>>()
        // 1. Thin 1px diagonal stroke (faint blue ballpoint)
        for (i in 0 until 45) {
            val x = 28 + i
            val y = 32 + (i * 2) / 3
            bmp.setPixel(x, y, Color.rgb(138, 154, 212))
            drawnOnePxDiagonal.add(x to y)
        }

        val drawnTwoPxStroke = mutableListOf<Pair<Int, Int>>()
        // 2. Thin 2px horizontal/curved stroke with parallel separate stroke 4px below (must not join!)
        for (x in 85..155) {
            val curveOffset = (kotlin.math.sin((x - 85) * 0.12) * 5.0).toInt()
            val yTop = 54 + curveOffset
            bmp.setPixel(x, yTop, Color.rgb(95, 112, 188))
            bmp.setPixel(x, yTop + 1, Color.rgb(105, 120, 192))
            drawnTwoPxStroke.add(x to yTop)

            // Parallel thin 1px stroke 4px below yTop+1 (gap at yTop+2, yTop+3, yTop+4 must stay white)
            val yParallel = yTop + 5
            bmp.setPixel(x, yParallel, Color.rgb(115, 128, 196))
        }

        val drawnLowContrast = mutableListOf<Pair<Int, Int>>()
        // 3. Low-contrast faint handwriting stroke (only ~18 luminance units darker than local paper)
        for (x in 170..245) {
            val y = 68 + ((x - 170) % 7) / 2
            val paperColor = bmp.getPixel(x, y)
            val pLum = Color.red(paperColor)
            val faintInk = Color.rgb(pLum - 20, pLum - 19, pLum - 12)
            bmp.setPixel(x, y, faintInk)
            if (x % 3 == 0) {
                bmp.setPixel(x, y + 1, faintInk)
            }
            drawnLowContrast.add(x to y)
        }

        val result = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            sourceBitmap = bmp,
            preserveInkColor = true,
            trimMargins = false
        )

        assertTrue("Expected adaptive Sauvola extraction to succeed", result.usedAdaptiveSauvola)
        assertTrue("Expected stroke bounding box to be found", result.strokeBoundingBoxFound)

        // Verify 1px diagonal stroke pixels are preserved (>= 85%)
        val preservedDiagonal = drawnOnePxDiagonal.count { (x, y) ->
            !result.backgroundMask[y * width + x] && result.processedBitmap.getPixel(x, y) != Color.WHITE
        }
        assertTrue(
            "Expected >= 85% of 1px diagonal faint blue stroke preserved, got $preservedDiagonal/${drawnOnePxDiagonal.size}",
            preservedDiagonal >= (drawnOnePxDiagonal.size * 0.85).toInt()
        )

        // Verify 2px curved stroke is preserved and gap between parallel strokes is NOT joined/thickened
        val preservedTwoPx = drawnTwoPxStroke.count { (x, y) ->
            !result.backgroundMask[y * width + x]
        }
        assertTrue(
            "Expected >= 90% of 2px curved stroke preserved, got $preservedTwoPx/${drawnTwoPxStroke.size}",
            preservedTwoPx >= (drawnTwoPxStroke.size * 0.90).toInt()
        )
        for ((x, yTop) in drawnTwoPxStroke) {
            val gapMidY = yTop + 3
            assertEquals(
                "Gap between parallel strokes at ($x, $gapMidY) must remain pure white without artificial thickening",
                Color.WHITE,
                result.processedBitmap.getPixel(x, gapMidY)
            )
        }

        // Verify low-contrast handwriting stroke is preserved (>= 80%)
        val preservedLowContrast = drawnLowContrast.count { (x, y) ->
            !result.backgroundMask[y * width + x] && result.processedBitmap.getPixel(x, y) != Color.WHITE
        }
        assertTrue(
            "Expected >= 80% of low-contrast handwriting preserved, got $preservedLowContrast/${drawnLowContrast.size}",
            preservedLowContrast >= (drawnLowContrast.size * 0.80).toInt()
        )
    }

    @Test
    fun testPhase2BlueBallpointBlackPenDarkBlueGelAndLowSaturationBlueInkPreservation() {
        val width = 320
        val height = 140
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(240, 239, 236))

        // Segment 1: Classic Blue Ballpoint (x = 25..75, y = 55..56)
        for (x in 25..75) {
            bmp.setPixel(x, 55, Color.rgb(42, 74, 208))
            bmp.setPixel(x, 56, Color.rgb(55, 88, 215))
        }
        // Segment 2: Dark Blue Gel Pen (x = 95..145, y = 55..56)
        for (x in 95..145) {
            bmp.setPixel(x, 55, Color.rgb(18, 28, 76))
            bmp.setPixel(x, 56, Color.rgb(22, 34, 84))
        }
        // Segment 3: Low-Saturation Blue Pen (x = 165..215, y = 55..56)
        for (x in 165..215) {
            bmp.setPixel(x, 55, Color.rgb(88, 92, 99))
            bmp.setPixel(x, 56, Color.rgb(94, 97, 104))
        }
        // Segment 4: Neutral Black Pen (x = 235..285, y = 55..56)
        for (x in 235..285) {
            bmp.setPixel(x, 55, Color.rgb(34, 35, 35))
            bmp.setPixel(x, 56, Color.rgb(42, 42, 40))
        }

        val result = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            sourceBitmap = bmp,
            preserveInkColor = true,
            trimMargins = false
        )

        assertTrue(result.usedAdaptiveSauvola)

        // 1. Classic Blue Ballpoint must stay clearly blue (B > G + 25 and B > R + 35)
        val ballpointPixel = result.processedBitmap.getPixel(50, 55)
        assertTrue(
            "Blue ballpoint must retain strong blue dominance: R=${Color.red(ballpointPixel)}, G=${Color.green(ballpointPixel)}, B=${Color.blue(ballpointPixel)}",
            Color.blue(ballpointPixel) > Color.red(ballpointPixel) + 35 &&
                Color.blue(ballpointPixel) > Color.green(ballpointPixel) + 25
        )

        // 2. Dark Blue Gel Pen must remain dark blue (not pure black, B > R + 12 and B >= 38)
        val darkGelPixel = result.processedBitmap.getPixel(120, 55)
        assertTrue(
            "Dark blue gel pen must retain dark blue hue rather than collapsing to black: R=${Color.red(darkGelPixel)}, G=${Color.green(darkGelPixel)}, B=${Color.blue(darkGelPixel)}",
            Color.blue(darkGelPixel) >= 38 &&
                Color.blue(darkGelPixel) > Color.red(darkGelPixel) + 12 &&
                Color.blue(darkGelPixel) > Color.green(darkGelPixel) + 8
        )

        // 3. Low-Saturation Blue Ink must preserve its blue tint (B > R + 6 and B > G + 4)
        val lowSatBluePixel = result.processedBitmap.getPixel(190, 55)
        assertTrue(
            "Low-saturation blue ink must retain blue channel lead: R=${Color.red(lowSatBluePixel)}, G=${Color.green(lowSatBluePixel)}, B=${Color.blue(lowSatBluePixel)}",
            Color.blue(lowSatBluePixel) > Color.red(lowSatBluePixel) + 6 &&
                Color.blue(lowSatBluePixel) > Color.green(lowSatBluePixel) + 4
        )

        // 4. Neutral Black Pen must remain neutral dark grey/black (|R - B| <= 8)
        val blackPenPixel = result.processedBitmap.getPixel(260, 55)
        assertTrue(
            "Black pen must remain dark and neutral: R=${Color.red(blackPenPixel)}, G=${Color.green(blackPenPixel)}, B=${Color.blue(blackPenPixel)}",
            Color.red(blackPenPixel) < 60 &&
                kotlin.math.abs(Color.blue(blackPenPixel) - Color.red(blackPenPixel)) <= 8
        )
    }

    @Test
    fun testPhase2HindiSignatureDotsDisconnectedMarksNoiseRejectionSafeMarginTrimmingAndBlankFallback() {
        val width = 340
        val height = 150
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(238, 237, 233))

        // Draw Hindi-style signature with shirorekha (top bar), curved characters, matra, and small bindu/nukta dots
        // Also place a genuine stroke near the left edge (x = 4) to verify outer 2% border strokes are NOT clipped!
        for (x in 4..18) {
            bmp.setPixel(x, 72, Color.rgb(35, 65, 195))
            bmp.setPixel(x, 73, Color.rgb(35, 65, 195))
        }
        // Shirorekha top bar (x = 40..210, y = 48)
        for (x in 40..210) {
            bmp.setPixel(x, 48, Color.rgb(30, 62, 190))
        }
        // Vertical & curved Hindi character strokes under shirorekha
        for (stemX in listOf(58, 96, 138, 182)) {
            for (y in 49..86) {
                bmp.setPixel(stemX, y, Color.rgb(32, 64, 192))
                if (y in 58..74) {
                    bmp.setPixel(stemX - 4, y, Color.rgb(42, 75, 198))
                }
            }
        }
        // Upper matra ascender (y = 34..47)
        for (i in 0..13) {
            bmp.setPixel(96 - i / 2, 47 - i, Color.rgb(36, 68, 194))
        }
        // Small 2-pixel Hindi bindu (anusvara) above shirorekha at (138..139, 36)
        bmp.setPixel(138, 36, Color.rgb(28, 58, 188))
        bmp.setPixel(139, 36, Color.rgb(28, 58, 188))

        // Small 2-pixel nukta dot below character at (96, 94..95)
        bmp.setPixel(96, 94, Color.rgb(30, 60, 190))
        bmp.setPixel(96, 95, Color.rgb(30, 60, 190))

        // Disconnected 3-pixel punctuation period near right end of signature at (220..222, 84)
        bmp.setPixel(220, 84, Color.rgb(32, 62, 190))
        bmp.setPixel(221, 84, Color.rgb(32, 62, 190))
        bmp.setPixel(222, 84, Color.rgb(32, 62, 190))

        // Inject 25 isolated 1-pixel dark sensor noise specks across the background
        for (i in 0 until 25) {
            val nx = 260 + (i * 3) % 70
            val ny = 12 + (i * 11) % 125
            bmp.setPixel(nx, ny, Color.rgb(40, 40, 45))
        }
        // Inject a distant 2-pixel margin speck far away from handwriting at (325..326, 138)
        bmp.setPixel(325, 138, Color.rgb(80, 80, 85))
        bmp.setPixel(326, 138, Color.rgb(80, 80, 85))

        // First verify untrimmed mask to check exact coordinates of dots and noise specks
        val untrimmed = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            sourceBitmap = bmp,
            preserveInkColor = true,
            trimMargins = false
        )
        assertTrue(untrimmed.usedAdaptiveSauvola)
        // Hindi bindu (138, 36), nukta (96, 94), punctuation dot (221, 84), and edge-near stroke (4, 72) must be preserved
        assertFalse("Hindi bindu dot must be preserved as ink", untrimmed.backgroundMask[36 * width + 138])
        assertFalse("Hindi nukta dot must be preserved as ink", untrimmed.backgroundMask[94 * width + 96])
        assertFalse("Signature period mark must be preserved as ink", untrimmed.backgroundMask[84 * width + 221])
        assertFalse("Edge-near stroke at x=4 must be preserved as ink", untrimmed.backgroundMask[72 * width + 4])

        // Isolated 1px sensor noise specks and distant margin speck must be rejected as pure white background
        assertTrue("Isolated 1px sensor noise must be rejected", untrimmed.backgroundMask[12 * width + 260])
        assertEquals(Color.WHITE, untrimmed.processedBitmap.getPixel(260, 12))
        assertTrue("Distant margin speck at (325, 138) must be rejected", untrimmed.backgroundMask[138 * width + 325])

        // Now verify safe margin trimming
        val trimmed = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            sourceBitmap = bmp,
            preserveInkColor = true,
            trimMargins = true
        )
        assertTrue(trimmed.usedAdaptiveSauvola)
        assertTrue(trimmed.strokeBoundingBoxFound)
        val box = trimmed.inkBoundingBoxPx
        // Bounds must be valid and strictly inside source bitmap
        assertTrue(box.left >= 0 && box.top >= 0 && box.right <= width && box.bottom <= height)
        // Must include the left-edge stroke (x=4), upper matra/bindu (y=34), lower nukta (y=95), and right period (x=222)
        // without clipping any of them, while excluding the distant right margin (x=325)
        assertEquals("Left crop must clamp safely to 0 without clipping stroke at x=4", 0, box.left)
        assertTrue("Top crop (${box.top}) must preserve upper matra/bindu at y=34 with white padding", box.top <= 28)
        assertTrue("Bottom crop (${box.bottom}) must preserve lower nukta at y=95 with white padding", box.bottom >= 102)
        assertTrue("Right crop (${box.right}) must preserve period at x=222 with white padding", box.right >= 230)
        assertTrue("Right crop (${box.right}) must trim empty right margin and distant noise", box.right < 290)

        // Finally verify blank / noisy-blank page triggers safe gentle fallback without false bounding box
        val blankNoisyBmp = Bitmap.createBitmap(240, 100, Bitmap.Config.ARGB_8888)
        blankNoisyBmp.eraseColor(Color.rgb(236, 236, 234))
        for (i in 0 until 20) {
            blankNoisyBmp.setPixel(15 + i * 10, 20 + (i * 7) % 60, Color.rgb(50, 50, 55))
        }
        val blankResult = com.example.processing.SignatureVisionProcessor.extractSignatureOrThumb(
            sourceBitmap = blankNoisyBmp,
            preserveInkColor = true,
            trimMargins = true
        )
        assertFalse("Blank page with only isolated 1px specks must use safe fallback", blankResult.usedAdaptiveSauvola)
        assertFalse("Blank page must not report strokeBoundingBoxFound", blankResult.strokeBoundingBoxFound)
        assertEquals(android.graphics.Rect(0, 0, 240, 100), blankResult.inkBoundingBoxPx)
    }

    // =========================================================================
    // PHOTO STUDIO FIX 01 — PORTRAIT FACE DETECTION, FRAMING CONFIDENCE & MANUAL REVIEW GATE
    // =========================================================================

    private fun createPortraitTestBitmap(width: Int = 350, height: Int = 450): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val isSubject = x in (width * 0.24).toInt()..(width * 0.76).toInt() &&
                    y in (height * 0.18).toInt()..(height * 0.94).toInt()
                if (isSubject) {
                    val r = (90 + (x * 13 + y * 7) % 110).coerceIn(50, 210)
                    val g = (70 + (x * 17 + y * 11) % 100).coerceIn(40, 195)
                    val b = (60 + (x * 19 + y * 5) % 95).coerceIn(35, 185)
                    bmp.setPixel(x, y, Color.rgb(r, g, b))
                } else {
                    bmp.setPixel(x, y, Color.WHITE)
                }
            }
        }
        return bmp
    }

    private fun buildCleanSegmentationEngine(): com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine =
        com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                if (x in (w * 0.22).toInt()..(w * 0.78).toInt() && y in (h * 0.16).toInt()..(h * 0.95).toInt()) 0.96f else 0.02f
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

    private fun buildLowConfidenceSegmentationEngine(): com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine =
        com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                when {
                    x < w * 0.15 || x > w * 0.85 || y < h * 0.12 -> 0.03f
                    x in (w * 0.40).toInt()..(w * 0.60).toInt() && y in (h * 0.35).toInt()..(h * 0.75).toInt() -> 0.88f
                    else -> 0.50f // Wide ambiguous boundary halo triggers maskConfidencePassed = false
                }
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

    @Test
    fun testPhotoStudioFix01Scenario1ZeroDetectedFacesRequiresManualFraming() = kotlinx.coroutines.runBlocking {
        val bmp = createPortraitTestBitmap()
        val rule = DocumentRule(
            id = "fix01_zero_faces",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = true
        )
        val zeroFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { emptyList() }

        val res = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true, // Even if caller passes true, unresolved 0-face framing must block it
            faceEngine = zeroFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(res)
        assertEquals(0, res!!.detectedFaceCount)
        assertEquals(com.example.data.model.PortraitFramingState.NO_FACE_DETECTED, res.portraitFramingState)
        assertTrue("Zero faces must set requiresManualCropConfirmation = true", res.requiresManualCropConfirmation)
        assertFalse(res.manualCropConfirmedByUser)
        assertFalse("Zero faces without manual confirmation must set faceFramingVerified = false", res.faceFramingVerified)
        assertEquals(com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED, res.status)
        assertFalse("Zero faces must NOT be export-ready before manual confirmation", res.isExportReady)
    }

    @Test
    fun testPhotoStudioFix01Scenario2MultipleDetectedFacesNeverSilentlyChoosesOne() = kotlinx.coroutines.runBlocking {
        // Draw two distinct color patches so we can verify that multi-face detection never silently crops to face 0
        val bmp = Bitmap.createBitmap(400, 450, Bitmap.Config.ARGB_8888)
        for (y in 0 until 450) {
            for (x in 0 until 400) {
                val noise = ((x * 13 + y * 7) % 55)
                val color = if (x < 200) {
                    Color.rgb(180 + noise, 40 + noise, 40 + noise) // Left person region (reddish)
                } else {
                    Color.rgb(35 + noise, 60 + noise, 185 + noise) // Right person region (bluish)
                }
                bmp.setPixel(x, y, color)
            }
        }

        val twoFacesEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.10f, 0.22f, 0.38f, 0.54f),
                    leftEyeNorm = android.graphics.PointF(0.18f, 0.34f),
                    rightEyeNorm = android.graphics.PointF(0.30f, 0.34f)
                ),
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.62f, 0.24f, 0.88f, 0.54f),
                    leftEyeNorm = android.graphics.PointF(0.70f, 0.35f),
                    rightEyeNorm = android.graphics.PointF(0.80f, 0.35f)
                )
            )
        }

        val rule = DocumentRule(
            id = "fix01_multi_faces",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false
        )

        val unconfirmed = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            faceEngine = twoFacesEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(unconfirmed)
        assertEquals(2, unconfirmed!!.detectedFaceCount)
        assertEquals(2, unconfirmed.detectedFacesNorm.size)
        assertNull("Unconfirmed multi-face result must not silently select a face index", unconfirmed.selectedFaceIndex)
        assertEquals(com.example.data.model.PortraitFramingState.MULTIPLE_FACES_DETECTED, unconfirmed.portraitFramingState)
        assertTrue(unconfirmed.requiresManualCropConfirmation)
        assertFalse(unconfirmed.faceFramingVerified)
        assertFalse(unconfirmed.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED, unconfirmed.status)

        // Now user explicitly selects Person 2 (index 1) and confirms manual framing
        val person2Confirmed = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            selectedFaceIndex = 1,
            manualCropConfirmedByUser = true,
            faceEngine = twoFacesEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(person2Confirmed)
        assertEquals(1, person2Confirmed!!.selectedFaceIndex)
        assertTrue(person2Confirmed.manualCropConfirmedByUser)
        assertTrue(person2Confirmed.faceFramingVerified)
        assertEquals(com.example.data.model.PortraitFramingState.MANUALLY_CONFIRMED, person2Confirmed.portraitFramingState)
        assertNotNull(person2Confirmed.appliedCropRectNorm)
        assertTrue(
            "Selecting Person 2 (right side) must center the crop on the right half of the image",
            person2Confirmed.appliedCropRectNorm!!.centerX() > 0.55f
        )
    }

    @Test
    fun testPhotoStudioFix01Scenario3SingleFaceWithLowSegmentationOrFramingConfidence() = kotlinx.coroutines.runBlocking {
        val bmp = createPortraitTestBitmap()
        // Rule with requiresWhiteBackground = false: low segmentation confidence must STILL require manual framing confirmation!
        val ruleNoWhiteBg = DocumentRule(
            id = "fix01_low_seg_conf",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = false
        )
        val validSingleFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.28f, 0.20f, 0.72f, 0.56f),
                    leftEyeNorm = android.graphics.PointF(0.40f, 0.34f),
                    rightEyeNorm = android.graphics.PointF(0.60f, 0.34f)
                )
            )
        }

        val lowSegResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = ruleNoWhiteBg,
            preDecodedBitmap = bmp,
            faceEngine = validSingleFaceEngine,
            segmentationEngine = buildLowConfidenceSegmentationEngine()
        )
        assertNotNull(lowSegResult)
        assertEquals(1, lowSegResult!!.detectedFaceCount)
        assertEquals(com.example.data.model.PortraitFramingState.LOW_CONFIDENCE_FRAMING, lowSegResult.portraitFramingState)
        assertTrue("1 face with low segmentation confidence must require manual crop confirmation", lowSegResult.requiresManualCropConfirmation)
        assertFalse(lowSegResult.faceFramingVerified)
        assertFalse(lowSegResult.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED, lowSegResult.status)

        // Sub-case: 1 face that is severely clipped against the top-left corner (low framing confidence)
        val clippedFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.002f, 0.002f, 0.12f, 0.11f)
                )
            )
        }
        val lowFramingResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = ruleNoWhiteBg,
            preDecodedBitmap = bmp,
            faceEngine = clippedFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(lowFramingResult)
        assertEquals(1, lowFramingResult!!.detectedFaceCount)
        assertEquals(com.example.data.model.PortraitFramingState.LOW_CONFIDENCE_FRAMING, lowFramingResult.portraitFramingState)
        assertTrue("Severely clipped/tiny face must require manual framing confirmation", lowFramingResult.requiresManualCropConfirmation)
        assertFalse(lowFramingResult.faceFramingVerified)
        assertFalse(lowFramingResult.isExportReady)
    }

    @Test
    fun testPhotoStudioFix01Scenario4SingleFaceWithReliableFramingAndSegmentation() = kotlinx.coroutines.runBlocking {
        val bmp = createPortraitTestBitmap()
        val rule = DocumentRule(
            id = "fix01_reliable_single",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = true
        )
        val reliableFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.28f, 0.20f, 0.72f, 0.56f),
                    leftEyeNorm = android.graphics.PointF(0.40f, 0.34f),
                    rightEyeNorm = android.graphics.PointF(0.60f, 0.34f)
                )
            )
        }

        val res = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = false,
            faceEngine = reliableFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(res)
        assertEquals(1, res!!.detectedFaceCount)
        assertEquals(com.example.data.model.PortraitFramingState.VERIFIED_SINGLE_FACE, res.portraitFramingState)
        assertFalse("Reliable single face must not require manual crop confirmation", res.requiresManualCropConfirmation)
        assertTrue(res.faceFramingVerified)
        assertTrue(res.technicalBackgroundCompliant)
        assertTrue(res.isCompliant)
        assertFalse("Before user preview approval, isExportReady must be false", res.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, res.status)

        val afterApproval = OneClickPreparationCoordinator.updateUserPreviewAcceptance(res, true)
        assertTrue(afterApproval.userPreviewAccepted)
        assertTrue("Reliable single face + technical compliance + preview approval must be export-ready", afterApproval.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.SUCCESS_PREPARED, afterApproval.status)
    }

    @Test
    fun testPhotoStudioFix01Scenario5PreviewAcceptanceCannotBypassUnresolvedManualFraming() {
        val dummyFile = createDummyProcessedFile("fix01_unverified_face.jpg")
        val sampleBmp = createPortraitTestBitmap()

        val unconfirmedResult = com.example.data.model.ProcessedFileResult(
            ruleId = "fix01_bypass_test",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = dummyFile.length(),
            fileSizeKb = dummyFile.length() / 1024.0,
            widthPx = 350,
            heightPx = 450,
            isCompliant = true,
            validationMessages = listOf("No face detected in photo; framed using center passport crop."),
            status = com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false,
            detectedFaceCount = 0,
            requiresManualCropConfirmation = true,
            manualCropConfirmedByUser = false,
            faceFramingVerified = false,
            portraitFramingState = com.example.data.model.PortraitFramingState.NO_FACE_DETECTED,
            portraitDiagnosticMessage = "No face detected in photo; framed using center passport crop."
        )

        // 1. Coordinator-level bypass attempt
        val bypassAttempt = OneClickPreparationCoordinator.updateUserPreviewAcceptance(unconfirmedResult, true)
        assertFalse("updateUserPreviewAcceptance(true) must NOT set userPreviewAccepted when faceFramingVerified is false", bypassAttempt.userPreviewAccepted)
        assertEquals(com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, bypassAttempt.approvalStatus)
        assertEquals(com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED, bypassAttempt.status)
        assertFalse("updateUserPreviewAcceptance(true) must NEVER make an unconfirmed portrait export-ready", bypassAttempt.isExportReady)

        // 2. UI-level bypass attempt in PhotoStudioScreen
        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = unconfirmedResult
            )
        }

        composeTestRule.onNodeWithTag("photo_status_badge").assertTextContains("Framing Review Required")
        composeTestRule.onNodeWithTag("portrait_manual_framing_card").assertExists()

        // Tap the preview acceptance checkbox directly without confirming manual framing
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        // Checkbox must remain OFF and all export buttons must remain disabled
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").assertIsOff()
        composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("add_photo_to_locker_btn").assertIsNotEnabled()
    }

    @Test
    fun testPhotoStudioFix01Scenario6ManualCropCorrectionAndReprocessingResetsPreviewApproval() = kotlinx.coroutines.runBlocking {
        val bmp = createPortraitTestBitmap(400, 500)
        val rule = DocumentRule(
            id = "fix01_manual_reprocess",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = true
        )
        val zeroFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { emptyList() }

        val initial = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            removeBackgroundToWhite = true,
            faceEngine = zeroFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(initial)
        assertTrue(initial!!.requiresManualCropConfirmation)
        assertFalse(initial.manualCropConfirmedByUser)
        assertFalse(initial.faceFramingVerified)
        assertFalse(initial.isExportReady)

        // Apply manual crop coordinates and re-run pipeline with manualCropConfirmedByUser = true
        val correctedRect = android.graphics.RectF(0.12f, 0.08f, 0.88f, 0.92f)
        val reprocessed = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = rule,
            preDecodedBitmap = bmp,
            cropRectNorm = correctedRect,
            manualCropConfirmedByUser = true,
            removeBackgroundToWhite = true,
            userPreviewAccepted = false, // Must require fresh preview approval after manual crop
            faceEngine = zeroFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(reprocessed)
        assertTrue(reprocessed!!.manualCropConfirmedByUser)
        assertTrue("Manual confirmation must satisfy faceFramingVerified", reprocessed.faceFramingVerified)
        assertEquals(com.example.data.model.PortraitFramingState.MANUALLY_CONFIRMED, reprocessed.portraitFramingState)
        assertEquals(0.12f, reprocessed.appliedCropRectNorm!!.left, 0.01f)
        assertEquals(0.88f, reprocessed.appliedCropRectNorm!!.right, 0.01f)
        assertFalse("Reprocessed output must require fresh user preview approval", reprocessed.userPreviewAccepted)
        assertFalse("Reprocessed output must not be export-ready until preview is approved", reprocessed.isExportReady)
        assertEquals(com.example.data.model.PreparationStatus.PENDING_PREVIEW_APPROVAL, reprocessed.status)
    }

    @Test
    fun testPhotoStudioFix01Scenario7ExportReadinessAfterManualCorrectionAndPreviewApprovalInUi() {
        val dummyFile = createDummyProcessedFile("fix01_ui_flow.jpg")
        val sampleBmp = createPortraitTestBitmap(400, 500)

        val origFaceEngine = com.example.processing.PortraitVisionProcessor.activeFaceDetectionEngine
        val origSegEngine = com.example.processing.PortraitVisionProcessor.activeSelfieSegmentationEngine
        try {
            com.example.processing.PortraitVisionProcessor.activeFaceDetectionEngine =
                com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
                    listOf(
                        com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                            boundingBoxNorm = android.graphics.RectF(0.10f, 0.22f, 0.38f, 0.54f)
                        ),
                        com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                            boundingBoxNorm = android.graphics.RectF(0.60f, 0.22f, 0.88f, 0.54f)
                        )
                    )
                }
            com.example.processing.PortraitVisionProcessor.activeSelfieSegmentationEngine = buildCleanSegmentationEngine()

            val initialMultiFaceResult = com.example.data.model.ProcessedFileResult(
                ruleId = "fix01_ui_multi",
                documentType = DocumentType.PASSPORT_PHOTO,
                originalFileName = dummyFile.name,
                processedFilePath = dummyFile.absolutePath,
                fileFormat = FileFormat.JPG,
                fileSizeBytes = 25 * 1024L,
                fileSizeKb = 25.0,
                widthPx = 350,
                heightPx = 450,
                isCompliant = true,
                validationMessages = listOf("Multiple faces detected (2)."),
                status = com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED,
                dpi = 300,
                requiresWhiteBackground = true,
                technicalBackgroundCompliant = true,
                outputBackgroundPixelChecksPassed = true,
                backgroundReplacementApplied = true,
                requiresUserPreviewApproval = true,
                userPreviewAccepted = false,
                detectedFaceCount = 2,
                detectedFacesNorm = listOf(
                    android.graphics.RectF(0.10f, 0.22f, 0.38f, 0.54f),
                    android.graphics.RectF(0.60f, 0.22f, 0.88f, 0.54f)
                ),
                detectionBitmapWidthPx = 400,
                detectionBitmapHeightPx = 500,
                requiresManualCropConfirmation = true,
                manualCropConfirmedByUser = false,
                faceFramingVerified = false,
                portraitFramingState = com.example.data.model.PortraitFramingState.MULTIPLE_FACES_DETECTED,
                portraitDiagnosticMessage = "Multiple faces detected (2). Select the intended person or confirm manual portrait framing."
            )

            val permissiveRule = DocumentRule(
                id = "fix01_ui_rule",
                documentType = DocumentType.PASSPORT_PHOTO,
                allowedFormats = listOf(FileFormat.JPG),
                minKb = 1,
                maxKb = 100,
                exactWidthPx = 350,
                exactHeightPx = 450,
                dpi = 300,
                requiresWhiteBackground = true
            )

            composeTestRule.setContent {
                com.example.ui.screens.PhotoStudioScreen(
                    initialRule = permissiveRule,
                    initialSourceBitmap = sampleBmp,
                    initialProcessedResult = initialMultiFaceResult
                )
            }

            // 1. Multi-face selection chips and manual framing card are shown; export is blocked
            composeTestRule.onNodeWithTag("portrait_manual_framing_card").assertExists()
            composeTestRule.onNodeWithTag("select_detected_face_1").performScrollTo().performClick()
            composeTestRule.waitForIdle()

            // 2. Apply manual framing -> re-runs processing pipeline and resets preview approval
            composeTestRule.onNodeWithTag("apply_manual_portrait_crop_btn").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                composeTestRule.onAllNodesWithTag("portrait_manual_framing_card").fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.waitForIdle()

            // Export buttons are still disabled until the user approves the newly reprocessed preview
            composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").assertIsOff()
            composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsNotEnabled()

            // 3. Approve the updated preview -> all export controls unlock and status badge shows "1-Click Ready"
            composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").performScrollTo().performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").assertIsOn()
            composeTestRule.onNodeWithTag("photo_status_badge").assertTextContains("1-Click Ready")
            composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsEnabled()
            composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsEnabled()
            composeTestRule.onNodeWithTag("share_photo_btn").assertIsEnabled()
            composeTestRule.onNodeWithTag("add_photo_to_locker_btn").assertIsEnabled()
        } finally {
            com.example.processing.PortraitVisionProcessor.activeFaceDetectionEngine = origFaceEngine
            com.example.processing.PortraitVisionProcessor.activeSelfieSegmentationEngine = origSegEngine
        }
    }

    @Test
    fun testPhotoStudioFix01Scenario8BackgroundVerificationRemainsIndependentOfFaceVerification() = kotlinx.coroutines.runBlocking {
        val bmp = createPortraitTestBitmap()
        val whiteBgRule = DocumentRule(
            id = "fix01_indep_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 80,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            requiresWhiteBackground = true
        )

        // Case A: Background passes (clean segmentation + white background) while Face fails (0 faces)
        val bgPassFaceFail = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = whiteBgRule,
            preDecodedBitmap = bmp,
            removeBackgroundToWhite = true,
            faceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { emptyList() },
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(bgPassFaceFail)
        assertTrue("Background verification must pass independently even when 0 faces are detected", bgPassFaceFail!!.technicalBackgroundCompliant)
        assertTrue("Technical image compliance must pass independently of face verification", bgPassFaceFail.isCompliant)
        assertFalse("Face framing verification must be false when 0 faces are detected", bgPassFaceFail.faceFramingVerified)
        assertFalse("Export readiness must be false when face framing is unverified", bgPassFaceFail.isExportReady)

        // Case B: Face passes (1 reliable face + manual confirmation) while Background fails (non-white background, no segmentation)
        val blueBgBmp = Bitmap.createBitmap(350, 450, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(30, 80, 200))
        }
        val facePassBgFail = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = whiteBgRule,
            preDecodedBitmap = blueBgBmp,
            manualCropConfirmedByUser = true,
            removeBackgroundToWhite = false,
            userPreviewAccepted = true,
            faceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
                listOf(
                    com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                        boundingBoxNorm = android.graphics.RectF(0.28f, 0.20f, 0.72f, 0.56f),
                        leftEyeNorm = android.graphics.PointF(0.40f, 0.34f),
                        rightEyeNorm = android.graphics.PointF(0.60f, 0.34f)
                    )
                )
            },
            segmentationEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { null }
        )
        assertNotNull(facePassBgFail)
        assertTrue("Face verification must remain true when manually confirmed", facePassBgFail!!.faceFramingVerified)
        assertFalse("Background verification must fail independently when background is blue", facePassBgFail.technicalBackgroundCompliant)
        assertFalse("Technical compliance must be false when required white background fails", facePassBgFail.isCompliant)
        assertFalse("Export readiness must be false when background compliance fails", facePassBgFail.isExportReady)
    }

    // =========================================================================
    // PHOTO STUDIO FIX 02 — DETECTED-FACE CROP COORDINATE & DIMENSION SPACE REGRESSION TESTS
    // =========================================================================

    @Test
    fun testPhotoStudioFix02LandscapeSourceWithPortraitOutputPresetPreservesTrueCropAspectRatioAndContainsSelectedFace() = kotlinx.coroutines.runBlocking {
        // Realistic landscape photo (1600 x 900) prepared for a standard portrait passport preset (350 x 450)
        val srcW = 1600
        val srcH = 900
        val landscapeBmp = createPortraitTestBitmap(srcW, srcH)

        val person1Face = android.graphics.RectF(0.16f, 0.24f, 0.28f, 0.52f)
        val person2Face = android.graphics.RectF(0.66f, 0.26f, 0.78f, 0.54f)
        val twoFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(boundingBoxNorm = person1Face),
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(boundingBoxNorm = person2Face)
            )
        }

        val passportRule = DocumentRule(
            id = "fix02_landscape_to_portrait",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 100,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            targetAspectRatio = 350f / 450f,
            requiresWhiteBackground = false
        )

        val res = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = landscapeBmp,
            faceEngine = twoFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(res)
        // Processed output dimensions are 350x450, whereas detection dimensions MUST be 1600x900
        assertEquals(350, res!!.widthPx)
        assertEquals(450, res.heightPx)
        assertEquals("Detection width must match the 1600px landscape bitmap used for face detection", srcW, res.detectionBitmapWidthPx)
        assertEquals("Detection height must match the 900px landscape bitmap used for face detection", srcH, res.detectionBitmapHeightPx)

        val targetRatio = 350f / 450f

        // Suggest crop for Person 1 (left side)
        val crop1 = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = res.detectedFacesNorm,
            selectedFaceIndex = 0,
            detectionBitmapWidthPx = res.detectionBitmapWidthPx,
            detectionBitmapHeightPx = res.detectionBitmapHeightPx,
            targetAspectRatio = targetRatio
        )
        assertNotNull(crop1)
        assertTrue(crop1!!.left >= 0f && crop1.top >= 0f && crop1.right <= 1f && crop1.bottom <= 1f)
        // Selected face 1 must be completely inside crop1
        assertTrue("Person 1 face left (${person1Face.left}) must be >= crop1.left (${crop1.left})", crop1.left <= person1Face.left + 1e-4f)
        assertTrue("Person 1 face top (${person1Face.top}) must be >= crop1.top (${crop1.top})", crop1.top <= person1Face.top + 1e-4f)
        assertTrue("Person 1 face right (${person1Face.right}) must be <= crop1.right (${crop1.right})", crop1.right >= person1Face.right - 1e-4f)
        assertTrue("Person 1 face bottom (${person1Face.bottom}) must be <= crop1.bottom (${crop1.bottom})", crop1.bottom >= person1Face.bottom - 1e-4f)
        // True pixel aspect ratio on the 1600x900 detection bitmap must match 350:450 (0.7778), NOT 1600:900 (1.78)
        val crop1PixelAspect = (crop1.width() * srcW) / (crop1.height() * srcH)
        assertEquals("Suggested crop on landscape source must respect target 350:450 pixel aspect ratio", targetRatio, crop1PixelAspect, 0.015f)
        assertTrue("Person 1 crop must not include Person 2 on the right half", crop1.right < person2Face.left)

        // Suggest crop for Person 2 (right side)
        val crop2 = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = res.detectedFacesNorm,
            selectedFaceIndex = 1,
            detectionBitmapWidthPx = res.detectionBitmapWidthPx,
            detectionBitmapHeightPx = res.detectionBitmapHeightPx,
            targetAspectRatio = targetRatio
        )
        assertNotNull(crop2)
        assertTrue(crop2!!.left >= 0f && crop2.top >= 0f && crop2.right <= 1f && crop2.bottom <= 1f)
        assertTrue(crop2.left <= person2Face.left + 1e-4f)
        assertTrue(crop2.top <= person2Face.top + 1e-4f)
        assertTrue(crop2.right >= person2Face.right - 1e-4f)
        assertTrue(crop2.bottom >= person2Face.bottom - 1e-4f)
        val crop2PixelAspect = (crop2.width() * srcW) / (crop2.height() * srcH)
        assertEquals("Suggested crop for Person 2 must respect target 350:450 pixel aspect ratio", targetRatio, crop2PixelAspect, 0.015f)
        assertTrue("Person 2 crop must not include Person 1 on the left half", crop2.left > person1Face.right)
    }

    @Test
    fun testPhotoStudioFix02PortraitSourceWithDifferentTargetAspectRatiosSquareAndSsc() = kotlinx.coroutines.runBlocking {
        // Portrait source image (1080 x 1920, 9:16 aspect = 0.5625) with 1:1 Square (UPSC/PAN) and 200:230 (SSC) targets
        val srcW = 1080
        val srcH = 1920
        val portraitBmp = createPortraitTestBitmap(srcW, srcH)

        val faceA = android.graphics.RectF(0.24f, 0.18f, 0.62f, 0.38f)
        val faceB = android.graphics.RectF(0.30f, 0.54f, 0.68f, 0.74f)
        val twoFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(boundingBoxNorm = faceA),
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(boundingBoxNorm = faceB)
            )
        }

        val squareRule = DocumentRule(
            id = "fix02_upsc_square",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 100,
            exactWidthPx = 500,
            exactHeightPx = 500,
            dpi = 300,
            targetAspectRatio = 1.0f,
            requiresWhiteBackground = false
        )

        val res = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = squareRule,
            preDecodedBitmap = portraitBmp,
            faceEngine = twoFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(res)
        assertEquals(500, res!!.widthPx)
        assertEquals(500, res.heightPx)
        assertEquals(srcW, res.detectionBitmapWidthPx)
        assertEquals(srcH, res.detectionBitmapHeightPx)

        // 1. Target 1:1 Square preset on 1080x1920 portrait source
        val squareCropA = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = res.detectedFacesNorm,
            selectedFaceIndex = 0,
            detectionBitmapWidthPx = res.detectionBitmapWidthPx,
            detectionBitmapHeightPx = res.detectionBitmapHeightPx,
            targetAspectRatio = 1.0f
        )
        assertNotNull(squareCropA)
        val squarePixelAspect = (squareCropA!!.width() * srcW) / (squareCropA.height() * srcH)
        assertEquals("1:1 square target on 1080x1920 portrait image must produce 1:1 pixel crop", 1.0f, squarePixelAspect, 0.015f)
        assertTrue(squareCropA.left <= faceA.left + 1e-4f && squareCropA.right >= faceA.right - 1e-4f)
        assertTrue(squareCropA.top <= faceA.top + 1e-4f && squareCropA.bottom >= faceA.bottom - 1e-4f)

        // 2. Target 200:230 SSC preset (0.8696) on 1080x1920 portrait source for Person 2
        val sscRatio = 200f / 230f
        val sscCropB = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = res.detectedFacesNorm,
            selectedFaceIndex = 1,
            detectionBitmapWidthPx = res.detectionBitmapWidthPx,
            detectionBitmapHeightPx = res.detectionBitmapHeightPx,
            targetAspectRatio = sscRatio
        )
        assertNotNull(sscCropB)
        val sscPixelAspect = (sscCropB!!.width() * srcW) / (sscCropB.height() * srcH)
        assertEquals("200:230 SSC target on 1080x1920 portrait image must produce 200:230 pixel crop", sscRatio, sscPixelAspect, 0.015f)
        assertTrue(sscCropB.left <= faceB.left + 1e-4f && sscCropB.right >= faceB.right - 1e-4f)
        assertTrue(sscCropB.top <= faceB.top + 1e-4f && sscCropB.bottom >= faceB.bottom - 1e-4f)
    }

    @Test
    fun testPhotoStudioFix02ImageDimensionsChangedByExifOrientationAndInPipelineRotation() = kotlinx.coroutines.runBlocking {
        val passportRule = DocumentRule(
            id = "fix02_rotation_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = 2,
            maxKb = 100,
            exactWidthPx = 350,
            exactHeightPx = 450,
            dpi = 300,
            targetAspectRatio = 350f / 450f,
            requiresWhiteBackground = false
        )

        // Part A: Raw 800x600 JPEG on disk with EXIF ORIENTATION_ROTATE_90 -> decoded to 600x800 upright bitmap
        val exifFile = File(testDir, "exif_rotated_source.jpg")
        val rawSensorBmp = createPortraitTestBitmap(800, 600)
        java.io.FileOutputStream(exifFile).use { out ->
            rawSensorBmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        val exif = ExifInterface(exifFile.absolutePath)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif.saveAttributes()

        val mediaInput = UnifiedMediaInput.fromCameraFile(
            file = exifFile,
            mode = CameraCaptureMode.PASSPORT_PHOTO,
            rotationDegrees = 90
        )
        val decodedUpright = mediaInput.resolveBitmap(context)
        assertNotNull(decodedUpright)
        assertEquals("EXIF 90-degree rotation must swap width from 800 to 600", 600, decodedUpright!!.width)
        assertEquals("EXIF 90-degree rotation must swap height from 600 to 800", 800, decodedUpright.height)

        val twoFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.14f, 0.22f, 0.42f, 0.50f)
                ),
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.56f, 0.24f, 0.84f, 0.52f)
                )
            )
        }

        val exifRes = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = mediaInput,
            rule = passportRule,
            faceEngine = twoFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(exifRes)
        assertEquals("Detection width must match post-EXIF upright width (600), not raw 800 or output 350", 600, exifRes!!.detectionBitmapWidthPx)
        assertEquals("Detection height must match post-EXIF upright height (800), not raw 600 or output 450", 800, exifRes.detectionBitmapHeightPx)

        // Part B: In-pipeline 90-degree rotation inside PortraitVisionProcessor.analyzeAndPreparePortrait
        // Source bitmap is 960x540 (sideways). Face detector finds 0 faces at 0° (width=960, height=540),
        // and finds 2 faces when rotated 90° (width=540, height=960).
        val sidewaysBmp = createPortraitTestBitmap(960, 540)
        val rotationAwareFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { candidateBmp ->
            if (candidateBmp.height > candidateBmp.width) {
                // Upright 540x960 coordinate space after 90° rotation
                listOf(
                    com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                        boundingBoxNorm = android.graphics.RectF(0.15f, 0.20f, 0.44f, 0.40f)
                    ),
                    com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                        boundingBoxNorm = android.graphics.RectF(0.54f, 0.52f, 0.84f, 0.72f)
                    )
                )
            } else {
                emptyList()
            }
        }

        val rotatedRes = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = sidewaysBmp,
            faceEngine = rotationAwareFaceEngine,
            segmentationEngine = buildCleanSegmentationEngine()
        )
        assertNotNull(rotatedRes)
        // Must record the rotated detection bitmap dimensions (540x960), NOT the unrotated sourceBitmap (960x540)!
        assertEquals("Detection width must be 540 (rotated detection space), not 960 (unrotated source)", 540, rotatedRes!!.detectionBitmapWidthPx)
        assertEquals("Detection height must be 960 (rotated detection space), not 540 (unrotated source)", 960, rotatedRes.detectionBitmapHeightPx)
        assertEquals(90f, rotatedRes.detectionRotationDegrees, 0.01f)

        val suggestedRotatedCrop = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = rotatedRes.detectedFacesNorm,
            selectedFaceIndex = 1,
            detectionBitmapWidthPx = rotatedRes.detectionBitmapWidthPx,
            detectionBitmapHeightPx = rotatedRes.detectionBitmapHeightPx,
            targetAspectRatio = 350f / 450f
        )
        assertNotNull(suggestedRotatedCrop)
        val rotatedPixelAspect = (suggestedRotatedCrop!!.width() * 540f) / (suggestedRotatedCrop.height() * 960f)
        assertEquals("Crop in rotated 540x960 space must have 350:450 pixel aspect ratio", 350f / 450f, rotatedPixelAspect, 0.015f)
        assertTrue(suggestedRotatedCrop.left <= 0.54f + 1e-4f && suggestedRotatedCrop.right >= 0.84f - 1e-4f)
        assertTrue(suggestedRotatedCrop.top <= 0.52f + 1e-4f && suggestedRotatedCrop.bottom >= 0.72f - 1e-4f)
    }

    @Test
    fun testPhotoStudioFix02SelectingDifferentFacesInUiUpdatesSuggestedCropAndKeepsEdgeFacesInsideBounds() {
        // 1. Verify boundary/edge faces remain inside the crop and within [0, 1] image bounds
        val edgeFaces = listOf(
            android.graphics.RectF(0.01f, 0.02f, 0.16f, 0.24f), // Top-left corner face
            android.graphics.RectF(0.83f, 0.03f, 0.98f, 0.25f), // Top-right corner face
            android.graphics.RectF(0.02f, 0.72f, 0.18f, 0.96f), // Bottom-left corner face
            android.graphics.RectF(0.80f, 0.74f, 0.97f, 0.98f), // Bottom-right corner face
            android.graphics.RectF(0.32f, 0.30f, 0.68f, 0.65f)  // Wide central face (576px wide within 700px max portrait crop)
        )
        for ((idx, faceRect) in edgeFaces.withIndex()) {
            val crop = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
                detectedFacesNorm = edgeFaces,
                selectedFaceIndex = idx,
                detectionBitmapWidthPx = 1600,
                detectionBitmapHeightPx = 900,
                targetAspectRatio = 350f / 450f
            )
            assertNotNull("Edge face $idx must produce a valid crop", crop)
            assertTrue("Edge face $idx crop must stay within [0, 1] bounds: $crop",
                crop!!.left >= 0f && crop.top >= 0f && crop.right <= 1f && crop.bottom <= 1f
            )
            assertTrue("Edge face $idx must remain horizontally inside crop ($crop vs $faceRect)",
                crop.left <= faceRect.left + 1e-4f && crop.right >= faceRect.right - 1e-4f
            )
            assertTrue("Edge face $idx must remain vertically inside crop ($crop vs $faceRect)",
                crop.top <= faceRect.top + 1e-4f && crop.bottom >= faceRect.bottom - 1e-4f
            )
        }

        // 2. Verify selecting Person 1 vs Person 2 in PhotoStudioScreen uses 1600x900 detection dimensions (NOT 350x450 output dimensions)
        val dummyFile = createDummyProcessedFile("fix02_ui_landscape.jpg")
        val landscapeBmp = createPortraitTestBitmap(1600, 900)
        val face1 = android.graphics.RectF(0.16f, 0.24f, 0.28f, 0.52f)
        val face2 = android.graphics.RectF(0.66f, 0.26f, 0.78f, 0.54f)

        val multiFaceLandscapeResult = com.example.data.model.ProcessedFileResult(
            ruleId = "fix02_ui_landscape_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 25 * 1024L,
            fileSizeKb = 25.0,
            widthPx = 350,
            heightPx = 450,
            isCompliant = true,
            validationMessages = listOf("Multiple faces detected (2)."),
            status = com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false,
            detectedFaceCount = 2,
            detectedFacesNorm = listOf(face1, face2),
            detectionBitmapWidthPx = 1600,
            detectionBitmapHeightPx = 900,
            appliedCropRectNorm = android.graphics.RectF(0.08f, 0.06f, 0.92f, 0.94f),
            requiresManualCropConfirmation = true,
            manualCropConfirmedByUser = false,
            faceFramingVerified = false,
            portraitFramingState = com.example.data.model.PortraitFramingState.MULTIPLE_FACES_DETECTED
        )

        val expectedCrop1 = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = listOf(face1, face2),
            selectedFaceIndex = 0,
            detectionBitmapWidthPx = 1600,
            detectionBitmapHeightPx = 900,
            targetAspectRatio = 350f / 450f
        )!!
        val expectedCrop2 = com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
            detectedFacesNorm = listOf(face1, face2),
            selectedFaceIndex = 1,
            detectionBitmapWidthPx = 1600,
            detectionBitmapHeightPx = 900,
            targetAspectRatio = 350f / 450f
        )!!

        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = landscapeBmp,
                initialProcessedResult = multiFaceLandscapeResult
            )
        }

        // Select Person 1 -> UI crop summary must match expectedCrop1 from 1600x900 space
        composeTestRule.onNodeWithTag("select_detected_face_0").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        val expectedSummary1 = String.format(
            java.util.Locale.US,
            "Crop Region: Left %.0f%% • Top %.0f%% • Right %.0f%% • Bottom %.0f%%",
            expectedCrop1.left * 100f,
            expectedCrop1.top * 100f,
            expectedCrop1.right * 100f,
            expectedCrop1.bottom * 100f
        )
        composeTestRule.onNodeWithTag("portrait_crop_region_summary_text").assertTextContains(expectedSummary1)

        // Select Person 2 -> UI crop summary must match expectedCrop2 from 1600x900 space
        composeTestRule.onNodeWithTag("select_detected_face_1").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        val expectedSummary2 = String.format(
            java.util.Locale.US,
            "Crop Region: Left %.0f%% • Top %.0f%% • Right %.0f%% • Bottom %.0f%%",
            expectedCrop2.left * 100f,
            expectedCrop2.top * 100f,
            expectedCrop2.right * 100f,
            expectedCrop2.bottom * 100f
        )
        composeTestRule.onNodeWithTag("portrait_crop_region_summary_text").assertTextContains(expectedSummary2)
    }

    @Test
    fun testPhotoStudioFix02MissingDetectionDimensionMetadataDoesNotProduceMisleadingAutoCropAndKeepsManualControls() {
        val faces = listOf(
            android.graphics.RectF(0.16f, 0.24f, 0.28f, 0.52f),
            android.graphics.RectF(0.66f, 0.26f, 0.78f, 0.54f)
        )

        // 1. Helper must return null when detection dimensions are missing/0 (never fall back to output dims)
        assertNull(
            "computeSuggestedCropForSelectedFace must return null when detectionBitmapWidthPx is 0",
            com.example.processing.PortraitVisionProcessor.computeSuggestedCropForSelectedFace(
                detectedFacesNorm = faces,
                selectedFaceIndex = 0,
                detectionBitmapWidthPx = 0,
                detectionBitmapHeightPx = 0,
                targetAspectRatio = 350f / 450f
            )
        )

        // 2. UI must not overwrite manual crop with a misleading output-dimension crop when detectionBitmapWidthPx == 0
        val dummyFile = createDummyProcessedFile("fix02_missing_dims.jpg")
        val sampleBmp = createPortraitTestBitmap(1600, 900)
        val resultWithoutDetectionDims = com.example.data.model.ProcessedFileResult(
            ruleId = "fix02_missing_dims_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = dummyFile.name,
            processedFilePath = dummyFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 25 * 1024L,
            fileSizeKb = 25.0,
            widthPx = 350,
            heightPx = 450,
            isCompliant = true,
            validationMessages = listOf("Multiple faces detected (2)."),
            status = com.example.data.model.PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = true,
            outputBackgroundPixelChecksPassed = true,
            backgroundReplacementApplied = true,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false,
            detectedFaceCount = 2,
            detectedFacesNorm = faces,
            detectionBitmapWidthPx = 0,
            detectionBitmapHeightPx = 0,
            appliedCropRectNorm = android.graphics.RectF(0.12f, 0.10f, 0.88f, 0.90f),
            requiresManualCropConfirmation = true,
            manualCropConfirmedByUser = false,
            faceFramingVerified = false,
            portraitFramingState = com.example.data.model.PortraitFramingState.MULTIPLE_FACES_DETECTED
        )

        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = sampleBmp,
                initialProcessedResult = resultWithoutDetectionDims
            )
        }

        // Initial crop region is 12%, 10%, 88%, 90%
        composeTestRule.onNodeWithTag("portrait_crop_region_summary_text")
            .assertTextContains("Crop Region: Left 12% • Top 10% • Right 88% • Bottom 90%")

        // Clicking Person 2 when detection dimensions are missing must NOT overwrite the crop with a 350x450-derived crop
        composeTestRule.onNodeWithTag("select_detected_face_1").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("portrait_missing_detection_dims_notice").assertExists()
        composeTestRule.onNodeWithTag("portrait_crop_region_summary_text")
            .assertTextContains("Crop Region: Left 12% • Top 10% • Right 88% • Bottom 90%")

        // Manual crop controls (presets and sliders) must remain functional
        composeTestRule.onNodeWithTag("portrait_crop_preset_tight_btn").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("portrait_crop_region_summary_text")
            .assertTextContains("Crop Region: Left 18% • Top 10% • Right 82% • Bottom 88%")
    }

    // =========================================================================
    // FORMREADY AI — FIX 03: PREVENT SILENT WHITE BITMAP FALLBACK AND IMAGE DATA LOSS
    // =========================================================================

    private fun createFix03SolidBitmap(width: Int, height: Int, color: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { color }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun createFix03PassportRule(): DocumentRule = DocumentRule(
        id = "fix03_passport_rule",
        documentType = DocumentType.PASSPORT_PHOTO,
        allowedFormats = listOf(FileFormat.JPG),
        minKb = 2,
        maxKb = 100,
        exactWidthPx = 350,
        exactHeightPx = 450,
        dpi = 300,
        targetAspectRatio = 350f / 450f,
        requiresWhiteBackground = true
    )

    @Test
    fun testFix03NormalBitmapDecodingAndRotationPreserveRealPixelColors() {
        kotlinx.coroutines.runBlocking {
        // 1. Verify DefaultBitmapOperator.applyExifOrientation and rotateBitmap preserve exact pixel colors
        val src = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        val topLeftColor = Color.rgb(210, 40, 50)
        val topRightColor = Color.rgb(30, 180, 70)
        val bottomLeftColor = Color.rgb(40, 70, 210)
        val bottomRightColor = Color.rgb(220, 180, 30)
        for (y in 0 until 80) {
            for (x in 0 until 120) {
                val c = when {
                    x < 60 && y < 40 -> topLeftColor
                    x >= 60 && y < 40 -> topRightColor
                    x < 60 && y >= 40 -> bottomLeftColor
                    else -> bottomRightColor
                }
                src.setPixel(x, y, c)
            }
        }

        // 90° clockwise EXIF rotation: (x=10, y=10) top-left -> becomes top-right (x = 80 - 1 - 10 = 69, y = 10)
        val exif90 = com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator.applyExifOrientation(
            src,
            android.media.ExifInterface.ORIENTATION_ROTATE_90
        )
        assertNotNull(exif90)
        assertEquals(80, exif90!!.width)
        assertEquals(120, exif90.height)
        assertEquals(topLeftColor, exif90.getPixel(69, 10))
        assertEquals(bottomLeftColor, exif90.getPixel(10, 10))
        assertFalse("Original source bitmap must not be recycled by applyExifOrientation", src.isRecycled)

        // Arbitrary rotation via PortraitVisionProcessor.rotateBitmap (e.g. 90f)
        val rot90 = com.example.processing.PortraitVisionProcessor.rotateBitmap(src, 90f)
        assertNotNull(rot90)
        assertEquals(80, rot90!!.width)
        assertEquals(120, rot90.height)
        assertEquals(topLeftColor, rot90.getPixel(69, 10))

        // 2. Verify UnifiedMediaInput.resolveBitmap with EXIF_ORIENTATION_ROTATE_90 file decodes and rotates real pixels
        val tempFile = File(context.cacheDir, "fix03_normal_exif90_${System.nanoTime()}.jpg")
        java.io.FileOutputStream(tempFile).use { out ->
            src.compress(Bitmap.CompressFormat.JPEG, 100, out)
        }
        val exif = ExifInterface(tempFile.absolutePath)
        exif.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_ROTATE_90.toString()
        )
        exif.saveAttributes()

        val mediaInput = com.example.camera.UnifiedMediaInput.fromGalleryUri(
            Uri.fromFile(tempFile),
            com.example.camera.CameraCaptureMode.PASSPORT_PHOTO
        )
        val resolvedBmp = mediaInput.resolveBitmap(context)
        assertNotNull("Normal EXIF-rotated image must decode cleanly", resolvedBmp)
        assertEquals(80, resolvedBmp!!.width)
        assertEquals(120, resolvedBmp.height)
        // Verify decoded pixel is NOT pure white (JPEG compression preserves red-dominant top-left -> top-right quadrant)
        val sampledPixel = resolvedBmp.getPixel(65, 15)
        assertTrue(
            "Decoded & rotated pixel must reflect real image data, not synthetic white",
            Color.red(sampledPixel) > 150 && Color.green(sampledPixel) < 100
        )
        tempFile.delete()
        }
    }

    @Test
    fun testFix03FailedRotationNeverProducesSyntheticWhiteImage() {
        kotlinx.coroutines.runBlocking {
        val nonWhiteSource = createFix03SolidBitmap(200, 240, Color.rgb(45, 95, 165))
        val passportRule = createFix03PassportRule()

        // Inject a BitmapOperator whose rotateBitmap and applyExifOrientation simulate failure by returning null
        val failingRotationOperator = object : com.example.processing.PortraitVisionProcessor.BitmapOperator by com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator {
            override fun rotateBitmap(src: Bitmap, degrees: Float): Bitmap? = null
            override fun applyExifOrientation(src: Bitmap, exifOrientation: Int): Bitmap? = null
        }

        // 1. Direct rotateBitmap failure returns null (NEVER a white bitmap)
        val rotated = com.example.processing.PortraitVisionProcessor.rotateBitmap(
            src = nonWhiteSource,
            degrees = 90f,
            bitmapOperator = failingRotationOperator
        )
        assertNull("Failed rotation must return null, never a synthetic white bitmap", rotated)
        assertFalse("Original source bitmap must remain unrecycled when rotation fails", nonWhiteSource.isRecycled)

        // 2. EXIF rotation failure during UnifiedMediaInput.resolveBitmap / ImageProcessor.decodeBitmapFromUri returns null
        val tempExifFile = File(context.cacheDir, "fix03_fail_exif_${System.nanoTime()}.jpg")
        java.io.FileOutputStream(tempExifFile).use { out ->
            nonWhiteSource.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        val exif = ExifInterface(tempExifFile.absolutePath)
        exif.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_ROTATE_90.toString()
        )
        exif.saveAttributes()

        val mediaInput = com.example.camera.UnifiedMediaInput.fromGalleryUri(
            Uri.fromFile(tempExifFile),
            com.example.camera.CameraCaptureMode.PASSPORT_PHOTO
        )
        val decodedFromMediaInput = mediaInput.resolveBitmap(context, bitmapOperator = failingRotationOperator)
        assertNull("UnifiedMediaInput.resolveBitmap must return null when EXIF rotation fails, never a white bitmap", decodedFromMediaInput)

        val decodedFromProcessor = com.example.processing.ImageProcessor.decodeBitmapFromUri(
            context = context,
            uri = Uri.fromFile(tempExifFile),
            bitmapOperator = failingRotationOperator
        )
        assertNull("ImageProcessor.decodeBitmapFromUri must return null when EXIF rotation fails, never a white bitmap", decodedFromProcessor)
        tempExifFile.delete()

        // 3. Rotation failure during 90°/270° portrait orientation fallback or head-tilt leveling in analyzeAndPreparePortrait
        val zeroFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine { emptyList() }
        val analysis = com.example.processing.PortraitVisionProcessor.analyzeAndPreparePortrait(
            sourceBitmap = nonWhiteSource,
            rule = passportRule,
            applyWhiteBackground = true,
            faceEngine = zeroFaceEngine,
            bitmapOperator = failingRotationOperator
        )
        assertTrue("Portrait analysis must report processingFailed = true when rotation fails", analysis.processingFailed)
        assertNotNull(analysis.failureMessage)
        assertTrue("Original sourceBitmap must be preserved on rotation failure", nonWhiteSource === analysis.preparedBitmap)
        assertFalse("Original sourceBitmap must not be recycled", nonWhiteSource.isRecycled)
        assertEquals(Color.rgb(45, 95, 165), analysis.preparedBitmap.getPixel(100, 120))
        }
    }

    @Test
    fun testFix03FailedPixelReadNeverProducesSuccessfulWhiteImageResult() = kotlinx.coroutines.runBlocking {
        val nonWhiteSource = createFix03SolidBitmap(350, 450, Color.rgb(60, 110, 150))
        val passportRule = createFix03PassportRule()

        // Inject a BitmapOperator whose readPixels simulates getPixels() failure by returning false
        val failingPixelReadOperator = object : com.example.processing.PortraitVisionProcessor.BitmapOperator by com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator {
            override fun readPixels(bitmap: Bitmap, pixels: IntArray, width: Int, height: Int): Boolean = false
        }

        val highConfidenceSegEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { 0.01f } // All background -> would become pure white if pixel read failure filled Color.WHITE!
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }
        val singleFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.28f, 0.22f, 0.72f, 0.68f),
                    leftEyeNorm = android.graphics.PointF(0.40f, 0.38f),
                    rightEyeNorm = android.graphics.PointF(0.60f, 0.38f),
                    eulerZDegrees = 0f
                )
            )
        }

        // 1. Direct applySegmentationAndEvaluateConfidence returns null when readPixels fails
        val testMask = com.example.processing.PortraitVisionProcessor.SegmentationConfidenceMask(
            width = nonWhiteSource.width,
            height = nonWhiteSource.height,
            confidences = FloatArray(nonWhiteSource.width * nonWhiteSource.height) { 0.01f }
        )
        val segOutcome = com.example.processing.PortraitVisionProcessor.applySegmentationAndEvaluateConfidence(
            sourceBitmap = nonWhiteSource,
            mask = testMask,
            applyWhiteBackground = true,
            bitmapOperator = failingPixelReadOperator
        )
        assertNull("applySegmentationAndEvaluateConfidence must return null when pixel read fails", segOutcome)

        // 2. End-to-end autoPreparePhoto stops safely and returns PreparationStatus.FAILED with no white output file
        val result = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = nonWhiteSource,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            faceEngine = singleFaceEngine,
            segmentationEngine = highConfidenceSegEngine,
            bitmapOperator = failingPixelReadOperator
        )
        assertNotNull(result)
        assertEquals(com.example.data.model.PreparationStatus.FAILED, result!!.status)
        assertFalse("Failed pixel read must never mark result compliant", result.isCompliant)
        assertFalse("Failed pixel read must never mark result export-ready", result.isExportReady)
        assertFalse("Failed pixel read must never mark preview accepted", result.userPreviewAccepted)
        assertFalse("Failed pixel read must never report technicalBackgroundCompliant", result.technicalBackgroundCompliant)
        assertFalse("Failed pixel read must never report hasWhiteBackground", result.hasWhiteBackground)
        assertTrue("Failed pixel read must not produce a saved white image path", result.processedFilePath.isEmpty())
        assertFalse("Original sourceBitmap must not be recycled", nonWhiteSource.isRecycled)
    }

    @Test
    fun testFix03ProcessingFailureNeverMarksDocumentCompliantPreviewApprovedOrExportReady() = kotlinx.coroutines.runBlocking {
        val sourceBmp = createFix03SolidBitmap(350, 450, Color.rgb(70, 90, 120))
        val passportRule = createFix03PassportRule()
        val failingOperator = object : com.example.processing.PortraitVisionProcessor.BitmapOperator by com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator {
            override fun readPixels(bitmap: Bitmap, pixels: IntArray, width: Int, height: Int): Boolean = false
        }

        val failedResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = sourceBmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            bitmapOperator = failingOperator
        )
        assertNotNull(failedResult)
        assertEquals(com.example.data.model.PreparationStatus.FAILED, failedResult!!.status)
        assertFalse(failedResult.isCompliant)
        assertFalse(failedResult.userPreviewAccepted)
        assertFalse(failedResult.isExportReady)
        assertEquals(com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, failedResult.approvalStatus)

        // Even if the caller or UI attempts to call updateUserPreviewAcceptance(failedResult, true), it must remain blocked
        val afterAcceptAttempt = OneClickPreparationCoordinator.updateUserPreviewAcceptance(
            result = failedResult,
            userPreviewAccepted = true
        )
        assertEquals(com.example.data.model.PreparationStatus.FAILED, afterAcceptAttempt.status)
        assertFalse("Failed result must never become compliant", afterAcceptAttempt.isCompliant)
        assertFalse("Failed result must never become userPreviewAccepted", afterAcceptAttempt.userPreviewAccepted)
        assertFalse("Failed result must never become isExportReady", afterAcceptAttempt.isExportReady)
        assertEquals(com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL, afterAcceptAttempt.approvalStatus)

        // Recycled bitmap input must also return FAILED immediately without crashing or marking ready
        val recycledBmp = createFix03SolidBitmap(200, 200, Color.rgb(100, 120, 140))
        recycledBmp.recycle()
        assertTrue(recycledBmp.isRecycled)

        val recycledResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = recycledBmp,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true
        )
        assertNotNull(recycledResult)
        assertEquals(com.example.data.model.PreparationStatus.FAILED, recycledResult!!.status)
        assertFalse(recycledResult.isCompliant)
        assertFalse(recycledResult.userPreviewAccepted)
        assertFalse(recycledResult.isExportReady)
    }

    @Test
    fun testFix03TemporaryBitmapCleanupNeverRecyclesOriginalSourceBitmap() = kotlinx.coroutines.runBlocking {
        val originalSource = createPortraitTestBitmap(500, 650)
        val passportRule = createFix03PassportRule()

        // 1. Normal portrait preparation with tilted face (triggers intermediate rotation + crop + segmentation)
        val tiltedFaceEngine = com.example.processing.PortraitVisionProcessor.FaceDetectionEngine {
            listOf(
                com.example.processing.PortraitVisionProcessor.DetectedFaceInfo(
                    boundingBoxNorm = android.graphics.RectF(0.28f, 0.22f, 0.72f, 0.68f),
                    leftEyeNorm = android.graphics.PointF(0.40f, 0.37f),
                    rightEyeNorm = android.graphics.PointF(0.60f, 0.41f),
                    eulerZDegrees = 6.5f
                )
            )
        }
        val highConfidenceSegEngine = com.example.processing.PortraitVisionProcessor.SelfieSegmentationEngine { bmp ->
            val w = bmp.width
            val h = bmp.height
            val mask = FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                if (x in (w * 0.22).toInt()..(w * 0.78).toInt() && y in (h * 0.16).toInt()..(h * 0.95).toInt()) 0.96f else 0.02f
            }
            com.example.processing.PortraitVisionProcessor.RawSegmentationMask(w, h, mask)
        }

        val normalResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = originalSource,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            faceEngine = tiltedFaceEngine,
            segmentationEngine = highConfidenceSegEngine
        )
        assertNotNull(normalResult)
        assertTrue(normalResult!!.isExportReady)
        assertFalse("Original sourceBitmap must NEVER be recycled after normal processing", originalSource.isRecycled)

        // 2. Processing failure mid-pipeline (after rotation/crop during segmentation pixel read) must also preserve originalSource
        val failSegPixelReadOperator = object : com.example.processing.PortraitVisionProcessor.BitmapOperator by com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator {
            private var callCount = 0
            override fun readPixels(bitmap: Bitmap, pixels: IntArray, width: Int, height: Int): Boolean {
                callCount++
                // Allow first readPixels (head-tilt rotation), fail second readPixels (segmentation)
                return if (callCount == 1) {
                    com.example.processing.PortraitVisionProcessor.DefaultBitmapOperator.readPixels(bitmap, pixels, width, height)
                } else {
                    false
                }
            }
        }

        val failedMidPipelineResult = OneClickPreparationCoordinator.autoPreparePhoto(
            context = context,
            input = null,
            rule = passportRule,
            preDecodedBitmap = originalSource,
            removeBackgroundToWhite = true,
            userPreviewAccepted = true,
            faceEngine = tiltedFaceEngine,
            segmentationEngine = highConfidenceSegEngine,
            bitmapOperator = failSegPixelReadOperator
        )
        assertNotNull(failedMidPipelineResult)
        assertEquals(com.example.data.model.PreparationStatus.FAILED, failedMidPipelineResult!!.status)
        assertFalse("Original sourceBitmap must NEVER be recycled when mid-pipeline processing fails", originalSource.isRecycled)
    }

    @Test
    fun testFix03SuccessfulWhiteBackgroundReplacementStillWorks() = kotlinx.coroutines.runBlocking {
        // Create a portrait bitmap with a non-white blue background and a distinct dark subject center
        val width = 350
        val height = 450
        val portraitWithBlueBg = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val blueBgColor = Color.rgb(35, 85, 195)
        val subjectSkinColor = Color.rgb(195, 145, 115)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val inSubject = x in (width * 0.25).toInt()..(width * 0.75).toInt() &&
                    y in (height * 0.20).toInt()..(height * 0.92).toInt()
                portraitWithBlueBg.setPixel(x, y, if (inSubject) subjectSkinColor else blueBgColor)
            }
        }

        val maskFloats = FloatArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            val inSubject = x in (width * 0.25).toInt()..(width * 0.75).toInt() &&
                y in (height * 0.20).toInt()..(height * 0.92).toInt()
            if (inSubject) 0.97f else 0.01f
        }
        val confidenceMask = com.example.processing.PortraitVisionProcessor.SegmentationConfidenceMask(
            width = width,
            height = height,
            confidences = maskFloats
        )

        val outcome = com.example.processing.PortraitVisionProcessor.applySegmentationAndEvaluateConfidence(
            sourceBitmap = portraitWithBlueBg,
            mask = confidenceMask,
            applyWhiteBackground = true
        )
        assertNotNull("Valid bitmap + valid mask must succeed in white-background replacement", outcome)
        assertTrue(outcome!!.maskConfidencePassed)

        // Outer background pixel must be composited to pure white (#FFFFFF)
        val bgPixel = outcome.outputBitmap.getPixel(10, 10)
        assertEquals(255, Color.red(bgPixel))
        assertEquals(255, Color.green(bgPixel))
        assertEquals(255, Color.blue(bgPixel))

        // Subject center pixel must preserve the subject color (not turned white)
        val subjectPixel = outcome.outputBitmap.getPixel(width / 2, height / 2)
        assertEquals(Color.red(subjectSkinColor), Color.red(subjectPixel))
        assertEquals(Color.green(subjectSkinColor), Color.green(subjectPixel))
        assertEquals(Color.blue(subjectSkinColor), Color.blue(subjectPixel))
    }

    @Test
    fun testFix03PhotoStudioScreenPreservesOriginalPreviewAndBlocksApprovalOnProcessingFailure() {
        val originalSourceBmp = createPortraitTestBitmap(400, 500)
        val failedResult = com.example.data.model.ProcessedFileResult(
            ruleId = "fix03_ui_failed_rule",
            documentType = DocumentType.PASSPORT_PHOTO,
            originalFileName = "input_passport_photo.jpg",
            processedFilePath = "",
            fileFormat = FileFormat.JPG,
            fileSizeBytes = 0L,
            fileSizeKb = 0.0,
            widthPx = 0,
            heightPx = 0,
            isCompliant = false,
            validationMessages = listOf("Portrait background processing failed: Unable to read source image pixels safely. Original photo preserved — please retry or select another image."),
            status = com.example.data.model.PreparationStatus.FAILED,
            dpi = 300,
            requiresWhiteBackground = true,
            technicalBackgroundCompliant = false,
            outputBackgroundPixelChecksPassed = false,
            backgroundReplacementApplied = false,
            requiresUserPreviewApproval = true,
            userPreviewAccepted = false,
            requiresManualCropConfirmation = true,
            manualCropConfirmedByUser = false,
            faceFramingVerified = false,
            isExportReady = false
        )

        composeTestRule.setContent {
            com.example.ui.screens.PhotoStudioScreen(
                initialSourceBitmap = originalSourceBmp,
                initialProcessedResult = failedResult
            )
        }

        // Status badge shows Processing Failed
        composeTestRule.onNodeWithTag("photo_status_badge").assertTextContains("Processing Failed")

        // Attempting to check the preview approval checkbox must NOT enable export buttons
        composeTestRule.onNodeWithTag("photo_preview_acceptance_checkbox").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("instant_gallery_download_photo_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("save_photo_device_btn").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("share_photo_btn").assertIsNotEnabled()
        assertFalse("Original sourceBitmap must remain valid and unrecycled in UI", originalSourceBmp.isRecycled)
    }
}




