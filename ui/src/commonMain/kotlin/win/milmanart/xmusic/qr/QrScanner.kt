package win.milmanart.xmusic.qr

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Live camera preview for scanning device-pairing QR codes (6-digit code QR from a linked device).
 * Calls [onCodeScanned] with the raw QR payload; the caller validates it with [parsePairLinkCode].
 * Platforms without a camera implementation show a neutral placeholder; the manual code field in the same
 * dialog stays available either way. [active] lets the dialog pause scanning while the manual field is open.
 */
@Composable
expect fun QrScannerPreview(
    onCodeScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
)
