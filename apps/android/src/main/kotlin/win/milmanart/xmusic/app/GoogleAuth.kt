package win.milmanart.xmusic.app

import androidx.activity.ComponentActivity
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.BuildConfig
import win.milmanart.xmusic.connect.GoogleIdTokenVerifier
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

internal const val GOOGLE_WEB_CLIENT_ID = "305808898597-vogmsg7b0vagcohsrtk1nk3kbepu4ugj.apps.googleusercontent.com"
private const val WEB_CLIENT_ID = GOOGLE_WEB_CLIENT_ID
private val GOOGLE_CLIENT_ID_PATTERN = Regex("[A-Za-z0-9_-]+\\.apps\\.googleusercontent\\.com")

/** Registered Android presenter allowlist for hybrid tokens; configured explicitly, never inferred from token data. */
internal fun googleAllowedPresenters(raw: String = BuildConfig.GOOGLE_ANDROID_CLIENT_ID): Set<String> {
    val clean = raw.trim()
    return if (clean.matches(GOOGLE_CLIENT_ID_PATTERN)) setOf(clean) else emptySet()
}

private val googleIdTokenVerifier by lazy {
    GoogleIdTokenVerifier(allowedPresenters = googleAllowedPresenters())
}

/**
 * Signs in with Google via Android Credential Manager and returns an OpenID ID token targeting the xMusic Web OAuth
 * client. The token is strictly verified locally (RS256/JWKS, issuer/audience/azp/nonce/exp/iat/subject, duplicate-key
 * and UTF-8 checks) before returning; the Connect broker remains an independent verifier. Never logs the token.
 */
suspend fun signInWithGoogle(activity: ComponentActivity, nonce: String? = null): Result<String> {
    val expectedNonce = nonce?.trim().orEmpty()
    if (expectedNonce.isEmpty()) {
        return Result.failure(IllegalStateException(tr("Некорректный запрос входа", "Invalid sign-in request")))
    }
    val cm = CredentialManager.create(activity)
    val builder = GetSignInWithGoogleOption.Builder(WEB_CLIENT_ID)
    builder.setNonce(expectedNonce)
    val opt = builder.build()
    val req = GetCredentialRequest.Builder().addCredentialOption(opt).build()
    return try {
        val resp = cm.getCredential(activity, req)
        val parsed = GoogleIdTokenCredential.createFrom(resp.credential.data)
        val tok = parsed.idToken.trim()
        if (tok.isEmpty()) {
            Result.failure(IllegalStateException(tr("Пустой токен Google", "Empty Google token")))
        } else {
            val verified = withContext(Dispatchers.IO) {
                googleIdTokenVerifier.verify(tok, WEB_CLIENT_ID, expectedNonce)
            }
            if (verified) {
                Result.success(tok)
            } else {
                xlog("connect: google token verification failed")
                Result.failure(IllegalStateException(tr("Не удалось проверить токен Google", "Could not verify Google token")))
            }
        }
    } catch (_: GetCredentialCancellationException) {
        // A sentinel: the UI compares the message to skip the toast, so it is not translated.
        Result.failure(IllegalStateException(tr("Вход отменён", "Sign-in cancelled")))
    } catch (_: NoCredentialException) {
        xlog("connect: no Google credential available")
        val msg = tr(
            "На устройстве нет аккаунта Google или вход заблокирован",
            "No Google account on this device or sign-in is blocked",
        )
        Result.failure(IllegalStateException(msg))
    } catch (e: GoogleIdTokenParsingException) {
        xlog("connect: google token parse error")
        Result.failure(IllegalStateException(tr("Не удалось разобрать ответ Google", "Could not parse the Google response")))
    } catch (e: GetCredentialException) {
        xlog("connect: google credential failed (${e.type})")
        Result.failure(IllegalStateException(tr("Ошибка входа Google", "Google sign-in error")))
    } catch (e: Throwable) {
        xlog("connect: google auth failed (${e::class.simpleName})")
        Result.failure(IllegalStateException(tr("Ошибка входа Google", "Google sign-in error")))
    }
}
