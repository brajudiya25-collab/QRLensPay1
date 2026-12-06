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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import androidx.camera.view.PreviewView
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * One selectable lens. Most phones (Xiaomi/Redmi included) hide their extra back lenses
 * (ultra-wide, macro, telephoto) behind ONE "logical" camera that Android's normal camera
 * list only reports once. The individual lenses are only reachable via their Camera2
 * "physical camera ID", exactly how the phone's own Pro-mode camera app switches between
 * them. physicalCameraId == null means "just use the logical camera's default output"
 * (used only as a last-resort fallback if no physical IDs are exposed at all).
 */
data class LensOption(
    val physicalCameraId: String?,
    val focalLengthMm: Float,
    val label: String,
    val megapixels: Double = 0.0,
    val minFocusDiopters: Float = 0f
)

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var btnSwitchLens: MaterialButton
    private lateinit var statusText: android.widget.TextView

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
                Toast.makeText(this, "Camera permission ke bina scan nahi ho sakta", Toast.LENGTH_LONG).show()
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

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------- Camera + lens discovery (via Camera2's physical-camera-ID API) ----------

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            discoverBackLenses()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Finds the device's back-facing logical camera, then asks Camera2 which physical
     * lenses are hiding behind it (this is the same API the phone's own Pro-mode camera
     * app uses to offer separate Ultra-wide / Wide / Macro / Telephoto options).
     */
    private fun discoverBackLenses() {
        lensOptions.clear()
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager

        try {
            val backCameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }

            if (backCameraId == null) {
                useFallbackSingleLens()
                return
            }

            val logicalChars = manager.getCameraCharacteristics(backCameraId)
            val physicalIds: Set<String> =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try { logicalChars.physicalCameraIds } catch (e: Exception) { emptySet() }
                } else {
                    emptySet()
                }

            if (physicalIds.isEmpty()) {
                // Device doesn't expose separate physical lenses; just use the one camera as-is.
                addLensFromCharacteristics(manager, backCameraId, physicalCameraId = null)
            } else {
                for (physId in physicalIds) {
                    addLensFromCharacteristics(manager, physId, physicalCameraId = physId)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera characteristics lookup failed", e)
        }

        if (lensOptions.isEmpty()) {
            useFallbackSingleLens()
            return
        }

        finalizeLensLabels()
    }

    private fun addLensFromCharacteristics(
        manager: CameraManager,
        idForCharacteristics: String,
        physicalCameraId: String?
    ) {
        try {
            val chars = manager.getCameraCharacteristics(idForCharacteristics)
            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull() ?: return
            val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val megapixels = pixelArray?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000.0 } ?: 0.0
            if (megapixels <= 0.0) return
            val minFocusDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

            lensOptions.add(LensOption(physicalCameraId, focal, "", megapixels, minFocusDiopters))
        } catch (e: Exception) {
            Log.e(TAG, "Could not read characteristics for $idForCharacteristics", e)
        }
    }

    private fun useFallbackSingleLens() {
        lensOptions.clear()
        lensOptions.add(LensOption(null, 0f, "Default", 0.0, 0f))
        currentLensIndex = 0
    }

    /** Sorts by focal length and assigns human-friendly labels (Ultra-wide/Wide/Macro/Telephoto). */
    private fun finalizeLensLabels() {
        lensOptions.sortBy { it.focalLengthMm }
        val maxMegapixels = lensOptions.maxOf { it.megapixels }
        val maxDiopters = lensOptions.maxOf { it.minFocusDiopters }

        val labeled = lensOptions.mapIndexed { index, lens ->
            val label = when {
                lensOptions.size == 1 -> "Wide"
                lens.megapixels == maxMegapixels && lens.megapixels >= 15.0 -> "Wide (${lens.megapixels.toInt()}MP)"
                lens.minFocusDiopters == maxDiopters && maxDiopters > 4f && lens.megapixels < 15.0 -> "Macro"
                index == 0 -> "Ultra-wide"
                index == lensOptions.size - 1 -> "Telephoto"
                else -> "Lens ${index + 1} (${lens.megapixels.toInt()}MP)"
            }
            lens.copy(label = label)
        }
        lensOptions.clear()
        lensOptions.addAll(labeled)

        currentLensIndex = lensOptions.indexOfFirst { it.label == "Ultra-wide" }.takeIf { it >= 0 } ?: 0
    }

    /** Lets the user manually pick any detected lens instead of only cycling forward. */
    private fun showLensPickerDialog() {
        if (lensOptions.isEmpty()) return
        if (lensOptions.size == 1) {
            Toast.makeText(this, "Is device par sirf ek hi back lens available hai", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = lensOptions.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Lens chuno")
            .setSingleChoiceItems(labels, currentLensIndex) { dialog, which ->
                currentLensIndex = which
                bindUseCases()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- Use case binding: preview + QR analysis ----------

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        if (lensOptions.isEmpty()) return

        provider.unbindAll()

        val lens = lensOptions[currentLensIndex]
        btnSwitchLens.text = "Lens: ${lens.label}  ·  tap to choose"

        val previewBuilder = Preview.Builder()
        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

        // This is the key step: pin both use cases to one specific physical lens,
        // the same mechanism the phone's native Pro-mode camera uses.
        lens.physicalCameraId?.let { physId ->
            Camera2Interop.Extender(previewBuilder).setPhysicalCameraId(physId)
            Camera2Interop.Extender(analysisBuilder).setPhysicalCameraId(physId)
        }

        val preview = previewBuilder.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = analysisBuilder.build()
        analysis.setAnalyzer(cameraExecutor) { imageProxy -> analyzeFrame(imageProxy) }

        try {
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "Lens bind failed for physicalCameraId=${lens.physicalCameraId}, falling back", e)
            try {
                val plainPreview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val plainAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                plainAnalysis.setAnalyzer(cameraExecutor) { imageProxy -> analyzeFrame(imageProxy) }
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, plainPreview, plainAnalysis)
                Toast.makeText(this, "${lens.label} is phone par support nahi hua, default camera use ho raha hai", Toast.LENGTH_SHORT).show()
            } catch (e2: Exception) {
                Toast.makeText(this, "Camera start nahi ho payi: ${e2.message}", Toast.LENGTH_LONG).show()
            }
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
        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val value = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                if (value != null && !isHandlingScan) {
                    isHandlingScan = true
                    runOnUiThread { handleScannedValue(value) }
                }
            }
            .addOnFailureListener { e -> Log.e(TAG, "Barcode scan failed", e) }
            .addOnCompleteListener { imageProxy.close() }
    }

    // ---------- What to do once a QR payload is found ----------

    private fun handleScannedValue(raw: String) {
        statusText.text = "QR mil gaya — payment app khol rahe hain..."

        val uri = Uri.parse(raw)
        val isUpi = raw.startsWith("upi://", ignoreCase = true) || uri.scheme.equals("upi", ignoreCase = true)

        if (isUpi) {
            openPaymentChooser(raw)
        } else if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Link kholne wala app nahi mila", Toast.LENGTH_SHORT).show()
            }
            resumeScanningAfterDelay()
        } else {
            Toast.makeText(this, "Ye payment QR nahi lagta: $raw", Toast.LENGTH_LONG).show()
            resumeScanningAfterDelay()
        }
    }

    /**
     * Lets the user pick ANY installed UPI app (GPay/PhonePe/Paytm/BHIM/etc).
     *
     * We deliberately do NOT use Intent.createChooser() here. Some UPI apps reject or show
     * "this method is not supported" for payment intents forwarded through Android's generic
     * chooser/resolver. NPCI's own UPI deep-linking guidance is to query installed apps that
     * can handle the upi:// scheme ourselves, show our own list, then launch an EXPLICIT
     * intent targeted at that one app's exact component.
     */
    private fun openPaymentChooser(upiUri: String) {
        val baseIntent = Intent(Intent.ACTION_VIEW, Uri.parse(upiUri))
        val resolveInfos: List<ResolveInfo> = packageManager.queryIntentActivities(baseIntent, 0)

        if (resolveInfos.isEmpty()) {
            Toast.makeText(this, "Koi UPI payment app installed nahi mila", Toast.LENGTH_LONG).show()
            resumeScanningAfterDelay()
            return
        }

        if (resolveInfos.size == 1) {
            launchUpiApp(upiUri, resolveInfos[0])
            resumeScanningAfterDelay()
            return
        }

        val appLabels = resolveInfos.map { it.loadLabel(packageManager).toString() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Payment app chuno")
            .setItems(appLabels) { dialog, which ->
                launchUpiApp(upiUri, resolveInfos[which])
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
            Toast.makeText(this, "Ye app payment nahi khol paayi: ${e.message}", Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            Toast.makeText(this, "Permission issue: ${e.message}", Toast.LENGTH_LONG).show()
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
        cameraExecutor.shutdown()
        scanner.close()
    }

    companion object {
        private const val TAG = "QRLensPay"
    }
}
