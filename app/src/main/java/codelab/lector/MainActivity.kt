package codelab.lector

import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import codelab.lector.data.settings.AppearanceSettings
import codelab.lector.ui.navigation.AppRoot
import codelab.lector.ui.theme.LectorTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** AppCompatActivity: necesaria para el idioma por app en Android 8–12. Única Activity (singleTask). */
class MainActivity : AppCompatActivity() {
    /** Peticiones de abrir Escuchando (notificación, widget). */
    private val openPlayer = Channel<Unit>(Channel.CONFLATED)

    /** La primera pantalla ya tiene su contenido: se quita la pantalla de inicio. */
    @Volatile
    private var ready = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Pantalla de inicio con el icono hasta que la Biblioteca está completa, en vez de negro y
        // luego la cabecera sola. Como mucho SplashMaxMs, por si algo tarda.
        val started = SystemClock.uptimeMillis()
        installSplashScreen().setKeepOnScreenCondition { !ready && SystemClock.uptimeMillis() - started < SplashMaxMs }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Arranque en frío desde la notificación o el widget: la pila empieza ya con Escuchando, sin
        // un fotograma de la Biblioteca (y su minirreproductor) antes de que suba.
        val startWithPlayer = savedInstanceState == null && intent?.action == ACTION_OPEN_PLAYER
        // Abierta desde recientes, la intención es la de la otra vez: no se repite.
        val fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) playFromSearch(intent)
        val appearance = container.appearance
        setContent {
            val settings by appearance.settings.collectAsStateWithLifecycle(AppearanceSettings())
            LectorTheme(settings) {
                SystemBars()
                AppRoot(openPlayer.receiveAsFlow(), startWithPlayer, onReady = { ready = true })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_PLAYER) openPlayer.trySend(Unit)
        playFromSearch(intent)
    }

    /** "Pon … en lector": el asistente lo pide con una intención cuando no lo hace por la sesión. */
    private fun playFromSearch(intent: Intent?) {
        if (intent?.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        container.playback.playFromSearch(intent.getStringExtra(SearchManager.QUERY).orEmpty())
    }

    /** Iconos de la barra de estado según el tema activo. */
    @Composable
    private fun SystemBars() {
        val dark = LectorTheme.colors.isDark
        val transparent = android.graphics.Color.TRANSPARENT
        LaunchedEffect(dark) {
            val style = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
            enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        }
    }

    companion object {
        const val ACTION_OPEN_PLAYER = "codelab.lector.action.OPEN_PLAYER"
        private const val SplashMaxMs = 2_000L
    }
}
