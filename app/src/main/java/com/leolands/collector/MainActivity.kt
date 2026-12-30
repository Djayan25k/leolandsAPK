package com.leolands.collector

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val prefs by lazy { getSharedPreferences("leolands_prefs", Context.MODE_PRIVATE) }
    private var exportTreeUri: Uri? = null

    data class MediaEntry(val id: String, val uri: Uri, val name: String, val sizeBytes: Long)
    private val pendingPhotos = linkedMapOf<String, MediaEntry>()
    private val pendingVideos = linkedMapOf<String, MediaEntry>()

    private val lastShareUris = arrayListOf<Uri>()
    private var lastShareText: String = ""
    private var lastShareHasImage = false
    private var lastShareHasVideo = false

    private var cameraTempUri: Uri? = null
    private var cameraTempName: String = ""
    private var pendingCameraAction: (() -> Unit)? = null

    private val openTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {}
            exportTreeUri = uri
            prefs.edit().putString("export_tree_uri", uri.toString()).apply()
            val name = DocumentFile.fromTreeUri(this, uri)?.name ?: "Selected Folder"
            callJs("window.onFolderSelected(${JSONObject.quote(name)})")
        }
    }

    private val pickImagesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            showProgress("Loading Photos", "Reading ${uris.size} photo(s) from phone...")
            Thread {
                val arr = JSONArray()
                uris.forEachIndexed { idx, u ->
                    showProgress("Loading Photos", "Preparing photo ${idx + 1} of ${uris.size}...")
                    val info = getUriInfo(u, "photo.jpg")
                    val id = "p_" + UUID.randomUUID().toString().take(8)
                    val entry = MediaEntry(id, u, info.first, info.second)
                    synchronized(pendingPhotos) { pendingPhotos[id] = entry }
                    val preview = createPreviewDataUrl(u)
                    arr.put(JSONObject().apply {
                        put("id", id)
                        put("name", entry.name)
                        put("previewUrl", preview)
                    })
                }
                hideProgress()
                callJs("window.onPhotosAdded($arr)")
            }.start()
        }
    }

    private val pickVideosLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val arr = JSONArray()
            for (u in uris) {
                val info = getUriInfo(u, "video.mp4")
                val id = "v_" + UUID.randomUUID().toString().take(8)
                val entry = MediaEntry(id, u, info.first, info.second)
                pendingVideos[id] = entry
                arr.put(JSONObject().apply {
                    put("id", id)
                    put("name", entry.name)
                    put("sizeBytes", entry.sizeBytes)
                })
            }
            callJs("window.onVideosAdded($arr)")
        }
    }

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val uri = cameraTempUri
        if (success && uri != null) {
            showProgress("Processing Photo", "Preparing camera preview...")
            Thread {
                val id = "p_" + UUID.randomUUID().toString().take(8)
                val entry = MediaEntry(id, uri, cameraTempName, getUriInfo(uri, cameraTempName).second)
                synchronized(pendingPhotos) { pendingPhotos[id] = entry }
                val preview = createPreviewDataUrl(uri)
                val arr = JSONArray().put(JSONObject().apply {
                    put("id", id)
                    put("name", entry.name)
                    put("previewUrl", preview)
                })
                hideProgress()
                callJs("window.onPhotosAdded($arr)")
            }.start()
        }
    }

    private val captureVideoLauncher = registerForActivityResult(ActivityResultContracts.CaptureVideo()) { success ->
        val uri = cameraTempUri
        if (success && uri != null) {
            val info = getUriInfo(uri, cameraTempName)
            val id = "v_" + UUID.randomUUID().toString().take(8)
            val entry = MediaEntry(id, uri, cameraTempName, info.second)
            pendingVideos[id] = entry
            val arr = JSONArray().put(JSONObject().apply {
                put("id", id)
                put("name", entry.name)
                put("sizeBytes", entry.sizeBytes)
            })
            callJs("window.onVideosAdded($arr)")
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingCameraAction?.invoke()
        else callJs("window.onNativeError('Camera permission denied.')")
        pendingCameraAction = null
    }

    private val locationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) fetchGpsNow()
        else callJs("window.onGpsError('Location permission denied.')")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Prevent collision with Android notification/status bar & navigation bar
        window.statusBarColor = Color.parseColor("#111827")
        window.navigationBarColor = Color.parseColor("#F4F5F7")
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = true

        val saved = prefs.getString("export_tree_uri", null)
        if (saved != null) exportTreeUri = Uri.parse(saved)

        webView = WebView(this)
        ViewCompat.setOnApplyWindowInsetsListener(webView) { v, windowInsets ->
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
        }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun callJs(script: String) {
        runOnUiThread { webView.evaluateJavascript(script, null) }
    }

    private fun showProgress(title: String, detail: String) {
        callJs("window.onProgressUpdate(${JSONObject.quote(title)}, ${JSONObject.quote(detail)})")
    }

    private fun hideProgress() {
        callJs("window.onProgressHide()")
    }

    private fun getUriInfo(uri: Uri, fallback: String): Pair<String, Long> {
        var name = fallback
        var size = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}
        return Pair(name, size)
    }

    private fun createPreviewDataUrl(uri: Uri): String {
        return try {
            val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsBounds) }
            var sample = 1
            while (optsBounds.outWidth / sample > 1200 || optsBounds.outHeight / sample > 1200) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return ""
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) { "" }
    }

    private fun runWithCameraPermission(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingCameraAction = action
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun createTempCameraFile(ext: String): Pair<Uri, String> {
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        val name = "${System.currentTimeMillis()}.$ext"
        val file = File(dir, name)
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        return Pair(uri, name)
    }

    @SuppressLint("MissingPermission")
    private fun fetchGpsNow() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            var best: Location? = null
            for (p in providers) {
                if (lm.isProviderEnabled(p)) {
                    val loc = lm.getLastKnownLocation(p)
                    if (loc != null && (best == null || loc.accuracy < best.accuracy)) best = loc
                }
            }
            if (best != null) callJs("window.onGpsReceived(${best.latitude}, ${best.longitude})")
            else callJs("window.onGpsError('Turn on phone GPS and try again outdoors.')")
        } catch (e: Exception) {
            callJs("window.onGpsError(${JSONObject.quote(e.message ?: "GPS failed")})")
        }
    }

    private fun findOrCreateDir(parent: DocumentFile, name: String): DocumentFile {
        return parent.findFile(name)?.takeIf { it.isDirectory }
            ?: parent.createDirectory(name)
            ?: throw IllegalStateException("Cannot create folder: $name")
    }

    private fun writeBytesToDoc(dir: DocumentFile, mime: String, fileName: String, bytes: ByteArray) {
        dir.findFile(fileName)?.delete()
        val file = dir.createFile(mime, fileName) ?: throw IllegalStateException("Cannot create $fileName")
        contentResolver.openOutputStream(file.uri)?.use { it.write(bytes) }
    }

    private fun copyUriToDocAndShareCache(
        dir: DocumentFile,
        mime: String,
        fileName: String,
        srcUri: Uri,
        shareFile: File
    ) {
        dir.findFile(fileName)?.delete()
        val docFile = dir.createFile(mime, fileName) ?: throw IllegalStateException("Cannot create $fileName")
        contentResolver.openInputStream(srcUri)?.use { input ->
            contentResolver.openOutputStream(docFile.uri)?.use { docOut ->
                shareFile.outputStream().use { shareOut ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        docOut.write(buf, 0, n)
                        shareOut.write(buf, 0, n)
                    }
                }
            }
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getSavedFolderName(): String {
            val uri = exportTreeUri ?: return ""
            return try { DocumentFile.fromTreeUri(this@MainActivity, uri)?.name ?: "" } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun pickExportFolder() {
            runOnUiThread { openTreeLauncher.launch(exportTreeUri) }
        }

        @JavascriptInterface
        fun pickImagesFromPhone() {
            runOnUiThread { pickImagesLauncher.launch(arrayOf("image/*")) }
        }

        @JavascriptInterface
        fun takePhotoWithCamera() {
            runOnUiThread {
                runWithCameraPermission {
                    val (uri, name) = createTempCameraFile("jpg")
                    cameraTempUri = uri
                    cameraTempName = name
                    takePictureLauncher.launch(uri)
                }
            }
        }

        @JavascriptInterface
        fun pickVideosFromPhone() {
            runOnUiThread { pickVideosLauncher.launch(arrayOf("video/*")) }
        }

        @JavascriptInterface
        fun recordVideoWithCamera() {
            runOnUiThread {
                runWithCameraPermission {
                    val (uri, name) = createTempCameraFile("mp4")
                    cameraTempUri = uri
                    cameraTempName = name
                    captureVideoLauncher.launch(uri)
                }
            }
        }

        @JavascriptInterface
        fun removePhoto(id: String) {
            synchronized(pendingPhotos) { pendingPhotos.remove(id) }
        }

        @JavascriptInterface
        fun removeVideo(id: String) {
            pendingVideos.remove(id)
        }

        @JavascriptInterface
        fun clearAllMedia() {
            synchronized(pendingPhotos) { pendingPhotos.clear() }
            pendingVideos.clear()
        }

        @JavascriptInterface
        fun requestGpsLocation() {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    fetchGpsNow()
                } else {
                    locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        }

        @JavascriptInterface
        fun exportListing(jsonPayload: String) {
            val treeUri = exportTreeUri
            if (treeUri == null) {
                callJs("window.onExportError('Please tap Choose Folder at the top first.')")
                return
            }

            showProgress("Exporting Listing", "Creating folder on your phone...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible. Please choose it again.")

                    val obj = JSONObject(jsonPayload)
                    val rawId = obj.optString("id", "").trim()
                    if (rawId.isEmpty()) throw IllegalArgumentException("Listing ID is required.")
                    val safeFolderId = rawId.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val lowerFolder = safeFolderId.lowercase(Locale.US)

                    val listingDir = findOrCreateDir(rootDir, safeFolderId)
                    val imagesDir = findOrCreateDir(listingDir, "images")
                    val videosDir = findOrCreateDir(listingDir, "videos")

                    // Prepare clean share cache folder for WhatsApp
                    val shareDir = File(cacheDir, "share").apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    lastShareUris.clear()
                    lastShareHasImage = false
                    lastShareHasVideo = false

                    val photoOrder = obj.optJSONArray("photoOrder") ?: JSONArray()
                    val exportedImgPaths = JSONArray()
                    for (i in 0 until photoOrder.length()) {
                        showProgress("Exporting Photos", "Saving photo ${i + 1} of ${photoOrder.length()}...")
                        val pObj = photoOrder.getJSONObject(i)
                        val type = pObj.optString("type")
                        val indexNum = i + 1
                        if (type == "dataUrl") {
                            val b64 = pObj.optString("dataUrl").substringAfter("base64,", "")
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val outName = "$indexNum.jpg"
                            writeBytesToDoc(imagesDir, "image/jpeg", outName, bytes)
                            val sf = File(shareDir, "img_$outName").apply { writeBytes(bytes) }
                            lastShareUris.add(FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", sf))
                            lastShareHasImage = true
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        } else if (type == "uri") {
                            val mediaId = pObj.optString("id")
                            val entry = synchronized(pendingPhotos) { pendingPhotos[mediaId] } ?: continue
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                .replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                            val mime = contentResolver.getType(entry.uri) ?: "image/$ext"
                            val outName = "$indexNum.$ext"
                            val sf = File(shareDir, "img_$outName")
                            copyUriToDocAndShareCache(imagesDir, mime, outName, entry.uri, sf)
                            lastShareUris.add(FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", sf))
                            lastShareHasImage = true
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        }
                    }

                    val videoIds = obj.optJSONArray("videoIds") ?: JSONArray()
                    val exportedVidPaths = JSONArray()
                    for (i in 0 until videoIds.length()) {
                        val vId = videoIds.getString(i)
                        val entry = pendingVideos[vId] ?: continue
                        val mb = String.format(Locale.US, "%.1f MB", entry.sizeBytes / (1024.0 * 1024.0))
                        showProgress("Exporting Videos", "Copying video ${i + 1} of ${videoIds.length()} ($mb)...")
                        val ext = entry.name.substringAfterLast('.', "mp4").lowercase(Locale.US)
                            .replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp4" }
                        val mime = contentResolver.getType(entry.uri) ?: "video/mp4"
                        val outName = "${i + 1}.$ext"
                        val sf = File(shareDir, "vid_$outName")
                        copyUriToDocAndShareCache(videosDir, mime, outName, entry.uri, sf)
                        lastShareUris.add(FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", sf))
                        lastShareHasVideo = true
                        exportedVidPaths.put("videos/$lowerFolder/$outName")
                    }

                    showProgress("Finishing Up", "Writing details.txt & listing.json...")
                    val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                    val detailsTxt = buildString {
                        appendLine("Listing ID: $rawId")
                        appendLine("Category: ${obj.optString("category")}")
                        appendLine("Status: ${obj.optString("status")}")
                        appendLine("Title: ${obj.optString("title")}")
                        appendLine("Display Price: ${obj.optString("priceText")}")
                        appendLine("Numeric Price: ${obj.optLong("priceNumeric", 0)}")
                        appendLine("Location: ${obj.optString("location")}")
                        appendLine("Google Maps: ${obj.optString("mapUrl")}")
                        appendLine("Exported: $timestamp")
                        appendLine()
                        appendLine("Description:")
                        appendLine(obj.optString("description"))
                    }
                    writeBytesToDoc(listingDir, "text/plain", "details.txt", detailsTxt.toByteArray(Charsets.UTF_8))

                    val listingJson = JSONObject().apply {
                        put("id", rawId)
                        put("category", obj.optString("category"))
                        put("title", obj.optString("title"))
                        put("priceNumeric", obj.optLong("priceNumeric", 0))
                        put("priceText", obj.optString("priceText"))
                        put("location", obj.optString("location"))
                        put("status", obj.optString("status"))
                        put("mapUrl", obj.optString("mapUrl"))
                        put("description", obj.optString("description"))
                        put("images", exportedImgPaths)
                        put("videos", exportedVidPaths)
                    }
                    writeBytesToDoc(listingDir, "application/json", "listing.json", listingJson.toString(2).toByteArray(Charsets.UTF_8))

                    lastShareText = detailsTxt.trim()
                    val baseName = rootDir.name ?: "Selected Folder"
                    val summary = "$baseName/$safeFolderId (${exportedImgPaths.length()} photos, ${exportedVidPaths.length()} videos)"
                    hideProgress()
                    callJs("window.onExportSuccess(${JSONObject.quote(summary)})")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onExportError(${JSONObject.quote(e.message ?: "Export failed")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun shareExportedViaWhatsApp(rawPhone: String) {
            runOnUiThread {
                val digits = rawPhone.replace(Regex("[^0-9]"), "")
                if (lastShareUris.isEmpty()) {
                    openWhatsAppTextOnly(rawPhone)
                    return@runOnUiThread
                }

                val mime = when {
                    lastShareHasImage && lastShareHasVideo -> "*/*"
                    lastShareHasVideo -> "video/*"
                    else -> "image/*"
                }

                val intent = if (lastShareUris.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, lastShareUris[0])
                        putExtra(Intent.EXTRA_TEXT, lastShareText)
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = mime
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(lastShareUris))
                        putExtra(Intent.EXTRA_TEXT, lastShareText)
                    }
                }

                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (digits.isNotEmpty()) {
                    intent.putExtra("jid", "$digits@s.whatsapp.net")
                }

                try {
                    intent.setPackage("com.whatsapp")
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        intent.setPackage("com.whatsapp.w4b")
                        startActivity(intent)
                    } catch (_: Exception) {
                        intent.setPackage(null)
                        startActivity(Intent.createChooser(intent, "Send via WhatsApp"))
                    }
                }
            }
        }

        @JavascriptInterface
        fun openWhatsAppTextOnly(rawPhone: String) {
            runOnUiThread {
                val digits = rawPhone.replace(Regex("[^0-9]"), "")
                val url = "https://wa.me/$digits?text=${Uri.encode(lastShareText)}"
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
    }
}
