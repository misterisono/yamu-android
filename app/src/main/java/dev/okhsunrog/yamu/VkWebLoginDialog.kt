package dev.okhsunrog.yamu

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun VkWebLoginDialog(
    onDismiss: () -> Unit,
    onAuthorized: suspend (VkSession) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var statusText by remember {
        mutableStateOf("Войдите в аккаунт ВК — после входа окно закроется само.")
    }
    var lastCheckedCookie by remember { mutableStateOf("") }
    var completed by remember { mutableStateOf(false) }

    fun tryCompleteLogin(force: Boolean = false) {
        if (checking || completed) return
        val mergedCookies = collectVkCookies() ?: return
        if (!force && mergedCookies == lastCheckedCookie) return
        lastCheckedCookie = mergedCookies
        checking = true
        statusText = "Проверяю сессию ВКонтакте…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { VkMusicClient.exchangeCookiesForSession(mergedCookies) }
            }
            result.onSuccess { session ->
                completed = true
                onAuthorized(session)
            }.onFailure { error ->
                checking = false
                statusText = if (force) {
                    error.message ?: "Пока не удалось получить токен — завершите вход на странице."
                } else {
                    "Войдите в аккаунт ВК — после входа окно закроется само."
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        while (isActive && !completed) {
            delay(1_200)
            tryCompleteLogin(force = false)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Вход во ВКонтакте") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = "Закрыть")
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = { tryCompleteLogin(force = true) },
                            enabled = !checking,
                        ) {
                            Text("Проверить")
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (checking) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    var webViewRef by remember { mutableStateOf<WebView?>(null) }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            val cookieManager = CookieManager.getInstance()
                            cookieManager.setAcceptCookie(true)
                            WebView(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                cookieManager.setAcceptThirdPartyCookies(this, true)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = VkMusicClient.WEB_USER_AGENT
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean = false

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        CookieManager.getInstance().flush()
                                        tryCompleteLogin(force = false)
                                    }
                                }
                                loadUrl("https://m.vk.ru/")
                                webViewRef = this
                            }
                        },
                    )
                    DisposableEffect(Unit) {
                        onDispose {
                            webViewRef?.destroy()
                        }
                    }
                }
            }
        }
    }
}

private fun collectVkCookies(): String? {
    val cookieManager = CookieManager.getInstance()
    val domains = listOf(
        "https://login.vk.ru",
        "https://vk.ru",
        "https://m.vk.ru",
        "https://id.vk.ru",
        "https://vk.com",
    )
    val merged = linkedMapOf<String, String>()
    domains.forEach { domain ->
        val raw = cookieManager.getCookie(domain) ?: return@forEach
        raw.split(';').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val key = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    merged[key] = value
                }
            }
        }
    }
    if (!merged.containsKey("remixsid")) return null
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

internal fun clearVkWebCookies() {
    val cookieManager = CookieManager.getInstance()
    cookieManager.removeAllCookies(null)
    cookieManager.flush()
}
