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

    private val lastSharePhotoUris = arrayListOf<Uri>()
    private val lastShareVideoUris = arrayListOf<Uri>()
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

    // Modern Gallery / Albums Picker (Photos)
    private val pickGalleryImagesLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(25)
    ) { uris -> handlePickedImages(uris) }

    // Modern Gallery / Albums Picker (Videos)
    private val pickGalleryVideosLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris -> handlePickedVideos(uris) }

    // Any Folder / File Manager Picker (GET_CONTENT - unrestricted across all device folders)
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
        // Proceed even if partial (e.g., "Allow limited access" on Android 14+)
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

        // Consistent status bar & nav bar separation across Android 7 through Android 16
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = true

        val saved = prefs.getString("export_tree_uri", null)
        if (saved != null) exportTreeUri = Uri.parse(saved)

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F5F7"))
        }

        val statusBarSpacer = View(this).apply {
            setBackgroundColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0)
        }

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val navBarSpacer = View(this).apply {
            setBackgroundColor(Color.parseColor("#F4F5F7"))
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
        if (allGranted) {
            action()
        } else {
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

    private fun readTextFromDoc(file: DocumentFile): String {
        return contentResolver.openInputStream(file.uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    private fun naturalNumberPrefix(name: String?): Int {
        if (name == null) return Int.MAX_VALUE
        return name.substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE
    }

    private fun launchWhatsAppWithUris(uris: ArrayList<Uri>, mime: String, includeText: Boolean) {
        if (uris.isEmpty()) return

        // Explicitly grant URI read permissions to both WhatsApp apps
        for (u in uris) {
            try { grantUriPermission("com.whatsapp", u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            try { grantUriPermission("com.whatsapp.w4b", u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }

        val clip = ClipData.newRawUri("LeoLandsMedia", uris[0])
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }

        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }

        if (includeText && lastShareText.isNotEmpty()) {
            intent.putExtra(Intent.EXTRA_TEXT, lastShareText)
        }
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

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

    data class StagedMedia(val localFile: File, val mime: String, val outName: String, val relPath: String)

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
        fun pickImagesFromGallery() {
            runOnUiThread {
                pickGalleryImagesLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }

        @JavascriptInterface
        fun pickImagesFromFolders() {
            runOnUiThread {
                runWithStoragePermission(isVideo = false) {
                    browseFolderImagesLauncher.launch("image/*")
                }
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
                runWithStoragePermission(isVideo = true) {
                    browseFolderVideosLauncher.launch("video/*")
                }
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
        fun listExportedListings() {
            val treeUri = exportTreeUri
            if (treeUri == null) {
                callJs("window.onNativeError('Please choose your Export Base Folder first.')")
                return
            }

            showProgress("Scanning Folders", "Reading saved listings from phone...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible.")
                    val items = JSONArray()
                    val dirs = rootDir.listFiles().filter { it.isDirectory }.sortedByDescending { it.lastModified() }

                    for (dir in dirs) {
                        val folderName = dir.name ?: continue
                        val jsonFile = dir.findFile("listing.json")
                        val txtFile = dir.findFile("details.txt")
                        if (jsonFile == null && txtFile == null) continue

                        var title = folderName
                        var category = "Lands"
                        var priceText = ""
                        var location = ""
                        var status = "Available"

                        if (jsonFile != null) {
                            try {
                                val j = JSONObject(readTextFromDoc(jsonFile))
                                title = j.optString("title", folderName)
                                category = j.optString("category", "Lands")
                                priceText = j.optString("priceText", "")
                                location = j.optString("location", "")
                                status = j.optString("status", "Available")
                            } catch (_: Exception) {}
                        }

                        val imgCount = dir.findFile("images")?.listFiles()?.count { it.isFile } ?: 0
                        val vidCount = dir.findFile("videos")?.listFiles()?.count { it.isFile } ?: 0

                        items.put(JSONObject().apply {
                            put("folderName", folderName)
                            put("title", title)
                            put("category", category)
                            put("priceText", priceText)
                            put("location", location)
                            put("status", status)
                            put("imgCount", imgCount)
                            put("vidCount", vidCount)
                        })
                    }

                    hideProgress()
                    callJs("window.onFolderListLoaded($items)")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onNativeError(${JSONObject.quote(e.message ?: "Failed to read folders")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun loadExistingListing(folderName: String) {
            val treeUri = exportTreeUri ?: return
            showProgress("Opening $folderName", "Loading details, photos & videos...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible.")
                    val dir = rootDir.findFile(folderName)?.takeIf { it.isDirectory }
                        ?: throw IllegalStateException("Folder $folderName not found.")

                    synchronized(pendingPhotos) { pendingPhotos.clear() }
                    synchronized(pendingVideos) { pendingVideos.clear() }

                    val data = JSONObject()
                    val jsonFile = dir.findFile("listing.json")
                    if (jsonFile != null) {
                        val parsed = JSONObject(readTextFromDoc(jsonFile))
                        data.put("id", parsed.optString("id", folderName))
                        data.put("category", parsed.optString("category", "Lands"))
                        data.put("title", parsed.optString("title", ""))
                        data.put("priceText", parsed.optString("priceText", ""))
                        data.put("priceNumeric", parsed.optLong("priceNumeric", 0))
                        data.put("location", parsed.optString("location", ""))
                        data.put("status", parsed.optString("status", "Available"))
                        data.put("mapUrl", parsed.optString("mapUrl", ""))
                        data.put("description", parsed.optString("description", ""))
                    } else {
                        data.put("id", folderName)
                    }

                    val imgArr = JSONArray()
                    val imgFiles = (dir.findFile("images")?.listFiles()?.filter { it.isFile } ?: emptyList())
                        .sortedWith(compareBy({ naturalNumberPrefix(it.name) }, { it.name ?: "" }))
                    imgFiles.forEachIndexed { idx, f ->
                        showProgress("Opening $folderName", "Loading photo ${idx + 1} of ${imgFiles.size}...")
                        val id = "p_" + UUID.randomUUID().toString().take(8)
                        val name = f.name ?: "photo_${idx + 1}.jpg"
                        val entry = MediaEntry(id, f.uri, name, f.length())
                        synchronized(pendingPhotos) { pendingPhotos[id] = entry }
                        imgArr.put(JSONObject().apply {
                            put("id", id)
                            put("name", name)
                            put("previewUrl", createPreviewDataUrl(f.uri))
                        })
                    }

                    val vidArr = JSONArray()
                    val vidFiles = (dir.findFile("videos")?.listFiles()?.filter { it.isFile } ?: emptyList())
                        .sortedWith(compareBy({ naturalNumberPrefix(it.name) }, { it.name ?: "" }))
                    vidFiles.forEachIndexed { idx, f ->
                        val id = "v_" + UUID.randomUUID().toString().take(8)
                        val name = f.name ?: "video_${idx + 1}.mp4"
                        val entry = MediaEntry(id, f.uri, name, f.length())
                        synchronized(pendingVideos) { pendingVideos[id] = entry }
                        vidArr.put(JSONObject().apply {
                            put("id", id)
                            put("name", name)
                            put("sizeBytes", entry.sizeBytes)
                        })
                    }

                    data.put("photos", imgArr)
                    data.put("videos", vidArr)
                    data.put("folderName", folderName)

                    hideProgress()
                    callJs("window.onExistingListingLoaded($data)")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onNativeError(${JSONObject.quote(e.message ?: "Could not load folder")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun exportListing(jsonPayload: String) {
            val treeUri = exportTreeUri
            if (treeUri == null) {
                callJs("window.onExportError('Please tap Choose Folder at the top first.')")
                return
            }

            showProgress("Preparing Files", "Staging photos & videos safely...")
            Thread {
                try {
                    val rootDir = DocumentFile.fromTreeUri(this@MainActivity, treeUri)
                        ?: throw IllegalStateException("Export folder is not accessible. Please choose it again.")

                    val obj = JSONObject(jsonPayload)
                    val rawId = obj.optString("id", "").trim()
                    if (rawId.isEmpty()) throw IllegalArgumentException("Listing ID is required.")
                    val safeFolderId = rawId.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    val lowerFolder = safeFolderId.lowercase(Locale.US)

                    val shareDir = File(cacheDir, "share").apply {
                        deleteRecursively()
                        mkdirs()
                    }
                    val stagedImages = mutableListOf<StagedMedia>()
                    val stagedVideos = mutableListOf<StagedMedia>()
                    lastSharePhotoUris.clear()
                    lastShareVideoUris.clear()

                    val photoOrder = obj.optJSONArray("photoOrder") ?: JSONArray()
                    for (i in 0 until photoOrder.length()) {
                        showProgress("Staging Photos", "Preparing photo ${i + 1} of ${photoOrder.length()}...")
                        val pObj = photoOrder.getJSONObject(i)
                        val type = pObj.optString("type")
                        val indexNum = i + 1
                        if (type == "dataUrl") {
                            val b64 = pObj.optString("dataUrl").substringAfter("base64,", "")
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val outName = "$indexNum.jpg"
                            val sf = File(shareDir, "img_$outName").apply { writeBytes(bytes) }
                            stagedImages.add(StagedMedia(sf, "image/jpeg", outName, "images/$lowerFolder/$outName"))
                        } else if (type == "uri") {
                            val mediaId = pObj.optString("id")
                            val entry = synchronized(pendingPhotos) { pendingPhotos[mediaId] } ?: continue
                            val ext = entry.name.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                .replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
                            val mime = contentResolver.getType(entry.uri) ?: "image/$ext"
                            val outName = "$indexNum.$ext"
                            val sf = File(shareDir, "img_$outName")
                            copyUriToLocalFile(entry.uri, sf)
                            stagedImages.add(StagedMedia(sf, mime, outName, "images/$lowerFolder/$outName"))
                        }
                    }

                    val videoIds = obj.optJSONArray("videoIds") ?: JSONArray()
                    for (i in 0 until videoIds.length()) {
                        val vId = videoIds.getString(i)
                        val entry = synchronized(pendingVideos) { pendingVideos[vId] } ?: continue
                        val mb = String.format(Locale.US, "%.1f MB", entry.sizeBytes / (1024.0 * 1024.0))
                        showProgress("Staging Videos", "Preparing video ${i + 1} of ${videoIds.length()} ($mb)...")
                        val ext = entry.name.substringAfterLast('.', "mp4").lowercase(Locale.US)
                            .replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp4" }
                        val mime = contentResolver.getType(entry.uri) ?: "video/mp4"
                        val outName = "${i + 1}.$ext"
                        val sf = File(shareDir, "vid_$outName")
                        copyUriToLocalFile(entry.uri, sf)
                        stagedVideos.add(StagedMedia(sf, mime, outName, "videos/$lowerFolder/$outName"))
                    }

                    showProgress("Saving to Folder", "Updating $safeFolderId folder...")
                    val listingDir = findOrCreateDir(rootDir, safeFolderId)
                    val imagesDir = findOrCreateDir(listingDir, "images")
                    val videosDir = findOrCreateDir(listingDir, "videos")

                    imagesDir.listFiles().forEach { it.delete() }
                    videosDir.listFiles().forEach { it.delete() }

                    val exportedImgPaths = JSONArray()
                    stagedImages.forEachIndexed { idx, s ->
                        showProgress("Exporting Photos", "Saving photo ${idx + 1} of ${stagedImages.size}...")
                        copyLocalFileToDoc(imagesDir, s.mime, s.outName, s.localFile)
                        lastSharePhotoUris.add(FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", s.localFile))
                        exportedImgPaths.put(s.relPath)
                    }

                    val exportedVidPaths = JSONArray()
                    stagedVideos.forEachIndexed { idx, s ->
                        showProgress("Exporting Videos", "Saving video ${idx + 1} of ${stagedVideos.size}...")
                        copyLocalFileToDoc(videosDir, s.mime, s.outName, s.localFile)
                        lastShareVideoUris.add(FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", s.localFile))
                        exportedVidPaths.put(s.relPath)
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
                        appendLine("Updated: $timestamp")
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
                    callJs("window.onExportSuccess(${JSONObject.quote(summary)}, ${exportedImgPaths.length()}, ${exportedVidPaths.length()})")
                } catch (e: Exception) {
                    hideProgress()
                    callJs("window.onExportError(${JSONObject.quote(e.message ?: "Export failed")})")
                }
            }.start()
        }

        @JavascriptInterface
        fun sharePhotosViaWhatsApp() {
            runOnUiThread {
                launchWhatsAppWithUris(ArrayList(lastSharePhotoUris), "image/*", includeText = true)
            }
        }

        @JavascriptInterface
        fun shareVideosViaWhatsApp() {
            runOnUiThread {
                launchWhatsAppWithUris(ArrayList(lastShareVideoUris), "video/mp4", includeText = true)
            }
        }

        @JavascriptInterface
        fun shareAllViaWhatsApp() {
            runOnUiThread {
                val all = ArrayList<Uri>().apply {
                    addAll(lastSharePhotoUris)
                    addAll(lastShareVideoUris)
                }
                if (all.isEmpty()) return@runOnUiThread
                val mime = when {
                    lastSharePhotoUris.isNotEmpty() && lastShareVideoUris.isNotEmpty() -> "*/*"
                    lastShareVideoUris.isNotEmpty() -> "video/mp4"
                    else -> "image/*"
                }
                launchWhatsAppWithUris(all, mime, includeText = true)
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
