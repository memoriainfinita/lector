package codelab.lector.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import codelab.lector.R
import codelab.lector.ui.components.LectorSheet
import codelab.lector.ui.theme.LectorTheme
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Inicio y duración de cada página que pasa: primero deprisa, luego más despacio. */
private val Pages = listOf(0 to 450, 300 to 600, 700 to 900)

private const val SheetRiseMs = 350L

/**
 * Easter egg de Acerca de (design.md › Acerca de): siete toques abren esta hoja. Pasan tres
 * páginas del logo y aparece "Tolle, lege.", la voz que oyó Agustín (Confesiones VIII, 12).
 * Tocar el logo lo repite. Con las animaciones quitadas en Android, se ve directamente el final.
 */
@Composable
fun TolleLegeSheet(onDismiss: () -> Unit) {
    val c = LectorTheme.colors
    val t = LectorTheme.type
    var run by remember { mutableIntStateOf(0) }
    val turns = remember { Pages.map { Animatable(0f) } }
    val text = remember { Animatable(0f) }

    LaunchedEffect(run) {
        turns.forEach { it.snapTo(0f) }
        // Al abrir, espera a que la hoja haya subido: si no, la primera página pasa a medio subir.
        if (run == 0) delay(SheetRiseMs)
        coroutineScope {
            Pages.forEachIndexed { i, (start, duration) ->
                launch {
                    delay(start.toLong())
                    turns[i].animateTo(180f, tween(duration, easing = FastOutSlowInEasing))
                }
            }
            // El texto solo aparece la primera vez; al repetir ya está.
            launch {
                delay(1_500)
                text.animateTo(1f, tween(600))
            }
        }
    }

    LectorSheet(onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Box(
                Modifier
                    .size(96.dp)
                    // Sin recuadro al tocar: la respuesta es que las páginas vuelven a pasar.
                    .clickable(
                        interactionSource = null,
                        indication = null,
                        onClickLabel = stringResource(R.string.tolle_lege_replay),
                        role = Role.Image,
                    ) { run++ },
            ) {
                Image(painterResource(R.drawable.ic_lector_logo), contentDescription = null, modifier = Modifier.fillMaxSize())
                val page = painterResource(R.drawable.ic_lector_logo_page)
                turns.forEach { turn ->
                    Image(
                        page,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            val angle = turn.value
                            // Gira sobre el lomo, que cae en el centro del dibujo. Al cruzarlo se
                            // desvanece: al caer no tapa la página de la izquierda.
                            rotationY = -angle
                            transformOrigin = TransformOrigin(0.5f, 0.5f)
                            cameraDistance = 12f * density
                            alpha = when {
                                angle <= 0f -> 0f
                                angle <= 90f -> 1f
                                else -> 1f - (angle - 90f) / 90f
                            }
                        },
                    )
                }
            }
            val author = stringResource(R.string.tolle_lege_author)
            val work = stringResource(R.string.tolle_lege_work)
            Column(
                Modifier.graphicsLayer { alpha = text.value }.semantics(mergeDescendants = true) {},
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Tolle, lege.", style = t.headline.copy(fontStyle = FontStyle.Italic), color = c.accent, textAlign = TextAlign.Center)
                Text(stringResource(R.string.tolle_lege_translation), style = t.body, color = c.text, textAlign = TextAlign.Center)
                Text(
                    buildAnnotatedString {
                        append(author)
                        append(", ")
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(work) }
                        append(" VIII, 12")
                    },
                    style = t.secondary,
                    color = c.textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}
