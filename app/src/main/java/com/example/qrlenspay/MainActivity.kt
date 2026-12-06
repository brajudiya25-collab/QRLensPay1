package com.example.qrlenspay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A single logical back-camera ID can expose several physical lens IDs.
 * We keep both IDs so each lens can be bound reliably.
 */
data class LensOption(
    val logicalCameraId: String,
    val physicalCameraId: String?,
    val focalLengthMm: Float,
    val label: String,
    val megapixels: Double = 0.0,
    val minFocusDiopters: Float = 0f
)

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var btnSwitchLens: MaterialButton
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private val lensOptions = mutableListOf<LensOption>()
    private var currentLensIndex = 0
    private var isHandlingScan = false

    private val scanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(
                    this,
                    "Camera permission ke bina scan nahi ho sakta",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        btnSwitchLens = findViewById(R.id.btnSwitchLens)
        statusText = findViewById(R.id.statusText)

        cameraExecutor = Executors.newSingleThreadExecutor()
        btnSwitchLens.setOnClickListener { showLensPickerDialog() }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)

        providerFuture.addListener({
            try {
                cameraProvider = providerFuture.get()
                discoverBackLenses()
                bindUseCases()
            } catch (e: Exception) {
                Log.e(TAG, "ProcessCameraProvider start failed", e)
                Toast.makeText(this, "Camera start nahi ho payi", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun discoverBackLenses() {
        lensOptions.clear()

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        try {
            // Find a logical back-facing camera first.
            val logicalBackId = manager.cameraIdList.firstOrNull { cameraId ->
                val characteristics = manager.getCameraCharacteristics(cameraId)
                characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: run {
                useFallbackSingleLens()
                return
            }

            val logicalCharacteristics =
                manager.getCameraCharacteristics(logicalBackId)

            val physicalIds =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        logicalCharacteristics.physicalCameraIds
                            .toList()
                            .sorted()
                    } catch (_: Exception) {
                        emptyList()
                    }
                } else {
                    emptyList()
                }

            Log.i(
                TAG,
                "Logical back camera=$logicalBackId; physical IDs=${physicalIds.joinToString()}"
            )

            if (physicalIds.isEmpty()) {
                // Some devices hide physical lenses behind the logical camera.
                // Android then exposes only the logical camera ID.
                addLogicalLens(manager, logicalBackId)
            } else {
                for (physicalId in physicalIds) {
                    addPhysicalLens(manager, logicalBackId, physicalId)
                }

                // Also add the logical camera if no usable physical lens was found.
                if (lensOptions.isEmpty()) {
                    addLogicalLens(manager, logicalBackId)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera characteristics lookup failed", e)
            useFallbackSingleLens()
            return
        }

        if (lensOptions.isEmpty()) {
            useFallbackSingleLens()
            return
        }

        finalizeLensLabels()
    }

    private fun addLogicalLens(manager: CameraManager, logicalCameraId: String) {
        try {
            val characteristics = manager.getCameraCharacteristics(logicalCameraId)
            val focalLength = characteristics
                .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()
                ?: 0f

            val sensorSize = characteristics
                .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)

            val megapixels = sensorSize?.let {
                it.width.toLong() * it.height.toLong() / 1_000_000.0
            } ?: 0.0

            val minimumFocusDistance = characteristics
                .get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                ?: 0f

            lensOptions.add(
                LensOption(
                    logicalCameraId = logicalCameraId,
                    physicalCameraId = null,
                    focalLengthMm = focalLength,
                    label = "",
                    megapixels = megapixels,
                    minFocusDiopters = minimumFocusDistance
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not add logical lens $logicalCameraId", e)
        }
    }

    private fun addPhysicalLens(
        manager: CameraManager,
        logicalCameraId: String,
        physicalCameraId: String
    ) {
        try {
            val characteristics =
                manager.getCameraCharacteristics(physicalCameraId)

            val focalLength = characteristics
                .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()

            if (focalLength == null) {
                Log.w(TAG, "No focal length for physical camera $physicalCameraId")
                return
            }

            val sensorSize = characteristics
                .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)

            val megapixels = sensorSize?.let {
                it.width.toLong() * it.height.toLong() / 1_000_000.0
            } ?: 0.0

            val minimumFocusDistance = characteristics
                .get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                ?: 0f

            lensOptions.add(
                LensOption(
                    logicalCameraId = logicalCameraId,
                    physicalCameraId = physicalCameraId,
                    focalLengthMm = focalLength,
                    label = "",
                    megapixels = megapixels,
                    minFocusDiopters = minimumFocusDistance
                )
            )

            Log.i(
                TAG,
                "Physical camera=$physicalCameraId, " +
                    "focal=$focalLength mm, MP=$megapixels, " +
                    "minimumFocus=$minimumFocusDistance"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not read physical camera $physicalCameraId", e)
        }
    }

    private fun finalizeLensLabels() {
        if (lensOptions.size == 1) {
            lensOptions[0] = lensOptions[0].copy(label = "Wide")
            currentLensIndex = 0
            return
        }

        lensOptions.sortBy { it.focalLengthMm }

        val minimumFocal = lensOptions.first().focalLengthMm
        val maximumFocal = lensOptions.last().focalLengthMm
        val maximumMegapixels = lensOptions.maxOf { it.megapixels }

        val labeled = lensOptions.map { lens ->
            val label = when {
                lens.minFocusDiopters >= 4f && lens.megapixels < 15.0 -> "Macro"
                lens.focalLengthMm == minimumFocal -> "UW"
                lens.focalLengthMm == maximumFocal -> "Telephoto"
                lens.megapixels == maximumMegapixels -> "Wide"
                else -> "Lens"
            }

            lens.copy(label = label)
        }

        lensOptions.clear()
        lensOptions.addAll(labeled)

        currentLensIndex = lensOptions.indexOfFirst { it.label == "Wide" }
            .takeIf { it >= 0 } ?: 0
    }

    private fun useFallbackSingleLens() {
        lensOptions.clear()

        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        try {
            val logicalBackId = manager.cameraIdList.firstOrNull { cameraId ->
                manager.getCameraCharacteristics(cameraId)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }

            if (logicalBackId != null) {
                lensOptions.add(
                    LensOption(
                        logicalCameraId = logicalBackId,
                        physicalCameraId = null,
                        focalLengthMm = 0f,
                        label = "Default"
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback camera lookup failed", e)
        }

        currentLensIndex = 0
    }

    private fun showLensPickerDialog() {
        if (lensOptions.isEmpty()) return

        if (lensOptions.size == 1) {
            Toast.makeText(
                this,
                "Is device par sirf ek hi back camera available hai",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val labels = lensOptions.map { it.label }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Lens chuno")
            .setSingleChoiceItems(labels, currentLensIndex) { dialog, index ->
                currentLensIndex = index
                bindUseCases()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        if (lensOptions.isEmpty()) return

        provider.unbindAll()

        val lens = lensOptions[currentLensIndex]
        btnSwitchLens.text = "Lens: ${lens.label} · tap to choose"

        val cameraSelector = CameraSelector.Builder()
            .addCameraFilter { cameraInfos ->
                cameraInfos.filter { cameraInfo ->
                    try {
                        Camera2CameraInfo
                            .from(cameraInfo)
                            .cameraId == lens.logicalCameraId
                    } catch (_: Exception) {
                        false
                    }
                }
            }
            .build()

        val previewBuilder = Preview.Builder()
        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

        lens.physicalCameraId?.let { physicalId ->
            Camera2Interop.Extender(previewBuilder)
                .setPhysicalCameraId(physicalId)

            Camera2Interop.Extender(analysisBuilder)
                .setPhysicalCameraId(physicalId)
        }

        val preview = previewBuilder.build().apply {
            setSurfaceProvider(previewView.surfaceProvider)
        }

        val analysis = analysisBuilder.build().apply {
            setAnalyzer(cameraExecutor) { imageProxy ->
                analyzeFrame(imageProxy)
            }
        }

        try {
            provider.bindToLifecycle(
                this,
                cameraSelector,
                preview,
                analysis
            )

            statusText.text = "${lens.label} lens active"

            Log.i(
                TAG,
                "Bound logical=${lens.logicalCameraId}, " +
                    "physical=${lens.physicalCameraId}, label=${lens.label}"
            )
        } catch (e: Exception) {
            Log.e(
                TAG,
                "Lens bind failed: logical=${lens.logicalCameraId}, " +
                    "physical=${lens.physicalCameraId}, label=${lens.label}",
                e
            )

            bindDefaultFallback(provider)
        }
    }

    private fun bindDefaultFallback(provider: ProcessCameraProvider) {
        try {
            val fallbackPreview = Preview.Builder().build().apply {
                setSurfaceProvider(previewView.surfaceProvider)
            }

            val fallbackAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .apply {
                    setAnalyzer(cameraExecutor) { imageProxy ->
                        analyzeFrame(imageProxy)
                    }
                }

            provider.unbindAll()

            provider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                fallbackPreview,
                fallbackAnalysis
            )

            Toast.makeText(
                this,
                "Selected lens is phone par support nahi hua",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Log.e(TAG, "Default camera fallback failed", e)
            Toast.makeText(
                this,
                "Camera start nahi ho payi: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @androidx.camera.core.ExperimentalGetImage
    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (isHandlingScan) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(
            mediaImage,
            imageProxy.imageInfo.rotationDegrees
        )

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val value = barcodes
                    .firstOrNull { !it.rawValue.isNullOrBlank() }
                    ?.rawValue

                if (value != null && !isHandlingScan) {
                    isHandlingScan = true
                    runOnUiThread { handleScannedValue(value) }
                }
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Barcode scan failed", e)
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun handleScannedValue(raw: String) {
        statusText.text = "QR mil gaya — payment app khol rahe hain..."

        val uri = Uri.parse(raw)
        val isUpi = raw.startsWith("upi://", ignoreCase = true) ||
            uri.scheme.equals("upi", ignoreCase = true)

        if (isUpi) {
            openPaymentChooser(raw)
        } else if (raw.startsWith("http://", true) ||
            raw.startsWith("https://", true)
        ) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "Link kholne wala app nahi mila",
                    Toast.LENGTH_SHORT
                ).show()
            }
            resumeScanningAfterDelay()
        } else {
            Toast.makeText(
                this,
                "Ye payment QR nahi lagta: $raw",
                Toast.LENGTH_LONG
            ).show()
            resumeScanningAfterDelay()
        }
    }

    private fun openPaymentChooser(upiUri: String) {
        val baseIntent = Intent(Intent.ACTION_VIEW, Uri.parse(upiUri))
        val resolveInfos: List<ResolveInfo> =
            packageManager.queryIntentActivities(baseIntent, 0)

        if (resolveInfos.isEmpty()) {
            Toast.makeText(
                this,
                "Koi UPI payment app installed nahi mila",
                Toast.LENGTH_LONG
            ).show()
            resumeScanningAfterDelay()
            return
        }

        if (resolveInfos.size == 1) {
            launchUpiApp(upiUri, resolveInfos[0])
            resumeScanningAfterDelay()
            return
        }

        val appLabels = resolveInfos
            .map { it.loadLabel(packageManager).toString() }
            .toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Payment app chuno")
            .setItems(appLabels) { dialog, index ->
                launchUpiApp(upiUri, resolveInfos[index])
                dialog.dismiss()
            }
            .setOnCancelListener { resumeScanningAfterDelay() }
            .setOnDismissListener { resumeScanningAfterDelay() }
            .show()
    }

    private fun launchUpiApp(upiUri: String, resolveInfo: ResolveInfo) {
        try {
            val explicitIntent = Intent(Intent.ACTION_VIEW, Uri.parse(upiUri)).apply {
                setClassName(
                    resolveInfo.activityInfo.packageName,
                    resolveInfo.activityInfo.name
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            startActivity(explicitIntent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Ye app payment nahi khol paayi: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: SecurityException) {
            Toast.makeText(
                this,
                "Permission issue: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun resumeScanningAfterDelay() {
        previewView.postDelayed({
            isHandlingScan = false
            statusText.text = "QR code ko frame ke andar laayein"
        }, 2500)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::cameraExecutor.isInitialized) {
            cameraExecutor.shutdown()
        }
        scanner.close()
    }

    companion object {
        private const val TAG = "QRLensPay"
    }
}
