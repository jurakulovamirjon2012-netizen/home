package com.amirjon.smarthome

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * Plays YouTube inside the app using YouTube's official IFrame Player API (the supported embed).
 * Only videos whose owners allow embedding can play; for those that cannot, [Listener.onError]
 * reports the YouTube error code so the assistant can skip to the next one.
 *
 * Playback follows the screen: when the app leaves the foreground the player is paused, which is
 * what YouTube's terms require for embedded players.
 */
class YoutubePlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    interface Listener {
        fun onReady() {}
        /** YouTube player state: -1 unstarted, 0 ended, 1 playing, 2 paused, 3 buffering, 5 cued. */
        fun onState(state: Int)
        fun onTitle(title: String)
        fun onError(code: Int)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var ready = false
    private var pendingId: String? = null

    /** The embed page needs a real-looking https origin; the app id is used so YouTube can identify the embedding app. */
    private val origin: String = "https://" + context.packageName.lowercase()

    private val page = """
        <!DOCTYPE html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#player{position:absolute;left:0;top:0;width:100%;height:100%}</style>
        </head><body><div id="player"></div>
        <script>
        var player=null, ready=false, pending=null, vol=100;
        var s=document.createElement('script'); s.src='https://www.youtube.com/iframe_api'; document.head.appendChild(s);
        function onYouTubeIframeAPIReady(){
          player=new YT.Player('player',{width:'100%',height:'100%',
            playerVars:{playsinline:1,autoplay:1,controls:1,rel:0,fs:0,modestbranding:1,origin:'$origin'},
            events:{
              onReady:function(){ready=true;Native.onReady();if(pending){player.loadVideoById({videoId:pending,suggestedQuality:'medium'});pending=null;}},
              onStateChange:function(e){Native.onState(e.data);
                if(e.data==1||e.data==3){try{var t=player.getVideoData().title;if(t){Native.onTitle(t);}}catch(x){}}},
              onError:function(e){Native.onError(e.data);}
            }});
        }
        function loadId(id){ if(ready){player.loadVideoById({videoId:id,suggestedQuality:'medium'});}else{pending=id;} }
        function cmd(c){ if(!ready)return;
          if(c=='play')player.playVideo(); else if(c=='pause')player.pauseVideo(); else if(c=='stop')player.stopVideo(); }
        function setVol(v){ vol=v; if(ready)player.setVolume(v); }
        </script></body></html>
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun ensureWeb(): WebView {
        web?.let { return it }
        val w = WebView(context)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
        }
        w.setBackgroundColor(0xFF000000.toInt())
        w.webViewClient = object : WebViewClient() {
            // The player must never navigate the page away from the embed (e.g. by tapping the logo).
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                request?.isForMainFrame == true
        }
        w.addJavascriptInterface(Bridge(), "Native")
        addView(w, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        w.loadDataWithBaseURL(origin, page, "text/html", "utf-8", null)
        web = w
        return w
    }

    private inner class Bridge {
        @JavascriptInterface fun onReady() { main.post { ready = true; listener?.onReady() } }
        @JavascriptInterface fun onState(state: Int) { main.post { listener?.onState(state) } }
        @JavascriptInterface fun onTitle(title: String) { main.post { listener?.onTitle(title.take(120)) } }
        @JavascriptInterface fun onError(code: Int) { main.post { listener?.onError(code) } }
    }

    // ------------------------------------------------------------------ control

    /** Creates the WebView and loads the YouTube player script now, so the first video starts sooner. */
    fun prewarm() {
        ensureWeb()
    }

    fun playVideo(id: String) {
        if (!id.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        val w = ensureWeb()
        // JSONObject.quote gives a safely escaped JS string literal.
        w.evaluateJavascript("loadId(${JSONObject.quote(id)})", null)
    }

    fun play() = run("cmd('play')")
    fun pause() = run("cmd('pause')")
    fun stop() = run("cmd('stop')")
    fun setVolume(percent: Int) = run("setVol(${percent.coerceIn(0, 100)})")

    private fun run(js: String) {
        web?.evaluateJavascript(js, null)
    }

    fun onHostPause() { pause(); web?.onPause() }
    fun onHostResume() { web?.onResume() }

    /** Frees the WebView. Call from Activity.onDestroy. */
    fun release() {
        listener = null
        web?.let {
            it.stopLoading()
            it.removeJavascriptInterface("Native")
            removeView(it)
            it.destroy()
        }
        web = null
        ready = false
    }
}
