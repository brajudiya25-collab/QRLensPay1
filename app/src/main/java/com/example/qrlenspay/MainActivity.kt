package com.example.qrlenspay

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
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

data class LensOption(
    val cameraId: String,
    val selector: CameraSelector,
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

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            cameraProvider = providerFuture.get()
            discoverBackLenses()
            bindUseCases()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun discoverBackLenses() {
        lensOptions.clear()
        val provider = cameraProvider ?: return

        for (cameraInfo in provider.availableCameraInfos) {
            if (!CameraSelector.DEFAULT_BACK_CAMERA.filter(listOf(cameraInfo)).contains(cameraInfo)) {
                continue
            }
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val cameraId = camera2Info.cameraId
            val focalLengths = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )
            val focal = focalLengths?.firstOrNull() ?: continue

            val pixelArray = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE
            )
            val megapixels = pixelArray?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000.0 } ?: 0.0
            if (megapixels <= 0.0) continue

            val minFocusDiopters = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
            ) ?: 0f

            lensOptions.add(
                LensOption(
                    cameraId = cameraId,
                    selector = CameraSelector.Builder()
                        .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId } }
                        .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                        .build(),
                    focalLengthMm = focal,
                    label = "",
                    megapixels = megapixels,
                    minFocusDiopters = minFocusDiopters
                )
            )
        }

        if (lensOptions.isEmpty()) {
            lensOptions.add(
                LensOption(
                    cameraId = "default",
                    selector = CameraSelector.DEFAULT_BACK_CAMERA,
                    focalLengthMm = 0f,
                    label = "Default",
                    megapixels = 0.0,
                    minFocusDiopters = 0f
                )
            )
            return
        }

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

    private fun bindUseCases() {
        val provider = cameraProvider ?: return
        if (lensOptions.isEmpty()) return

        provider.unbindAll()

        val lens = lensOptions[currentLensIndex]
        btnSwitchLens.text = "Lens: ${lens.label}  ·  tap to choose"

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(cameraExecutor) { imageProxy -> analyzeFrame(imageProxy) }

        try {
            provider.bindToLifecycle(this, lens.selector, preview, analysis)
        } catch (e: Exception) {
            Log.e(TAG, "Lens bind failed, falling back to default back camera", e)
            try {
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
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

    private fun handleScannedValue(raw: String) {
        statusText.text = "QR mil gaya..."

        val uri = Uri.parse(raw)
        val isUpi = raw.startsWith("upi://", ignoreCase = true) || uri.scheme.equals("upi", ignoreCase = true)

        if (isUpi) {
            // Payment apps (GPay/PhonePe/Paytm) block third-party apps from
            // directly INITIATING a UPI payment intent ("This app is not
            // allowed to initiate payment" — an NPCI/UPI security rule).
            // So instead of launching the payment app ourselves, we show the
            // decoded details and let the user copy the UPI ID and pay
            // manually inside whichever app they choose.
            showUpiDetails(raw)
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

    private fun showUpiDetails(upiUri: String) {
        val uri = Uri.parse(upiUri)
        val pa = uri.getQueryParameter("pa")   // UPI ID (payee address)
        val pn = uri.getQueryParameter("pn")   // Payee name
        val am = uri.getQueryParameter("am")   // Amount (optional)
        val note = uri.getQueryParameter("tn") // Transaction note (optional)

        if (pa.isNullOrBlank()) {
            Toast.makeText(this, "UPI ID is QR mein nahi mili", Toast.LENGTH_LONG).show()
            resumeScanningAfterDelay()
            return
        }

        val message = buildString {
            append("Name: ${pn ?: "N/A"}\n")
            append("UPI ID: $pa")
            if (!am.isNullOrBlank()) append("\nAmount: ₹$am")
            if (!note.isNullOrBlank()) append("\nNote: $note")
        }

        AlertDialog.Builder(this)
            .setTitle("Payment Details Mila")
            .setMessage(message)
            .setPositiveButton("UPI ID Copy Karein") { _, _ ->
                copyToClipboard("UPI ID", pa)
                Toast.makeText(
                    this,
                    "UPI ID copy ho gaya — ab apni payment app kholkar paste karein",
                    Toast.LENGTH_LONG
                ).show()
                resumeScanningAfterDelay()
            }
            .setNeutralButton("Payment Apps Dikhao") { _, _ ->
                openAnyPaymentAppChooser()
                resumeScanningAfterDelay()
            }
            .setNegativeButton("Band Karein") { _, _ -> resumeScanningAfterDelay() }
            .setOnCancelListener { resumeScanningAfterDelay() }
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    /**
     * Opens the generic UPI app chooser (without a pay:// payload) so the
     * user can simply pick and open their preferred app to paste the UPI ID
     * themselves. We pass only the scheme, not a payment-initiating intent.
     */
    private fun openAnyPaymentAppChooser() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("upi://"))
        try {
            val chooser = Intent.createChooser(intent, "Payment app chuno")
            startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Koi UPI app installed nahi mila", Toast.LENGTH_LONG).show()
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
