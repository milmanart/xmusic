package win.milmanart.xmusic.qr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import win.milmanart.xmusic.tr

@Composable
actual fun QrScannerPreview(
    onCodeScanned: (String) -> Unit,
    modifier: Modifier,
    active: Boolean,
) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        Text(
            tr(
                "Камера недоступна на этом устройстве — введите код вручную",
                "Camera is unavailable on this device — enter the code manually",
            ),
            color = Color.White,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(16.dp),
        )
    }
}

actual val qrScannerSupported: Boolean = false
