package com.leolands.collector

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

    private var cameraTempUri: Uri? = null
    private var cameraTempName: String = ""
    private var pendingCameraAction: (() -> Unit)? = null

    // Pick / Create Export Base Folder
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

    // Pick Existing Photos from Phone
    private val pickImagesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            Thread {
                val arr = JSONArray()
                for (u in uris) {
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
                callJs("window.onPhotosAdded($arr)")
            }.start()
        }
    }

    // Pick Existing Videos from Phone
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

    // Real-Time Camera Photo
    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val uri = cameraTempUri
        if (success && uri != null) {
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
                callJs("window.onPhotosAdded($arr)")
            }.start()
        }
    }

    // Real-Time Camera Video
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

    // Camera Permission
    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingCameraAction?.invoke()
        else callJs("window.onNativeError('Camera permission denied.')")
        pendingCameraAction = null
    }

    // GPS Permission
    private val locationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) fetchGpsNow()
        else callJs("window.onGpsError('Location permission denied.')")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val saved = prefs.getString("export_tree_uri", null)
        if (saved != null) {
            exportTreeUri = Uri.parse(saved)
        }

        webView = WebView(this)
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
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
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
            while (optsBounds.outWidth / sample > 1200 || optsBounds.outHeight / sample > 1200) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return ""
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            bmp.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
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
            if (best != null) {
                callJs("window.onGpsReceived(${best.latitude}, ${best.longitude})")
            } else {
                callJs("window.onGpsError('Turn on phone GPS and try again outdoors.')")
            }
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

    private fun copyUriToDoc(dir: DocumentFile, mime: String, fileName: String, srcUri: Uri) {
        dir.findFile(fileName)?.delete()
        val file = dir.createFile(mime, fileName) ?: throw IllegalStateException("Cannot create $fileName")
        contentResolver.openInputStream(srcUri)?.use { input ->
            contentResolver.openOutputStream(file.uri)?.use { output ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
            }
        }
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getSavedFolderName(): String {
            val uri = exportTreeUri ?: return ""
            return try {
                DocumentFile.fromTreeUri(this@MainActivity, uri)?.name ?: ""
            } catch (_: Exception) { "" }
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

            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is no longer accessible. Please choose it again.")

                    val obj = JSONObject(jsonPayload)
                    val rawId = obj.optString("id", "").trim()
                    if (rawId.isEmpty()) throw IllegalArgumentException("Listing ID is required.")
                    val safeFolderId = rawId.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val lowerFolder = safeFolderId.lowercase(Locale.US)

                    val listingDir = findOrCreateDir(rootDir, safeFolderId)
                    val imagesDir = findOrCreateDir(listingDir, "images")
                    val videosDir = findOrCreateDir(listingDir, "videos")

                    // Export photos
                    val photoOrder = obj.optJSONArray("photoOrder") ?: JSONArray()
                    val exportedImgPaths = JSONArray()
                    for (i in 0 until photoOrder.length()) {
                        val pObj = photoOrder.getJSONObject(i)
                        val type = pObj.optString("type")
                        val indexNum = i + 1
                        if (type == "dataUrl") {
                            val dataUrl = pObj.optString("dataUrl")
                            val b64 = dataUrl.substringAfter("base64,", "")
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val outName = "$indexNum.jpg"
                            writeBytesToDoc(imagesDir, "image/jpeg", outName, bytes)
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        } else if (type == "uri") {
                            val mediaId = pObj.optString("id")
                            val entry = synchronized(pendingPhotos) { pendingPhotos[mediaId] } ?: continue
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                .replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                            val mime = contentResolver.getType(entry.uri) ?: "image/$ext"
                            val outName = "$indexNum.$ext"
                            copyUriToDoc(imagesDir, mime, outName, entry.uri)
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        }
                    }

                    // Export videos
                    val videoIds = obj.optJSONArray("videoIds") ?: JSONArray()
                    val exportedVidPaths = JSONArray()
                    for (i in 0 until videoIds.length()) {
                        val vId = videoIds.getString(i)
                        val entry = pendingVideos[vId] ?: continue
                        val ext = entry.name.substringAfterLast('.', "mp4").lowercase(Locale.US)
                            .replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp4" }
                        val mime = contentResolver.getType(entry.uri) ?: "video/mp4"
                        val outName = "${i + 1}.$ext"
                        copyUriToDoc(videosDir, mime, outName, entry.uri)
                        exportedVidPaths.put("videos/$lowerFolder/$outName")
                    }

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

                    val baseName = rootDir.name ?: "Selected Folder"
                    val summary = "$baseName/$safeFolderId (${exportedImgPaths.length()} photos, ${exportedVidPaths.length()} videos)"
                    callJs("window.onExportSuccess(${JSONObject.quote(summary)})")
                } catch (e: Exception) {
                    callJs("window.onExportError(${JSONObject.quote(e.message ?: "Export failed")})")
                }
            }.start()
        }
    }
}
