package mx.sntss1puebla.credenciales

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

/** An official, foreground-only YouTube embed. No data from the radio beyond the reviewed video ID. */
internal class RadioYoutubeDialog(
    private val owner: Activity,
    val video: RadioYoutubePilot.Video,
    private val openExternally: (Uri) -> Unit,
) : Dialog(owner) {
    companion object {
        fun renderBadge(button: ImageButton, video: RadioYoutubePilot.Video?) {
            button.visibility = if (video == null) View.GONE else View.VISIBLE
            val label = button.context.getString(
                if (video?.liveVersion() == true) R.string.radio_youtube_inline_live else R.string.radio_youtube_inline,
            )
            button.contentDescription = label
            button.tooltipText = label
        }
    }

    private var web: WebView? = null
    private var fullVideoView: View? = null
    private var fullVideoCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var detail: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(video.title())
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }
        detail = TextView(context).apply { setText(R.string.radio_youtube_inline_hint) }
        val viewport = FrameLayout(context)
        content.addView(viewport, LinearLayout.LayoutParams(-1, 0, 1f))
        content.addView(detail)
        content.addView(Button(context).apply {
            setText(if (video.liveVersion()) R.string.radio_youtube_open_live else R.string.radio_youtube_open)
            setOnClickListener { openExternally(Uri.parse(video.watchUrl())) }
        })
        content.addView(Button(context).apply {
            setText(R.string.radio_close_video)
            setOnClickListener { dismiss() }
        })
        setContentView(content)
        viewport.post {
            if (!isShowing || owner.isFinishing || owner.isDestroyed) return@post
            if (viewport.width < dp(200) || viewport.height < dp(200)) {
                detail.setText(R.string.radio_youtube_inline_small)
                return@post
            }
            val embedPath = RadioYoutubePilot.embedPath(video.youtubeId()) ?: return@post
            val player = try {
                WebView(context)
            } catch (_: RuntimeException) {
                detail.setText(R.string.radio_youtube_inline_network)
                return@post
            }
            web = player
            player.apply {
                setBackgroundColor(Color.BLACK)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    mediaPlaybackRequiresUserGesture = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(view: WebView, process: RenderProcessGoneDetail): Boolean {
                        if (web === view) {
                            releasePlayer(rendererGone = true)
                            detail.setText(R.string.radio_youtube_inline_network)
                        }
                        return true
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        val uri = request.url
                        val isSameEmbed = uri.scheme == "https" && uri.encodedAuthority == "www.youtube.com" &&
                            uri.encodedPath == embedPath && uri.fragment == null
                        if (isSameEmbed) return false
                        // Player links work on an explicit tap, never on a redirect or script.
                        if (request.hasGesture() && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
                            uri.userInfo == null) {
                            view.post { if (isShowing && web === view) openExternally(uri) }
                        }
                        return true
                    }
                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame && web === view) detail.setText(R.string.radio_youtube_inline_network)
                    }
                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        if (request.isForMainFrame && web === view) detail.setText(R.string.radio_youtube_inline_network)
                    }
                }
                webChromeClient = object : WebChromeClient() {
                    override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                        if (!isShowing || fullVideoView != null) {
                            callback.onCustomViewHidden()
                            return
                        }
                        fullVideoView = view
                        fullVideoCallback = callback
                        player.visibility = View.INVISIBLE
                        viewport.addView(view, FrameLayout.LayoutParams(-1, -1))
                    }

                    override fun onHideCustomView() = hideFullVideo()
                }
                viewport.addView(this, FrameLayout.LayoutParams(-1, -1))
                loadUrl(
                    "https://www.youtube.com$embedPath?playsinline=1",
                    mapOf("Referer" to "https://${owner.packageName}/"),
                )
            }
        }
    }

    private fun hideFullVideo(rendererGone: Boolean = false) {
        val full = fullVideoView ?: return
        (full.parent as? ViewGroup)?.removeView(full)
        fullVideoView = null
        val callback = fullVideoCallback
        fullVideoCallback = null
        if (!rendererGone) callback?.onCustomViewHidden()
        web?.visibility = View.VISIBLE
    }

    private fun releasePlayer(rendererGone: Boolean = false) {
        hideFullVideo(rendererGone)
        web?.let {
            web = null
            if (!rendererGone) {
                it.onPause()
                it.stopLoading()
            }
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    override fun onStop() {
        releasePlayer()
        super.onStop()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
