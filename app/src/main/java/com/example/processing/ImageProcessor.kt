package com.example.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import com.example.data.model.ColorMode
import com.example.data.model.DocumentRule
import com.example.data.model.FileFormat
import com.example.data.model.PreparationStatus
import com.example.data.model.ProcessedFileResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ImageProcessor {

    /**
     * Decodes a Bitmap from Uri with memory protection and EXIF orientation correction.
     * Prevents sideways or upside-down camera photos.
     */
    suspend fun decodeBitmapFromUri(
        context: Context,
        uri: Uri,
        maxDimension: Int = 2048,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): Bitmap? = withContext(Dispatchers.IO) {
        decodeBitmapFromUriSync(context, uri, maxDimension, bitmapOperator)
    }

    /**
     * Synchronous version of [decodeBitmapFromUri] with identical EXIF orientation and memory bounds protection.
     */
    fun decodeBitmapFromUriSync(
        context: Context,
        uri: Uri,
        maxDimension: Int = 2048,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): Bitmap? {
        return try {
            // 0. Verify valid image magic bytes
            val header = ByteArray(12)
            val headerRead = context.contentResolver.openInputStream(uri)?.use { it.read(header) } ?: -1
            if (!com.example.camera.UnifiedMediaInput.hasValidImageHeader(header, headerRead)) {
                return null
            }

            // 1. Read EXIF Orientation
            var orientation = ExifInterface.ORIENTATION_NORMAL
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 2. Sample size downscaling to prevent OOM on large camera images
            var input: InputStream? = context.contentResolver.openInputStream(uri) ?: return null
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, boundsOptions)
            input?.close()

            if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) return null

            var inSampleSize = 1
            while (boundsOptions.outWidth / inSampleSize > maxDimension || boundsOptions.outHeight / inSampleSize > maxDimension) {
                inSampleSize *= 2
            }

            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            input = context.contentResolver.openInputStream(uri)
            val decodedBitmap = BitmapFactory.decodeStream(input, null, decodeOptions)
            input?.close()

            if (!bitmapOperator.isValid(decodedBitmap)) {
                if (decodedBitmap != null && !decodedBitmap.isRecycled) decodedBitmap.recycle()
                return null
            }

            // 3. Apply EXIF Orientation if needed without getPixel probes or white-bitmap fallbacks
            if (orientation == ExifInterface.ORIENTATION_NORMAL ||
                orientation == ExifInterface.ORIENTATION_UNDEFINED
            ) {
                decodedBitmap
            } else {
                val rotated = bitmapOperator.applyExifOrientation(decodedBitmap!!, orientation)
                if (rotated == null || !bitmapOperator.isValid(rotated)) {
                    if (rotated != null && rotated !== decodedBitmap && !rotated.isRecycled) {
                        rotated.recycle()
                    }
                    if (!decodedBitmap.isRecycled) {
                        decodedBitmap.recycle()
                    }
                    null
                } else {
                    if (rotated !== decodedBitmap && !decodedBitmap.isRecycled) {
                        decodedBitmap.recycle()
                    }
                    rotated
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * Crops a bitmap to a normalized crop rectangle [0f..1f] by copying the exact pixel sub-region
     * into a newly allocated bitmap buffer, avoiding Robolectric/sub-bitmap buffer nulls and
     * throwing a clear exception if pixel reading fails.
     */
    fun cropBitmap(
        src: Bitmap,
        cropRectNorm: RectF,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): Bitmap {
        if (!bitmapOperator.isValid(src)) {
            throw IllegalStateException("Cannot crop invalid or recycled source bitmap.")
        }
        val left = (cropRectNorm.left.coerceIn(0f, 1f) * src.width).toInt()
        val top = (cropRectNorm.top.coerceIn(0f, 1f) * src.height).toInt()
        val right = (cropRectNorm.right.coerceIn(0f, 1f) * src.width).toInt()
        val bottom = (cropRectNorm.bottom.coerceIn(0f, 1f) * src.height).toInt()

        val width = (right - left).coerceAtLeast(10).coerceAtMost(src.width)
        val height = (bottom - top).coerceAtLeast(10).coerceAtMost(src.height)

        val safeLeft = left.coerceIn(0, (src.width - width).coerceAtLeast(0))
        val safeTop = top.coerceIn(0, (src.height - height).coerceAtLeast(0))

        if (safeLeft == 0 && safeTop == 0 && width == src.width && height == src.height) {
            return src
        }

        val srcW = src.width
        val srcH = src.height
        val srcPixels = IntArray(srcW * srcH)
        if (!bitmapOperator.readPixels(src, srcPixels, srcW, srcH)) {
            throw IllegalStateException("Failed to read source pixels during crop.")
        }

        val dstPixels = IntArray(width * height)
        for (row in 0 until height) {
            System.arraycopy(
                srcPixels,
                (safeTop + row) * srcW + safeLeft,
                dstPixels,
                row * width,
                width
            )
        }

        val outConfig = src.config ?: Bitmap.Config.ARGB_8888
        val cropped = Bitmap.createBitmap(width, height, outConfig)
        cropped.setPixels(dstPixels, 0, width, 0, 0, width, height)
        return cropped
    }

    /**
     * Center crops a bitmap to match a target aspect ratio (width / height)
     * without distorting or stretching.
     */
    fun cropToAspectRatio(src: Bitmap, targetRatio: Float): Bitmap {
        if (targetRatio <= 0f) return src
        val currentRatio = src.width.toFloat() / src.height.toFloat()

        return if (currentRatio > targetRatio) {
            // Image is wider than target ratio: crop sides
            val targetWidth = (src.height * targetRatio).toInt().coerceIn(10, src.width)
            val left = (src.width - targetWidth) / 2
            Bitmap.createBitmap(src, left, 0, targetWidth, src.height)
        } else if (currentRatio < targetRatio) {
            // Image is taller than target ratio: crop top/bottom
            val targetHeight = (src.width / targetRatio).toInt().coerceIn(10, src.height)
            val top = (src.height - targetHeight) / 2
            Bitmap.createBitmap(src, 0, top, src.width, targetHeight)
        } else {
            src
        }
    }

    /**
     * Safely replaces an intermediate [current] bitmap with [next], recycling [current] ONLY when
     * it is owned by the processing pipeline (not [originalBitmap], not [next], and not in [protectedBitmaps]).
     */
    private fun replaceIntermediateBitmap(
        current: Bitmap?,
        next: Bitmap,
        originalBitmap: Bitmap,
        protectedBitmaps: Set<Bitmap> = emptySet()
    ): Bitmap {
        if (current != null &&
            current !== next &&
            current !== originalBitmap &&
            !protectedBitmaps.contains(current) &&
            !current.isRecycled
        ) {
            current.recycle()
        }
        return next
    }

    /**
     * Comprehensive Image Preparation Engine:
     * - Respects aspect ratio cropping
     * - Resizes with proportional or exact scaling
     * - Applies official Name & Date of Photo strips
     * - Executes intelligent stepped compression
     * - Checks for requirement conflicts (including minKb > maxKb or impossible format/dimension limits)
     * - Validates actual written output file on disk using bounded reads and safe bitmap ownership
     */
    suspend fun processImageForRule(
        context: Context,
        originalBitmap: Bitmap,
        rule: DocumentRule,
        candidateName: String = "",
        dateOfPhoto: String = "",
        customTargetKb: Int? = null,
        customWidthPx: Int? = null,
        customHeightPx: Int? = null,
        enforceProportional: Boolean = true,
        cropRectNorm: RectF? = null,
        autoCropMargins: Boolean = false,
        contrastFactor: Float = 1.0f,
        brightnessOffset: Float = 0f,
        inkThreshold: Int = 180,
        preserveInkColor: Boolean = true,
        removeBackgroundToWhite: Boolean = false,
        customDpi: Int? = null,
        backgroundMask: BooleanArray? = null,
        backgroundMaskWidth: Int = 0,
        backgroundMaskHeight: Int = 0,
        alreadyBackgroundReplaced: Boolean = false,
        segmentationExecuted: Boolean = backgroundMask != null,
        backgroundReplacementApplied: Boolean = removeBackgroundToWhite,
        maskConfidencePassed: Boolean = true,
        subjectMaskConfidence: Float = if (backgroundMask != null) 1.0f else 0f,
        edgeUncertaintyRatio: Float = 0f,
        requiresUserPreviewApproval: Boolean = true,
        userPreviewAccepted: Boolean = false,
        signatureExtractionResult: SignatureVisionProcessor.SignatureExtractionResult? = null,
        detectedFaceCount: Int = 0,
        detectedFacesNorm: List<RectF> = emptyList(),
        detectionBitmapWidthPx: Int = 0,
        detectionBitmapHeightPx: Int = 0,
        detectionRotationDegrees: Float = 0f,
        selectedFaceIndex: Int? = null,
        appliedCropRectNorm: RectF? = null,
        requiresManualCropConfirmation: Boolean = false,
        manualCropConfirmedByUser: Boolean = false,
        portraitFramingState: com.example.data.model.PortraitFramingState = com.example.data.model.PortraitFramingState.NOT_APPLICABLE,
        portraitDiagnosticMessage: String? = null,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): ProcessedFileResult = withContext(Dispatchers.Default) {
        val chosenFormat = if (rule.allowedFormats.contains(FileFormat.PNG) && !rule.allowedFormats.contains(FileFormat.JPG)) {
            FileFormat.PNG
        } else {
            FileFormat.JPG
        }

        if (!bitmapOperator.isValid(originalBitmap)) {
            val failMsg = "Image processing failed: Source bitmap is invalid or recycled. Original photo preserved — please retry or select another image."
            return@withContext ProcessedFileResult(
                ruleId = rule.id,
                documentType = rule.documentType,
                originalFileName = "",
                processedFilePath = "",
                fileFormat = chosenFormat,
                fileSizeBytes = 0L,
                fileSizeKb = 0.0,
                widthPx = 0,
                heightPx = 0,
                pageCount = 1,
                isCompliant = false,
                validationMessages = listOf(failMsg),
                status = PreparationStatus.FAILED,
                dpi = 0,
                requiresWhiteBackground = rule.requiresWhiteBackground,
                technicalBackgroundCompliant = false,
                requiresUserPreviewApproval = requiresUserPreviewApproval,
                userPreviewAccepted = false,
                approvalStatus = com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL,
                isExportReady = false,
                verifiedBackgroundCompliance = false,
                hasWhiteBackground = false,
                backgroundVerificationState = "INVALID_SOURCE_BITMAP",
                segmentationExecuted = false,
                backgroundReplacementApplied = false,
                outputBackgroundPixelChecksPassed = false,
                detectedFaceCount = detectedFaceCount,
                detectedFacesNorm = detectedFacesNorm.map { RectF(it) },
                detectionBitmapWidthPx = detectionBitmapWidthPx,
                detectionBitmapHeightPx = detectionBitmapHeightPx,
                detectionRotationDegrees = detectionRotationDegrees,
                selectedFaceIndex = selectedFaceIndex,
                appliedCropRectNorm = appliedCropRectNorm?.let { RectF(it) },
                requiresManualCropConfirmation = true,
                manualCropConfirmedByUser = false,
                faceFramingVerified = false,
                portraitFramingState = portraitFramingState,
                portraitDiagnosticMessage = failMsg
            )
        }

        var workingBitmap: Bitmap = originalBitmap
        var scaled: Bitmap? = null

        val compressFormat = if (chosenFormat == FileFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG

        // Preserve original rule.minKb without silent coercion
        val targetMaxKb = customTargetKb ?: rule.maxKb
        val targetMinKb = rule.minKb
        val targetDpi = (customDpi ?: rule.dpi ?: 300).coerceIn(72, 1200)
        val dpiExplicitlyRequired = customDpi != null || rule.dpi != null || compressFormat == Bitmap.CompressFormat.JPEG

        val reqExactW = customWidthPx ?: rule.exactWidthPx
        val reqExactH = customHeightPx ?: rule.exactHeightPx

        var hasConflict = false
        var conflictReason: String? = null

        if (targetMinKb < 0 || targetMaxKb <= 0) {
            hasConflict = true
            conflictReason = "Requirements Conflict: Invalid file size bounds (minKb=$targetMinKb KB, maxKb=$targetMaxKb KB)."
        } else if (targetMinKb > targetMaxKb) {
            hasConflict = true
            conflictReason = "Requirements Conflict: Minimum required size ($targetMinKb KB) exceeds maximum allowed limit ($targetMaxKb KB)."
        }

        val shouldApplyWhiteBg = removeBackgroundToWhite &&
            (rule.documentType == com.example.data.model.DocumentType.PASSPORT_PHOTO ||
             rule.documentType == com.example.data.model.DocumentType.POSTCARD_PHOTO)

        val fileName = "formready_${rule.documentType.name.lowercase()}_${System.currentTimeMillis()}.${chosenFormat.extension}"
        val docsDir = File(context.cacheDir, "prepared_docs").apply { mkdirs() }
        val outputFile = File(docsDir, fileName)

        var processingError: String? = null
        val compressionResult: CompressionDetails? = try {
            // 1. Manual or Guide-Frame Crop if specified
            if (cropRectNorm != null) {
                val cropped = cropBitmap(workingBitmap, cropRectNorm)
                workingBitmap = replaceIntermediateBitmap(workingBitmap, cropped, originalBitmap)
            }

            // 2. Auto-crop blank margins (Signature & Thumb)
            if (autoCropMargins) {
                val marginTrimmed = cropBlankMargins(workingBitmap)
                workingBitmap = replaceIntermediateBitmap(workingBitmap, marginTrimmed, originalBitmap)
            }

            // 3. Aspect ratio conforming (if aspect ratio is designated and no custom exact stretch was chosen)
            val desiredRatio = rule.targetAspectRatio
            if (desiredRatio != null && desiredRatio > 0f && cropRectNorm == null && enforceProportional) {
                val ratioCropped = cropToAspectRatio(workingBitmap, desiredRatio)
                workingBitmap = replaceIntermediateBitmap(workingBitmap, ratioCropped, originalBitmap)
            }

            // 4. Calculate target dimensions
            val targetWidth: Int
            val targetHeight: Int

            if (reqExactW != null && reqExactH != null && reqExactW > 0 && reqExactH > 0) {
                if (enforceProportional && cropRectNorm == null) {
                    val ratio = reqExactW.toFloat() / reqExactH.toFloat()
                    val exactRatioCropped = cropToAspectRatio(workingBitmap, ratio)
                    workingBitmap = replaceIntermediateBitmap(workingBitmap, exactRatioCropped, originalBitmap)
                }
                targetWidth = reqExactW
                targetHeight = reqExactH
            } else {
                val maxBound = rule.maxWidthPx ?: 800
                val curRatio = workingBitmap.width.toFloat() / workingBitmap.height.toFloat()
                if (workingBitmap.width > maxBound || workingBitmap.height > maxBound) {
                    if (curRatio >= 1.0f) {
                        targetWidth = maxBound
                        targetHeight = (maxBound / curRatio).toInt().coerceAtLeast(50)
                    } else {
                        targetHeight = maxBound
                        targetWidth = (maxBound * curRatio).toInt().coerceAtLeast(50)
                    }
                } else {
                    targetWidth = workingBitmap.width
                    targetHeight = workingBitmap.height
                }
            }

            // 5. Scale Bitmap and release intermediate workingBitmap if distinct
            val initialScaled = Bitmap.createScaledBitmap(workingBitmap, targetWidth, targetHeight, true)
            scaled = replaceIntermediateBitmap(workingBitmap, initialScaled, originalBitmap)
            workingBitmap = originalBitmap

            // 5b. On-Device White Background Replacement + Gentle Face Enhancement (for Passport Photos)
            if (shouldApplyWhiteBg && !alreadyBackgroundReplaced && scaled != null) {
                val bgWhitened = applyAutoWhiteBackgroundAndFaceEnhance(scaled!!, bitmapOperator)
                scaled = replaceIntermediateBitmap(scaled, bgWhitened, originalBitmap)
            }

            // 6. Signature Enhancement & Background Whitening
            if (scaled != null && (contrastFactor != 1.0f || brightnessOffset != 0f || inkThreshold != 180 || !preserveInkColor)) {
                val sigAdjusted = adjustSignatureLighting(scaled!!, contrastFactor, brightnessOffset, inkThreshold, preserveInkColor)
                scaled = replaceIntermediateBitmap(scaled, sigAdjusted, originalBitmap)
            }

            // 7. Name & Date Strip (UPSC, NTA, SSC requirements)
            if (scaled != null && rule.requiresNameAndDateStrip && (candidateName.isNotBlank() || dateOfPhoto.isNotBlank())) {
                val withStrip = addNameAndDateStrip(scaled!!, candidateName, dateOfPhoto)
                scaled = replaceIntermediateBitmap(scaled, withStrip, originalBitmap)
            }

            // 8. Color Mode Transformations
            if (scaled != null) {
                when (rule.colorMode) {
                    ColorMode.GRAYSCALE -> {
                        val gray = applyGrayscale(scaled!!)
                        scaled = replaceIntermediateBitmap(scaled, gray, originalBitmap)
                    }
                    ColorMode.BLACK_AND_WHITE -> {
                        val bw = applyHighContrastMonochrome(scaled!!, inkThreshold)
                        scaled = replaceIntermediateBitmap(scaled, bw, originalBitmap)
                    }
                    else -> {}
                }
            }

            val activeScaled = scaled ?: originalBitmap
            if (!hasConflict && compressFormat == Bitmap.CompressFormat.PNG && targetMaxKb < 35 && (activeScaled.width > 400 || activeScaled.height > 400)) {
                hasConflict = true
                conflictReason = "PNG is a lossless format and cannot compress ${activeScaled.width}x${activeScaled.height}px below $targetMaxKb KB. Consider JPG format."
            }

            val effectiveMaxKbForEncoding = targetMaxKb.coerceAtLeast(1)
            val effectiveMinKbForEncoding = targetMinKb.coerceIn(0, effectiveMaxKbForEncoding)

            val compRes = compressToTargetKbWithDetails(
                src = activeScaled,
                targetMinKb = effectiveMinKbForEncoding,
                targetMaxKb = effectiveMaxKbForEncoding,
                format = compressFormat,
                allowDownscale = !hasConflict,
                dpi = targetDpi
            )

            // 10. Write actual file to cache directory
            withContext(Dispatchers.IO) {
                FileOutputStream(outputFile).use { it.write(compRes.bytes) }
            }
            compRes
        } catch (e: Throwable) {
            processingError = "Image processing failed: ${e.message ?: "Bitmap read or transformation error"}. Original photo preserved — please retry or select another image."
            runCatching { if (outputFile.exists()) outputFile.delete() }
            null
        } finally {
            if (scaled != null && scaled !== originalBitmap && !scaled!!.isRecycled) {
                scaled!!.recycle()
            }
            if (workingBitmap !== originalBitmap && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
        }

        if (compressionResult == null) {
            val failMsg = processingError ?: "Image processing failed: Unable to process bitmap safely. Original photo preserved — please retry or select another image."
            return@withContext ProcessedFileResult(
                ruleId = rule.id,
                documentType = rule.documentType,
                originalFileName = "",
                processedFilePath = "",
                fileFormat = chosenFormat,
                fileSizeBytes = 0L,
                fileSizeKb = 0.0,
                widthPx = 0,
                heightPx = 0,
                pageCount = 1,
                isCompliant = false,
                validationMessages = listOf(failMsg),
                status = PreparationStatus.FAILED,
                dpi = 0,
                requiresWhiteBackground = rule.requiresWhiteBackground,
                technicalBackgroundCompliant = false,
                requiresUserPreviewApproval = requiresUserPreviewApproval,
                userPreviewAccepted = false,
                approvalStatus = com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL,
                isExportReady = false,
                verifiedBackgroundCompliance = false,
                hasWhiteBackground = false,
                backgroundVerificationState = "PROCESSING_FAILED",
                segmentationExecuted = false,
                backgroundReplacementApplied = false,
                outputBackgroundPixelChecksPassed = false,
                detectedFaceCount = detectedFaceCount,
                detectedFacesNorm = detectedFacesNorm.map { RectF(it) },
                detectionBitmapWidthPx = detectionBitmapWidthPx,
                detectionBitmapHeightPx = detectionBitmapHeightPx,
                detectionRotationDegrees = detectionRotationDegrees,
                selectedFaceIndex = selectedFaceIndex,
                appliedCropRectNorm = appliedCropRectNorm?.let { RectF(it) },
                requiresManualCropConfirmation = true,
                manualCropConfirmedByUser = false,
                faceFramingVerified = false,
                portraitFramingState = portraitFramingState,
                portraitDiagnosticMessage = failMsg
            )
        }

        // 11. Inspect the ACTUAL saved output file on disk using streaming/bounded reads
        val actualBytes = if (outputFile.exists()) outputFile.length() else 0L
        val actualSizeKb = actualBytes / 1024.0

        val decodedSavedBitmap = withContext(Dispatchers.IO) {
            if (outputFile.exists() && outputFile.canRead() && actualBytes > 0L) {
                try {
                    outputFile.inputStream().buffered().use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
        }

        val decodeSucceeded = decodedSavedBitmap != null && decodedSavedBitmap.width > 0 && decodedSavedBitmap.height > 0
        val finalWidth = decodedSavedBitmap?.width ?: 0
        val finalHeight = decodedSavedBitmap?.height ?: 0
        val finalAspectRatio = if (finalHeight > 0) finalWidth.toFloat() / finalHeight.toFloat() else 0f

        val isSigOrDoc = rule.documentType != com.example.data.model.DocumentType.PASSPORT_PHOTO &&
            rule.documentType != com.example.data.model.DocumentType.POSTCARD_PHOTO

        val effectiveMaskForSaved = if (backgroundMask != null && finalWidth > 0 && finalHeight > 0) {
            if (backgroundMask.size == finalWidth * finalHeight) {
                backgroundMask
            } else if (backgroundMaskWidth > 0 && backgroundMaskHeight > 0 &&
                backgroundMask.size == backgroundMaskWidth * backgroundMaskHeight
            ) {
                resampleBooleanMask(
                    mask = backgroundMask,
                    srcW = backgroundMaskWidth,
                    srcH = backgroundMaskHeight,
                    dstW = finalWidth,
                    dstH = finalHeight,
                    excludeBottomStripRatio = if (rule.requiresNameAndDateStrip && (candidateName.isNotBlank() || dateOfPhoto.isNotBlank())) 0.18f else 0f
                )
            } else {
                backgroundMask
            }
        } else {
            null
        }

        val isSignatureOrThumbRule = SignatureVisionProcessor.isSignatureOrThumbType(rule.documentType)
        val signatureEvidence = if (decodedSavedBitmap != null && isSignatureOrThumbRule) {
            SignatureVisionProcessor.validateSavedSignatureOrThumbImage(
                savedBitmap = decodedSavedBitmap,
                documentType = rule.documentType,
                extractionResult = signatureExtractionResult
            )
        } else {
            null
        }

        val whitenessReport = try {
            if (decodedSavedBitmap != null) {
                measureBackgroundWhiteness(
                    bitmap = decodedSavedBitmap,
                    isSignatureOrDocument = isSigOrDoc,
                    backgroundMask = effectiveMaskForSaved,
                    maskConfidencePassed = maskConfidencePassed,
                    userPreviewAccepted = userPreviewAccepted,
                    bitmapOperator = bitmapOperator
                )
            } else {
                BackgroundWhitenessReport(
                    measuredNearWhite = false,
                    technicalBackgroundCompliant = false,
                    verifiedBackgroundCompliance = false,
                    whitePixelRatio = 0f,
                    exactWhitePixelRatio = 0f,
                    meanLuminance = 0,
                    isMaskVerified = false,
                    verificationState = "DECODE_FAILED"
                )
            }
        } finally {
            if (decodedSavedBitmap != null && decodedSavedBitmap !== originalBitmap && !decodedSavedBitmap.isRecycled) {
                decodedSavedBitmap.recycle()
            }
        }

        val measuredNearWhite = whitenessReport.measuredNearWhite
        val technicalBackgroundCompliant: Boolean = when {
            !decodeSucceeded -> false
            isSignatureOrThumbRule && signatureEvidence != null -> {
                signatureEvidence.inkPresenceVerified &&
                    signatureEvidence.inkRatioWithinBounds &&
                    signatureEvidence.strokeBoundingBoxFound &&
                    signatureEvidence.paperWhitenessRatio >= SignatureVisionProcessor.MIN_PAPER_WHITENESS_RATIO &&
                    signatureEvidence.paperMeanLuminance >= SignatureVisionProcessor.MIN_PAPER_MEAN_LUMINANCE
            }
            !isSigOrDoc -> {
                // Portrait photo: requires explicit verified segmentation mask + confidence + pixel whiteness
                whitenessReport.technicalBackgroundCompliant
            }
            else -> {
                // Document / ID card
                whitenessReport.technicalBackgroundCompliant ||
                    (effectiveMaskForSaved == null && whitenessReport.measuredNearWhite)
            }
        }
        val legacyVerifiedBackgroundCompliance =
            technicalBackgroundCompliant && (!requiresUserPreviewApproval || userPreviewAccepted)

        // 11b. Format-specific DPI Metadata Verification from the saved file on disk
        val isJpegOutput = compressFormat == Bitmap.CompressFormat.JPEG
        val jfifMetaReadback = if (isJpegOutput) readJfifResolutionMetadata(outputFile) else null
        val exifMetaReadback = if (isJpegOutput) readExifResolutionMetadata(outputFile) else null
        val pngMetaReadback = if (!isJpegOutput) readPngPhysMetadata(outputFile) else null

        val dpiVerified: Boolean
        val finalReportedDpi: Int

        if (isJpegOutput) {
            val jfifMatches = jfifMetaReadback != null &&
                jfifMetaReadback.resolutionUnit == 1 &&
                jfifMetaReadback.xDpi == targetDpi &&
                jfifMetaReadback.yDpi == targetDpi
            val exifMatches = exifMetaReadback != null &&
                exifMetaReadback.resolutionUnit == 2 &&
                exifMetaReadback.xDpi == targetDpi &&
                exifMetaReadback.yDpi == targetDpi
            dpiVerified = jfifMatches && exifMatches
            finalReportedDpi = if (dpiVerified) {
                targetDpi
            } else {
                jfifMetaReadback?.xDpi ?: exifMetaReadback?.xDpi ?: 0
            }
        } else {
            val pngMatches = pngMetaReadback != null &&
                pngMetaReadback.resolutionUnit == 2 &&
                pngMetaReadback.xDpi == targetDpi &&
                pngMetaReadback.yDpi == targetDpi
            dpiVerified = if (dpiExplicitlyRequired) pngMatches else true
            finalReportedDpi = if (pngMatches) targetDpi else (pngMetaReadback?.xDpi ?: 0)
        }

        // 12. Deterministic Validation against Rule on the Saved File
        val validationMessages = mutableListOf<String>()
        val targetMinBytes = targetMinKb.toLong() * 1024L
        val targetMaxBytes = targetMaxKb.toLong() * 1024L

        val sizeWithinMax = !hasConflict && actualBytes in 1L..targetMaxBytes
        val sizeAboveMin = !hasConflict && actualBytes >= targetMinBytes

        if (!decodeSucceeded) {
            validationMessages.add("Saved output file could not be decoded as a valid image.")
        }

        if (hasConflict && conflictReason != null) {
            validationMessages.add(conflictReason!!)
        } else if (!sizeWithinMax) {
            validationMessages.add("File size (${String.format(Locale.US, "%.1f", actualSizeKb)} KB / $actualBytes bytes) exceeds the maximum allowed limit of $targetMaxKb KB.")
        } else if (!sizeAboveMin) {
            validationMessages.add("File size (${String.format(Locale.US, "%.1f", actualSizeKb)} KB / $actualBytes bytes) is below the required portal minimum of $targetMinKb KB.")
        } else {
            validationMessages.add("File size verified: ${String.format(Locale.US, "%.1f", actualSizeKb)} KB ($actualBytes bytes, Allowed: $targetMinKb - $targetMaxKb KB)")
        }

        // Keep pixel dimensions separate from physical print resolution
        val exactDimsMet: Boolean
        if (reqExactW != null && reqExactH != null) {
            if (finalWidth == reqExactW && finalHeight == reqExactH) {
                exactDimsMet = true
                validationMessages.add("Pixel Dimensions verified: $finalWidth x $finalHeight px (Exact match)")
            } else {
                exactDimsMet = false
                if (compressionResult.wasDownscaled) {
                    validationMessages.add("Dimensions Mismatch: Downscaled to $finalWidth x $finalHeight px to satisfy $targetMaxKb KB limit, failing required exact $reqExactW x $reqExactH px.")
                } else {
                    validationMessages.add("Dimensions Mismatch: Saved output ($finalWidth x $finalHeight px) does not match required $reqExactW x $reqExactH px.")
                }
            }
        } else {
            exactDimsMet = true
            validationMessages.add("Pixel Dimensions: $finalWidth x $finalHeight px (Aspect Ratio: ${String.format(Locale.US, "%.2f", finalAspectRatio)})")
        }

        val boundedDimsMet = (rule.minWidthPx == null || finalWidth >= rule.minWidthPx) &&
            (rule.maxWidthPx == null || finalWidth <= rule.maxWidthPx) &&
            (rule.minHeightPx == null || finalHeight >= rule.minHeightPx) &&
            (rule.maxHeightPx == null || finalHeight <= rule.maxHeightPx)
        if (!boundedDimsMet) {
            validationMessages.add("Dimensions ($finalWidth x $finalHeight px) fall outside rule bounds.")
        }

        if (signatureEvidence != null) {
            val inkPct = String.format(Locale.US, "%.1f", signatureEvidence.inkPixelRatio * 100f)
            val minPct = String.format(Locale.US, "%.1f", signatureEvidence.minRequiredInkRatio * 100f)
            val maxPct = String.format(Locale.US, "%.1f", signatureEvidence.maxAllowedInkRatio * 100f)
            val paperWhitePct = (signatureEvidence.paperWhitenessRatio * 100f).toInt()
            if (signatureEvidence.usedGentleFallback) {
                validationMessages.add("Note: Processed via gentle contrast fallback; verify stroke legibility.")
            }
            if (!signatureEvidence.inkPresenceVerified || !signatureEvidence.inkRatioWithinBounds || !signatureEvidence.strokeBoundingBoxFound) {
                validationMessages.add(
                    "Signature/Thumb Validation Warning: Ink coverage is $inkPct% (Allowed: $minPct%–$maxPct%, pixels=${signatureEvidence.verifiedInkPixelCount}, bboxFound=${signatureEvidence.strokeBoundingBoxFound})."
                )
            } else {
                validationMessages.add(
                    "Signature/Thumb Verified (${signatureEvidence.processingMethod.name}): Ink coverage $inkPct% ($minPct%–$maxPct%), Paper whiteness $paperWhitePct% (Avg lum ${signatureEvidence.paperMeanLuminance}/255)."
                )
            }
        }

        // Strict Technical Background Compliance (independent of userPreviewAccepted)
        val whiteBgMet = !rule.requiresWhiteBackground || technicalBackgroundCompliant
        if (rule.requiresWhiteBackground || shouldApplyWhiteBg) {
            val nearWhitePct = (whitenessReport.whitePixelRatio * 100).toInt()
            val exactWhitePct = (whitenessReport.exactWhitePixelRatio * 100).toInt()
            when {
                technicalBackgroundCompliant -> {
                    validationMessages.add(
                        "Background Verified (${whitenessReport.verificationState}): Near-white (>=240): $nearWhitePct%, Exact #FFFFFF: $exactWhitePct%, Avg lum: ${whitenessReport.meanLuminance}/255."
                    )
                }
                measuredNearWhite -> {
                    val reasonDetail = when (whitenessReport.verificationState) {
                        "LOW_MASK_CONFIDENCE" -> "Segmentation mask confidence (${String.format(Locale.US, "%.2f", subjectMaskConfidence)}) or edge uncertainty (${String.format(Locale.US, "%.2f", edgeUncertaintyRatio)}) requires manual review."
                        else -> "No reliable segmentation or ink mask is available to verify full background compliance."
                    }
                    validationMessages.add(
                        "Background Unverified (${whitenessReport.verificationState}): Near-white ($nearWhitePct% >=240, Exact #FFFFFF: $exactWhitePct%, Avg lum: ${whitenessReport.meanLuminance}/255). $reasonDetail"
                    )
                }
                else -> {
                    validationMessages.add(
                        "Background Warning (${whitenessReport.verificationState}): Measured near-white is $nearWhitePct%, Exact #FFFFFF is $exactWhitePct%, Avg lum ${whitenessReport.meanLuminance}/255 (Does not meet white background requirement)."
                    )
                }
            }
        }

        if (isJpegOutput) {
            if (dpiVerified) {
                validationMessages.add("Print Resolution Metadata verified: JFIF=${jfifMetaReadback?.xDpi} DPI, EXIF=${exifMetaReadback?.xDpi}x${exifMetaReadback?.yDpi} DPI (Unit=Inches).")
            } else {
                validationMessages.add("DPI Metadata Mismatch: Expected $targetDpi DPI, read JFIF=${jfifMetaReadback?.xDpi}, EXIF=${exifMetaReadback?.xDpi}x${exifMetaReadback?.yDpi} (unit=${exifMetaReadback?.resolutionUnit}).")
            }
        } else {
            if (pngMetaReadback != null && dpiVerified) {
                validationMessages.add("Print Resolution Metadata verified (PNG pHYs): ${pngMetaReadback.xDpi}x${pngMetaReadback.yDpi} DPI.")
            } else {
                validationMessages.add(
                    "DPI Metadata Limitation: PNG output does not embed physical print resolution (pHYs/EXIF) metadata on disk; requested $targetDpi DPI is unverified. Pixel dimensions ($finalWidth x $finalHeight px) are preserved separately from print DPI."
                )
            }
        }

        val isCompliant = decodeSucceeded &&
            !hasConflict &&
            sizeWithinMax &&
            sizeAboveMin &&
            exactDimsMet &&
            boundedDimsMet &&
            whiteBgMet &&
            dpiVerified

        val faceFramingVerified = !requiresManualCropConfirmation || manualCropConfirmedByUser
        val effectiveUserPreviewAccepted = decodeSucceeded && userPreviewAccepted && faceFramingVerified

        if (!portraitDiagnosticMessage.isNullOrBlank()) {
            validationMessages.add(portraitDiagnosticMessage)
        }
        if (isCompliant && !faceFramingVerified) {
            validationMessages.add("Manual Framing Required: Please select the intended person or confirm manual portrait framing before approving export.")
        }

        val approvalStatus = when {
            !requiresUserPreviewApproval -> com.example.data.model.PreviewApprovalStatus.NOT_REQUIRED
            effectiveUserPreviewAccepted -> com.example.data.model.PreviewApprovalStatus.APPROVED_BY_USER
            else -> com.example.data.model.PreviewApprovalStatus.PENDING_USER_APPROVAL
        }

        val isExportReady =
            isCompliant &&
            (!rule.requiresWhiteBackground || technicalBackgroundCompliant) &&
            faceFramingVerified &&
            (!requiresUserPreviewApproval || effectiveUserPreviewAccepted)

        if (isCompliant && faceFramingVerified && requiresUserPreviewApproval && !effectiveUserPreviewAccepted) {
            validationMessages.add("Preview Approval Pending: Please review the processed preview and accept it to mark export-ready.")
        }

        val status = when {
            !decodeSucceeded -> PreparationStatus.FAILED
            hasConflict -> PreparationStatus.CONFLICT_LIMITS
            !sizeWithinMax -> PreparationStatus.SIZE_EXCEEDED
            !sizeAboveMin -> PreparationStatus.SIZE_BELOW_MIN
            !exactDimsMet || !boundedDimsMet -> PreparationStatus.DIMENSIONS_MISMATCH
            !whiteBgMet -> if (!measuredNearWhite) PreparationStatus.BACKGROUND_NOT_WHITE else PreparationStatus.BACKGROUND_UNVERIFIED
            !dpiVerified -> PreparationStatus.DPI_MISMATCH
            !faceFramingVerified -> PreparationStatus.FACE_FRAMING_CONFIRMATION_REQUIRED
            requiresUserPreviewApproval && !effectiveUserPreviewAccepted -> PreparationStatus.PENDING_PREVIEW_APPROVAL
            else -> PreparationStatus.SUCCESS_PREPARED
        }

        ProcessedFileResult(
            ruleId = rule.id,
            documentType = rule.documentType,
            originalFileName = fileName,
            processedFilePath = outputFile.absolutePath,
            fileFormat = chosenFormat,
            fileSizeBytes = actualBytes,
            fileSizeKb = actualSizeKb,
            widthPx = finalWidth,
            heightPx = finalHeight,
            pageCount = 1,
            isCompliant = isCompliant,
            validationMessages = validationMessages,
            status = status,
            aspectRatio = finalAspectRatio,
            hasConflict = hasConflict,
            conflictReason = conflictReason,
            dpi = finalReportedDpi,
            wasPaddedToMinKb = false,
            measuredNearWhite = measuredNearWhite,
            requiresWhiteBackground = rule.requiresWhiteBackground,
            technicalBackgroundCompliant = technicalBackgroundCompliant,
            requiresUserPreviewApproval = requiresUserPreviewApproval,
            userPreviewAccepted = effectiveUserPreviewAccepted,
            approvalStatus = approvalStatus,
            isExportReady = isExportReady,
            verifiedBackgroundCompliance = legacyVerifiedBackgroundCompliance,
            hasWhiteBackground = technicalBackgroundCompliant,
            backgroundVerificationState = whitenessReport.verificationState,
            nearWhitePixelRatio = whitenessReport.whitePixelRatio,
            exactWhitePixelRatio = whitenessReport.exactWhitePixelRatio,
            backgroundMeanLuminance = whitenessReport.meanLuminance,
            segmentationExecuted = if (isSignatureOrThumbRule) false else (segmentationExecuted || (backgroundMask != null)),
            backgroundReplacementApplied = shouldApplyWhiteBg || backgroundReplacementApplied || alreadyBackgroundReplaced,
            outputBackgroundPixelChecksPassed = measuredNearWhite,
            subjectMaskConfidence = if (isSignatureOrThumbRule) 0f else subjectMaskConfidence,
            edgeUncertaintyRatio = if (isSignatureOrThumbRule) 0f else edgeUncertaintyRatio,
            signatureEvidence = signatureEvidence,
            detectedFaceCount = if (isSignatureOrThumbRule) 0 else detectedFaceCount,
            detectedFacesNorm = if (isSignatureOrThumbRule) emptyList() else detectedFacesNorm.map { RectF(it) },
            detectionBitmapWidthPx = if (isSignatureOrThumbRule) 0 else detectionBitmapWidthPx,
            detectionBitmapHeightPx = if (isSignatureOrThumbRule) 0 else detectionBitmapHeightPx,
            detectionRotationDegrees = if (isSignatureOrThumbRule) 0f else detectionRotationDegrees,
            selectedFaceIndex = if (isSignatureOrThumbRule) null else selectedFaceIndex,
            appliedCropRectNorm = if (isSignatureOrThumbRule) null else appliedCropRectNorm?.let { RectF(it) },
            requiresManualCropConfirmation = if (isSignatureOrThumbRule) false else requiresManualCropConfirmation,
            manualCropConfirmedByUser = if (isSignatureOrThumbRule) false else manualCropConfirmedByUser,
            faceFramingVerified = if (isSignatureOrThumbRule) true else faceFramingVerified,
            portraitFramingState = if (isSignatureOrThumbRule) com.example.data.model.PortraitFramingState.NOT_APPLICABLE else portraitFramingState,
            portraitDiagnosticMessage = if (isSignatureOrThumbRule) null else portraitDiagnosticMessage
        )
    }

    fun resampleBooleanMask(
        mask: BooleanArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        excludeBottomStripRatio: Float = 0f
    ): BooleanArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0 || mask.size != srcW * srcH) {
            return BooleanArray(0)
        }
        val out = BooleanArray(dstW * dstH)
        val maxY = if (excludeBottomStripRatio > 0f) {
            (dstH * (1f - excludeBottomStripRatio)).toInt().coerceIn(1, dstH)
        } else {
            dstH
        }
        for (y in 0 until maxY) {
            val srcY = ((y.toLong() * srcH) / dstH).toInt().coerceIn(0, srcH - 1)
            val srcRowOffset = srcY * srcW
            val dstRowOffset = y * dstW
            for (x in 0 until dstW) {
                val srcX = ((x.toLong() * srcW) / dstW).toInt().coerceIn(0, srcW - 1)
                out[dstRowOffset + x] = mask[srcRowOffset + srcX]
            }
        }
        return out
    }

    data class BackgroundWhitenessReport(
        val measuredNearWhite: Boolean,
        val technicalBackgroundCompliant: Boolean = false,
        val verifiedBackgroundCompliance: Boolean,
        val isWhiteBackground: Boolean = technicalBackgroundCompliant,
        val whitePixelRatio: Float,
        val exactWhitePixelRatio: Float = 0f,
        val meanLuminance: Int,
        val isMaskVerified: Boolean = false,
        val verificationState: String = "UNVERIFIED_PERIMETER_SAMPLE"
    )

    /**
     * Evaluates background pixels on the decoded saved image.
     * - [BackgroundWhitenessReport.technicalBackgroundCompliant] depends strictly on objective
     *   processing and saved-pixel evidence ([backgroundMask], [measuredNearWhite], [maskConfidencePassed])
     *   and NEVER depends on [userPreviewAccepted].
     * - [BackgroundWhitenessReport.verifiedBackgroundCompliance] is retained only for legacy callers
     *   that combined technical verification with [userPreviewAccepted].
     */
    fun measureBackgroundWhiteness(
        bitmap: Bitmap,
        isSignatureOrDocument: Boolean = false,
        backgroundMask: BooleanArray? = null,
        maskConfidencePassed: Boolean = true,
        userPreviewAccepted: Boolean = true,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): BackgroundWhitenessReport {
        if (!bitmapOperator.isValid(bitmap)) {
            return BackgroundWhitenessReport(
                measuredNearWhite = false,
                technicalBackgroundCompliant = false,
                verifiedBackgroundCompliance = false,
                whitePixelRatio = 0f,
                exactWhitePixelRatio = 0f,
                meanLuminance = 0,
                isMaskVerified = false,
                verificationState = "INVALID_BITMAP"
            )
        }
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return BackgroundWhitenessReport(
                measuredNearWhite = false,
                technicalBackgroundCompliant = false,
                verifiedBackgroundCompliance = false,
                whitePixelRatio = 0f,
                exactWhitePixelRatio = 0f,
                meanLuminance = 0,
                isMaskVerified = false,
                verificationState = "EMPTY_IMAGE"
            )
        }

        val pixels = IntArray(width * height)
        if (!bitmapOperator.readPixels(bitmap, pixels, width, height)) {
            return BackgroundWhitenessReport(
                measuredNearWhite = false,
                technicalBackgroundCompliant = false,
                verifiedBackgroundCompliance = false,
                whitePixelRatio = 0f,
                exactWhitePixelRatio = 0f,
                meanLuminance = 0,
                isMaskVerified = false,
                verificationState = "PIXEL_READ_FAILED"
            )
        }

        val hasExplicitMask = backgroundMask != null &&
            backgroundMask.size == pixels.size &&
            backgroundMask.any { it }

        val verificationState = when {
            !hasExplicitMask -> if (isSignatureOrDocument) "UNVERIFIED_DOCUMENT_MARGIN" else "UNVERIFIED_PERIMETER_SAMPLE"
            !maskConfidencePassed -> "LOW_MASK_CONFIDENCE"
            else -> "VERIFIED_MASK"
        }

        var bgCount = 0
        var nearWhiteCount = 0
        var exactWhiteCount = 0
        var lumSum = 0L

        // Exclude bottom 20% on portraits in case a Name & Date strip is present
        val maxPortraitY = (height * 0.80f).toInt().coerceAtLeast(1)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val isBgPixel = when {
                    hasExplicitMask -> backgroundMask!![idx]
                    isSignatureOrDocument -> {
                        x < width * 0.15f || x >= width * 0.85f ||
                            y < height * 0.18f || y >= height * 0.82f
                    }
                    else -> {
                        // Sample outer top and upper-side perimeter bands where background is visible
                        if (y >= maxPortraitY) {
                            false
                        } else {
                            val inTopBand = y < height * 0.12f
                            val inSideBands = (x < width * 0.14f || x >= width * 0.86f) && y < height * 0.65f
                            val inUpperCorners = (x < width * 0.24f || x >= width * 0.76f) && y < height * 0.28f
                            inTopBand || inSideBands || inUpperCorners
                        }
                    }
                }

                if (isBgPixel) {
                    val c = pixels[idx]
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    val lum = ((r * 299 + g * 587 + b * 114) / 1000)
                    val maxChromaDiff = maxOf(r, g, b) - minOf(r, g, b)

                    bgCount++
                    lumSum += lum
                    if (r == 255 && g == 255 && b == 255) {
                        exactWhiteCount++
                    }
                    if (r >= 240 && g >= 240 && b >= 240 && maxChromaDiff <= 15) {
                        nearWhiteCount++
                    }
                }
            }
        }

        if (bgCount == 0) {
            return BackgroundWhitenessReport(
                measuredNearWhite = false,
                technicalBackgroundCompliant = false,
                verifiedBackgroundCompliance = false,
                whitePixelRatio = 0f,
                exactWhitePixelRatio = 0f,
                meanLuminance = 0,
                isMaskVerified = false,
                verificationState = verificationState
            )
        }

        val nearWhiteRatio = nearWhiteCount.toFloat() / bgCount.toFloat()
        val exactWhiteRatio = exactWhiteCount.toFloat() / bgCount.toFloat()
        val meanLum = (lumSum / bgCount).toInt()
        val measuredNearWhite = nearWhiteRatio >= 0.85f && meanLum >= 242
        val technicalCompliance = hasExplicitMask && measuredNearWhite && maskConfidencePassed
        val legacyVerifiedCompliance = technicalCompliance && userPreviewAccepted
        return BackgroundWhitenessReport(
            measuredNearWhite = measuredNearWhite,
            technicalBackgroundCompliant = technicalCompliance,
            verifiedBackgroundCompliance = legacyVerifiedCompliance,
            isWhiteBackground = technicalCompliance,
            whitePixelRatio = nearWhiteRatio,
            exactWhitePixelRatio = exactWhiteRatio,
            meanLuminance = meanLum,
            isMaskVerified = hasExplicitMask && maskConfidencePassed,
            verificationState = verificationState
        )
    }

    /**
     * 100% On-Device Subject & Wall Background Separator + Face Brightness Enhancer (₹0 Cloud Cost).
     * Samples the outer perimeter (top & side edges) to model the wall/curtain background color,
     * replaces background pixels outside the head & shoulder silhouette with pure #FFFFFF white,
     * and applies a subtle studio brightness/contrast lift on the subject's face.
     */
    fun applyAutoWhiteBackgroundAndFaceEnhance(
        src: Bitmap,
        bitmapOperator: PortraitVisionProcessor.BitmapOperator = PortraitVisionProcessor.activeBitmapOperator
    ): Bitmap {
        if (!bitmapOperator.isValid(src)) {
            throw IllegalStateException("Portrait background processing failed: source bitmap is invalid or recycled.")
        }
        val width = src.width
        val height = src.height
        if (width < 16 || height < 16) return src

        val pixels = IntArray(width * height)
        if (!bitmapOperator.readPixels(src, pixels, width, height)) {
            throw IllegalStateException("Portrait background processing failed: could not read pixels from bitmap.")
        }
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        // 1. Sample top & upper-side perimeter pixels to learn the wall/background color
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0L
        val borderW = (width * 0.08f).toInt().coerceAtLeast(2)
        val borderH = (height * 0.08f).toInt().coerceAtLeast(2)

        for (y in 0 until (height * 0.65f).toInt()) {
            for (x in 0 until width) {
                if (y < borderH || x < borderW || x >= width - borderW) {
                    val c = pixels[y * width + x]
                    sumR += Color.red(c)
                    sumG += Color.green(c)
                    sumB += Color.blue(c)
                    count++
                }
            }
        }

        val bgR = if (count > 0) (sumR / count).toInt() else 240
        val bgG = if (count > 0) (sumG / count).toInt() else 240
        val bgB = if (count > 0) (sumB / count).toInt() else 240

        // Center of headellipse & shoulder trapezoid in passport framing
        val headCenterX = width * 0.50f
        val headCenterY = height * 0.40f
        val headRadiusX = width * 0.30f
        val headRadiusY = height * 0.32f

        val shoulderCenterY = height * 0.88f
        val shoulderRadiusX = width * 0.46f
        val shoulderRadiusY = height * 0.28f

        val colorToleranceSq = 48 * 48

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val c = pixels[idx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)

                // Normalized distance to head oval and shoulder arc
                val dxHead = (x - headCenterX) / headRadiusX
                val dyHead = (y - headCenterY) / headRadiusY
                val distHead = dxHead * dxHead + dyHead * dyHead

                val dxShoulder = (x - headCenterX) / shoulderRadiusX
                val dyShoulder = (y - shoulderCenterY) / shoulderRadiusY
                val distShoulder = if (y >= headCenterY) (dxShoulder * dxShoulder + dyShoulder * dyShoulder) else 99f

                val minSubjectDist = kotlin.math.min(distHead, distShoulder)

                val dr = r - bgR
                val dg = g - bgG
                val db = b - bgB
                val colorDistSq = dr * dr + dg * dg + db * db

                val isOuterWallZone = minSubjectDist > 1.28f
                val isBorderSimilarToBg = minSubjectDist > 0.88f && colorDistSq <= colorToleranceSq

                if (isOuterWallZone && colorDistSq <= colorToleranceSq * 2) {
                    // Pure #FFFFFF white background
                    pixels[idx] = Color.WHITE
                } else if (isBorderSimilarToBg) {
                    // Smooth blend toward pure white near hair/shoulder edge
                    val alpha = ((minSubjectDist - 0.88f) / 0.40f).coerceIn(0f, 1f)
                    val blendR = (r + (255 - r) * alpha).toInt().coerceIn(0, 255)
                    val blendG = (g + (255 - g) * alpha).toInt().coerceIn(0, 255)
                    val blendB = (b + (255 - b) * alpha).toInt().coerceIn(0, 255)
                    pixels[idx] = Color.rgb(blendR, blendG, blendB)
                } else {
                    // Foreground face/subject: apply gentle studio lighting boost (+6 brightness, 1.04x contrast)
                    val liftR = (((r - 128) * 1.04f) + 128 + 5f).toInt().coerceIn(0, 255)
                    val liftG = (((g - 128) * 1.04f) + 128 + 5f).toInt().coerceIn(0, 255)
                    val liftB = (((b - 128) * 1.04f) + 128 + 5f).toInt().coerceIn(0, 255)
                    pixels[idx] = Color.rgb(liftR, liftG, liftB)
                }
            }
        }

        output.setPixels(pixels, 0, width, 0, 0, width, height)
        return output
    }

    /**
     * Cleans up scanned signatures by detecting the bounding box of non-white pixels
     * and trimming away unnecessary paper borders while protecting thin ink strokes.
     */
    fun cropBlankMargins(src: Bitmap, paddingPercent: Float = 0.08f): Bitmap {
        val width = src.width
        val height = src.height
        var minX = width
        var minY = height
        var maxX = 0
        var maxY = 0

        val pixels = IntArray(width * height)
        src.getPixels(pixels, 0, width, 0, 0, width, height)

        var foundContent = false
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = pixels[y * width + x]
                val r = Color.red(color)
                val g = Color.green(color)
                val b = Color.blue(color)
                val brightness = (r * 0.299 + g * 0.587 + b * 0.114).toInt()

                // Consider pixel as ink if brightness is less than 225
                if (brightness < 225) {
                    foundContent = true
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (!foundContent || minX >= maxX || minY >= maxY) return src

        // Add comfortable breathing margin so strokes are never clipped
        val padX = ((maxX - minX) * paddingPercent).toInt().coerceAtLeast(10)
        val padY = ((maxY - minY) * paddingPercent).toInt().coerceAtLeast(10)

        val cropLeft = (minX - padX).coerceAtLeast(0)
        val cropTop = (minY - padY).coerceAtLeast(0)
        val cropRight = (maxX + padX).coerceAtMost(width)
        val cropBottom = (maxY + padY).coerceAtMost(height)

        val cropW = cropRight - cropLeft
        val cropH = cropBottom - cropTop

        return if (cropW > 16 && cropH > 16) {
            Bitmap.createBitmap(src, cropLeft, cropTop, cropW, cropH)
        } else {
            src
        }
    }

    /**
     * User-controllable signature enhancer with Adaptive Shadow Removal:
     * - Normalizes uneven mobile shadows across the paper into 100% pure white (#FFFFFF)
     * - Darkens and deepens ink strokes without destroying thin lines
     * - Supports preserving original pen color (Blue/Black ink) or pure Black ink
     */
    fun adjustSignatureLighting(
        src: Bitmap,
        contrastFactor: Float,
        brightnessOffset: Float,
        inkThreshold: Int,
        preserveInkColor: Boolean
    ): Bitmap {
        val width = src.width
        val height = src.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        src.getPixels(pixels, 0, width, 0, 0, width, height)

        val paperWhitePoint = (inkThreshold + 15).coerceAtMost(245)

        for (i in pixels.indices) {
            val c = pixels[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            val lum = (r * 0.299 + g * 0.587 + b * 0.114).toInt()

            if (lum >= paperWhitePoint) {
                // Pure clean white paper background (#FFFFFF)
                pixels[i] = Color.WHITE
            } else {
                // Ink stroke: deepen according to contrast and inkThreshold
                if (preserveInkColor) {
                    val inkRatio = (lum.toFloat() / paperWhitePoint.toFloat()).coerceIn(0f, 1f)
                    val darkenedRatio = Math.pow(inkRatio.toDouble(), contrastFactor.toDouble().coerceAtLeast(0.5)).toFloat()

                    val newR = ((r * darkenedRatio) + brightnessOffset).toInt().coerceIn(0, 255)
                    val newG = ((g * darkenedRatio) + brightnessOffset).toInt().coerceIn(0, 255)
                    val newB = ((b * darkenedRatio) + brightnessOffset).toInt().coerceIn(0, 255)
                    pixels[i] = Color.rgb(newR, newG, newB)
                } else {
                    // High-contrast clean black ink
                    val newLum = ((lum * (1f / contrastFactor)) + brightnessOffset).toInt().coerceIn(0, 255)
                    val finalVal = if (newLum < inkThreshold) (newLum * 0.55f).toInt().coerceIn(0, 255) else 255
                    pixels[i] = Color.rgb(finalVal, finalVal, finalVal)
                }
            }
        }

        output.setPixels(pixels, 0, width, 0, 0, width, height)
        return output
    }

    /**
     * Adds candidate name and DOP (Date of Photo) strip at the bottom of the photo.
     */
    fun addNameAndDateStrip(src: Bitmap, name: String, date: String): Bitmap {
        val width = src.width
        val height = src.height
        val stripHeight = (height * 0.18f).toInt().coerceAtLeast(36)

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)

        canvas.drawBitmap(src, 0f, 0f, null)

        val stripPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, (height - stripHeight).toFloat(), width.toFloat(), height.toFloat(), stripPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        val formattedDate = if (date.isNotBlank()) date else SimpleDateFormat("dd-MM-yyyy", Locale.US).format(Date())

        if (name.isNotBlank() && date.isNotBlank()) {
            val textSize = (stripHeight * 0.38f).coerceIn(11f, 32f)
            textPaint.textSize = textSize
            val nameY = height - stripHeight + textSize + (stripHeight * 0.12f)
            canvas.drawText(name.uppercase(Locale.US), (width / 2).toFloat(), nameY, textPaint)

            val dateText = "DOP: $formattedDate"
            val dateY = nameY + textSize + (stripHeight * 0.08f)
            textPaint.textSize = (textSize * 0.85f).coerceIn(10f, 28f)
            canvas.drawText(dateText, (width / 2).toFloat(), dateY, textPaint)
        } else {
            val text = if (name.isNotBlank()) name.uppercase(Locale.US) else "DOP: $formattedDate"
            val textSize = (stripHeight * 0.45f).coerceIn(12f, 34f)
            textPaint.textSize = textSize
            val textY = height - (stripHeight / 2) + (textSize / 3)
            canvas.drawText(text, (width / 2).toFloat(), textY, textPaint)
        }

        return result
    }

    fun applyGrayscale(src: Bitmap): Bitmap {
        val bmpGrayscale = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmpGrayscale)
        val paint = Paint()
        val cm = ColorMatrix().apply { setSaturation(0f) }
        paint.colorFilter = ColorMatrixColorFilter(cm)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return bmpGrayscale
    }

    fun applyHighContrastMonochrome(src: Bitmap, threshold: Int = 180): Bitmap {
        val width = src.width
        val height = src.height
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        src.getPixels(pixels, 0, width, 0, 0, width, height)

        for (i in pixels.indices) {
            val c = pixels[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            val lum = (r * 0.299 + g * 0.587 + b * 0.114).toInt()
            pixels[i] = if (lum > threshold) Color.WHITE else Color.BLACK
        }
        output.setPixels(pixels, 0, width, 0, 0, width, height)
        return output
    }

    fun applyMagicDocFilter(src: Bitmap): Bitmap {
        return adjustSignatureLighting(
            src = src,
            contrastFactor = 1.35f,
            brightnessOffset = 2f,
            inkThreshold = 190,
            preserveInkColor = true
        )
    }

    /**
     * Combines a candidate's Passport Photo (top) and Signature (bottom) into a single Joint Image
     * required by several State & Central exam portals.
     * Safely recycles all intermediate bitmaps while preserving caller-owned [photoBitmap] and [signatureBitmap].
     */
    suspend fun createJointPhotoAndSignature(
        context: Context,
        photoBitmap: Bitmap,
        signatureBitmap: Bitmap,
        targetWidthPx: Int = 350,
        targetHeightPx: Int = 550,
        minKb: Int = 20,
        maxKb: Int = 50,
        dpi: Int = 300,
        candidateName: String = "",
        dateOfPhoto: String = ""
    ): ProcessedFileResult = withContext(Dispatchers.Default) {
        val safeW = targetWidthPx.coerceAtLeast(150)
        val safeH = targetHeightPx.coerceAtLeast(220)
        val photoAreaH = (safeH * 0.78f).toInt()
        val signAreaH = safeH - photoAreaH

        val protectedSources = setOf(photoBitmap, signatureBitmap)
        val combined = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        var workingPhoto: Bitmap? = null
        var workingSign: Bitmap? = null

        try {
            val canvas = Canvas(combined)
            canvas.drawColor(Color.WHITE)

            // Prepare top photo portion with safe intermediate bitmap replacement
            val ratioCroppedPhoto = cropToAspectRatio(photoBitmap, safeW.toFloat() / photoAreaH.toFloat())
            workingPhoto = ratioCroppedPhoto
            val scaledPhoto = Bitmap.createScaledBitmap(workingPhoto, safeW, photoAreaH, true)
            workingPhoto = replaceIntermediateBitmap(workingPhoto, scaledPhoto, photoBitmap, protectedSources)
            if (candidateName.isNotBlank() || dateOfPhoto.isNotBlank()) {
                val stripPhoto = addNameAndDateStrip(workingPhoto, candidateName, dateOfPhoto)
                workingPhoto = replaceIntermediateBitmap(workingPhoto, stripPhoto, photoBitmap, protectedSources)
            }
            canvas.drawBitmap(workingPhoto, 0f, 0f, null)

            // Draw clean divider line
            val dividerPaint = Paint().apply {
                color = Color.rgb(203, 213, 225)
                strokeWidth = 2f
            }
            canvas.drawLine(0f, photoAreaH.toFloat(), safeW.toFloat(), photoAreaH.toFloat(), dividerPaint)

            // Prepare bottom cleaned signature portion with safe intermediate bitmap replacement
            val trimmedSign = cropBlankMargins(signatureBitmap)
            workingSign = trimmedSign
            val cleanedSign = adjustSignatureLighting(workingSign, 1.3f, 0f, 185, true)
            workingSign = replaceIntermediateBitmap(workingSign, cleanedSign, signatureBitmap, protectedSources)
            val pad = 8
            val availSignW = (safeW - pad * 2).coerceAtLeast(40)
            val availSignH = (signAreaH - pad * 2).coerceAtLeast(24)
            val scaledSign = Bitmap.createScaledBitmap(workingSign, availSignW, availSignH, true)
            workingSign = replaceIntermediateBitmap(workingSign, scaledSign, signatureBitmap, protectedSources)
            canvas.drawBitmap(workingSign, pad.toFloat(), (photoAreaH + pad).toFloat(), null)
        } finally {
            if (workingPhoto != null && !protectedSources.contains(workingPhoto) && !workingPhoto.isRecycled) {
                workingPhoto.recycle()
            }
            if (workingSign != null && !protectedSources.contains(workingSign) && !workingSign.isRecycled) {
                workingSign.recycle()
            }
        }

        val jointRule = DocumentRule(
            id = "joint_photo_sign_${System.currentTimeMillis()}",
            documentType = com.example.data.model.DocumentType.PASSPORT_PHOTO,
            allowedFormats = listOf(FileFormat.JPG),
            minKb = minKb,
            maxKb = maxKb,
            exactWidthPx = safeW,
            exactHeightPx = safeH,
            dpi = dpi,
            requiresWhiteBackground = false
        )

        try {
            processImageForRule(
                context = context,
                originalBitmap = combined,
                rule = jointRule,
                customTargetKb = maxKb,
                customWidthPx = safeW,
                customHeightPx = safeH,
                enforceProportional = false,
                customDpi = dpi
            )
        } finally {
            if (!combined.isRecycled && !protectedSources.contains(combined)) {
                combined.recycle()
            }
        }
    }

    /**
     * Generates a Printable 300 DPI Sheet containing 8 or 12 tiled passport photos with cut guides
     * on a 4x6 inch (1200x1800 px) or A4 (1654x2339 px) canvas for ₹10 shop printing.
     * Safely recycles all intermediate bitmaps while preserving caller-owned [photoBitmap].
     */
    suspend fun createPrintablePassportSheet(
        context: Context,
        photoBitmap: Bitmap,
        photoCount: Int = 8, // 8 or 12
        dpi: Int = 300
    ): ProcessedFileResult = withContext(Dispatchers.Default) {
        val cols = if (photoCount >= 12) 3 else 2
        val rows = 4
        val sheetW = if (photoCount >= 12) 1500 else 1200
        val sheetH = 1800

        val sheetBitmap = Bitmap.createBitmap(sheetW, sheetH, Bitmap.Config.ARGB_8888)
        var workingTile: Bitmap? = null

        val rawBytes: ByteArray = try {
            val canvas = Canvas(sheetBitmap)
            canvas.drawColor(Color.WHITE)

            val marginX = 48
            val marginY = 48
            val gapX = 28
            val gapY = 28

            val cellW = (sheetW - marginX * 2 - gapX * (cols - 1)) / cols
            val cellH = (sheetH - marginY * 2 - gapY * (rows - 1)) / rows

            val croppedTile = cropToAspectRatio(photoBitmap, cellW.toFloat() / cellH.toFloat())
            workingTile = croppedTile
            val tileBmp = Bitmap.createScaledBitmap(workingTile, cellW, cellH, true)
            workingTile = replaceIntermediateBitmap(workingTile, tileBmp, photoBitmap)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(148, 163, 184)
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }

            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val left = marginX + c * (cellW + gapX)
                    val top = marginY + r * (cellH + gapY)
                    canvas.drawBitmap(workingTile, left.toFloat(), top.toFloat(), null)
                    canvas.drawRect(
                        left.toFloat(),
                        top.toFloat(),
                        (left + cellW).toFloat(),
                        (top + cellH).toFloat(),
                        borderPaint
                    )
                }
            }

            val stream = ByteArrayOutputStream()
            sheetBitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)
            injectJfifDpiHeader(stream.toByteArray(), dpi)
        } finally {
            if (workingTile != null && workingTile !== photoBitmap && !workingTile.isRecycled) {
                workingTile.recycle()
            }
            if (!sheetBitmap.isRecycled && sheetBitmap !== photoBitmap) {
                sheetBitmap.recycle()
            }
        }

        val fileName = "formready_print_sheet_${photoCount}photos_${System.currentTimeMillis()}.jpg"
        val docsDir = File(context.cacheDir, "prepared_docs").apply { mkdirs() }
        val outputFile = File(docsDir, fileName)
        withContext(Dispatchers.IO) {
            FileOutputStream(outputFile).use { it.write(rawBytes) }
        }

        val sizeBytes = outputFile.length()
        val sizeKb = sizeBytes / 1024.0
        val jfifDpi = readJfifDpiHeader(outputFile)
        val exifDpi = readExifDpi(outputFile)
        val verifiedDpi = if (jfifDpi == dpi && exifDpi == dpi) dpi else (jfifDpi ?: exifDpi ?: 0)

        ProcessedFileResult(
            ruleId = "print_sheet_${photoCount}",
            documentType = com.example.data.model.DocumentType.POSTCARD_PHOTO,
            originalFileName = fileName,
            processedFilePath = outputFile.absolutePath,
            fileFormat = FileFormat.JPG,
            fileSizeBytes = sizeBytes,
            fileSizeKb = sizeKb,
            widthPx = sheetW,
            heightPx = sheetH,
            pageCount = 1,
            isCompliant = verifiedDpi == dpi && sizeBytes > 0L,
            validationMessages = listOf(
                "Printable Sheet Ready: $photoCount Passport Photos ($cols x $rows grid)",
                "Pixel Dimensions: $sheetW x $sheetH px • Print Resolution: $verifiedDpi DPI (${String.format(Locale.US, "%.1f", sizeKb)} KB)"
            ),
            status = if (verifiedDpi == dpi) PreparationStatus.SUCCESS_PREPARED else PreparationStatus.DPI_MISMATCH,
            dpi = verifiedDpi,
            measuredNearWhite = true,
            verifiedBackgroundCompliance = false,
            hasWhiteBackground = false,
            backgroundVerificationState = "PRINT_SHEET_CANVAS"
        )
    }

    /**
     * 1-Click Direct Save to Device Gallery / Downloads via Android MediaStore (Zero Watermark).
     */
    suspend fun saveFileToGalleryMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String = "image/jpeg"
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!sourceFile.exists() || sourceFile.length() <= 0L) {
                return@withContext Result.failure(IllegalArgumentException("Source file is missing"))
            }
            val resolver = context.contentResolver
            if (mimeType == "application/pdf" && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/FormReadyAI")
                }
                val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { it.copyTo(out) }
                    }
                    return@withContext Result.success("Saved to Downloads/FormReadyAI/$displayName")
                }
            } else if (mimeType.startsWith("image/")) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, mimeType)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/FormReadyAI")
                    }
                }
                val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { it.copyTo(out) }
                    }
                    return@withContext Result.success("Saved to Gallery (Pictures/FormReadyAI/$displayName)")
                }
            }

            // Fallback to app external files / public exports directory
            val fallbackDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "FormReadyAI_Downloads").apply { mkdirs() }
            val destFile = File(fallbackDir, displayName)
            sourceFile.copyTo(destFile, overwrite = true)
            Result.success("Saved to ${destFile.name}")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Reads at most [maxBytes] from the beginning of [file] using a bounded buffer
     * to avoid unnecessary full-file `readBytes()` allocations on large output files.
     */
    private fun readBoundedHeaderBytes(file: File, maxBytes: Int = 8192): ByteArray {
        if (!file.exists() || !file.canRead() || maxBytes <= 0) return ByteArray(0)
        val cap = minOf(file.length(), maxBytes.toLong()).toInt()
        if (cap <= 0) return ByteArray(0)
        val buffer = ByteArray(cap)
        var offset = 0
        file.inputStream().use { input ->
            while (offset < cap) {
                val read = input.read(buffer, offset, cap - offset)
                if (read <= 0) break
                offset += read
            }
        }
        return if (offset == cap) buffer else buffer.copyOf(offset)
    }

    /**
     * Injects exact DPI (e.g., 200 DPI, 300 DPI, or 600 DPI) into BOTH the JPEG JFIF APP0 segment header
     * AND the EXIF APP1 (TIFF IFD0 XResolution, YResolution, ResolutionUnit=2) segment so portals that
     * inspect either JFIF or EXIF headers validate the exact resolution metadata.
     */
    fun injectJfifDpiHeader(jpegBytes: ByteArray, dpi: Int): ByteArray {
        if (jpegBytes.size < 20) return jpegBytes
        if (jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) return jpegBytes

        val safeDpi = dpi.coerceIn(72, 1200)
        val hi = ((safeDpi shr 8) and 0xFF).toByte()
        val lo = (safeDpi and 0xFF).toByte()

        // 1. Update existing JFIF APP0 if present, or prepare a standard 18-byte APP0 segment
        var working = jpegBytes.copyOf()
        var foundJfif = false
        val limit = kotlin.math.min(working.size - 12, 512)
        for (i in 2 until limit) {
            if (working[i] == 'J'.code.toByte() &&
                working[i + 1] == 'F'.code.toByte() &&
                working[i + 2] == 'I'.code.toByte() &&
                working[i + 3] == 'F'.code.toByte() &&
                working[i + 4] == 0.toByte()
            ) {
                working[i + 7] = 1.toByte() // Units = 1 (dots per inch)
                working[i + 8] = hi
                working[i + 9] = lo
                working[i + 10] = hi
                working[i + 11] = lo
                foundJfif = true
                break
            }
        }

        if (!foundJfif) {
            val app0 = byteArrayOf(
                0xFF.toByte(), 0xE0.toByte(),
                0x00, 0x10, // Length = 16
                'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
                0x01, 0x01, // Version 1.1
                0x01,       // Units = 1 (DPI)
                hi, lo,     // Xdensity
                hi, lo,     // Ydensity
                0x00, 0x00  // No thumbnail
            )
            val withApp0 = ByteArray(working.size + app0.size)
            withApp0[0] = working[0]
            withApp0[1] = working[1]
            System.arraycopy(app0, 0, withApp0, 2, app0.size)
            System.arraycopy(working, 2, withApp0, 2 + app0.size, working.size - 2)
            working = withApp0
        }

        // 2. Inject or update standard EXIF APP1 segment (TIFF IFD0 with XResolution, YResolution, ResolutionUnit=2)
        val app1Exif = buildExifApp1DpiSegment(safeDpi)
        // Insert APP1 right after APP0 (at offset 20 if standard 18-byte APP0 follows 2-byte SOI)
        val insertPos = if (working.size >= 20 && working[2] == 0xFF.toByte() && working[3] == 0xE0.toByte()) {
            val app0Len = ((working[4].toInt() and 0xFF) shl 8) or (working[5].toInt() and 0xFF)
            (2 + 2 + app0Len).coerceAtMost(working.size)
        } else {
            2
        }

        val combined = ByteArray(working.size + app1Exif.size)
        System.arraycopy(working, 0, combined, 0, insertPos)
        System.arraycopy(app1Exif, 0, combined, insertPos, app1Exif.size)
        System.arraycopy(working, insertPos, combined, insertPos + app1Exif.size, working.size - insertPos)
        return combined
    }

    /**
     * Builds a standards-compliant 76-byte JPEG APP1 Exif segment containing a Big-Endian ("MM")
     * TIFF IFD0 with XResolution (0x011A), YResolution (0x011B), and ResolutionUnit (0x0128 = 2 / Inches).
     */
    private fun buildExifApp1DpiSegment(dpi: Int): ByteArray {
        val hi = ((dpi shr 8) and 0xFF).toByte()
        val lo = (dpi and 0xFF).toByte()
        return byteArrayOf(
            // APP1 Marker + Length (74 = 0x004A)
            0xFF.toByte(), 0xE1.toByte(),
            0x00, 0x4A,
            // Exif Header ("Exif\0\0")
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00,
            // TIFF Header (offset 0..7): Big-Endian "MM", magic 42, IFD0 at offset 8
            'M'.code.toByte(), 'M'.code.toByte(),
            0x00, 0x2A,
            0x00, 0x00, 0x00, 0x08,
            // IFD0 Entry Count = 3 (offset 8..9)
            0x00, 0x03,
            // Entry 1 (offset 10..21): Tag 0x011A (XResolution), Type 5 (RATIONAL), Count 1, Value Offset 50 (0x32)
            0x01, 0x1A, 0x00, 0x05, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x32,
            // Entry 2 (offset 22..33): Tag 0x011B (YResolution), Type 5 (RATIONAL), Count 1, Value Offset 58 (0x3A)
            0x01, 0x1B, 0x00, 0x05, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3A,
            // Entry 3 (offset 34..45): Tag 0x0128 (ResolutionUnit), Type 3 (SHORT), Count 1, Value = 2 (Inches)
            0x01, 0x28, 0x00, 0x03, 0x00, 0x00, 0x00, 0x01, 0x00, 0x02, 0x00, 0x00,
            // Next IFD Offset = 0 (offset 46..49)
            0x00, 0x00, 0x00, 0x00,
            // XResolution Rational (offset 50..57): dpi / 1
            0x00, 0x00, hi, lo, 0x00, 0x00, 0x00, 0x01,
            // YResolution Rational (offset 58..65): dpi / 1
            0x00, 0x00, hi, lo, 0x00, 0x00, 0x00, 0x01
        )
    }

    data class ExifResolutionMetadata(
        val xDpi: Int,
        val yDpi: Int,
        val resolutionUnit: Int
    )

    /**
     * Reads Xdensity, Ydensity, and density units (1 = DPI / dots per inch) from a JPEG's JFIF APP0 header
     * using bounded header bytes from [file] without reading the entire file into memory.
     */
    fun readJfifResolutionMetadata(file: File): ExifResolutionMetadata? {
        val header = readBoundedHeaderBytes(file, 4096)
        return readJfifResolutionMetadata(header)
    }

    /**
     * Reads Xdensity, Ydensity, and density units (1 = DPI / dots per inch) from a JPEG's JFIF APP0 header.
     */
    fun readJfifResolutionMetadata(jpegBytes: ByteArray): ExifResolutionMetadata? {
        if (jpegBytes.size < 20) return null
        val limit = kotlin.math.min(jpegBytes.size - 12, 4096)
        for (i in 2 until limit) {
            if (jpegBytes[i] == 'J'.code.toByte() &&
                jpegBytes[i + 1] == 'F'.code.toByte() &&
                jpegBytes[i + 2] == 'I'.code.toByte() &&
                jpegBytes[i + 3] == 'F'.code.toByte() &&
                jpegBytes[i + 4] == 0.toByte()
            ) {
                val units = jpegBytes[i + 7].toInt() and 0xFF
                val xDpi = ((jpegBytes[i + 8].toInt() and 0xFF) shl 8) or (jpegBytes[i + 9].toInt() and 0xFF)
                val yDpi = ((jpegBytes[i + 10].toInt() and 0xFF) shl 8) or (jpegBytes[i + 11].toInt() and 0xFF)
                if (xDpi > 0 && yDpi > 0) {
                    return ExifResolutionMetadata(xDpi = xDpi, yDpi = yDpi, resolutionUnit = units)
                }
            }
        }
        return null
    }

    /**
     * Reads the DPI value from a JPEG file's JFIF APP0 header using bounded header reads, or returns null if not present.
     */
    fun readJfifDpiHeader(file: File): Int? {
        val meta = readJfifResolutionMetadata(file) ?: return null
        return if (meta.resolutionUnit == 1 && meta.xDpi == meta.yDpi) meta.xDpi else null
    }

    /**
     * Reads the DPI value from a JPEG's JFIF APP0 header, or returns null if not present.
     */
    fun readJfifDpiHeader(jpegBytes: ByteArray): Int? {
        val meta = readJfifResolutionMetadata(jpegBytes) ?: return null
        return if (meta.resolutionUnit == 1 && meta.xDpi == meta.yDpi) meta.xDpi else null
    }

    /**
     * Reads EXIF XResolution, YResolution, and ResolutionUnit (2 = Inches, 3 = Centimeters)
     * from a saved JPEG file on disk using [ExifInterface] and a bounded 8 KB header fallback.
     */
    fun readExifResolutionMetadata(file: File): ExifResolutionMetadata? {
        if (!file.exists() || !file.canRead()) return null
        try {
            val exif = ExifInterface(file.absolutePath)
            val xRat = exif.getAttribute(ExifInterface.TAG_X_RESOLUTION)
            val yRat = exif.getAttribute(ExifInterface.TAG_Y_RESOLUTION)
            val unitAttr = exif.getAttributeInt(ExifInterface.TAG_RESOLUTION_UNIT, -1)
            val xParsed = parseExifRationalToInt(xRat)
            val yParsed = parseExifRationalToInt(yRat)
            if (xParsed != null && yParsed != null && unitAttr > 0) {
                return ExifResolutionMetadata(xDpi = xParsed, yDpi = yParsed, resolutionUnit = unitAttr)
            }
        } catch (_: Exception) {
        }

        // Bounded fallback: read at most 8192 header bytes to inspect APP1 "Exif\0\0" Big-Endian TIFF IFD0
        return try {
            val bytes = readBoundedHeaderBytes(file, 8192)
            if (bytes.size < 64) return null
            val limit = kotlin.math.min(bytes.size - 64, 4096)
            for (i in 2 until limit) {
                if (bytes[i] == 'E'.code.toByte() &&
                    bytes[i + 1] == 'x'.code.toByte() &&
                    bytes[i + 2] == 'i'.code.toByte() &&
                    bytes[i + 3] == 'f'.code.toByte() &&
                    bytes[i + 4] == 0.toByte() &&
                    bytes[i + 5] == 0.toByte()
                ) {
                    val tiffStart = i + 6
                    if (tiffStart + 58 <= bytes.size &&
                        bytes[tiffStart] == 'M'.code.toByte() &&
                        bytes[tiffStart + 1] == 'M'.code.toByte()
                    ) {
                        val entryCount = ((bytes[tiffStart + 8].toInt() and 0xFF) shl 8) or (bytes[tiffStart + 9].toInt() and 0xFF)
                        var xDpi: Int? = null
                        var yDpi: Int? = null
                        var resUnit: Int? = null
                        for (e in 0 until entryCount) {
                            val entryPos = tiffStart + 10 + (e * 12)
                            if (entryPos + 12 <= bytes.size) {
                                val tag = ((bytes[entryPos].toInt() and 0xFF) shl 8) or (bytes[entryPos + 1].toInt() and 0xFF)
                                when (tag) {
                                    0x011A, 0x011B -> {
                                        val valOffset = ((bytes[entryPos + 8].toInt() and 0xFF) shl 24) or
                                            ((bytes[entryPos + 9].toInt() and 0xFF) shl 16) or
                                            ((bytes[entryPos + 10].toInt() and 0xFF) shl 8) or
                                            (bytes[entryPos + 11].toInt() and 0xFF)
                                        val ratPos = tiffStart + valOffset
                                        if (ratPos + 8 <= bytes.size) {
                                            val num = ((bytes[ratPos].toInt() and 0xFF) shl 24) or
                                                ((bytes[ratPos + 1].toInt() and 0xFF) shl 16) or
                                                ((bytes[ratPos + 2].toInt() and 0xFF) shl 8) or
                                                (bytes[ratPos + 3].toInt() and 0xFF)
                                            val den = (((bytes[ratPos + 4].toInt() and 0xFF) shl 24) or
                                                ((bytes[ratPos + 5].toInt() and 0xFF) shl 16) or
                                                ((bytes[ratPos + 6].toInt() and 0xFF) shl 8) or
                                                (bytes[ratPos + 7].toInt() and 0xFF)).coerceAtLeast(1)
                                            val dpiVal = (num / den).takeIf { it > 0 }
                                            if (tag == 0x011A) xDpi = dpiVal else yDpi = dpiVal
                                        }
                                    }
                                    0x0128 -> {
                                        resUnit = ((bytes[entryPos + 8].toInt() and 0xFF) shl 8) or (bytes[entryPos + 9].toInt() and 0xFF)
                                    }
                                }
                            }
                        }
                        if (xDpi != null && yDpi != null && resUnit != null) {
                            return ExifResolutionMetadata(xDpi = xDpi, yDpi = yDpi, resolutionUnit = resUnit)
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Streams PNG chunk headers (`IHDR`, `pHYs`, etc.) from [file] using bounded reads to check whether
     * physical pixel density (`pHYs` chunk with unit = 1 / meter) is actually present on disk.
     * Returns null if no valid `pHYs` chunk exists (e.g., standard Android `Bitmap.CompressFormat.PNG` output).
     */
    fun readPngPhysMetadata(file: File): ExifResolutionMetadata? {
        if (!file.exists() || !file.canRead() || file.length() < 33L) return null
        return try {
            val header = readBoundedHeaderBytes(file, 4096)
            if (header.size < 33) return null
            val pngSig = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
            )
            for (i in pngSig.indices) {
                if (header[i] != pngSig[i]) return null
            }
            var pos = 8
            while (pos + 12 <= header.size) {
                val len = ((header[pos].toInt() and 0xFF) shl 24) or
                    ((header[pos + 1].toInt() and 0xFF) shl 16) or
                    ((header[pos + 2].toInt() and 0xFF) shl 8) or
                    (header[pos + 3].toInt() and 0xFF)
                if (len < 0) return null
                val type0 = header[pos + 4].toInt().toChar()
                val type1 = header[pos + 5].toInt().toChar()
                val type2 = header[pos + 6].toInt().toChar()
                val type3 = header[pos + 7].toInt().toChar()
                val chunkType = "$type0$type1$type2$type3"
                val dataStart = pos + 8
                if (chunkType == "pHYs" && len == 9 && dataStart + 9 <= header.size) {
                    val ppuX = ((header[dataStart].toInt() and 0xFF).toLong() shl 24) or
                        ((header[dataStart + 1].toInt() and 0xFF).toLong() shl 16) or
                        ((header[dataStart + 2].toInt() and 0xFF).toLong() shl 8) or
                        (header[dataStart + 3].toInt() and 0xFF).toLong()
                    val ppuY = ((header[dataStart + 4].toInt() and 0xFF).toLong() shl 24) or
                        ((header[dataStart + 5].toInt() and 0xFF).toLong() shl 16) or
                        ((header[dataStart + 6].toInt() and 0xFF).toLong() shl 8) or
                        (header[dataStart + 7].toInt() and 0xFF).toLong()
                    val unit = header[dataStart + 8].toInt() and 0xFF
                    if (unit == 1 && ppuX > 0 && ppuY > 0) {
                        val xDpi = kotlin.math.round(ppuX * 0.0254).toInt()
                        val yDpi = kotlin.math.round(ppuY * 0.0254).toInt()
                        if (xDpi > 0 && yDpi > 0) {
                            return ExifResolutionMetadata(xDpi = xDpi, yDpi = yDpi, resolutionUnit = 2)
                        }
                    }
                    return null
                }
                if (chunkType == "IDAT" || chunkType == "IEND") {
                    break
                }
                pos = dataStart + len + 4 // Skip chunk data + 4-byte CRC
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseExifRationalToInt(rational: String?): Int? {
        if (rational.isNullOrBlank()) return null
        return if (rational.contains("/")) {
            val parts = rational.split("/")
            val num = parts[0].trim().toDoubleOrNull() ?: return null
            val den = parts.getOrNull(1)?.trim()?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
            (num / den).toInt().takeIf { it > 0 }
        } else {
            rational.trim().toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
        }
    }

    /**
     * Reads the EXIF XResolution DPI tag from a JPEG file on disk, or returns null if absent.
     */
    fun readExifDpi(file: File): Int? {
        val meta = readExifResolutionMetadata(file) ?: return null
        return if (meta.resolutionUnit == 2 && meta.xDpi == meta.yDpi) meta.xDpi else null
    }

    /**
     * Streams JPEG markers from [file] without reading the entire file into memory to check
     * whether any JPEG Comment (0xFF 0xFE) padding segment is present.
     */
    fun hasJpegComSegment(file: File): Boolean {
        if (!file.exists() || !file.canRead() || file.length() < 4L) return false
        return try {
            file.inputStream().buffered().use { input ->
                val b0 = input.read()
                val b1 = input.read()
                if (b0 != 0xFF || b1 != 0xD8) return false
                while (true) {
                    var b = input.read()
                    if (b == -1) break
                    if (b != 0xFF) continue
                    var marker = input.read()
                    while (marker == 0xFF) {
                        marker = input.read()
                    }
                    if (marker == -1) break
                    if (marker == 0xFE) return true // COM segment found
                    if (marker == 0xDA || marker == 0xD9) break // Start of Scan or End of Image
                    if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) continue
                    val lenHi = input.read()
                    val lenLo = input.read()
                    if (lenHi == -1 || lenLo == -1) break
                    val segLen = ((lenHi and 0xFF) shl 8) or (lenLo and 0xFF)
                    if (segLen < 2) break
                    var remaining = (segLen - 2).toLong()
                    while (remaining > 0L) {
                        val skipped = input.skip(remaining)
                        if (skipped <= 0L) {
                            if (input.read() == -1) {
                                remaining = 0L
                                break
                            }
                            remaining--
                        } else {
                            remaining -= skipped
                        }
                    }
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Checks whether a JPEG byte array contains any JPEG Comment (0xFF 0xFE) padding segments.
     */
    fun hasJpegComSegment(jpegBytes: ByteArray): Boolean {
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) return false
        var pos = 2
        while (pos + 3 < jpegBytes.size) {
            if (jpegBytes[pos] != 0xFF.toByte()) {
                pos++
                continue
            }
            var marker = jpegBytes[pos + 1].toInt() and 0xFF
            while (marker == 0xFF && pos + 2 < jpegBytes.size) {
                pos++
                marker = jpegBytes[pos + 1].toInt() and 0xFF
            }
            if (marker == 0xFE) return true // COM segment found
            if (marker == 0xDA || marker == 0xD9) break // Start of Scan or End of Image
            if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
                pos += 2
                continue
            }
            if (pos + 3 >= jpegBytes.size) break
            val segLen = ((jpegBytes[pos + 2].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 3].toInt() and 0xFF)
            if (segLen < 2) break
            pos += 2 + segLen
        }
        return false
    }

    /**
     * Retained only for binary signature compatibility. Artificial JPEG COM padding is disabled in Phase 0;
     * always returns the unmodified [jpegBytes] and `false`.
     */
    @Deprecated("Artificial JPEG COM metadata padding is prohibited as a compliance strategy")
    fun padJpegBytesToTargetMinKb(
        jpegBytes: ByteArray,
        targetMinKb: Int,
        targetMaxKb: Int
    ): Pair<ByteArray, Boolean> {
        return Pair(jpegBytes, false)
    }

    data class CompressionDetails(
        val bytes: ByteArray,
        val finalWidth: Int,
        val finalHeight: Int,
        val finalQuality: Int,
        val wasDownscaled: Boolean,
        val wasPaddedToMinKb: Boolean = false
    )

    /**
     * Genuine binary-search compression algorithm that adjusts JPEG quality (100 down to 15),
     * injects exact JFIF + EXIF DPI headers, and applies controlled downscaling when above [targetMaxKb].
     * Never injects artificial JPEG comment segments or noise to fake [targetMinKb].
     * Never recycles caller-owned [src].
     */
    private fun compressToTargetKbWithDetails(
        src: Bitmap,
        targetMinKb: Int,
        targetMaxKb: Int,
        format: Bitmap.CompressFormat,
        allowDownscale: Boolean,
        dpi: Int = 300
    ): CompressionDetails {
        var currentBitmap = src
        var stream: ByteArrayOutputStream
        var bytes: ByteArray
        var currentKb: Double
        var wasDownscaled = false

        if (format == Bitmap.CompressFormat.PNG) {
            stream = ByteArrayOutputStream()
            currentBitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            bytes = stream.toByteArray()
            currentKb = bytes.size / 1024.0

            if (currentKb <= targetMaxKb || !allowDownscale) {
                return CompressionDetails(bytes, currentBitmap.width, currentBitmap.height, 100, false)
            }
            val scale = 0.92f
            while (currentKb > targetMaxKb && currentBitmap.width > 80 && currentBitmap.height > 80) {
                val newW = (currentBitmap.width * scale).toInt().coerceAtLeast(60)
                val newH = (currentBitmap.height * scale).toInt().coerceAtLeast(60)
                val prev = currentBitmap
                currentBitmap = Bitmap.createScaledBitmap(currentBitmap, newW, newH, true)
                if (prev !== src && !prev.isRecycled) prev.recycle()
                wasDownscaled = true

                stream = ByteArrayOutputStream()
                currentBitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                bytes = stream.toByteArray()
                currentKb = bytes.size / 1024.0
            }
            val finalW = currentBitmap.width
            val finalH = currentBitmap.height
            if (currentBitmap !== src && !currentBitmap.isRecycled) currentBitmap.recycle()
            return CompressionDetails(bytes, finalW, finalH, 100, wasDownscaled)
        }

        // Binary search for optimal genuine JPEG quality within [targetMinKb, targetMaxKb]
        var lowQuality = 15
        var highQuality = 100
        var bestQuality = 92
        var bestBytes: ByteArray? = null

        while (lowQuality <= highQuality) {
            val midQuality = (lowQuality + highQuality) / 2
            stream = ByteArrayOutputStream()
            currentBitmap.compress(Bitmap.CompressFormat.JPEG, midQuality, stream)
            val candidateBytes = injectJfifDpiHeader(stream.toByteArray(), dpi)
            val candidateKb = candidateBytes.size / 1024.0

            if (candidateKb > targetMaxKb) {
                highQuality = midQuality - 1
            } else {
                bestQuality = midQuality
                bestBytes = candidateBytes
                if (candidateKb < targetMinKb && midQuality < 100) {
                    lowQuality = midQuality + 1
                } else {
                    break
                }
            }
        }

        if (bestBytes != null) {
            bytes = bestBytes
        } else {
            stream = ByteArrayOutputStream()
            currentBitmap.compress(Bitmap.CompressFormat.JPEG, 15, stream)
            bytes = injectJfifDpiHeader(stream.toByteArray(), dpi)
        }
        currentKb = bytes.size / 1024.0

        // If at lowest quality (15) it still exceeds targetMaxKb and downscale is allowed:
        if (currentKb > targetMaxKb && allowDownscale) {
            val scale = 0.90f
            while (currentKb > targetMaxKb && currentBitmap.width > 80 && currentBitmap.height > 80) {
                val newW = (currentBitmap.width * scale).toInt().coerceAtLeast(60)
                val newH = (currentBitmap.height * scale).toInt().coerceAtLeast(60)
                val prev = currentBitmap
                currentBitmap = Bitmap.createScaledBitmap(currentBitmap, newW, newH, true)
                if (prev !== src && !prev.isRecycled) prev.recycle()
                wasDownscaled = true

                stream = ByteArrayOutputStream()
                currentBitmap.compress(Bitmap.CompressFormat.JPEG, 70, stream)
                bytes = injectJfifDpiHeader(stream.toByteArray(), dpi)
                currentKb = bytes.size / 1024.0
            }
        }

        val finalW = currentBitmap.width
        val finalH = currentBitmap.height
        if (currentBitmap !== src && !currentBitmap.isRecycled) {
            currentBitmap.recycle()
        }

        return CompressionDetails(
            bytes = bytes,
            finalWidth = finalW,
            finalHeight = finalH,
            finalQuality = bestQuality,
            wasDownscaled = wasDownscaled,
            wasPaddedToMinKb = false
        )
    }
}


