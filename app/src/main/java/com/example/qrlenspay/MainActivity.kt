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
import android.os.Bundle
import android.util.Log
import android.widget.TextView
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
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class LensOption(
    val cameraId: String?,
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
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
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

        btnSwitchLens.setOnClickListener {
            showLensPickerDialog()
        }

        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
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
                Toast.makeText(
                    this,
                    "Camera start nahi ho payi",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun discoverBackLenses() {
        lensOptions.clear()

        val manager =
            getSystemService(Context.CAMERA_SERVICE) as CameraManager

        val discovered = mutableListOf<LensOption>()

        try {
            for (cameraId in manager.cameraIdList) {
                val characteristics = try {
                    manager.getCameraCharacteristics(cameraId)
                } catch (e: Exception) {
                    Log.w(TAG, "Characteristics unavailable: $cameraId")
                    continue
                }

                val facing =
                    characteristics.get(
                        CameraCharacteristics.LENS_FACING
                    )

                if (facing != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }

                val focalLength =
                    characteristics
                        .get(
                            CameraCharacteristics
                                .LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                        )
                        ?.firstOrNull()

                if (focalLength == null) continue

                val sensorSize =
                    characteristics.get(
                        CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE
                    )

                val megapixels = sensorSize?.let {
                    (it.width.toLong() * it.height.toLong()) /
                        1_000_000.0
                } ?: 0.0

                val minimumFocusDistance =
                    characteristics.get(
                        CameraCharacteristics
                            .LENS_INFO_MINIMUM_FOCUS_DISTANCE
                    ) ?: 0f

                discovered.add(
                    LensOption(
                        cameraId = cameraId,
                        focalLengthMm = focalLength,
                        label = "",
                        megapixels = megapixels,
                        minFocusDiopters = minimumFocusDistance
                    )
                )

                Log.i(
                    TAG,
                    "Back camera: id=$cameraId, " +
                        "focal=$focalLength mm, " +
                        "MP=$megapixels, " +
                        "minimumFocusDiopters=" +
                        minimumFocusDistance
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera discovery failed", e)
        }

        if (discovered.isEmpty()) {
            useFallbackSingleLens()
            return
        }

        lensOptions.addAll(discovered)
        finalizeLensLabels()
    }

    private fun finalizeLensLabels() {
        if (lensOptions.size == 1) {
            lensOptions[0] =
                lensOptions[0].copy(label = "Wide")
            currentLensIndex = 0
            return
        }

        lensOptions.sortBy {
            it.focalLengthMm
        }

        val minimumFocalLength =
            lensOptions.first().focalLengthMm

        val maximumFocalLength =
            lensOptions.last().focalLengthMm

        val maximumMegapixels =
            lensOptions.maxOf {
                it.megapixels
            }

        val labeled = lensOptions.mapIndexed { index, lens ->
            val label = when {
                lens.minFocusDiopters > 4f -> "Macro"

                lens.focalLengthMm == minimumFocalLength ->
                    "UW"

                lens.focalLengthMm == maximumFocalLength ->
                    "Telephoto"

                lens.megapixels == maximumMegapixels ->
                    "Wide"

                index == lensOptions.lastIndex ->
                    "Telephoto"

                else -> "Lens ${index + 1}"
            }

            lens.copy(label = label)
        }

        lensOptions.clear()
        lensOptions.addAll(labeled)

        currentLensIndex =
            lensOptions.indexOfFirst {
                it.label == "Wide"
            }.takeIf {
                it >= 0
            } ?: 0
    }

    private fun useFallbackSingleLens() {
        lensOptions.clear()
        lensOptions.add(
            LensOption(
                cameraId = null,
                focalLengthMm = 0f,
                label = "Default",
                megapixels = 0.0,
                minFocusDiopters = 0f
            )
        )

        currentLensIndex = 0
    }

    private fun showLensPickerDialog() {
        if (lensOptions.isEmpty()) return

        if (lensOptions.size == 1) {
            Toast.makeText(
                this,
                "Is device par sirf ek lens available hai",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val labels = lensOptions
            .map {
                it.label
            }
            .toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Lens chuno")
            .setSingleChoiceItems(
                labels,
                currentLensIndex
            ) { dialog, index ->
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

        btnSwitchLens.text =
            "Lens: ${lens.label} · tap to choose"

        val previewBuilder = Preview.Builder()

        val analysisBuilder =
            ImageAnalysis.Builder()
                .setBackpressureStrategy(
                    ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                )

        lens.cameraId?.let { cameraId ->
            try {
                Camera2Interop.Extender(previewBuilder)
                    .setPhysicalCameraId(cameraId)

                Camera2Interop.Extender(analysisBuilder)
                    .setPhysicalCameraId(cameraId)
            } catch (e: Exception) {
                Log.w(
                    TAG,
                    "Physical camera interop unavailable " +
                        "for camera $cameraId",
                    e
                )
            }
        }

        val preview =
            previewBuilder.build().apply {
                setSurfaceProvider(
                    previewView.surfaceProvider
                )
            }

        val analysis =
            analysisBuilder.build().apply {
                setAnalyzer(cameraExecutor) { imageProxy ->
                    analyzeFrame(imageProxy)
                }
            }

        try {
            provider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )

            statusText.text =
                "${lens.label} lens active"

            Log.i(
                TAG,
                "Selected lens: ${lens.label}, " +
                    "cameraId=${lens.cameraId}"
            )
        } catch (e: Exception) {
            Log.e(
                TAG,
                "Selected lens bind failed: " +
                    "${lens.label}, camera=${lens.cameraId}",
                e
            )

            tryFallbackBinding(provider)
        }
    }

    private fun tryFallbackBinding(
        provider: ProcessCameraProvider
    ) {
        try {
            val preview =
                Preview.Builder()
                    .build()
                    .apply {
                        setSurfaceProvider(
                            previewView.surfaceProvider
                        )
                    }

            val analysis =
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(
                        ImageAnalysis
                            .STRATEGY_KEEP_ONLY_LATEST
                    )
                    .build()
                    .apply {
                        setAnalyzer(cameraExecutor) {
                                imageProxy ->
                            analyzeFrame(imageProxy)
                        }
                    }

            provider.unbindAll()

            provider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )

            Toast.makeText(
                this,
                "Selected lens support nahi hua, " +
                    "default camera chal raha hai",
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Log.e(TAG, "Fallback camera bind failed", e)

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

        val inputImage =
            InputImage.fromMediaImage(
                mediaImage,
                imageProxy.imageInfo.rotationDegrees
            )

        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                val barcode =
                    barcodes.firstOrNull {
                        !it.rawValue.isNullOrBlank()
                    }

                val value = barcode?.rawValue

                if (
                    value != null &&
                    !isHandlingScan
                ) {
                    isHandlingScan = true
                    runOnUiThread {
                        handleScannedValue(value)
                    }
                }
            }
            .addOnFailureListener { exception ->
                Log.e(
                    TAG,
                    "Barcode scan failed",
                    exception
                )
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun handleScannedValue(raw: String) {
        statusText.text =
            "QR mil gaya — payment app khol rahe hain..."

        val uri = Uri.parse(raw)

        val isUpi =
            raw.startsWith(
                "upi://",
                ignoreCase = true
            ) ||
                uri.scheme.equals(
                    "upi",
                    ignoreCase = true
                )

        when {
            isUpi -> {
                openPaymentChooser(raw)
            }

            raw.startsWith("http://", true) ||
                raw.startsWith("https://", true) -> {
                try {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            uri
                        )
                    )
                } catch (_:
                    ActivityNotFoundException
                ) {
                    Toast.makeText(
                        this,
                        "Link kholne wala app nahi mila",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                resumeScanningAfterDelay()
            }

            else -> {
                Toast.makeText(
                    this,
                    "Ye payment QR nahi lagta: $raw",
                    Toast.LENGTH_LONG
                ).show()

                resumeScanningAfterDelay()
            }
        }
    }

    private fun openPaymentChooser(upiUri: String) {
        val baseIntent =
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(upiUri)
            )

        val resolveInfos: List<ResolveInfo> =
            packageManager.queryIntentActivities(
                baseIntent,
                0
            )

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
            launchUpiApp(
                upiUri,
                resolveInfos[0]
            )

            resumeScanningAfterDelay()
            return
        }

        val appLabels =
            resolveInfos
                .map {
                    it.loadLabel(packageManager)
                        .toString()
                }
                .toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Payment app chuno")
            .setItems(appLabels) { dialog, index ->
                launchUpiApp(
                    upiUri,
                    resolveInfos[index]
                )

                dialog.dismiss()
            }
            .setOnCancelListener {
                resumeScanningAfterDelay()
            }
            .setOnDismissListener {
                resumeScanningAfterDelay()
            }
            .show()
    }

    private fun launchUpiApp(
        upiUri: String,
        resolveInfo: ResolveInfo
    ) {
        try {
            val explicitIntent =
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(upiUri)
                ).apply {
                    setClassName(
                        resolveInfo
                            .activityInfo
                            .packageName,
                        resolveInfo
                            .activityInfo
                            .name
                    )

                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }

            startActivity(explicitIntent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "Ye app payment nahi khol paayi: " +
                    e.message,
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
            statusText.text =
                "QR code ko frame ke andar laayein"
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
