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
import android.util.Base64
import android.util.Log
import java.io.File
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
                    val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                    val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                    while (cursor.moveToNext()) {
                        val uri = Uri.withAppendedPath(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            cursor.getString(idColumn)
                        )
                        val name = cursor.getString(nameColumn) ?: "audio"
                        val item = JSONObject()
                            .put("id", uri.toString())
                            .put("uri", uri.toString())
                            .put("name", name)
                            .put("title", cursor.getString(titleColumn)?.takeIf(String::isNotBlank) ?: name.substringBeforeLast('.'))
                            .put("artist", cursor.getString(artistColumn)?.takeIf(String::isNotBlank) ?: "Unknown artist")
                            .put("album", cursor.getString(albumColumn)?.takeIf(String::isNotBlank) ?: "Unknown album")
                            .put("duration", cursor.getLong(durationColumn))
                            .put("size", cursor.getLong(sizeColumn))
                            .put("mimeType", cursor.getString(mimeColumn) ?: contentResolver.getType(uri) ?: "audio/*")
                        tracks.put(item)
                    }
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    web.evaluateJavascript("window.novaBeginAllMusic&&window.novaBeginAllMusic()", null)
                    if (tracks.length() == 0) {
                        web.evaluateJavascript("window.novaAppendAllMusic&&window.novaAppendAllMusic([],true)", null)
                    } else {
                        val batchSize = 100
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
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(stagedFile.absolutePath)
                    imported.put("title", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?: imported.optString("title"))
                    imported.put("artist", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?: imported.optString("artist"))
                    imported.put("album", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        ?: imported.optString("album"))
                    val picture = retriever.embeddedPicture
                    if (picture != null) {
                        imported.put("art", "data:${imageMimeType(picture)};base64,${Base64.encodeToString(picture, Base64.NO_WRAP)}")
                    }
                } catch (error: Exception) {
                    Log.w("NovaPlayer", "Unable to extract embedded tags for $uri", error)
                } finally {
                    retriever.release()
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

    private fun imageMimeType(data: ByteArray): String {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, options)
        return options.outMimeType ?: "image/jpeg"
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
        web.evaluateJavascript("(()=>{const n=document.getElementById('now');const b=n.hidden?document.querySelector('#view .top button'):document.getElementById('back');if(b){b.click();return true}return false})()") {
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
