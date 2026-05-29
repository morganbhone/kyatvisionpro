package com.finalyear.kyatzeroui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.finalyear.kyatzeroui.databinding.ActivityMainBinding
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService
    private var interpreter: Interpreter? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var cameraStarted = false

    private val labels = mutableListOf<String>()
    private val frameLock = Any()
    private var latestBitmap: Bitmap? = null

    private val scanHandler = Handler(Looper.getMainLooper())
    private val waveHandler = Handler(Looper.getMainLooper())
    private val scanIntervalMs = 5000L

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) bindCameraAndStartScanning()
            else Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
        }

    private val frameAnalyzer = ImageAnalysis.Analyzer { image ->
        val bmp = imageProxyToBitmap(image)
        synchronized(frameLock) {
            latestBitmap?.recycle()
            latestBitmap = bmp
        }
        image.close()
    }

    private val scanLoop = object : Runnable {
        override fun run() {
            setScanningUi()
            val copy = synchronized(frameLock) {
                latestBitmap?.let { it.copy(it.config, false) }
            }
            if (copy != null) {
                try {
                    val out = classify(copy)
                    copy.recycle()
                    out?.let { (idx, confidence) ->
                        val label = labels.getOrNull(idx)?.ifBlank { "class $idx" } ?: "class $idx"
                        val pct = (confidence * 100).toInt()
                        showResultUi(label, pct)
                        val phrase = "$label, $pct percent"
                        if (ttsReady) {
                            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "kyat-$idx")
                        } else {
                            stopWaveform()
                        }
                    } ?: stopWaveform()
                } catch (e: Exception) {
                    Log.e(TAG, "classify", e)
                    copy.recycle()
                    stopWaveform()
                }
            } else {
                stopWaveform()
            }
            scanHandler.postDelayed(this, scanIntervalMs)
        }
    }

    private val waveLoop = object : Runnable {
        override fun run() {
            binding.waveform.tick()
            if (binding.waveform.animating) {
                waveHandler.postDelayed(this, 80L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        loadLabels()
        loadInterpreter()

        tts = TextToSpeech(this, this)
        binding.statusText.text = getString(R.string.status_scanning)
        binding.instructionText.text = getString(R.string.instruction_hold)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            bindCameraAndStartScanning()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            tts?.language = Locale.US
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    runOnUiThread { startWaveform() }
                }

                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        stopWaveform()
                        setScanningUi()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        stopWaveform()
                        setScanningUi()
                    }
                }
            })
        }
    }

    private fun setScanningUi() {
        binding.statusText.text = getString(R.string.status_scanning)
        startWaveform()
    }

    private fun showResultUi(label: String, confidencePct: Int) {
        binding.statusText.text = getString(R.string.status_result_format, label, confidencePct)
        startWaveform()
    }

    private fun startWaveform() {
        binding.waveform.animating = true
        waveHandler.removeCallbacks(waveLoop)
        waveHandler.post(waveLoop)
    }

    private fun stopWaveform() {
        binding.waveform.animating = false
        waveHandler.removeCallbacks(waveLoop)
    }

    private fun loadLabels() {
        labels.clear()
        assets.open("labels.txt").bufferedReader().useLines { seq ->
            seq.map { it.trim() }.filter { it.isNotEmpty() }.forEach { labels.add(it) }
        }
        if (labels.isEmpty()) labels.addAll(listOf("100", "1000", "10000", "200", "50", "500", "5000"))
    }

    private fun loadInterpreter() {
        try {
            assets.open("kyat_model.tflite").use { stream ->
                val bytes = stream.readBytes()
                val bb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
                bb.put(bytes)
                bb.rewind()
                interpreter = Interpreter(bb, Interpreter.Options().setNumThreads(4))
            }
        } catch (_: Exception) {
            interpreter = null
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Missing kyat_model.tflite in assets. Run export_tflite.py from project root.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun bindCameraAndStartScanning() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (cameraStarted) return
        cameraStarted = true

        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(binding.preview.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { it.setAnalyzer(cameraExecutor, frameAnalyzer) }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e(TAG, "bind camera", e)
                cameraStarted = false
                return@addListener
            }
            scanHandler.removeCallbacks(scanLoop)
            scanHandler.post(scanLoop)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun classify(bitmap: Bitmap): Pair<Int, Float>? {
        val intr = interpreter ?: return null
        val shape = intr.getInputTensor(0).shape()
        if (shape.size < 4 || shape[3] != 3) return null
        val inH = shape[1]
        val inW = shape[2]

        val input = preprocessCenterCrop(bitmap, inW, inH)
        val outShape = intr.getOutputTensor(0).shape()
        val classCount = outShape[1]
        val output = Array(1) { FloatArray(classCount) }
        intr.run(input, output)

        var bestIdx = 0
        var best = output[0][0]
        for (i in 1 until classCount) {
            if (output[0][i] > best) {
                best = output[0][i]
                bestIdx = i
            }
        }
        return bestIdx to best
    }

    /** Matches torch/camera_test style: center square crop, resize, RGB /255. */
    private fun preprocessCenterCrop(src: Bitmap, outW: Int, outH: Int): Array<Array<Array<FloatArray>>> {
        val width = src.width
        val height = src.height
        val side = min(width, height)
        val x0 = (width - side) / 2
        val y0 = (height - side) / 2
        val cropped = Bitmap.createBitmap(src, x0, y0, side, side)
        val scaled = Bitmap.createScaledBitmap(cropped, outW, outH, true)
        if (cropped != scaled && !cropped.isRecycled) cropped.recycle()

        val input = Array(1) { Array(outH) { Array(outW) { FloatArray(3) } } }
        val pixels = IntArray(outW * outH)
        scaled.getPixels(pixels, 0, outW, 0, 0, outW, outH)
        if (!scaled.isRecycled) scaled.recycle()

        var idx = 0
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val p = pixels[idx++]
                val r = ((p shr 16) and 0xff) / 255f
                val g = ((p shr 8) and 0xff) / 255f
                val b = (p and 0xff) / 255f
                input[0][y][x][0] = r
                input[0][y][x][1] = g
                input[0][y][x][2] = b
            }
        }
        return input
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        val bm = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val data = ByteArray(rowStride * height)
        buffer.get(data)
        val pixels = IntArray(width * height)
        var k = 0
        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in 0 until width) {
                val i = rowStart + x * pixelStride
                val r = data[i].toInt() and 0xFF
                val g = data[i + 1].toInt() and 0xFF
                val b = data[i + 2].toInt() and 0xFF
                val a = if (pixelStride >= 4) data[i + 3].toInt() and 0xFF else 0xFF
                pixels[k++] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bm.setPixels(pixels, 0, width, 0, 0, width, height)
        return bm
    }

    override fun onDestroy() {
        scanHandler.removeCallbacks(scanLoop)
        waveHandler.removeCallbacks(waveLoop)
        synchronized(frameLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        cameraExecutor.shutdown()
        interpreter?.close()
        interpreter = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "KyatZeroUi"
    }
}
