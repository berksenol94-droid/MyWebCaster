package com.example.webvideocaster

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import java.util.concurrent.Executors

data class CapturedVideo(
    val url: String,
    val type: String,
    val title: String
)

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                WebVideoCasterApp()
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebVideoCasterApp() {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    // Tarayıcı durumları
    var urlInput by remember { mutableStateOf("https://www.google.com") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }

    // Yakalanan videolar ve alt panel durumu
    val capturedVideos = remember { mutableStateListOf<CapturedVideo>() }
    var isPanelExpanded by remember { mutableStateOf(false) }

    // Seçilen video ve pencere durumları
    var selectedVideoForAction by remember { mutableStateOf<CapturedVideo?>(null) }
    var playingOnPhoneVideo by remember { mutableStateOf<CapturedVideo?>(null) }

    // Google Cast durumları
    var castContext by remember { mutableStateOf<CastContext?>(null) }
    var mediaRouteButtonRef by remember { mutableStateOf<MediaRouteButton?>(null) }
    var pendingCastVideo by remember { mutableStateOf<CapturedVideo?>(null) }
    var isCastConnected by remember { mutableStateOf(false) }

    // Cast SDK başlatma ve bağlantı dinleyicisi
    DisposableEffect(Unit) {
        val executor = Executors.newSingleThreadExecutor()
        var sessionListener: SessionManagerListener<CastSession>? = null

        try {
            CastContext.getSharedInstance(context, executor)
                .addOnSuccessListener { ctx ->
                    castContext = ctx
                    isCastConnected = ctx.sessionManager.currentCastSession?.isConnected == true

                    val listener = object : SessionManagerListener<CastSession> {
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStarted(session: CastSession, sessionId: String) {
                            isCastConnected = true
                            // Kullanıcı önce videoya basıp sonra TV seçtiyse videoyu hemen başlat
                            pendingCastVideo?.let { video ->
                                castVideoToSession(context, session, video)
                                pendingCastVideo = null
                            }
                        }
                        override fun onSessionStartFailed(session: CastSession, error: Int) {
                            isCastConnected = false
                        }
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionEnded(session: CastSession, error: Int) {
                            isCastConnected = false
                        }
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                            isCastConnected = true
                        }
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {
                            isCastConnected = false
                        }
                        override fun onSessionSuspended(session: CastSession, reason: Int) {
                            isCastConnected = false
                        }
                    }
                    sessionListener = listener
                    ctx.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                }
        } catch (_: Exception) {
            // Cihazda Google Play Hizmetleri yoksa uygulama çökmesin
        }

        onDispose {
            sessionListener?.let { listener ->
                castContext?.sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
            }
            executor.shutdown()
        }
    }

    // Telefonun geri tuşu WebView içinde geri gitsin
    BackHandler(enabled = canGoBack) {
        webViewRef?.goBack()
    }

    // URL yükleme yardımcı fonksiyonu
    fun loadUrlInWebView(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        val formattedUrl = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=${android.net.Uri.encode(trimmed)}"
        }
        urlInput = formattedUrl
        webViewRef?.loadUrl(formattedUrl)
        focusManager.clearFocus()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Geri Butonu
                    IconButton(
                        onClick = { webViewRef?.goBack() },
                        enabled = canGoBack,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Geri"
                        )
                    }

                    // İleri Butonu
                    IconButton(
                        onClick = { webViewRef?.goForward() },
                        enabled = canGoForward,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "İleri"
                        )
                    }

                    // URL Çubuğu
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        placeholder = { Text("Web adresi veya arama...") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(
                            onGo = { loadUrlInWebView(urlInput) }
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    if (isLoading) webViewRef?.stopLoading()
                                    else loadUrlInWebView(urlInput)
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Git / Yenile"
                                )
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        textStyle = MaterialTheme.typography.bodyMedium
                    )

                    // Google Cast TV Seçim Butonu
                    AndroidView(
                        factory = { ctx ->
                            MediaRouteButton(ctx).apply {
                                CastButtonFactory.setUpMediaRouteButton(ctx.applicationContext, this)
                                mediaRouteButtonRef = this
                            }
                        },
                        modifier = Modifier.size(40.dp)
                    )
                }

                // Sayfa Yüklenme Çubuğu
                if (isLoading && loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                    )
                } else {
                    HorizontalDivider()
                }
            }
        },
        bottomBar = {
            // Alttaki Yakalanan Videolar Penceresi
            Surface(
                shadowElevation = 10.dp,
                tonalElevation = 4.dp,
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Panel Başlık Çubuğu
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { isPanelExpanded = !isPanelExpanded }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.VideoLibrary,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "Yakalanan Videolar",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Badge(
                            containerColor = if (capturedVideos.isNotEmpty())
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = capturedVideos.size.toString(),
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                        if (capturedVideos.isNotEmpty()) {
                            IconButton(
                                onClick = { capturedVideos.clear() },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "Listeyi Temizle",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = if (isPanelExpanded)
                                Icons.Default.KeyboardArrowDown
                            else
                                Icons.Default.KeyboardArrowUp,
                            contentDescription = "Aç/Kapat"
                        )
                    }

                    // Açılır Video Listesi
                    AnimatedVisibility(visible = isPanelExpanded) {
                        if (capturedVideos.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "Henüz .mp4 veya .m3u8 video yakalanmadı.\nBir web sitesinde videoyu oynatmayı deneyin.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 260.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(capturedVideos, key = { it.url }) { video ->
                                    Card(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { selectedVideoForAction = video },
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                                        )
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.PlayCircleOutline,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(32.dp)
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Surface(
                                                        color = MaterialTheme.colorScheme.primaryContainer,
                                                        shape = RoundedCornerShape(4.dp)
                                                    ) {
                                                        Text(
                                                            text = video.type,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.Bold,
                                                            modifier = Modifier.padding(
                                                                horizontal = 6.dp,
                                                                vertical = 2.dp
                                                            )
                                                        )
                                                    }
                                                    Spacer(modifier = Modifier.width(8.dp))
                                                    Text(
                                                        text = video.title,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = video.url,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        // Orta Kısım: WebView
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                                isLoading = newProgress < 100
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                if (url != null) urlInput = url
                                canGoBack = view?.canGoBack() == true
                                canGoForward = view?.canGoForward() == true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (url != null) urlInput = url
                                canGoBack = view?.canGoBack() == true
                                canGoForward = view?.canGoForward() == true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val reqUrl = request?.url?.toString() ?: return false
                                return !(reqUrl.startsWith("http://") || reqUrl.startsWith("https://"))
                            }

                            // Arka planda .mp4 ve .m3u8 isteklerini yakalayan sistem
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val reqUrl = request?.url?.toString()
                                if (reqUrl != null && isVideoUrl(reqUrl)) {
                                    mainHandler.post {
                                        if (capturedVideos.none { it.url == reqUrl }) {
                                            val typeLabel = if (reqUrl.lowercase().contains(".m3u8")) {
                                                "HLS (.m3u8)"
                                            } else {
                                                "MP4"
                                            }
                                            val pageTitle = view?.title?.takeIf { it.isNotBlank() }
                                                ?: extractFileName(reqUrl)
                                            capturedVideos.add(
                                                0,
                                                CapturedVideo(
                                                    url = reqUrl,
                                                    type = typeLabel,
                                                    title = pageTitle
                                                )
                                            )
                                            // İlk video yakalandığında alt pencereyi otomatik aç
                                            if (capturedVideos.size == 1) {
                                                isPanelExpanded = true
                                            }
                                        }
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }
                        }

                        loadUrl(urlInput)
                        webViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }

    // Yakalanan videoya tıklandığında açılan "Cast" veya "Telefonda Aç" penceresi
    selectedVideoForAction?.let { video ->
        AlertDialog(
            onDismissRequest = { selectedVideoForAction = null },
            title = { Text("Video İşlemi Seçin") },
            text = {
                Column {
                    Text(
                        text = video.title,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = video.url,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        selectedVideoForAction = null
                        val currentSession = castContext?.sessionManager?.currentCastSession
                        if (currentSession != null && currentSession.isConnected) {
                            castVideoToSession(context, currentSession, video)
                        } else {
                            // TV bağlı değilse cihaz seçme penceresini aç ve seçilince otomatik oynat
                            pendingCastVideo = video
                            val dialogOpened = mediaRouteButtonRef?.showDialog() == true
                            if (!dialogOpened) {
                                Toast.makeText(
                                    context,
                                    "Cast başlatılamadı. Telefon ve TV'nin aynı Wi-Fi ağında olduğundan emin olun.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                ) {
                    Icon(Icons.Default.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isCastConnected) "Televizyona Yayınla (Cast)"
                        else "TV Seç ve Yayınla"
                    )
                }
            },
            dismissButton = {
                Row {
                    OutlinedButton(
                        onClick = {
                            selectedVideoForAction = null
                            playingOnPhoneVideo = video
                        }
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Telefonda Aç")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(onClick = { selectedVideoForAction = null }) {
                        Text("İptal")
                    }
                }
            }
        )
    }

    // "Telefonda Aç" seçildiğinde açılan dahili video oynatıcı
    playingOnPhoneVideo?.let { video ->
        VideoPlayerDialog(
            videoUrl = video.url,
            videoTitle = video.title,
            onDismiss = { playingOnPhoneVideo = null }
        )
    }
}

private fun isVideoUrl(url: String): Boolean {
    val lower = url.lowercase()
    if (lower.startsWith("blob:") || lower.startsWith("data:")) return false
    val cleanUrl = lower.substringBefore("?").substringBefore("#")
    return cleanUrl.endsWith(".mp4") ||
        cleanUrl.endsWith(".m3u8") ||
        lower.contains(".mp4?") ||
        lower.contains(".m3u8?")
}

private fun extractFileName(url: String): String {
    val clean = url.substringBefore("?").substringAfterLast("/")
    return clean.ifBlank { "Yakalanan Video" }
}

private fun castVideoToSession(
    context: Context,
    session: CastSession,
    video: CapturedVideo
) {
    val remoteMediaClient = session.remoteMediaClient
    if (remoteMediaClient == null) {
        Toast.makeText(context, "TV oynatıcısına erişilemedi.", Toast.LENGTH_SHORT).show()
        return
    }

    val contentType = if (video.url.lowercase().contains(".m3u8")) {
        "application/x-mpegURL"
    } else {
        "video/mp4"
    }

    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, video.title)
    }

    val mediaInfo = MediaInfo.Builder(video.url)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setContentType(contentType)
        .setMetadata(metadata)
        .build()

    val loadRequest = MediaLoadRequestData.Builder()
        .setMediaInfo(mediaInfo)
        .setAutoplay(true)
        .build()

    remoteMediaClient.load(loadRequest)
    Toast.makeText(context, "Video televizyona gönderiliyor...", Toast.LENGTH_SHORT).show()
}
