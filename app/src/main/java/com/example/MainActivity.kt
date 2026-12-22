package com.example

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import com.example.data.auth.SpotifyAuthManager
import com.example.ui.navigation.SpotifyRankerShell
import com.example.ui.theme.SpotifyRankerTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val appContainer: AppContainer
        get() = (application as SpotifyRankerApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        handleSpotifyRedirectIfPresent(intent)

        setContent {
            SpotifyRankerTheme {
                SpotifyRankerShell(container = appContainer)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSpotifyRedirectIfPresent(intent)
    }

    private fun handleSpotifyRedirectIfPresent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != SpotifyAuthManager.REDIRECT_SCHEME || data.host != SpotifyAuthManager.REDIRECT_HOST) {
            return
        }
        intent.data = null
        lifecycleScope.launch {
            val exchangeResult = appContainer.authManager.handleAuthCallback(data)
            if (exchangeResult.isSuccess) {
                runCatching {
                    val settings = appContainer.settingsStore.current()
                    val token = appContainer.authManager.getValidAccessToken(settings.clientId)
                    val displayName = appContainer.apiClient.fetchCurrentUserDisplayName(token)
                    appContainer.authManager.updateUserDisplayName(displayName)
                }
            }
        }
    }
}
