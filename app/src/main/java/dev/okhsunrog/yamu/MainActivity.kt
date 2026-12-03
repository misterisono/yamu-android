package dev.okhsunrog.yamu

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class MainActivity : ComponentActivity() {
    private lateinit var tokenStore: TokenStore
    private var incomingLink by mutableStateOf<IncomingLink?>(null)
    private var intentSequence by mutableLongStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeBridge.initialize(applicationContext)
        enableEdgeToEdge()
        tokenStore = TokenStore(this)
        publishShareShortcut()
        if (savedInstanceState == null) handleIncomingIntent(intent)

        setContent {
            DownloaderTheme {
                DownloaderApp(
                    tokenStore = tokenStore,
                    incomingLink = incomingLink,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val candidate = when {
            intent?.action == Intent.ACTION_VIEW -> intent.dataString
            intent?.action == Intent.ACTION_SEND && intent.type == "text/plain" ->
                intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }
        val link = LinkParser.extractSupportedUrl(candidate)
        if (link == null) {
            if (candidate != null) {
                Log.w(TAG, "Ignoring ${intent?.action} without a supported link: $candidate")
            }
            return
        }
        Log.i(TAG, "Received link via ${intent?.action}: $link")
        getSystemService(ShortcutManager::class.java)
            ?.reportShortcutUsed("download-shared-track")
        intentSequence += 1
        incomingLink = IncomingLink(link, intentSequence)
    }

    private fun publishShareShortcut() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val manager = getSystemService(ShortcutManager::class.java) ?: return
        val builder = ShortcutInfo.Builder(this, "download-shared-track")
            .setShortLabel("Скачать")
            .setLongLabel("Скачать музыку (Яндекс, YouTube, VK, TikTok, SoundCloud)")
            .setIcon(Icon.createWithResource(this, android.R.drawable.stat_sys_download_done))
            .setIntent(Intent(Intent.ACTION_VIEW).setClass(this, MainActivity::class.java))
            .setCategories(setOf(SHARE_CATEGORY))
            .setRank(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setLongLived(true)
        manager.addDynamicShortcuts(listOf(builder.build()))
    }

    companion object {
        private const val TAG = "YamuMain"
        private const val SHARE_CATEGORY =
            "dev.okhsunrog.yamu.category.DOWNLOAD"

        fun extractResourceLink(text: String?): String? = LinkParser.extractYandexLink(text)
    }
}

internal data class IncomingLink(val url: String, val sequence: Long)
