package com.leolands.collector

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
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

    private var lastShareZipUri: Uri? = null
    private var lastShareText: String = ""

    private var cameraTempUri: Uri? = null
    private var cameraTempName: String = ""
    private var pendingCameraAction: (() -> Unit)? = null
    private var pendingStorageAction: (() -> Unit)? = null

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

    private val pickGalleryImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(25)
    ) { uris -> handlePickedImages(uris) }

    private val pickGalleryVideosLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris -> handlePickedVideos(uris) }

    private val browseFolderImagesLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> handlePickedImages(uris) }

    private val browseFolderVideosLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris -> handlePickedVideos(uris) }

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
            synchronized(pendingVideos) { pendingVideos[id] = entry }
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

    private val storagePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        pendingStorageAction?.invoke()
        pendingStorageAction = null
    }

    private val locationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) fetchGpsNow()
        else callJs("window.onGpsError('Location permission denied.')")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dark Mode system bars + safe inset spacing
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        val saved = prefs.getString("export_tree_uri", null)
        if (saved != null) exportTreeUri = Uri.parse(saved)

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F19"))
        }

        val statusBarSpacer = View(this).apply {
            setBackgroundColor(Color.parseColor("#090D16"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0)
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val navBarSpacer = View(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0)
        }

        rootLayout.addView(statusBarSpacer)
        rootLayout.addView(webView)
        rootLayout.addView(navBarSpacer)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            statusBarSpacer.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, bars.top)
            navBarSpacer.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, bars.bottom)
            webView.setPadding(bars.left, 0, bars.right, 0)
            WindowInsetsCompat.CONSUMED
        }

        setContentView(rootLayout)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
        }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun handlePickedImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        showProgress("Loading Photos", "Reading ${uris.size} photo(s) from phone...")
        Thread {
            val arr = JSONArray()
            uris.forEachIndexed { idx, u ->
                showProgress("Loading Photos", "Preparing photo ${idx + 1} of ${uris.size}...")
                val info = getUriInfo(u, "photo_${idx + 1}.jpg")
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

    private fun handlePickedVideos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val arr = JSONArray()
        for (u in uris) {
            val info = getUriInfo(u, "video.mp4")
            val id = "v_" + UUID.randomUUID().toString().take(8)
            val entry = MediaEntry(id, u, info.first, info.second)
            synchronized(pendingVideos) { pendingVideos[id] = entry }
            arr.put(JSONObject().apply {
                put("id", id)
                put("name", entry.name)
                put("sizeBytes", entry.sizeBytes)
            })
        }
        callJs("window.onVideosAdded($arr)")
    }

    private fun runWithStoragePermission(isVideo: Boolean, action: () -> Unit) {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(if (isVideo) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val allGranted = perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (allGranted) action()
        else {
            pendingStorageAction = action
            storagePermissionLauncher.launch(perms)
        }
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

    private fun copyUriToLocalFile(srcUri: Uri, destFile: File) {
        contentResolver.openInputStream(srcUri)?.use { input ->
            destFile.outputStream().use { out ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private fun copyLocalFileToDoc(dir: DocumentFile, mime: String, fileName: String, srcFile: File) {
        dir.findFile(fileName)?.delete()
        val docFile = dir.createFile(mime, fileName) ?: throw IllegalStateException("Cannot create $fileName")
        srcFile.inputStream().use { input ->
            contentResolver.openOutputStream(docFile.uri)?.use { out ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private fun naturalNumberPrefix(name: String?): Int {
        if (name == null) return Int.MAX_VALUE
        return name.substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE
    }

    data class StagedMedia(val localFile: File, val mime: String, val outName: String, val relPath: String)

    inner class AndroidBridge {

        // Returns leo.jpeg as a base64 data URL so WebView <canvas> NEVER gets tainted!
        @JavascriptInterface
        fun getLogoDataUrl(): String {
            return try {
                assets.open("leo.jpeg").use { input ->
                    val bytes = input.readBytes()
                    "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                }
            } catch (_: Exception) {
                ""
            }
        }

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
        fun pickImagesFromGallery() {
            runOnUiThread {
                pickGalleryImagesLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }

        @JavascriptInterface
        fun pickImagesFromFolders() {
            runOnUiThread {
                runWithStoragePermission(isVideo = false) { browseFolderImagesLauncher.launch("image/*") }
            }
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
        fun pickVideosFromGallery() {
            runOnUiThread {
                pickGalleryVideosLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }
        }

        @JavascriptInterface
        fun pickVideosFromFolders() {
            runOnUiThread {
                runWithStoragePermission(isVideo = true) { browseFolderVideosLauncher.launch("video/*") }
            }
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
            synchronized(pendingVideos) { pendingVideos.remove(id) }
        }

        @JavascriptInterface
        fun clearAllMedia() {
            synchronized(pendingPhotos) { pendingPhotos.clear() }
            synchronized(pendingVideos) { pendingVideos.clear() }
            File(cacheDir, "edit_extract").deleteRecursively()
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

        // Lists all exported .zip files inside the selected Export Folder
        @JavascriptInterface
        fun listExportedZips() {
            val treeUri = exportTreeUri
            if (treeUri == null) {
                callJs("window.onNativeError('Please choose your Export Base Folder first.')")
                return
            }

            showProgress("Scanning ZIP Files", "Looking for saved listing ZIPs...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible.")
                    val items = JSONArray()
                    val zipFiles = rootDir.listFiles()
                        .filter { it.isFile && (it.name?.endsWith(".zip", ignoreCase = true) == true) }
                        .sortedByDescending { it.lastModified() }

                    val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                    for (zf in zipFiles) {
                        val name = zf.name ?: continue
                        items.put(JSONObject().apply {
                            put("zipName", name)
                            put("sizeBytes", zf.length())
                            put("modifiedText", df.format(Date(zf.lastModified())))
                        })
                    }

                    hideProgress()
                    callJs("window.onZipListLoaded($items)")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onNativeError(${JSONObject.quote(e.message ?: "Failed to scan ZIP files")})")
                }
            }.start()
        }

        // Extracts chosen .zip into private cacheDir/edit_extract/, loads details & media into form
        @JavascriptInterface
        fun loadExistingZip(zipName: String, zipPassword: String) {
            val treeUri = exportTreeUri ?: return
            showProgress("Extracting $zipName", "Decrypting & reading ZIP contents...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible.")
                    val docZip = rootDir.findFile(zipName)?.takeIf { it.isFile }
                        ?: throw IllegalStateException("ZIP file $zipName not found.")

                    val extractRoot = File(cacheDir, "edit_extract").apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    val tempZip = File(cacheDir, "temp_edit_input.zip").apply { delete() }
                    copyUriToLocalFile(docZip.uri, tempZip)

                    val zf = ZipFile(tempZip)
                    if (zf.isEncrypted) {
                        if (zipPassword.isEmpty()) {
                            tempZip.delete()
                            throw IllegalArgumentException("This ZIP is password-protected. Enter the ZIP Password above.")
                        }
                        zf.setPassword(zipPassword.toCharArray())
                    }
                    zf.extractAll(extractRoot.absolutePath)
                    tempZip.delete()

                    // Locate listing.json inside extracted folder
                    val jsonFile = extractRoot.walkTopDown().firstOrNull { it.isFile && it.name == "listing.json" }
                    val contentRoot = jsonFile?.parentFile ?: extractRoot.listFiles()?.firstOrNull { it.isDirectory } ?: extractRoot

                    synchronized(pendingPhotos) { pendingPhotos.clear() }
                    synchronized(pendingVideos) { pendingVideos.clear() }

                    val data = JSONObject()
                    val fallbackId = zipName.removeSuffix(".zip")
                    if (jsonFile != null) {
                        val parsed = JSONObject(jsonFile.readText(Charsets.UTF_8))
                        data.put("id", parsed.optString("id", fallbackId))
                        data.put("category", parsed.optString("category", "Lands"))
                        data.put("title", parsed.optString("title", ""))
                        data.put("priceText", parsed.optString("priceText", ""))
                        data.put("priceNumeric", parsed.optLong("priceNumeric", 0))
                        data.put("location", parsed.optString("location", ""))
                        data.put("status", parsed.optString("status", "Available"))
                        data.put("mapUrl", parsed.optString("mapUrl", ""))
                        data.put("description", parsed.optString("description", ""))
                    } else {
                        data.put("id", fallbackId)
                    }

                    // Load photos from extracted images/
                    val imgArr = JSONArray()
                    val imgFiles = (File(contentRoot, "images").listFiles()?.filter { it.isFile } ?: emptyList())
                        .sortedWith(compareBy({ naturalNumberPrefix(it.name) }, { it.name }))
                    imgFiles.forEachIndexed { idx, f ->
                        showProgress("Loading Photos", "Decoding photo ${idx + 1} of ${imgFiles.size}...")
                        val id = "p_" + UUID.randomUUID().toString().take(8)
                        val uri = Uri.fromFile(f)
                        val entry = MediaEntry(id, uri, f.name, f.length())
                        synchronized(pendingPhotos) { pendingPhotos[id] = entry }
                        imgArr.put(JSONObject().apply {
                            put("id", id)
                            put("name", f.name)
                            put("previewUrl", createPreviewDataUrl(uri))
                        })
                    }

                    // Load videos from extracted videos/
                    val vidArr = JSONArray()
                    val vidFiles = (File(contentRoot, "videos").listFiles()?.filter { it.isFile } ?: emptyList())
                        .sortedWith(compareBy({ naturalNumberPrefix(it.name) }, { it.name }))
                    vidFiles.forEach { f ->
                        val id = "v_" + UUID.randomUUID().toString().take(8)
                        val uri = Uri.fromFile(f)
                        val entry = MediaEntry(id, uri, f.name, f.length())
                        synchronized(pendingVideos) { pendingVideos[id] = entry }
                        vidArr.put(JSONObject().apply {
                            put("id", id)
                            put("name", f.name)
                            put("sizeBytes", f.length())
                        })
                    }

                    data.put("photos", imgArr)
                    data.put("videos", vidArr)
                    data.put("zipName", zipName)

                    hideProgress()
                    callJs("window.onExistingZipLoaded($data)")
                } catch (e: ZipException) {
                    hideProgress()
                    val msg = if (e.message?.contains("password", ignoreCase = true) == true) {
                        "Wrong ZIP password! Check the ZIP Password box and try again."
                    } else {
                        e.message ?: "Failed to extract ZIP"
                    }
                    callJs("window.onNativeError(${JSONObject.quote(msg)})")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onNativeError(${JSONObject.quote(e.message ?: "Failed to open ZIP")})")
                }
            }.start()
        }

        // Exports ONLY <ID>.zip into Export Base Folder (deletes temporary folders & older zip if updating)
        @JavascriptInterface
        fun exportListing(jsonPayload: String) {
            val treeUri = exportTreeUri
            if (treeUri == null) {
                callJs("window.onExportError('Please tap Choose Folder at the top first.')")
                return
            }

            showProgress("Preparing Files", "Staging photos & videos...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible. Please choose it again.")

                    val obj = JSONObject(jsonPayload)
                    val rawId = obj.optString("id", "").trim()
                    if (rawId.isEmpty()) throw IllegalArgumentException("Listing ID is required.")
                    val safeFolderId = rawId.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val lowerFolder = safeFolderId.lowercase(Locale.US)
                    val zipPassword = obj.optString("zipPassword", "").trim()
                    val oldZipName = obj.optString("oldZipName", "").trim()

                    // 1. Build folder privately in cacheDir/zip_stage/<safeFolderId>/
                    val stageRoot = File(cacheDir, "zip_stage").apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    val stageFolder = File(stageRoot, safeFolderId).apply { mkdirs() }
                    val stageImagesDir = File(stageFolder, "images").apply { mkdirs() }
                    val stageVideosDir = File(stageFolder, "videos").apply { mkdirs() }

                    val exportedImgPaths = JSONArray()
                    val exportedVidPaths = JSONArray()

                    val photoOrder = obj.optJSONArray("photoOrder") ?: JSONArray()
                    for (i in 0 until photoOrder.length()) {
                        showProgress("Packing Photos", "Adding photo ${i + 1} of ${photoOrder.length()}...")
                        val pObj = photoOrder.getJSONObject(i)
                        val type = pObj.optString("type")
                        val indexNum = i + 1
                        if (type == "dataUrl") {
                            val b64 = pObj.optString("dataUrl").substringAfter("base64,", "")
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val outName = "$indexNum.jpg"
                            File(stageImagesDir, outName).writeBytes(bytes)
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        } else if (type == "uri") {
                            val mediaId = pObj.optString("id")
                            val entry = synchronized(pendingPhotos) { pendingPhotos[mediaId] } ?: continue
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                .replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                            val outName = "$indexNum.$ext"
                            copyUriToLocalFile(entry.uri, File(stageImagesDir, outName))
                            exportedImgPaths.put("images/$lowerFolder/$outName")
                        }
                    }

                    val videoIds = obj.optJSONArray("videoIds") ?: JSONArray()
                    for (i in 0 until videoIds.length()) {
                        val vId = videoIds.getString(i)
                        val entry = synchronized(pendingVideos) { pendingVideos[vId] } ?: continue
                        val mb = String.format(Locale.US, "%.1f MB", entry.sizeBytes / (1024.0 * 1024.0))
                        showProgress("Packing Videos", "Adding video ${i + 1} of ${videoIds.length()} ($mb)...")
                        val ext = entry.name.substringAfterLast('.', "mp4").lowercase(Locale.US)
                            .replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp4" }
                            val outName = "${i + 1}.$ext"
                        copyUriToLocalFile(entry.uri, File(stageVideosDir, outName))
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
                        appendLine("Updated: $timestamp")
                        appendLine()
                        appendLine("Description:")
                        appendLine(obj.optString("description"))
                    }
                    File(stageFolder, "details.txt").writeText(detailsTxt, Charsets.UTF_8)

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
                    File(stageFolder, "listing.json").writeText(listingJson.toString(2), Charsets.UTF_8)

                    // 2. Compress & encrypt into <safeFolderId>.zip
                    showProgress(
                        if (zipPassword.isNotEmpty()) "Encrypting ZIP" else "Creating ZIP",
                        "Compressing $safeFolderId.zip..."
                    )
                    val shareDir = File(cacheDir, "share").apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    val zipFileName = "$safeFolderId.zip"
                    val localZipFile = File(shareDir, zipFileName)

                    val zipParams = ZipParameters().apply {
                        compressionMethod = CompressionMethod.STORE
                        if (zipPassword.isNotEmpty()) {
                            isEncryptFiles = true
                            encryptionMethod = EncryptionMethod.AES
                            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                        } else {
                            isEncryptFiles = false
                        }
                    }

                    val zf = if (zipPassword.isNotEmpty()) ZipFile(localZipFile, zipPassword.toCharArray()) else ZipFile(localZipFile)
                    zf.use { it.addFolder(stageFolder, zipParams) }

                    // 3. Remove any older zip & any leftover unpacked folder; keep ONLY the new .zip!
                    showProgress("Saving ZIP", "Saving $zipFileName & removing temporary folders...")
                    if (oldZipName.isNotEmpty()) {
                        rootDir.findFile(oldZipName)?.delete()
                    }
                    rootDir.findFile(zipFileName)?.delete()
                    rootDir.findFile(safeFolderId)?.takeIf { it.isDirectory }?.delete()

                    copyLocalFileToDoc(rootDir, "application/zip", zipFileName, localZipFile)

                    // Clean up staging & edit extraction folders completely
                    stageRoot.deleteRecursively()
                    File(cacheDir, "edit_extract").deleteRecursively()

                    lastShareZipUri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", localZipFile)
                    lastShareText = detailsTxt.trim()

                    val zipMb = String.format(Locale.US, "%.1f MB", localZipFile.length() / (1024.0 * 1024.0))
                    val encLabel = if (zipPassword.isNotEmpty()) "AES-256 Encrypted" else "Standard ZIP"
                    val baseName = rootDir.name ?: "Selected Folder"
                    val summary = "$baseName/$zipFileName ($zipMb · $encLabel)"

                    hideProgress()
                    callJs("window.onExportSuccess(${JSONObject.quote(summary)})")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onExportError(${JSONObject.quote(e.message ?: "Export failed")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun shareZipViaWhatsApp() {
            runOnUiThread {
                val zipUri = lastShareZipUri ?: return@runOnUiThread

                try { grantUriPermission("com.whatsapp", zipUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                try { grantUriPermission("com.whatsapp.w4b", zipUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}

                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, zipUri)
                    putExtra(Intent.EXTRA_TEXT, lastShareText)
                    clipData = ClipData.newRawUri("LeoLandsZip", zipUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
                        startActivity(Intent.createChooser(intent, "Send Encrypted ZIP"))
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
