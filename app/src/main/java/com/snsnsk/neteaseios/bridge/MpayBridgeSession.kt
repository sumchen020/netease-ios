package com.snsnsk.neteaseios.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-session loopback MPay iOS login bridge for NetEase UniSDK/GMBridge5 games.
 * Reads the currently logged-in UID & game_id via gameContextInfo and immediately loads
 * an iOS session seed (default empty token, or optional non-empty placeholder) in one pass.
 * Never receives passwords, OTPs or active login tokens.
 */
class MpayBridgeSession(
    context: Context,
    private val target: GameTarget,
    private val transportMode: SeedTransportMode = SeedTransportMode.STANDARD,
    private val nonEmptyToken: Boolean = false,
    private val rememberAccount: Boolean = false,
    private val listener: Listener
) : AutoCloseable {

    enum class FailureReason { OTHER, LOGIN_REQUIRED, GAME_NOT_READY, ACCOUNT_RESPONSE_MISSING }

    interface Listener {
        fun onSubmitted(gameId: String, confirmed: Boolean, usedSaf: Boolean, callbackReason: String)
        fun onFailed(message: String, reason: FailureReason)
    }

    private data class ContextIdentity(
        val uid: String?,
        val gameId: String
    )

    private val appContext: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val resultDelivered = AtomicBoolean(false)
    private val loadDispatched = AtomicBoolean(false)
    private val pageOpened = AtomicBoolean(false)
    private val accountCheckPassed = AtomicBoolean(false)
    private val preparationStarted = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val server: ServerSocket
    private val nonce: String
    private val base: String
    private val host: String
    private val expectedGameId: String? = target.spec.gameId
    @Volatile
    private var capturedGameId: String = ""
    @Volatile
    private var verifiedContext: ContextIdentity? = null
    @Volatile
    private var preparedSeed: PreparedSeed? = null
    @Volatile
    private var unconfirmedCleanupDeferred = false

    init {
        SeedStorage.ensureReady(appContext, target, transportMode)

        val random = ByteArray(24).also { SecureRandom().nextBytes(it) }
        nonce = random.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        base = "/bridge/$nonce"

        server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 1000
        }
        host = "127.0.0.1:${server.localPort}"
    }

    fun start() {
        BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.SESSION_STARTED)
        prefs(appContext).edit()
            .putString("state", "preparing")
            .putString("state_package", target.spec.packageName)
            .remove("last_error")
            .putString("operation", nonce)
            .remove("completed_operation")
            .apply()

        Thread(::serve, "NeteaseLocalBridge").apply {
            isDaemon = true
            start()
        }

        main.postDelayed({
            if (closed.get()) return@postDelayed
            if (!resultDelivered.get()) {
                if (preparedSeed != null && loadDispatched.get()) {
                    // The game WebView may suspend JavaScript timers while backgrounded.
                    // A native watchdog timeout is NOT proof that file writing or
                    // dispatch failed. Preserve the submitted / unconfirmed outcome.
                    deliverSubmission(false, "host_timeout")
                } else if (preparedSeed != null) {
                    fail("准备文件已写入，但未确认游戏网页桥发出 SDK 加载请求。请查看诊断日志。")
                } else if (preparationStarted.get()) {
                    fail("文件准备阶段超时，写入结果无法确认。请查看诊断日志，不要自动重试。")
                } else if (accountCheckPassed.get()) {
                    fail("账号检查已通过，但未收到后续文件准备结果。请查看诊断日志。")
                } else if (pageOpened.get()) {
                    fail("游戏桥接页已打开，但账号检查未完成。请检查游戏初始化及助手后台运行限制。")
                } else {
                    fail("未确认游戏桥接页打开。请检查游戏启动及系统调度限制。")
                }
            }
            close()
        }, 45_000L)

        // Opening a fresh container after any previous one has finished avoids stale static WebView state.
        main.postDelayed({
            if (closed.get()) return@postDelayed
            val intent = Intent().apply {
                component = ComponentName(target.spec.packageName, target.gmActivityClass)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("GM_WEBVIEW_URL", "http://$host$base/page")
            }
            try {
                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.BRIDGE_INTENT_ATTEMPTED)
                appContext.startActivity(intent)
                // Activity start accepted by Android != target game page opened;
                // only PAGE_OPENED confirms that the game WebView loaded the page.
                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.BRIDGE_INTENT_DISPATCHED)
            } catch (_: Exception) {
                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.BRIDGE_INTENT_REJECTED)
                fail("无法拉起「${target.appLabel}」网页容器，请检查游戏网页桥是否开放。")
                close()
            }
        }, 1500L)
    }

    private fun serve() {
        while (!closed.get()) {
            try {
                server.accept().use { socket ->
                    if (!socket.inetAddress.isLoopbackAddress) return@use
                    socket.soTimeout = 2500

                    val request = HttpRequest.read(socket.getInputStream())
                    val correctHost = host == request.headers["host"]
                    val origin = request.headers["origin"]
                    if (!correctHost || (origin != null && origin != "http://$host") || !request.path.startsWith("$base/")) {
                        reply(socket, 403, "text/plain", "Unavailable")
                        return@use
                    }

                    val route = request.path.substring(base.length)
                    if (request.method == "GET" && route == "/page") {
                        pageOpened.set(true)
                        BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.PAGE_OPENED)
                        reply(
                            socket,
                            200,
                            "text/html; charset=utf-8",
                            BridgePage.render(
                                appLabel = target.appLabel,
                                base = "http://$host$base",
                                compatibilityMode = nonEmptyToken
                            )
                        )
                        return@use
                    }
                    if (request.method != "POST") {
                        reply(socket, 404, "text/plain", "Unavailable")
                        return@use
                    }

                    val input = try {
                        JSONObject(String(request.body, StandardCharsets.UTF_8))
                    } finally {
                        request.body.fill(0)
                    }

                    // A terminal session must not accept another account check or preparation request.
                    if ((closed.get() || resultDelivered.get()) && (route == "/check" || route == "/prepare")) {
                        reply(socket, 403, "application/json", "{\"ok\":false,\"reason\":\"session_ended\"}")
                        return@use
                    }

                    when (route) {
                        "/check" -> {
                            // A fresh game bridge account-context response is required before
                            // any iOS preparation file is generated. This does not prove server login.
                            val identity = runCatching { readIdentity(input) }.getOrNull()
                            if (identity == null) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.ACCOUNT_CHECK_FAILED)
                                fail("游戏接口未返回可识别的账号状态，请返回游戏重新登录。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"source_mismatch\"}")
                                return@use
                            }
                            if (identity.uid == null) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.ACCOUNT_CHECK_FAILED)
                                fail("未检测到游戏登录账号，请先在游戏中完成登录。", FailureReason.LOGIN_REQUIRED)
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"not_logged_in\"}")
                                return@use
                            }
                            verifiedContext = identity
                            accountCheckPassed.set(true)
                            BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.ACCOUNT_CHECK_PASSED)
                            reply(socket, 200, "application/json", "{\"ok\":true}")
                        }

                        "/prepare" -> {
                            val parsed = runCatching { readIdentity(input) }.getOrNull()
                            if (parsed == null) {
                                fail("游戏客户端返回的上下文格式不匹配，请重新打开「${target.appLabel}」后再试。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"source_mismatch\"}")
                                return@use
                            }
                            val verified = verifiedContext
                            if (verified == null || verified != parsed || verified.uid == null) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.ACCOUNT_CHECK_FAILED)
                                fail("游戏登录状态已变化，请重新检测后再准备。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"context_changed\"}")
                                return@use
                            }
                            // One verified game context can be used for one seed only.
                            verifiedContext = null
                            val uid = parsed.uid
                            if (uid == null) {
                                fail("未读取到已登录的网易账号，请先在「${target.appLabel}」正常登录该账号后再试。", FailureReason.LOGIN_REQUIRED)
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"not_logged_in\"}")
                                return@use
                            }

                            BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.CONTEXT_RECEIVED)
                            capturedGameId = parsed.gameId
                            prefs(appContext).edit()
                                .putString("last_game_id_${target.spec.packageName}", parsed.gameId)
                                .apply()

                            preparationStarted.set(true)
                            val seed = try {
                                getOrWriteSeed(uid)
                            } catch (e: SeedStorageException) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.STORAGE_ERROR)
                                fail(e.message ?: "准备文件写入失败，请检查目录授权或写入方式后重试。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"storage_failed\"}")
                                return@use
                            } catch (_: DirectoryAccessRequired) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.STORAGE_ERROR)
                                fail("共享媒体目录授权已失效，请返回助手重新授权 Android/media 目录。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"directory_required\"}")
                                return@use
                            } catch (_: Exception) {
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.STORAGE_ERROR)
                                fail("准备文件写入失败，请返回助手检查写入方式与剩余空间后重试。")
                                reply(socket, 200, "application/json", "{\"ok\":false,\"reason\":\"storage_failed\"}")
                                return@use
                            }

                            BridgeDiagnosticLog.record(
                                appContext, target.spec.packageName,
                                if (seed.usedSaf) BridgeLogEvent.SAF_VERIFIED else BridgeLogEvent.CACHE_WRITTEN
                            )
                            val command = JSONObject()
                                .put("methodId", "execute_extend_func")
                                .put(
                                    "reqData",
                                    JSONObject()
                                        .put("channel", BridgeProtocol.DEFAULT_LOGIN_CHANNEL)
                                        .put("methodId", "loadMpaySession")
                                        .put("path", seed.sdkPath)
                                        .put("callback_mode", "web")
                                )
                            val resp = JSONObject()
                                .put("ok", true)
                                .put("command", command)
                                .toString()
                            BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.LOAD_REQUEST_READY)
                            reply(socket, 200, "application/json", resp)
                        }

                        "/stage" -> {
                            // Accept only fixed event identifiers; never persist arbitrary web input.
                            val event = when (input.optString("event")) {
                                "load_dispatched" -> BridgeLogEvent.LOAD_DISPATCHED
                                "sdk_callback_seen" -> BridgeLogEvent.SDK_CALLBACK_RECEIVED
                                else -> null
                            }
                            if (event == null || preparedSeed == null) {
                                reply(socket, 400, "application/json", "{\"ok\":false}")
                            } else {
                                if (event == BridgeLogEvent.LOAD_DISPATCHED) {
                                    loadDispatched.set(true)
                                }
                                BridgeDiagnosticLog.record(appContext, target.spec.packageName, event)
                                reply(socket, 200, "application/json", "{\"ok\":true}")
                            }
                        }

                        "/submitted" -> {
                            if (preparedSeed == null) {
                                reply(socket, 403, "application/json", "{\"ok\":false}")
                                return@use
                            }
                            val confirmed = input.optBoolean("confirmed", false)
                            val callbackReason = when {
                                confirmed -> "sdk_confirmed"
                                input.optString("reason") == "manual_return" -> "manual_return"
                                input.optString("reason") == "unrecognized_callback" -> "unrecognized_callback"
                                else -> "callback_timeout"
                            }
                            deliverSubmission(confirmed, callbackReason)
                            reply(socket, 200, "application/json", "{\"ok\":true}")
                        }

                        "/return-assistant" -> {
                            reply(socket, 200, "application/json", "{\"ok\":true}")
                            // A user request to leave the game WebView must never
                            // fabricate SDK success. Record the last verified stage.
                            when {
                                preparedSeed != null && loadDispatched.get() ->
                                    deliverSubmission(false, "manual_return")
                                preparedSeed != null ->
                                    fail("文件已写入，但 SDK 加载请求尚未确认发出。")
                                !resultDelivered.get() ->
                                    fail("已返回助手，本次没有完成游戏账号与文件准备。")
                            }
                            main.post {
                                val launch = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
                                if (launch != null) {
                                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    // Android may block a background Activity launch even
                                    // without throwing; callers offer manual fallback.
                                    runCatching { appContext.startActivity(launch) }
                                }
                            }
                        }

                        "/failed" -> {
                            val reason = input.optString("reason")
                            val message = when (reason) {
                                "not_logged_in" -> "未读取到已登录的网易账号，请先在「${target.appLabel}」正常登录该账号后再试。"
                                "helper_check_timeout" -> "游戏账号检查阶段通信超时。${backgroundRestrictionHint()}"
                                "helper_prepare_timeout" -> "准备文件阶段通信超时，无法确认本次是否完成写入。${backgroundRestrictionHint()}"
                                "no_callback" -> "游戏账号接口未响应，可能尚未完成初始化。请返回游戏进入主页，再返回助手；不能据此判断账号是否登录。"
                                "bridge_missing" -> "游戏网页桥未就绪，请先打开「${target.appLabel}」登录进入主页后再试。"
                                "load_not_dispatched" -> "临时准备文件已写入，但游戏网页桥未能提交 SDK 加载请求。请确认游戏组件是否支持此方法。"
                                "sdk_read_failed" -> "SDK 未能读取准备文件，该游戏可能不支持当前写入方式。"
                                "sdk_invalid_session" -> "SDK 已读取文件，但未接受账号准备格式，当前游戏仍需适配。"
                                "sdk_rejected" -> "SDK 拒绝了本次登录准备，当前游戏仍需适配。"
                                else -> "本次准备未完成，请返回游戏关闭当前页面后重试。"
                            }
                            BridgeDiagnosticLog.record(
                                appContext, target.spec.packageName,
                                when (reason) {
                                    "helper_check_timeout" -> BridgeLogEvent.HELPER_CHECK_TIMEOUT
                                    "helper_prepare_timeout" -> BridgeLogEvent.HELPER_PREPARE_TIMEOUT
                                    "sdk_read_failed" -> BridgeLogEvent.SDK_READ_FAILED
                                    "sdk_invalid_session", "sdk_rejected" -> BridgeLogEvent.SDK_REJECTED
                                    "load_not_dispatched" -> BridgeLogEvent.LOAD_NOT_DISPATCHED
                                    "not_logged_in" -> BridgeLogEvent.NO_ACCOUNT
                                    "no_callback", "bridge_missing" -> BridgeLogEvent.BRIDGE_NOT_READY
                                    "storage_failed", "directory_required" -> BridgeLogEvent.STORAGE_ERROR
                                    else -> BridgeLogEvent.REQUEST_FAILED
                                }
                            )
                            reply(socket, 200, "application/json", "{\"ok\":true}")
                            fail(message, when (reason) {
                                "not_logged_in" -> FailureReason.LOGIN_REQUIRED
                                "bridge_missing" -> FailureReason.GAME_NOT_READY
                                "no_callback" -> FailureReason.ACCOUNT_RESPONSE_MISSING
                                else -> FailureReason.OTHER
                            })
                        }

                        else -> reply(socket, 404, "text/plain", "Unavailable")
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Exception) {
            }
        }
    }

    private fun readIdentity(input: JSONObject): ContextIdentity {
        val game = input.optString("game")
        if (!BridgeProtocol.supportedSource(game = game, expectedGameId = expectedGameId)) {
            throw IOException("source")
        }
        val full = input.optString("full")
        if (full.isBlank()) {
            return ContextIdentity(uid = null, gameId = game)
        }
        return ContextIdentity(
            uid = BridgeProtocol.uidFromQualifiedName(full),
            gameId = game
        )
    }

    @Synchronized
    private fun getOrWriteSeed(uid: String): PreparedSeed {
        preparedSeed?.let { return it }

        val fileName = "ntes_mpay_${UUID.randomUUID().toString().replace("-", "")}.tmp"
        // Newer MPay account switchers may hide records carrying is_remember
        // when web_token_persist is disabled. Match upstream v1.3.3:
        // omit this field by default; opt in per game for older MPay SDKs.
        val pcExtInfo = JSONObject()
            .put("src_client_type", BridgeProtocol.IOS_CLIENT_TYPE)
            .put("is_from_ticket_login", true)
        if (rememberAccount) {
            pcExtInfo.put("is_remember", true)
        }
        val user = JSONObject()
            .put("id", uid)
            .put("token", if (nonEmptyToken) "0" else "")
            .put("need_mask", true)
            .put("login_type", BridgeProtocol.DEFAULT_LOGIN_TYPE)
            .put("login_channel", BridgeProtocol.DEFAULT_LOGIN_CHANNEL)
            .put("pc_ext_info", pcExtInfo)
        val bytes = (JSONObject().put("user", user).toString() + "\n")
            .toByteArray(StandardCharsets.UTF_8)

        val seed = try {
            SeedStorage.write(appContext, target, fileName, bytes, transportMode)
        } finally {
            bytes.fill(0)
        }
        preparedSeed = seed

        val cleanupUri = seed.cleanupUri.toString()
        main.postDelayed({ SeedStorage.deleteAsync(appContext, cleanupUri) }, 45_000L)
        return seed
    }

    private fun deliverSubmission(confirmed: Boolean, callbackReason: String): Boolean {
        val seed = preparedSeed ?: return false
        if (!resultDelivered.compareAndSet(false, true)) return false
        BridgeDiagnosticLog.record(
            appContext, target.spec.packageName,
            when {
                confirmed -> BridgeLogEvent.SDK_CONFIRMED
                callbackReason == "manual_return" -> BridgeLogEvent.USER_LEFT_EARLY
                callbackReason == "unrecognized_callback" -> BridgeLogEvent.SDK_UNKNOWN_CALLBACK
                callbackReason == "host_timeout" -> BridgeLogEvent.HOST_TIMEOUT_UNCONFIRMED
                else -> BridgeLogEvent.SDK_TIMEOUT
            }
        )
        unconfirmedCleanupDeferred = !confirmed
        prefs(appContext).edit()
            .putString("state", if (confirmed) "submitted" else "unconfirmed")
            .putString("state_package", target.spec.packageName)
            .putString("completed_operation", nonce)
            .apply()
        main.post {
            listener.onSubmitted(capturedGameId, confirmed, seed.usedSaf, callbackReason)
        }
        return true
    }

    private fun backgroundRestrictionHint(): String {
        // Power-save state is observable without collecting any user data.
        // An HTTP timeout alone does not prove that Android froze the app.
        val powerSave = runCatching {
            (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
        }.getOrDefault(false)
        val state = if (powerSave) {
            "检测到系统省电模式已开启。"
        } else {
            "系统可能限制了助手后台执行，或游戏网络桥暂时无响应。"
        }
        return "${state}请关闭省电模式，检查系统设置中的本助手「电池 / 后台运行」权限，必要时改为不限制后重试。"
    }

    private fun fail(message: String, reason: FailureReason = FailureReason.OTHER) {
        if (!resultDelivered.compareAndSet(false, true)) return
        BridgeDiagnosticLog.record(appContext, target.spec.packageName, BridgeLogEvent.REQUEST_FAILED)
        prefs(appContext).edit()
            .putString("state", "failed")
            .putString("state_package", target.spec.packageName)
            .putString("last_error", message)
            .remove("completed_operation")
            .apply()
        // Never retry automatically after a write or load dispatch.
        // Only a pre-check failure can offer a bounded user-return continuation.
        // In-flight or completed preparation results may be uncertain: never replay them.
        val reportedReason = if (!accountCheckPassed.get() && !preparationStarted.get() &&
            preparedSeed == null && !loadDispatched.get()) reason else FailureReason.OTHER
        main.post { listener.onFailed(message, reportedReason) }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { server.close() }
            val cleanupUri = preparedSeed?.cleanupUri?.toString()
            if (cleanupUri != null) {
                if (!unconfirmedCleanupDeferred) {
                    SeedStorage.deleteAsync(appContext, cleanupUri)
                }
                // Missing SDK callback is not a completed import. Keep the bounded
                // 45-second cleanup scheduled in getOrWriteSeed() instead of
                // deleting the seed 5 seconds after a provisional /submitted.
                // This avoids a race with games that read the file asynchronously.
            }
        }
    }

    companion object {
        private const val PREFS = "netease_mpay_bridge"

        fun prefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun cleanup(context: Context) {
            val appCtx = context.applicationContext
            Thread({ SeedStorage.cleanup(appCtx) }, "NeteaseSeedBootCleanup").apply {
                isDaemon = true
                start()
            }
        }

        private fun reply(socket: Socket, status: Int, type: String, text: String) {
            val body = text.toByteArray(StandardCharsets.UTF_8)
            val statusText = if (status == 200) "OK" else "Unavailable"
            val header = "HTTP/1.1 $status $statusText\r\n" +
                "Content-Type: $type\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n" +
                "Content-Security-Policy: default-src 'none';connect-src 'self';script-src 'unsafe-inline';style-src 'unsafe-inline'\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(body)
            out.flush()
        }
    }
}

/**
 * Bounded, local-only diagnostic events. Never writes UID, login tokens, payloads,
 * arbitrary SDK error messages or native response objects to the event history.
 */
internal enum class BridgeLogEvent(val label: String) {
    PREPARE_TAPPED("开始准备 iOS 登录"),
    TRANSPORT_SAF("准备方式：SAF 共享目录"),
    TRANSPORT_CACHE("准备方式：标准缓存"),
    PLACEHOLDER_ON("兼容设置：非空占位已开启"),
    PLACEHOLDER_OFF("兼容设置：非空占位已关闭"),
    LEGACY_REMEMBER_ON("旧版组件记住标记：开启（is_remember=true）"),
    LEGACY_REMEMBER_OFF("旧版组件记住标记：关闭（省略 is_remember）"),
    OVERLAY_CONFIRMED("在游戏悬浮窗点击确定（游戏通常仍在前台）"),
    ASSISTANT_CONFIRMED("返回助手弹窗点击确定（游戏可能进入后台）"),
    GAME_REOPENED_BEFORE_BRIDGE("无浮窗确认后重新切回游戏，再执行桥接"),
    GAME_LAUNCH_SENT("已向系统发出打开目标游戏请求"),
    OVERLAY_DISPLAYED("游戏悬浮窗已显示"),
    OVERLAY_FALLBACK("没有游戏悬浮窗，使用返回助手确认流程"),
    BRIDGE_INTENT_ATTEMPTED("尝试启动游戏网页桥容器"),
    BRIDGE_INTENT_DISPATCHED("系统已接受网页桥启动请求（非已打开证明）"),
    BRIDGE_INTENT_REJECTED("系统拒绝启动网页桥容器"),
    SESSION_STARTED("桥接会话已启动"),
    PAGE_OPENED("游戏桥接页已打开"),
    CONTEXT_RECEIVED("收到账号上下文（不保存内容）"),
    ACCOUNT_CHECK_PASSED("写入前游戏账号检查通过"),
    ACCOUNT_CHECK_FAILED("写入前游戏账号检查失败，未继续写入"),
    SAF_VERIFIED("临时文件写入完成且 SAF 读回一致"),
    CACHE_WRITTEN("缓存临时文件写入完成"),
    LOAD_REQUEST_READY("已生成 SDK 加载请求"),
    LOAD_DISPATCHED("网页桥调用已发出（非 SDK 成功证明）"),
    SDK_CALLBACK_RECEIVED("收到 SDK 回调（内容未记录）"),
    SDK_CONFIRMED("SDK 返回成功码，游戏角色需另行核对"),
    SDK_UNKNOWN_CALLBACK("SDK 回调无法识别，结果未知"),
    SDK_TIMEOUT("30 秒未得到 SDK 确认"),
    HOST_TIMEOUT_UNCONFIRMED("会话超时：已写入且发出 SDK 请求，结果待核对"),
    USER_LEFT_EARLY("提前返回游戏，无法确认 SDK 结果"),
    SDK_READ_FAILED("SDK 报告无法读取准备文件"),
    SDK_REJECTED("SDK 拒绝或报告登录格式无效"),
    LOAD_NOT_DISPATCHED("网页桥未能调用 SDK 加载方法"),
    NO_ACCOUNT("未读取到已登录账号"),
    STORAGE_ERROR("目录授权或文件写入失败"),
    BRIDGE_NOT_READY("游戏网页桥未就绪"),
    HELPER_CHECK_TIMEOUT("游戏账号检查期间助手通信超时（可能受后台限制）"),
    HELPER_PREPARE_TIMEOUT("iOS 文件准备期间助手通信超时（可能受后台限制）"),
    REQUEST_FAILED("本次准备未完成")
}

internal object BridgeDiagnosticLog {
    private const val MAX_ENTRIES = 60
    private const val MAX_TEXT_LENGTH = 12_000

    @Synchronized
    fun record(context: Context, packageName: String, event: BridgeLogEvent) {
        if (!BridgeProtocol.isValidPackageName(packageName)) return
        val prefs = MpayBridgeSession.prefs(context)
        val key = "bridge_log_$packageName"
        val old = prefs.getString(key, "").orEmpty().lineSequence()
            .filter { it.isNotBlank() }.takeLastSafe(MAX_ENTRIES - 1)
        val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val updated = (old + "$time  ${event.label}").takeLast(MAX_ENTRIES)
        prefs.edit().putString(key, updated.joinToString("\n").takeLast(MAX_TEXT_LENGTH)).apply()
    }

    @Synchronized
    fun entries(context: Context, packageName: String): List<String> {
        if (!BridgeProtocol.isValidPackageName(packageName)) return emptyList()
        return MpayBridgeSession.prefs(context)
            .getString("bridge_log_$packageName", "").orEmpty()
            .lineSequence().filter { it.isNotBlank() }.take(MAX_ENTRIES).toList()
    }

    @Synchronized
    fun clear(context: Context, packageName: String) {
        if (!BridgeProtocol.isValidPackageName(packageName)) return
        MpayBridgeSession.prefs(context).edit().remove("bridge_log_$packageName").apply()
    }

    private fun Sequence<String>.takeLastSafe(limit: Int): List<String> =
        toList().takeLast(limit)
}
