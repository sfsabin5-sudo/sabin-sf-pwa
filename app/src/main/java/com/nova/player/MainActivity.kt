package com.nova.player

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.*
import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore.Audio.Media
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var pick: ValueCallback<Array<Uri>>? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = phoneFile(r.url) ?: assets.shouldInterceptRequest(r.url)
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
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    @JavascriptInterface
    fun songs(): String {
        val out = JSONArray()
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread { requestPermissions(arrayOf(permission), 2) }
            return out.toString()
        }
        val cols = arrayOf(Media._ID, Media.TITLE, Media.ARTIST, Media.ALBUM, Media.DISPLAY_NAME, Media.SIZE)
        contentResolver.query(Media.EXTERNAL_CONTENT_URI, cols,
            "${Media.IS_MUSIC} != 0 OR ${Media.DATA} LIKE '%/Download/%'", null, "${Media.DATE_ADDED} ASC")?.use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("id", c.getLong(0)).put("title", c.getString(1))
                .put("artist", c.getString(2)).put("album", c.getString(3)).put("name", c.getString(4)).put("size", c.getLong(5)))
        }
        return out.toString()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) web.evaluateJavascript("scanPhone()", null)
    }

    private fun phoneFile(url: Uri): WebResourceResponse? {
        val kind = url.pathSegments.firstOrNull()
        if (kind != "song" && kind != "art") return null
        return runCatching {
            val uri = ContentUris.withAppendedId(Media.EXTERNAL_CONTENT_URI, url.lastPathSegment!!.toLong())
            if (kind == "song") WebResourceResponse(contentResolver.getType(uri) ?: "audio/mpeg", null, contentResolver.openInputStream(uri))
            else {
                val bytes = ByteArrayOutputStream()
                contentResolver.loadThumbnail(uri, Size(320, 320), null).compress(Bitmap.CompressFormat.JPEG, 85, bytes)
                WebResourceResponse("image/jpeg", null, bytes.toByteArray().inputStream())
            }
        }.getOrElse { WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), "".byteInputStream()) }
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
}
