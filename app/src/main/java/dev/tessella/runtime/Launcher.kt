package dev.tessella.runtime

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/*
 * Tessella: as telas no estilo Holo (grade paginada, dock, barra de navegação,
 * detalhes, configurações, sobre, apps e os diálogos) foram substituídas pelas
 * de dev.tessella.ui.screens. Ficam aqui só o que ainda é compartilhado: as
 * cores da tela de inicialização (LaunchScreen) e o ícone do APK.
 */

internal val HoloBlack = Color(0xFF000000)
internal val HoloText = Color(0xFFF2F2F2)
internal val HoloDim = Color(0xFF9A9A9A)
internal val HoloBlue = Color(0xFF33B5E5)

@Composable
internal fun AppIcon(app: ApkInfo, modifier: Modifier = Modifier) {
    AppIcon(app.iconPath, app.label, modifier)
}

/**
 * The same icon for a caller that only knows where the bitmap is, such as the
 * activity that runs an archive in a process of its own: it never reads the
 * library, so it has no [ApkInfo] to hand over.
 */
@Composable
internal fun AppIcon(iconPath: String?, label: String, modifier: Modifier = Modifier) {
    val icon = rememberApkIcon(iconPath)
    Box(modifier, contentAlignment = Alignment.Center) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                label.take(1).uppercase(Locale.getDefault()),
                color = HoloText,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
fun rememberApkIcon(app: ApkInfo): ImageBitmap? = rememberApkIcon(app.iconPath)

@Composable
fun rememberApkIcon(iconPath: String?): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, iconPath) {
        value = withContext(Dispatchers.IO) {
            iconPath
                ?.let { path -> runCatching { BitmapFactory.decodeFile(path) }.getOrNull() }
                ?.asImageBitmap()
        }
    }
    return bitmap
}
