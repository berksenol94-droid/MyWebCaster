package com.example.webvideocaster

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.core.content.ContextCompat
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors

data class CapturedVideo(
    val url: String,
    val type: String,
    val title: String,
    val referer: String,
    val isHls: Boolean,
    val sizeBytes: Long = -1L,
    val sizeOrQuality: String = "Ölçülüyor...",
    val isShortAd: Boolean = false
)

enum class CastTargetType {
    CHROMECAST,
    LG_WATCH,
    DLNA_WATCH
}

data class ActiveCastState(
    val targetType: CastTargetType,
    val deviceName: String,
    val videoTitle: String,
    val isPlaying: Boolean = true,
    val dlnaDevice: DlnaDevice? = null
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
    val coroutineScope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val proxyServer = remember { LocalProxyServer(context.applicationContext, 8080) }
    val dlnaManager = remember { DlnaManager(context.applicationContext) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { !it }) {
            Toast.makeText(
                context,
                "Yerel TV keşfi için konum / yakındaki cihaz izinleri gereklidir.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    LaunchedEffect(Unit) {
        val needed = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    DisposableEffect(Unit) {
        proxyServer.start()
        onDispose {
            proxyServer.stop()
        }
    }

    var urlInput by remember { mutableStateOf("https://www.google.com") }
    var currentPageUrl by remember { mutableStateOf("https://www.google.com") }
    var currentUserAgent by remember { mutableStateOf("") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(false) }

    var adBlockEnabled by remember { mutableStateOf(true) }
    var blockedPopupCount by remember { mutableIntStateOf(0) }

    val capturedVideos = remember { mutableStateListOf<CapturedVideo>() }
    var isVideoPanelExpanded by remember { mutableStateOf(false) }
    var playingOnPhoneVideo by remember { mutableStateOf<CapturedVideo?>(null) }

    var showTvPickerDialog by remember { mutableStateOf(false) }
    var isScanningTvs by remember { mutableStateOf(false) }
    var isCastingNow by remember { mutableStateOf(false) }
    val discoveredTvs = remember { mutableStateListOf<DlnaDevice>() }
    var preferredTv by remember { mutableStateOf<DlnaDevice?>(null) }
    var pendingVideoForTv by remember { mutableStateOf<CapturedVideo?>(null) }

    var castContext by remember { mutableStateOf<CastContext?>(null) }
    var activeCastState by remember { mutableStateOf<ActiveCastState?>(null) }
    var isRemoteExpanded by remember { mutableStateOf(true) }

    val mainVideo = selectMainVideo(capturedVideos)

    LaunchedEffect(Unit) {
        val found = dlnaManager.discoverDevices(3000L)
        discoveredTvs.clear()
        discoveredTvs.addAll(found)
        if (preferredTv == null) {
            preferredTv = found.firstOrNull { it.isLgWebOs } ?: found.firstOrNull()
        }
    }

    DisposableEffect(Unit) {
        val executor = Executors.newSingleThreadExecutor()
        var sessionListener: SessionManagerListener<CastSession>? = null
        try {
            CastContext.getSharedInstance(context, executor)
                .addOnSuccessListener { ctx ->
                    castContext = ctx
                    val listener = object : SessionManagerListener<CastSession> {
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStarted(session: CastSession, sessionId: String) {}
                        override fun onSessionStartFailed(session: CastSession, error: Int) {}
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionEnded(session: CastSession, error: Int) {
                            if (activeCastState?.targetType == CastTargetType.CHROMECAST) {
                                activeCastState = null
                            }
                        }
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {}
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                        override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    }
                    sessionListener = listener
                    ctx.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                }
        } catch (_: Exception) {
        }
        onDispose {
            sessionListener?.let { listener ->
                castContext?.sessionManager?.removeSessionManagerListener(
                    listener,
                    CastSession::class.java
                )
            }
            executor.shutdown()
        }
    }

    BackHandler(enabled = canGoBack) {
        webViewRef?.goBack()
    }

    fun loadUrlInWebView(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        val formattedUrl = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=${Uri.encode(trimmed)}"
        }
        urlInput = formattedUrl
        webViewRef?.loadUrl(formattedUrl)
        focusManager.clearFocus()
    }

    fun launchWatchOnTv(device: DlnaDevice, video: CapturedVideo) {
        preferredTv = device
        proxyServer.registerVideoContext(video.url, video.referer, currentUserAgent)
        proxyServer.setWatchMedia(video.url, video.referer, video.title, video.isHls)
        val watchUrl = proxyServer.getWatchUrl()

        isCastingNow = true
        coroutineScope.launch {
            Toast.makeText(
                context,
                "${device.friendlyName} üzerinde oynatılıyor...",
                Toast.LENGTH_SHORT
            ).show()

            val result = if (device.isLgWebOs) {
                dlnaManager.castWatchPageToLgTv(device, watchUrl)
            } else {
                dlnaManager.castVideo(device, watchUrl, video.title)
            }

            isCastingNow = false
            if (result.isSuccess) {
                activeCastState = ActiveCastState(
                    targetType = if (device.isLgWebOs) CastTargetType.LG_WATCH else CastTargetType.DLNA_WATCH,
                    deviceName = device.friendlyName,
                    videoTitle = video.title,
                    isPlaying = true,
                    dlnaDevice = device
                )
                isRemoteExpanded = true
            } else {
                Toast.makeText(
                    context,
                    result.exceptionOrNull()?.message ?: "TV'ye bağlanılamadı",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun castMainVideoDirectly(video: CapturedVideo) {
        val chromecastSession = castContext?.sessionManager?.currentCastSession
        if (chromecastSession != null && chromecastSession.isConnected) {
            proxyServer.registerVideoContext(video.url, video.referer, currentUserAgent)
            val proxiedUrl = proxyServer.buildProxyUrl(video.url, video.referer)
            if (castVideoToChromecast(context, chromecastSession, proxiedUrl, video.title)) {
                activeCastState = ActiveCastState(
                    targetType = CastTargetType.CHROMECAST,
                    deviceName = chromecastSession.castDevice?.friendlyName ?: "Chromecast",
                    videoTitle = video.title,
                    isPlaying = true
                )
                isRemoteExpanded = true
                return
            }
        }

        val readyTv = preferredTv ?: discoveredTvs.firstOrNull { it.isLgWebOs }
        if (readyTv != null) {
            launchWatchOnTv(readyTv, video)
            return
        }

        pendingVideoForTv = video
        isScanningTvs = true
        coroutineScope.launch {
            Toast.makeText(context, "TV aranıyor...", Toast.LENGTH_SHORT).show()
            val found = dlnaManager.discoverDevices(3500L)
            discoveredTvs.clear()
            discoveredTvs.addAll(found)
            isScanningTvs = false

            val lgTv = found.firstOrNull { it.isLgWebOs }
            when {
                lgTv != null -> {
                    pendingVideoForTv = null
                    launchWatchOnTv(lgTv, video)
                }
                found.size == 1 -> {
                    pendingVideoForTv = null
                    launchWatchOnTv(found.first(), video)
                }
                else -> {
                    showTvPickerDialog = true
                }
            }
        }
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
                    IconButton(
                        onClick = { webViewRef?.goBack() },
                        enabled = canGoBack,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Geri")
                    }

                    IconButton(
                        onClick = { webViewRef?.goForward() },
                        enabled = canGoForward,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "İleri")
                    }

                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        placeholder = { Text("Adres veya arama...") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go
                        ),
                        keyboardActions = KeyboardActions(onGo = { loadUrlInWebView(urlInput) }),
                        trailingIcon = {
                            IconButton(
                                onClick = {
                                    if (isLoading) webViewRef?.stopLoading()
                                    else loadUrlInWebView(urlInput)
                                }
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "Git / Yenile")
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        textStyle = MaterialTheme.typography.bodySmall
                    )

                    Box(contentAlignment = Alignment.TopEnd) {
                        IconButton(
                            onClick = {
                                adBlockEnabled = !adBlockEnabled
                                Toast.makeText(
                                    context,
                                    if (adBlockEnabled) "Reklam Kalkanı Açık" else "Reklam Kalkanı Kapalı",
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = "Reklam Kalkanı",
                                tint = if (adBlockEnabled) Color(0xFF2E7D32)
                                else MaterialTheme.colorScheme.outline
                            )
                        }
                        if (blockedPopupCount > 0) {
                            Badge(
                                containerColor = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 2.dp, end = 2.dp)
                            ) {
                                Text(
                                    text = if (blockedPopupCount > 99) "99+" else blockedPopupCount.toString(),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = {
                            pendingVideoForTv = mainVideo
                            showTvPickerDialog = true
                            isScanningTvs = true
                            coroutineScope.launch {
                                val found = dlnaManager.discoverDevices(3500L)
                                discoveredTvs.clear()
                                discoveredTvs.addAll(found)
                                isScanningTvs = false
                            }
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tv,
                            contentDescription = "TV Seç",
                            tint = if (preferredTv != null || discoveredTvs.isNotEmpty())
                                MaterialTheme.colorScheme.primary
                            else
                                MaterialTheme.colorScheme.onSurface
                        )
                    }

                    AndroidView(
                        factory = { ctx ->
                            MediaRouteButton(ctx).apply {
                                CastButtonFactory.setUpMediaRouteButton(ctx.applicationContext, this)
                            }
                        },
                        modifier = Modifier.size(36.dp)
                    )
                }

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
            Column(modifier = Modifier.fillMaxWidth()) {
                mainVideo?.let { video ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shadowElevation = 8.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Button(
                            onClick = { castMainVideoDirectly(video) },
                            enabled = !isScanningTvs && !isCastingNow,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF6200EE),
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .height(52.dp)
                        ) {
                            if (isScanningTvs || isCastingNow) {
                                CircularProgressIndicator(
                                    color = Color.White,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = if (isScanningTvs) "TV Aranıyor..." else "TV'ye Gönderiliyor...",
                                    fontWeight = FontWeight.Bold
                                )
                            } else {
                                Icon(Icons.Default.Tv, contentDescription = null)
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "TV'ye Yayınla",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "${video.type} • ${video.sizeOrQuality} • ${video.title}",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = Color(0xFFE0D4FC)
                                    )
                                }
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                            }
                        }
                    }
                }

                activeCastState?.let { castState ->
                    Surface(
                        color = Color(0xFF1A1625),
                        contentColor = Color.White,
                        shadowElevation = 12.dp,
                        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { isRemoteExpanded = !isRemoteExpanded },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Cast,
                                    contentDescription = null,
                                    tint = Color(0xFF03DAC5),
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${castState.deviceName} • Yayında",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Color(0xFF03DAC5),
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = castState.videoTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = { isRemoteExpanded = !isRemoteExpanded },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isRemoteExpanded)
                                            Icons.Default.KeyboardArrowDown
                                        else
                                            Icons.Default.KeyboardArrowUp,
                                        contentDescription = "Kumanda",
                                        tint = Color.White
                                    )
                                }
                            }

                            AnimatedVisibility(visible = isRemoteExpanded) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilledTonalIconButton(
                                        onClick = {
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                val rmc = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
                                                if (rmc != null) {
                                                    val pos = (rmc.approximateStreamPosition - 15000L).coerceAtLeast(0L)
                                                    rmc.seek(MediaSeekOptions.Builder().setPosition(pos).build())
                                                }
                                            } else {
                                                proxyServer.sendWatchCommand("seek_delta", -15.0)
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Default.FastRewind, "15 sn Geri")
                                    }

                                    FilledTonalIconButton(
                                        onClick = {
                                            val next = !castState.isPlaying
                                            activeCastState = castState.copy(isPlaying = next)
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                val rmc = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
                                                if (next) rmc?.play() else rmc?.pause()
                                            } else {
                                                proxyServer.sendWatchCommand(if (next) "play" else "pause")
                                            }
                                        },
                                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                                            containerColor = Color(0xFF6200EE),
                                            contentColor = Color.White
                                        ),
                                        modifier = Modifier.size(46.dp)
                                    ) {
                                        Icon(
                                            if (castState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                            "Oynat/Duraklat"
                                        )
                                    }

                                    FilledTonalIconButton(
                                        onClick = {
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                val rmc = castContext?.sessionManager?.currentCastSession?.remoteMediaClient
                                                if (rmc != null) {
                                                    val pos = rmc.approximateStreamPosition + 15000L
                                                    rmc.seek(MediaSeekOptions.Builder().setPosition(pos).build())
                                                }
                                            } else {
                                                proxyServer.sendWatchCommand("seek_delta", 15.0)
                                            }
                                        }
                                    ) {
                                        Icon(Icons.Default.FastForward, "15 sn İleri")
                                    }

                                    FilledTonalIconButton(
                                        onClick = {
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                val session = castContext?.sessionManager?.currentCastSession
                                                try {
                                                    if (session != null) {
                                                        session.volume = (session.volume - 0.1).coerceIn(0.0, 1.0)
                                                    }
                                                } catch (_: Exception) {
                                                }
                                            } else {
                                                proxyServer.sendWatchCommand("volume_delta", -0.1)
                                            }
                                        }
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.VolumeDown, "Ses Kıs")
                                    }

                                    FilledTonalIconButton(
                                        onClick = {
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                val session = castContext?.sessionManager?.currentCastSession
                                                try {
                                                    if (session != null) {
                                                        session.volume = (session.volume + 0.1).coerceIn(0.0, 1.0)
                                                    }
                                                } catch (_: Exception) {
                                                }
                                            } else {
                                                proxyServer.sendWatchCommand("volume_delta", 0.1)
                                            }
                                        }
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.VolumeUp, "Ses Aç")
                                    }

                                    FilledTonalIconButton(
                                        onClick = {
                                            if (castState.targetType == CastTargetType.CHROMECAST) {
                                                castContext?.sessionManager?.currentCastSession
                                                    ?.remoteMediaClient?.stop()
                                            } else {
                                                proxyServer.sendWatchCommand("stop")
                                            }
                                            activeCastState = null
                                        },
                                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                                            containerColor = Color(0xFFB00020),
                                            contentColor = Color.White
                                        )
                                    ) {
                                        Icon(Icons.Default.Stop, "Durdur")
                                    }
                                }
                            }
                        }
                    }
                }

                Surface(
                    shadowElevation = 10.dp,
                    tonalElevation = 4.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { isVideoPanelExpanded = !isVideoPanelExpanded }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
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
                                style = MaterialTheme.typography.titleSmall,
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
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteOutline,
                                        contentDescription = "Temizle",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Icon(
                                imageVector = if (isVideoPanelExpanded)
                                    Icons.Default.KeyboardArrowDown
                                else
                                    Icons.Default.KeyboardArrowUp,
                                contentDescription = "Aç/Kapat"
                            )
                        }

                        AnimatedVisibility(visible = isVideoPanelExpanded) {
                            val visibleVideos = capturedVideos.filter { !it.isShortAd }
                                .ifEmpty { capturedVideos.toList() }
                            if (visibleVideos.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(18.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Henüz video yakalanmadı. Sayfada videoyu oynatın.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 200.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    items(visibleVideos, key = { it.url }) { video ->
                                        val isMain = mainVideo?.url == video.url
                                        Card(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { castMainVideoDirectly(video) },
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (isMain)
                                                    MaterialTheme.colorScheme.primaryContainer
                                                else
                                                    MaterialTheme.colorScheme.surfaceVariant
                                            )
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Tv,
                                                    contentDescription = "TV'ye Yayınla",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                                Spacer(modifier = Modifier.width(10.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Text(
                                                            text = "${video.type} • ${video.sizeOrQuality}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.Bold,
                                                            color = MaterialTheme.colorScheme.primary
                                                        )
                                                        if (isMain) {
                                                            Spacer(modifier = Modifier.width(6.dp))
                                                            Text(
                                                                text = "• ANA VİDEO",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                fontWeight = FontWeight.Bold
                                                            )
                                                        }
                                                    }
                                                    Text(
                                                        text = video.title,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                                IconButton(
                                                    onClick = {
                                                        proxyServer.registerVideoContext(
                                                            video.url,
                                                            video.referer,
                                                            currentUserAgent
                                                        )
                                                        playingOnPhoneVideo = video.copy(
                                                            url = proxyServer.buildProxyUrl(
                                                                video.url,
                                                                video.referer
                                                            )
                                                        )
                                                    }
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.PlayCircleOutline,
                                                        contentDescription = "Telefonda Aç"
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
        }
    ) { innerPadding ->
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
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                        }

                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                        currentUserAgent = settings.userAgentString
                        proxyServer.updateUserAgent(currentUserAgent)

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                                isLoading = newProgress < 100
                            }

                            override fun onCreateWindow(
                                view: WebView?,
                                isDialog: Boolean,
                                isUserGesture: Boolean,
                                resultMsg: Message?
                            ): Boolean {
                                if (adBlockEnabled) {
                                    blockedPopupCount++
                                    return false
                                }
                                return super.onCreateWindow(view, isDialog, isUserGesture, resultMsg)
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(
                                view: WebView?,
                                url: String?,
                                favicon: Bitmap?
                            ) {
                                super.onPageStarted(view, url, favicon)
                                if (url != null) {
                                    urlInput = url
                                    currentPageUrl = url
                                }
                                canGoBack = view?.canGoBack() == true
                                canGoForward = view?.canGoForward() == true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (url != null) {
                                    urlInput = url
                                    currentPageUrl = url
                                }
                                canGoBack = view?.canGoBack() == true
                                canGoForward = view?.canGoForward() == true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val reqUrl = request?.url?.toString() ?: return false
                                val scheme = request.url?.scheme?.lowercase() ?: ""
                                if (scheme != "http" && scheme != "https") {
                                    blockedPopupCount++
                                    return true
                                }
                                val host = request.url?.host?.lowercase() ?: ""
                                if (adBlockEnabled && isAdOrPopupDomain(host)) {
                                    blockedPopupCount++
                                    return true
                                }
                                return false
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val reqUrl = request?.url?.toString() ?: return null
                                val host = request.url?.host?.lowercase() ?: ""

                                if (adBlockEnabled && isAdOrPopupDomain(host)) {
                                    mainHandler.post { blockedPopupCount++ }
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        ByteArrayInputStream(ByteArray(0))
                                    )
                                }

                                if (isVideoUrl(reqUrl) && !isLikelyAdVideoUrl(reqUrl)) {
                                    val capturedReferer =
                                        request.requestHeaders?.get("Referer")
                                            ?: request.requestHeaders?.get("referer")
                                            ?: currentPageUrl
                                    proxyServer.registerVideoContext(
                                        videoUrl = reqUrl,
                                        referer = capturedReferer,
                                        userAgent = currentUserAgent
                                    )

                                    mainHandler.post {
                                        if (capturedVideos.none { it.url == reqUrl }) {
                                            val isHls = reqUrl.lowercase().contains(".m3u8")
                                            val typeLabel = if (isHls) "HLS" else "MP4"
                                            val pageTitle = view?.title?.takeIf { it.isNotBlank() }
                                                ?: extractFileName(reqUrl)

                                            capturedVideos.add(
                                                0,
                                                CapturedVideo(
                                                    url = reqUrl,
                                                    type = typeLabel,
                                                    title = pageTitle,
                                                    referer = capturedReferer,
                                                    isHls = isHls,
                                                    sizeOrQuality = if (isHls) "HLS Akışı" else "Ölçülüyor..."
                                                )
                                            )

                                            coroutineScope.launch {
                                                val (info, bytes) = probeVideoMetadata(
                                                    videoUrl = reqUrl,
                                                    referer = capturedReferer,
                                                    userAgent = currentUserAgent,
                                                    isHls = isHls
                                                )
                                                val idx = capturedVideos.indexOfFirst { it.url == reqUrl }
                                                if (idx != -1) {
                                                    val shortAd = !isHls && bytes in 1L until 1_000_000L
                                                    capturedVideos[idx] = capturedVideos[idx].copy(
                                                        sizeBytes = bytes,
                                                        sizeOrQuality = info,
                                                        isShortAd = shortAd
                                                    )
                                                }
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

    if (showTvPickerDialog) {
        AlertDialog(
            onDismissRequest = {
                showTvPickerDialog = false
                pendingVideoForTv = null
            },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("TV Seç", modifier = Modifier.weight(1f))
                    IconButton(
                        onClick = {
                            isScanningTvs = true
                            coroutineScope.launch {
                                val found = dlnaManager.discoverDevices(3500L)
                                discoveredTvs.clear()
                                discoveredTvs.addAll(found)
                                isScanningTvs = false
                            }
                        },
                        enabled = !isScanningTvs
                    ) {
                        Icon(Icons.Default.Refresh, "Yeniden Tara")
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "TV Tarayıcı Adresi (/watch)",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = proxyServer.getWatchUrl(),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (isScanningTvs) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text("Ağdaki LG TV ve cihazlar taranıyor...")
                        }
                    }

                    if (!isScanningTvs && discoveredTvs.isEmpty()) {
                        Text(
                            text = "TV bulunamadı. TV tarayıcısından yukarıdaki /watch adresini doğrudan açabilirsiniz.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(discoveredTvs, key = { it.locationUrl }) { device ->
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            preferredTv = device
                                            showTvPickerDialog = false
                                            val videoToPlay = pendingVideoForTv ?: mainVideo
                                            pendingVideoForTv = null
                                            if (videoToPlay != null) {
                                                launchWatchOnTv(device, videoToPlay)
                                            } else {
                                                Toast.makeText(
                                                    context,
                                                    "${device.friendlyName} seçildi.",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        },
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.Tv,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = device.friendlyName,
                                                fontWeight = FontWeight.Bold,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                            Text(
                                                text = if (device.isLgWebOs) "LG webOS (/watch açılır)"
                                                else device.locationUrl,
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
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showTvPickerDialog = false
                        pendingVideoForTv = null
                    }
                ) {
                    Text("Kapat")
                }
            }
        )
    }

    playingOnPhoneVideo?.let { video ->
        VideoPlayerDialog(
            videoUrl = video.url,
            videoTitle = video.title,
            onDismiss = { playingOnPhoneVideo = null }
        )
    }
}

private fun selectMainVideo(videos: List<CapturedVideo>): CapturedVideo? {
    val valid = videos.filter { !it.isShortAd }
    val pool = valid.ifEmpty { videos }
    if (pool.isEmpty()) return null

    val hlsVideos = pool.filter { it.isHls }
    if (hlsVideos.isNotEmpty()) {
        return hlsVideos.firstOrNull {
            val lower = it.url.lowercase()
            lower.contains("master") || lower.contains("index") || lower.contains("playlist")
        } ?: hlsVideos.first()
    }

    return pool.maxByOrNull { it.sizeBytes } ?: pool.first()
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

private fun isLikelyAdVideoUrl(url: String): Boolean {
    val lower = url.lowercase()
    val adSegments = listOf(
        "/ads/", "/ad/", "preroll", "midroll", "postroll", "bumper",
        "doubleclick", "googlesyndication", "vast", "vmap", "popads", "adsterra"
    )
    return adSegments.any { lower.contains(it) }
}

private fun isAdOrPopupDomain(host: String): Boolean {
    if (host.isBlank()) return false
    val adKeywords = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.", "popads.net", "popcash.net", "propellerads.com",
        "exoclick.com", "juicyads.com", "adsterra.com", "adnxs.com",
        "taboola.com", "outbrain.com", "mgid.com", "onclickalgo.com",
        "trafficjunky.net", "hilltopads.net", "bet365", "1xbet"
    )
    return adKeywords.any { host.contains(it) }
}

private fun extractFileName(url: String): String {
    val clean = url.substringBefore("?").substringAfterLast("/")
    return clean.ifBlank { "Yakalanan Video" }
}

private suspend fun probeVideoMetadata(
    videoUrl: String,
    referer: String,
    userAgent: String,
    isHls: Boolean
): Pair<String, Long> = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        if (isHls) {
            conn = (URL(videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                val cookie = try {
                    CookieManager.getInstance().getCookie(videoUrl)
                } catch (_: Exception) {
                    null
                }
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            if (conn.responseCode in 200..299) {
                val manifest = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use {
                    it.readText()
                }
                val maxRes = Regex("RESOLUTION=\\d+x(\\d+)").findAll(manifest)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }
                    .maxOrNull()
                return@withContext if (maxRes != null) {
                    "HLS • ${maxRes}p" to -1L
                } else {
                    "HLS Akışı" to -1L
                }
            }
            "HLS Akışı" to -1L
        } else {
            conn = (URL(videoUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 5000
                readTimeout = 5000
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                val cookie = try {
                    CookieManager.getInstance().getCookie(videoUrl)
                } catch (_: Exception) {
                    null
                }
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            val length = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            if (length > 0L) {
                formatFileSize(length) to length
            } else {
                "MP4 Video" to -1L
            }
        }
    } catch (_: Exception) {
        (if (isHls) "HLS Akışı" else "MP4 Video") to -1L
    } finally {
        conn?.disconnect()
    }
}

private fun formatFileSize(bytes: Long): String {
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb)
    }
}

private fun castVideoToChromecast(
    context: Context,
    session: CastSession,
    streamUrl: String,
    title: String
): Boolean {
    val remoteMediaClient = session.remoteMediaClient
    if (remoteMediaClient == null) {
        Toast.makeText(context, "Chromecast oynatıcısına erişilemedi.", Toast.LENGTH_SHORT).show()
        return false
    }

    val contentType = if (streamUrl.lowercase().contains(".m3u8")) {
        "application/x-mpegURL"
    } else {
        "video/mp4"
    }

    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, title)
    }

    val mediaInfo = MediaInfo.Builder(streamUrl)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setContentType(contentType)
        .setMetadata(metadata)
        .build()

    val loadRequest = MediaLoadRequestData.Builder()
        .setMediaInfo(mediaInfo)
        .setAutoplay(true)
        .build()

    remoteMediaClient.load(loadRequest)
    Toast.makeText(context, "Chromecast'e gönderiliyor...", Toast.LENGTH_SHORT).show()
    return true
}
