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
import win.milmanart.xmusic.xlog

private const val WEB_CLIENT_ID = "305808898597-vogmsg7b0vagcohsrtk1nk3kbepu4ugj.apps.googleusercontent.com"

/**
 * Signs in with Google via Android Credential Manager and returns an OpenID ID token targeting the xMusic Web OAuth
 * client (validated on the Connect broker via RS256). Never logs the token.
 */
suspend fun signInWithGoogle(activity: ComponentActivity): Result<String> {
    val cm = CredentialManager.create(activity)
    val opt = GetSignInWithGoogleOption.Builder(WEB_CLIENT_ID).build()
    val req = GetCredentialRequest.Builder().addCredentialOption(opt).build()
    return try {
        val resp = cm.getCredential(activity, req)
        val parsed = GoogleIdTokenCredential.createFrom(resp.credential.data)
        val tok = parsed.idToken.trim()
        if (tok.isEmpty()) Result.failure(IllegalStateException("Пустой токен Google")) else Result.success(tok)
    } catch (_: GetCredentialCancellationException) {
        Result.failure(IllegalStateException("Вход отменён"))
    } catch (_: NoCredentialException) {
        xlog("connect: no Google credential available")
        Result.failure(IllegalStateException("На устройстве нет аккаунта Google или вход заблокирован"))
    } catch (e: GoogleIdTokenParsingException) {
        xlog("connect: google token parse error")
        Result.failure(IllegalStateException("Не удалось разобрать ответ Google"))
    } catch (e: GetCredentialException) {
        xlog("connect: google credential failed (${e.type})")
        Result.failure(IllegalStateException("Ошибка входа Google"))
    } catch (e: Throwable) {
        xlog("connect: google auth failed (${e::class.simpleName})")
        Result.failure(IllegalStateException("Ошибка входа Google"))
    }
}
