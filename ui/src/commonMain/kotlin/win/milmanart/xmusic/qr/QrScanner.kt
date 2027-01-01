package win.milmanart.xmusic.qr

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** True on platforms with a real camera-backed QR scanner. */
expect val qrScannerSupported: Boolean

/**
 * Live camera preview for scanning device-linking QR codes (pairing code or YouTube sync offer).
 * Calls [onCodeScanned] with the raw QR payload; the caller validates it with [parseLinkQrPayload].
 * Platforms without a camera implementation show a neutral placeholder; the manual code field in the same
 * dialog stays available either way. [active] lets the dialog pause scanning while the manual field is open.
 */
@Composable
expect fun QrScannerPreview(
    onCodeScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
)
