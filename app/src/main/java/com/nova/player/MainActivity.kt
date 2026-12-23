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
import org.json.JSONObject
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var pick: ValueCallback<Array<Uri>>? = null
    private var mediaReceiverRegistered = false
    private var notificationPermissionRequested = false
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
        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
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
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(if (zip) "application/zip" else "audio/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, !zip)
                startActivityForResult(intent, 1)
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
        pick?.onReceiveValue(uris)
        pick = null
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
