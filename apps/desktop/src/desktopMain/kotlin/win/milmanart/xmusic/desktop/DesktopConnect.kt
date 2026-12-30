package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.CONNECT_SIGNOUT_PENDING_KEY_PREFIX
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.connectHttpClient
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.xlog
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connect runtime of the desktop graph: owns the dedicated WebSocket client, its HTTP engine and the endpoint-scoped
 * secret store. It is created only when [DesktopConnectConfig] is [DesktopConnectConfig.Configured]; a default
 * profile never opens a broker connection.
 *
 * Closing the session cancels the client's coroutines and HTTP engine and closes the secret store's session state;
 * a persistent (DPAPI) credential stays on disk until explicit sign-out calls `clear()`.
 */
class DesktopConnectSession(
    val config: DesktopConnectConfig.Configured,
    val secrets: DesktopSecretStore,
    private val http: HttpClient,
    val client: ConnectClient,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val isPersistent: Boolean get() = secrets.isPersistent

    /** Ticket of the live authenticated broker session; consumers pin RPCs and pushes to it. */
    val syncSession: StateFlow<ConnectClient.SyncSession?> get() = client.syncSession

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { client.close() }
            .onFailure { xlog("desktop: Connect client close failed (${it::class.simpleName})") }
        runCatching { http.close() }
            .onFailure { xlog("desktop: Connect HTTP close failed (${it::class.simpleName})") }
        runCatching { secrets.close() }
            .onFailure { xlog("desktop: Connect secret store close failed (${it::class.simpleName})") }
    }
}

/**
 * Builds the Connect session for an explicitly configured broker endpoint.
 *
 * @param attach called once with the fresh client before it starts (the graph attaches the player handlers here).
 * @param capsProvider device capabilities read on every `hello` / `device.update`; it must reflect real state.
 * @param httpFactory injectable for tests; production uses [connectHttpClient].
 * @param secretsFactory injectable for tests; production uses an endpoint-scoped DPAPI store.
 */
fun createDesktopConnectSession(
    config: DesktopConnectConfig.Configured,
    profileDir: Path,
    prefs: Prefs,
    version: String,
    capsProvider: () -> JsonObject,
    attach: (ConnectClient) -> Unit,
    httpFactory: () -> HttpClient = { connectHttpClient() },
    secretsFactory: (Path, String) -> DesktopSecretStore = { dir, endpointId ->
        DesktopSecretStores.connectToken(dir, endpointId)
    },
): DesktopConnectSession {
    val secrets = secretsFactory(profileDir, config.endpointId)
    var http: HttpClient? = null
    var client: ConnectClient? = null
    try {
        // Create the HTTP client inside the guarded section so a factory failure still closes the owned store.
        val createdHttp = httpFactory()
        http = createdHttp
        val created = ConnectClient(
            http = createdHttp,
            secrets = secrets,
            prefs = prefs,
            device = { desktopDeviceInfo(prefs, version) },
            urlProvider = { config.url },
            userAgent = desktopUserAgent(version),
            // A failed durable sign-out is scoped to this broker endpoint, never to another configured endpoint.
            signOutPendingKey = "$CONNECT_SIGNOUT_PENDING_KEY_PREFIX.${config.endpointId}",
            secretStoreFailureListener = { op, error ->
                xlog("desktop: Connect secret store $op failed (${error::class.simpleName ?: "error"})")
            },
        )
        client = created
        // Verify broker-served signed config with the shared Ed25519 public key; store only allowlisted values.
        // Storage only: no request path consumes these keys yet.
        created.verifyConfigSignature = { body, sigHex -> verifyBrokerConfigSignature(body, sigHex) }
        created.onConfigApplied = { params ->
            params.forEach { (k, v) -> prefs.put("config.$k", v) }
            xlog(verifiedConfigStorageLogLine(params.size))
        }
        // Must be in place before the first hello; no offload/RTC/Focus host exists on desktop, so those caps are false.
        created.capsProvider = capsProvider
        attach(created)
        created.start()
        return DesktopConnectSession(config = config, secrets = secrets, http = createdHttp, client = created)
    } catch (t: Throwable) {
        runCatching { client?.close() }
        runCatching { http?.close() }
        runCatching { secrets.close() }
        throw t
    }
}

/** Fixed storage-only log line for verified broker config: count only, never keys, values or identifiers. */
internal fun verifiedConfigStorageLogLine(count: Int): String =
    "desktop: received $count verified Connect config values for storage only"

private fun desktopPlatformTag(os: DesktopOs): String = when (os) {
    DesktopOs.WINDOWS -> "windows"
    DesktopOs.MACOS -> "macos"
    DesktopOs.OTHER -> "linux"
}

/** User agent for the Connect broker WebSocket: `xMusic/<version> (<platform>)` like Android/old desktop. */
fun desktopUserAgent(version: String, os: DesktopOs = DesktopOs.current()): String =
    "xMusic/$version (${desktopPlatformTag(os)})"

/** Device identity shown to account peers: user-edited `connect.name`, else the computer name, never a secret. */
fun desktopDeviceInfo(
    prefs: Prefs,
    version: String,
    env: Map<String, String> = System.getenv(),
    osName: String = System.getProperty("os.name").orEmpty(),
    osVersion: String = System.getProperty("os.version").orEmpty(),
    arch: String = System.getProperty("os.arch").orEmpty(),
    os: DesktopOs = DesktopOs.current(),
): DeviceInfo {
    val envName = if (os == DesktopOs.WINDOWS) env["COMPUTERNAME"] else env["HOSTNAME"]
    val fallbackName = when (os) {
        DesktopOs.WINDOWS -> "Windows PC"
        DesktopOs.MACOS -> "Mac"
        DesktopOs.OTHER -> "Desktop"
    }
    val name = prefs.get(PREF_DEVICE_NAME)?.trim()?.takeIf { it.isNotEmpty() }
        ?: envName?.trim()?.takeIf { it.isNotEmpty() }
        ?: fallbackName
    val model = buildString {
        append(osName.ifBlank { fallbackName })
        if (osVersion.isNotBlank()) append(' ').append(osVersion)
        if (arch.isNotBlank()) append(" (").append(arch).append(')')
    }.take(80)
    return DeviceInfo(
        name = name.take(64),
        platform = desktopPlatformTag(os),
        model = model,
        appVersion = version,
    )
}

/**
 * Public Ed25519 key used by the broker to sign `config.get` payloads (`xmusic-config-v1\n` + body), the same key
 * as the Android host and the old Python desktop's update/config config.
 */
internal const val BROKER_CONFIG_PUBLIC_KEY_HEX =
    "937a2a4a0086e3065dd197e9a7e91f88c8e116217147328d9abaf5c6306263dd"

private fun decodeHex(hex: String): ByteArray? {
    val clean = hex.trim()
    if (clean.length % 2 != 0 || clean.isEmpty()) return null
    return runCatching {
        ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull()
}

/**
 * Verifies a signed broker config payload ([signedPayload] already includes the `"xmusic-config-v1\n"` prefix as
 * passed by [ConnectClient.verifyConfigSignature]). Broken hex/lengths return false and never throw.
 */
internal fun verifyBrokerConfigSignature(
    signedPayload: ByteArray,
    signatureHex: String,
    publicKeyHex: String = BROKER_CONFIG_PUBLIC_KEY_HEX,
): Boolean {
    val publicKey = decodeHex(publicKeyHex) ?: return false
    val signature = decodeHex(signatureHex) ?: return false
    return Ed25519.verify(publicKey, signedPayload, signature)
}

/**
 * Capabilities advertised to the broker. [playback] reflects the real engine; the host fields are filled from the
 * live [DesktopFocusHostController] (defaults keep the honest disabled shape for callers without Focus wiring).
 */
fun desktopDeviceCaps(
    playback: Boolean,
    gpuHost: Boolean = false,
    hostAvailable: Boolean = false,
    hostLoad: Double = 0.0,
    npu: Boolean = false,
): JsonObject = buildJsonObject {
    put("playback", playback)
    put("gpu_host", gpuHost)
    put("host_available", hostAvailable)
    put("host_load", hostLoad)
    put("npu", npu)
}

/**
 * Honest [win.milmanart.xmusic.capability.FeatureKey.CONNECT_SYNC] state derived from the resolved configuration and
 * the live client state:
 * - disabled by the user -> `Unavailable(DISABLED_BY_USER)`;
 * - invalid configuration -> `Unavailable(PROBE_FAILED)` (never echoes the secret URL parts);
 * - configured but not linked -> `Unavailable(SIGN_IN_REQUIRED)` (pairing UI stays reachable);
 * - linked but not ready -> `Unavailable(SERVICE_UNAVAILABLE)` (reconnecting; unlink stays reachable);
 * - authenticated `welcome` applied -> `Ready("Connect proto 2")`.
 */
fun connectCapabilityState(
    config: DesktopConnectConfig,
    ui: ConnectUi?,
    persistent: Boolean,
): FeatureState {
    val ru = Lang.isRu
    fun msg(ruText: String, enText: String) = if (ru) ruText else enText
    return when (config) {
        DesktopConnectConfig.Disabled -> FeatureState.Unavailable(
            ReasonCode.DISABLED_BY_USER,
            msg(
                "Синхронизация устройств выключена. Укажите адрес брокера в профиле xMusic-Unified или задайте XMUSIC_CONNECT_URL",
                "Device sync is turned off. Add a broker address in the desktop profile or set XMUSIC_CONNECT_URL to enable it",
            ),
        )
        is DesktopConnectConfig.Invalid -> FeatureState.Unavailable(
            ReasonCode.PROBE_FAILED,
            msg(
                "Конфигурация Connect неверна: ${connectProblemText(config.problem, true)}",
                "Connect configuration is invalid: ${connectProblemText(config.problem, false)}",
            ),
        )
        is DesktopConnectConfig.Configured -> when {
            ui?.ready == true && ui.linked -> FeatureState.Ready("Connect proto 2")
            ui?.linked == true -> FeatureState.Unavailable(
                ReasonCode.SERVICE_UNAVAILABLE,
                msg(
                    "Сервер Connect недоступен; переподключение",
                    "Connect broker is unreachable; reconnecting",
                ),
            )
            else -> FeatureState.Unavailable(
                ReasonCode.SIGN_IN_REQUIRED,
                if (persistent) {
                    msg(
                        "Привяжите это устройство, введя 6-значный код с другого устройства",
                        "Pair this device using a 6-digit code from your other device",
                    )
                } else {
                    msg(
                        "Привяжите это устройство, введя 6-значный код с другого устройства (учётные данные не сохраняются на этой системе)",
                        "Pair this device using a 6-digit code from your other device (credentials are session-only on this system)",
                    )
                },
            )
        }
    }
}

private fun connectProblemText(problem: DesktopConnectConfig.Problem, ru: Boolean): String = when (problem) {
    DesktopConnectConfig.Problem.URL_MISSING -> if (ru) "не указан адрес брокера" else "broker address is missing"
    DesktopConnectConfig.Problem.MALFORMED_URL -> if (ru) "некорректный адрес" else "malformed address"
    DesktopConnectConfig.Problem.CREDENTIALS_IN_URL -> if (ru) "логин и пароль в адресе запрещены" else "credentials in URL are not allowed"
    DesktopConnectConfig.Problem.SCHEME_NOT_WSS -> if (ru) "нужен wss://" else "wss:// is required"
    DesktopConnectConfig.Problem.PLAIN_WS_NOT_LOOPBACK -> if (ru) "ws:// разрешён только для локального адреса" else "plain ws:// is allowed only for localhost"
    DesktopConnectConfig.Problem.HOST_MISSING -> if (ru) "не указан хост" else "host is missing"
    DesktopConnectConfig.Problem.PORT_OUT_OF_RANGE -> if (ru) "недопустимый порт" else "port is out of range"
    DesktopConnectConfig.Problem.FRAGMENT_NOT_ALLOWED -> if (ru) "фрагмент #... запрещён" else "fragment is not allowed"
    DesktopConnectConfig.Problem.SENSITIVE_QUERY -> if (ru) "секретные параметры запрещены в адресе" else "sensitive query parameters are not allowed"
    DesktopConnectConfig.Problem.PATH_INVALID -> if (ru) "некорректный путь" else "invalid path"
}

private const val PREF_DEVICE_NAME = "connect.name"
