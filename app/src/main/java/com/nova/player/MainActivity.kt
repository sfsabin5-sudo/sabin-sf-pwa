package com.nova.player

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.webkit.*
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.media.MediaMetadataRetriever
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import java.io.File
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import org.json.JSONArray
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var pick: ValueCallback<Array<Uri>>? = null
    private var mediaReceiverRegistered = false
    private var notificationPermissionRequested = false
    private var pendingAudioPermission = false
    private val mediaControlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val nativeAction = intent.getStringExtra(PlaybackService.EXTRA_CONTROL) ?: return
            val action = when (nativeAction) {
                PlaybackService.ACTION_PLAY -> "play"
                PlaybackService.ACTION_PAUSE -> "pause"
                PlaybackService.ACTION_PREVIOUS -> "previous"
                PlaybackService.ACTION_NEXT -> "next"
                PlaybackService.ACTION_SEEK -> "seekto"
                PlaybackService.ACTION_STOP_PLAYBACK -> "cleanup"
                else -> return
            }
            val detail = JSONObject().put("action", action)
            if (intent.hasExtra(PlaybackService.EXTRA_SEEK_POSITION)) {
                detail.put("seekTime", intent.getLongExtra(PlaybackService.EXTRA_SEEK_POSITION, 0L) / 1000.0)
            }
            val event = "window.dispatchEvent(new CustomEvent('novaMediaAction',{detail:JSON.parse(${JSONObject.quote(detail.toString())})}))"
            web.evaluateJavascript(event, null)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val deviceAudioCache = File(cacheDir, "device-audio").apply { mkdirs() }
        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/local-audio/", WebViewAssetLoader.InternalStoragePathHandler(this, deviceAudioCache))
            .build()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = assets.shouldInterceptRequest(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, callback: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                pick?.onReceiveValue(null)
                pick = callback
                val zip = p.acceptTypes.any { it.contains("zip") }
                openDocumentPicker(zip)
                return true
            }
        }
        web.addJavascriptInterface(this, "Phone")
        setContentView(web)
        val filter = IntentFilter(PlaybackService.ACTION_MEDIA_CONTROL)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(mediaControlReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(mediaControlReceiver, filter)
        mediaReceiverRegistered = true
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun openDocumentPicker(zip: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (zip) "application/zip" else "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, !zip)
        startActivityForResult(intent, 1)
    }

    @JavascriptInterface
    fun scanAllAudio() {
        runOnUiThread {
            val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
            else Manifest.permission.READ_EXTERNAL_STORAGE
            if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
                scanMediaStore()
            } else {
                pendingAudioPermission = true
                requestPermissions(arrayOf(permission), 2)
            }
        }
    }

    private fun scanMediaStore() {
        Thread {
            try {
                val tracks = JSONArray()
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM,
                    MediaStore.Audio.Media.ALBUM_ID,
                    MediaStore.Audio.Media.DURATION,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE
                )
                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
                )?.use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val titleColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artistColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val albumColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    val albumIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                    val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                    val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val uri = Uri.withAppendedPath(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            cursor.getString(idColumn)
                        )
                        val name = cursor.getString(nameColumn) ?: "audio"
                        val albumId = cursor.getLong(albumIdColumn)
                        val metadata = readTrackMetadata(
                            uri,
                            cleanMetadata(cursor.getString(titleColumn), name.substringBeforeLast('.')),
                            cursor.getString(artistColumn),
                            cursor.getString(albumColumn),
                            albumId,
                            uri.toString()
                        )
                        val item = JSONObject()
                            .put("id", uri.toString())
                            .put("uri", uri.toString())
                            .put("name", name)
                            .put("title", metadata.title)
                            .put("artist", metadata.artist)
                            .put("album", metadata.album)
                            .put("albumId", albumId)
                            .put("duration", cursor.getLong(durationColumn))
                            .put("size", cursor.getLong(sizeColumn))
                            .put("mimeType", cursor.getString(mimeColumn) ?: contentResolver.getType(uri) ?: "audio/*")
                        metadata.artwork?.let {
                            item.put("art", "data:image/jpeg;base64,${Base64.encodeToString(it, Base64.NO_WRAP)}")
                        }
                        tracks.put(item)
                    }
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    web.evaluateJavascript("window.novaBeginAllMusic&&window.novaBeginAllMusic()", null)
                    if (tracks.length() == 0) {
                        web.evaluateJavascript("window.novaAppendAllMusic&&window.novaAppendAllMusic([],true)", null)
                    } else {
                        val batchSize = 12
                        for (start in 0 until tracks.length() step batchSize) {
                            val batch = JSONArray()
                            for (index in start until minOf(start + batchSize, tracks.length())) {
                                batch.put(tracks.getJSONObject(index))
                            }
                            val complete = start + batch.length() >= tracks.length()
                            val script = "window.novaAppendAllMusic&&window.novaAppendAllMusic(JSON.parse(${JSONObject.quote(batch.toString())}),$complete)"
                            web.evaluateJavascript(script, null)
                        }
                    }
                }
            } catch (error: Exception) {
                Log.e("NovaPlayer", "Unable to scan device audio", error)
                runOnUiThread {
                    if (!isFinishing) web.evaluateJavascript("window.novaAudioScanFailed&&window.novaAudioScanFailed()", null)
                }
            }
        }.start()
    }

    @JavascriptInterface
    fun importDeviceAudio(trackJson: String) {
        Thread {
            val cache = File(cacheDir, "device-audio").apply { mkdirs() }
            var track: JSONObject? = null
            var target: File? = null
            try {
                val parsedTrack = JSONObject(trackJson)
                track = parsedTrack
                val uri = Uri.parse(parsedTrack.getString("uri"))
                val originalName = parsedTrack.optString("name", "audio")
                val extension = originalName.substringAfterLast('.', "audio")
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) } ?: "audio"
                val tempName = "${UUID.randomUUID()}.$extension"
                val stagedFile = File(cache, tempName)
                target = stagedFile
                contentResolver.openInputStream(uri)?.use { input ->
                    stagedFile.outputStream().buffered().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("Audio source is no longer available")
                val imported = JSONObject(parsedTrack.toString())
                    .put("tempName", tempName)
                    .put("url", "https://appassets.androidplatform.net/local-audio/$tempName")
                    .put("size", stagedFile.length())
                val metadata = readTrackMetadata(
                    stagedFile.absolutePath,
                    imported.optString("title", originalName.substringBeforeLast('.')),
                    imported.optString("artist"),
                    imported.optString("album"),
                    imported.optLong("albumId", -1L),
                    uri.toString()
                )
                imported.put("title", metadata.title)
                    .put("artist", metadata.artist)
                    .put("album", metadata.album)
                metadata.artwork?.let {
                    imported.put("art", "data:image/jpeg;base64,${Base64.encodeToString(it, Base64.NO_WRAP)}")
                }
                runOnUiThread {
                    if (!isFinishing) {
                        val script = "window.novaImportDeviceAudio&&window.novaImportDeviceAudio(JSON.parse(${JSONObject.quote(imported.toString())}))"
                        web.evaluateJavascript(script, null)
                    }
                }
            } catch (error: Exception) {
                target?.delete()
                Log.w("NovaPlayer", "Unable to stage selected device audio", error)
                runOnUiThread {
                    if (!isFinishing) {
                        val failure = JSONObject().put("id", track?.optString("id")).put("name", track?.optString("name"))
                        val script = "window.novaDeviceAudioImportFailed&&window.novaDeviceAudioImportFailed(JSON.parse(${JSONObject.quote(failure.toString())}))"
                        web.evaluateJavascript(script, null)
                    }
                }
            }
        }.start()
    }

    @JavascriptInterface
    fun deleteStagedAudio(tempName: String) {
        val safeName = File(tempName).name
        File(File(cacheDir, "device-audio"), safeName).delete()
    }

    private fun finishPick(uris: Array<Uri>?) {
        pick?.onReceiveValue(uris)
        pick = null
    }

    private data class TrackMetadata(
        val title: String,
        val artist: String,
        val album: String,
        val artwork: ByteArray?
    )

    private fun readTrackMetadata(
        uri: Uri,
        fallbackTitle: String,
        fallbackArtist: String?,
        fallbackAlbum: String?,
        albumId: Long,
        cacheKey: String
    ): TrackMetadata = readTrackMetadata(fallbackTitle, fallbackArtist, fallbackAlbum, albumId, cacheKey) { retriever ->
        retriever.setDataSource(this, uri)
    }

    private fun readTrackMetadata(
        path: String,
        fallbackTitle: String,
        fallbackArtist: String?,
        fallbackAlbum: String?,
        albumId: Long,
        cacheKey: String
    ): TrackMetadata = readTrackMetadata(fallbackTitle, fallbackArtist, fallbackAlbum, albumId, cacheKey) { retriever ->
        retriever.setDataSource(path)
    }

    private fun readTrackMetadata(
        fallbackTitle: String,
        fallbackArtist: String?,
        fallbackAlbum: String?,
        albumId: Long,
        cacheKey: String,
        setDataSource: (MediaMetadataRetriever) -> Unit
    ): TrackMetadata {
        var title = cleanMetadata(fallbackTitle, "Unknown title")
        var artist = cleanMetadata(fallbackArtist, "Unknown artist")
        var album = cleanMetadata(fallbackAlbum, "Unknown album")
        var artwork: ByteArray? = null
        val cachedArtwork = readCachedArtwork(cacheKey)
        val retriever = MediaMetadataRetriever()
        try {
            setDataSource(retriever)
            title = cleanMetadata(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE), title)
            artist = cleanMetadata(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST), artist)
            album = cleanMetadata(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM), album)
            if (cachedArtwork == null) artwork = retriever.embeddedPicture
        } catch (error: Exception) {
            Log.w("NovaPlayer", "Unable to extract embedded tags for $cacheKey", error)
        } finally {
            retriever.release()
        }
        var thumbnail = cachedArtwork ?: artwork?.let { cacheArtworkThumbnail(it, cacheKey) }
        if (thumbnail == null && cachedArtwork == null && albumId >= 0) {
            val albumArtUri = Uri.parse("content://media/external/audio/albumart/$albumId")
            try {
                artwork = contentResolver.openInputStream(albumArtUri)?.use { it.readBytes() }
            } catch (error: Exception) {
                Log.d("NovaPlayer", "No MediaStore album artwork for $cacheKey", error)
            }
            thumbnail = artwork?.let { cacheArtworkThumbnail(it, cacheKey) }
        }
        return TrackMetadata(title, artist, album, thumbnail)
    }

    private fun cleanMetadata(value: String?, fallback: String): String {
        val cleaned = value?.trim().orEmpty()
        return if (cleaned.isBlank() || cleaned.equals("<unknown>", ignoreCase = true) ||
            cleaned.equals("unknown", ignoreCase = true)
        ) fallback else cleaned
    }

    @Synchronized
    private fun readCachedArtwork(cacheKey: String): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cached = File(File(cacheDir, "artwork"), "$digest.jpg")
        if (!cached.isFile) return null
        return try {
            cached.readBytes()
        } catch (error: java.io.IOException) {
            Log.w("NovaPlayer", "Unable to read cached artwork thumbnail", error)
            cached.delete()
            null
        }
    }

    @Synchronized
    private fun cacheArtworkThumbnail(data: ByteArray, cacheKey: String): ByteArray? {
        val directory = File(cacheDir, "artwork").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cached = File(directory, "$digest.jpg")
        if (cached.isFile) {
            try {
                return cached.readBytes()
            } catch (error: java.io.IOException) {
                Log.w("NovaPlayer", "Unable to read cached artwork thumbnail", error)
                cached.delete()
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = BitmapFactory.Options().apply {
            inSampleSize = generateSequence(1) { it * 2 }
                .takeWhile { bounds.outWidth / it > 192 || bounds.outHeight / it > 192 }
                .lastOrNull() ?: 1
        }
        val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, sample) ?: return null
        try {
            val scaled = if (bitmap.width > 192 || bitmap.height > 192) {
                val factor = minOf(192f / bitmap.width, 192f / bitmap.height)
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * factor).toInt(), (bitmap.height * factor).toInt(), true)
            } else bitmap
            val output = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 82, output)) return null
            if (scaled !== bitmap) scaled.recycle()
            val bytes = output.toByteArray()
            val temporary = File(directory, "$digest.tmp")
            try {
                temporary.writeBytes(bytes)
                if (!temporary.renameTo(cached)) temporary.delete()
            } catch (error: java.io.IOException) {
                Log.w("NovaPlayer", "Unable to cache artwork thumbnail", error)
                temporary.delete()
            }
            return bytes
        } finally {
            bitmap.recycle()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2 && pendingAudioPermission) {
            pendingAudioPermission = false
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) scanMediaStore()
            else web.evaluateJavascript("window.novaAudioPermissionDenied&&window.novaAudioPermissionDenied()", null)
        }
    }

    @JavascriptInterface
    fun updateMediaSession(
        title: String,
        artist: String,
        album: String,
        artworkBase64: String,
        artworkUpdated: Boolean,
        playing: Boolean,
        duration: Double,
        position: Double
    ) {
        if (playing && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !notificationPermissionRequested
        ) {
            notificationPermissionRequested = true
            runOnUiThread { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3) }
        }
        val intent = Intent(this, PlaybackService::class.java).apply {
            action = PlaybackService.ACTION_UPDATE
            putExtra(PlaybackService.EXTRA_TITLE, title)
            putExtra(PlaybackService.EXTRA_ARTIST, artist)
            putExtra(PlaybackService.EXTRA_ALBUM, album)
            putExtra(PlaybackService.EXTRA_ARTWORK, artworkBase64)
            putExtra(PlaybackService.EXTRA_ARTWORK_UPDATED, artworkUpdated)
            putExtra(PlaybackService.EXTRA_PLAYING, playing)
            putExtra(PlaybackService.EXTRA_DURATION, duration)
            putExtra(PlaybackService.EXTRA_POSITION, position)
        }
        runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        }
    }

    @JavascriptInterface
    fun clearMediaSession() {
        runOnUiThread {
            startService(Intent(this, PlaybackService::class.java).setAction(PlaybackService.ACTION_CLEAR))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val clip = data?.clipData
        val uris = when {
            result != RESULT_OK -> null
            clip != null -> Array(clip.itemCount) { clip.getItemAt(it).uri }
            else -> data?.data?.let { arrayOf(it) }
        }
        finishPick(uris)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.novaHandleBack ? window.novaHandleBack() : false") {
            if (it != "true") moveTaskToBack(true)
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            web.evaluateJavascript("window.dispatchEvent(new Event('novaNativeCleanup'))", null)
            stopService(Intent(this, PlaybackService::class.java))
        }
        if (mediaReceiverRegistered) unregisterReceiver(mediaControlReceiver)
        if (isFinishing) web.destroy()
        super.onDestroy()
    }
}
