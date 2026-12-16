package com.snsnsk.neteaseios

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import java.util.UUID
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.snsnsk.neteaseios.bridge.BridgeDiagnosticLog
import com.snsnsk.neteaseios.bridge.BridgeLogEvent
import com.snsnsk.neteaseios.bridge.BridgeProtocol
import com.snsnsk.neteaseios.bridge.DirectoryAccessRequired
import com.snsnsk.neteaseios.bridge.GameSpec
import com.snsnsk.neteaseios.bridge.GameTransportDetection
import com.snsnsk.neteaseios.bridge.GameTarget
import com.snsnsk.neteaseios.bridge.InstalledGame
import com.snsnsk.neteaseios.bridge.MpayBridgeSession
import com.snsnsk.neteaseios.bridge.SeedStorage
import com.snsnsk.neteaseios.bridge.SeedStorageException
import com.snsnsk.neteaseios.bridge.SeedTransportMode
import com.snsnsk.neteaseios.ui.BridgeScreen
import com.snsnsk.neteaseios.ui.BridgeUiState
import com.snsnsk.neteaseios.ui.StatusTone
import com.snsnsk.neteaseios.ui.theme.NeteaseiosTheme

/** Generic NetEase MPay iOS account login helper; uses the target game's own login UI. */
class MainActivity : ComponentActivity() {

    private var uiState by mutableStateOf(BridgeUiState())
    private val history by lazy { PreparationHistory(MpayBridgeSession.prefs(this)) }
    private var activeAttempt: String? = null
    private var session: MpayBridgeSession? = null
    private var directorySpec: GameSpec? = null
    private var directoryContinuation: LoginRecovery? = null
    private var directoryAllowsLoginRecovery = false

    // A bounded continuation of an explicit user request, never a login proof.
    // Keep only installation/settings metadata, not account data.
    private data class LoginRecovery(
        val pkg: String,
        val build: Long,
        val mode: SeedTransportMode,
        val automatic: Boolean,
        val nonEmpty: Boolean,
        val remember: Boolean,
        val startedAt: Long,
        val paused: Boolean = false,
        val needsInitialization: Boolean = false
    )

    private var loginRecovery: LoginRecovery? = null
    private var loginExpiryJob: Job? = null

    // Launch-and-return signal, not privileged cross-app process monitoring.
    // Returning from a game is only a hint; the MPay gameContextInfo check
    // independently gates every write.
    private var pendingGameVisitPackage: String? = null
    private var pendingGameVisitForPrepare: Boolean = false
    private var pendingPrepareMode: SeedTransportMode? = null
    private var pendingGameVisitPaused: Boolean = false
    private var lastReturnedGamePackage: String? = null
    private var lastReturnedGameTimeMs: Long = 0L
    private var gameReadyOverlay: GameReadyOverlay? = null
    private var pendingOverlayPermissionPackage: String? = null
    private var launchGameAfterOverlaySettings: GameSpec? = null

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val expected = pendingOverlayPermissionPackage
            pendingOverlayPermissionPackage = null
            val game = uiState.currentGame
            if (expected != null && game?.spec?.packageName == expected && !uiState.busy) {
                // Activity-result delivery can precede onResume. Wait until the
                // helper is resumed before opening the game and showing overlay.
                launchGameAfterOverlaySettings = game.spec
            }
        }

    private val directoryPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val spec = directorySpec
            val continuation = directoryContinuation
            val allowLoginRecovery = directoryAllowsLoginRecovery
            directorySpec = null
            directoryContinuation = null
            directoryAllowsLoginRecovery = false

            val uri = result.data?.data
            if (spec == null || result.resultCode != RESULT_OK || uri == null) {
                if (continuation != null) {
                    complete("未授权目录，本次准备已取消。", StatusTone.Warning, result = "cancelled")
                } else {
                    complete("已取消目录授权。", StatusTone.Neutral)
                }
            } else {
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            SeedStorage.saveDirectoryGrant(
                                context = this@MainActivity,
                                packageName = spec.packageName,
                                uri = uri,
                                flags = result.data?.flags ?: 0
                            )
                        }
                        // The picker callback may arrive before the Activity resumes.
                        lifecycle.withResumed {
                            uiState.currentGame?.let {
                                uiState = uiState.copy(currentGame = GameTarget.inspect(this@MainActivity, it.spec, loadIcon = true))
                            }
                            refreshFromPrefs(updateStatusMessage = false)
                            if (continuation != null && loginRecoveryMatches(continuation)) {
                                complete("目录授权已完成，继续准备。", StatusTone.Neutral, result = "cancelled")
                                requestPrepareIosLogin(allowLoginRecovery = allowLoginRecovery, allowDirectoryRecovery = false)
                            } else if (continuation != null) {
                                complete("目录已授权，但原任务已超时或配置已变化，请重新开始准备。", StatusTone.Warning, result = "cancelled")
                            } else {
                                complete("「${spec.displayName}」目录已授权，可以开始准备。", StatusTone.Neutral, result = "cancelled")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = if (e is SeedStorageException) {
                            e.message.orEmpty().ifBlank { "目录授权失败，请重试。" }
                        } else {
                            "目录授权失败，请重试。"
                        }
                        complete(msg, StatusTone.Warning)
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        MpayBridgeSession.cleanup(this)
        history.migratePreviousResult()
        val savedGame = loadSavedGameSpec()?.let { GameTarget.inspect(this, it, loadIcon = true) }

        if (history.recentPackages().isEmpty()) savedGame?.let { history.rememberPackage(it.spec.packageName) }
        uiState = uiState.copy(currentGame = savedGame, recentPackages = history.recentPackages())
        savedInstanceState?.getString("directory_package")?.let { pkg ->
            if (BridgeProtocol.isValidPackageName(pkg)) {
                activeAttempt = savedInstanceState.getString("directory_attempt")
                directorySpec = GameSpec(pkg, savedInstanceState.getString("directory_name") ?: pkg)
                directoryContinuation = readRecovery(savedInstanceState.getBundle("directory_continuation"))
                    ?.takeIf { it.pkg == pkg }
                directoryAllowsLoginRecovery = savedInstanceState.getBoolean("directory_allows_login_recovery", false)
                uiState = uiState.copy(busy = true)
            }
        }
        pendingPrepareMode = savedInstanceState?.getString("pending_prepare_mode")?.let { saved ->
            SeedTransportMode.entries.firstOrNull { it.prefValue == saved }
        }
        savedInstanceState?.getString("pending_game_visit_package")
            ?.takeIf(BridgeProtocol::isValidPackageName)?.let {
                pendingGameVisitPackage = it
                pendingGameVisitForPrepare =
                    savedInstanceState?.getBoolean("pending_game_visit_for_prepare", false) == true
                pendingGameVisitPaused =
                    savedInstanceState?.getBoolean("pending_game_visit_paused", false) == true
            }
        refreshFromPrefs(updateStatusMessage = true)
        restoreLoginRecovery(savedInstanceState?.getBundle("login_recovery"))
        loadInstalledAppsAsync()

        setContent {
            NeteaseiosTheme {
                BridgeScreen(
                    state = uiState,
                    onOpenGame = ::openTargetGame,
                    onSelectInstalledGame = ::selectInstalledGame,
                    onRefreshApps = ::loadInstalledAppsAsync,
                    onSelectTransportMode = ::selectTransportMode,
                    onSaveCompatibility = ::saveCompatibility,
                    onRevokeSafDirectory = ::revokeCurrentGameDirectory,
                    onPrepareIosLogin = { requestPrepareIosLogin() },
                    onPrepareWithConfirmation = { requestPrepareIosLogin(withGameConfirmation = true) },
                    onGameReadyContinue = ::confirmGameReadyAndPrepare,
                    onGameReadyCancel = ::cancelGameReadyPrompt,
                    onOverlayPermissionRequest = ::requestOverlayPermission,
                    onOverlayPermissionSkip = ::skipOverlayPermission,
                    onRefreshDiagnosticLog = ::refreshDiagnosticLog,
                    onClearDiagnosticLog = ::clearDiagnosticLog
                )
            }
        }
    }

    override fun onPause() {
        if (pendingGameVisitPackage != null) {
            pendingGameVisitPaused = true
        }
        super.onPause()
    }

    override fun onStop() {
        // A transient dialog or rotation is not a completed game visit.
        if (!isChangingConfigurations) loginRecovery = loginRecovery?.copy(paused = true)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Do not purge pending seed files on every return to the assistant.
        // A callback-less MPay import may still be reading asynchronously;
        // the bridge schedules bounded cleanup and onCreate handles leftovers.
        val current = uiState.currentGame
        if (current != null) {
            uiState = uiState.copy(
                currentGame = GameTarget.inspect(this, current.spec, loadIcon = true)
            )
        }
        refreshFromPrefs(updateStatusMessage = !uiState.busy && !uiState.waitingForLogin)

        // If the user switched back to the helper instead of using the game
        // overlay, remove it and fall back to the in-app confirmation dialog.
        if (gameReadyOverlay != null) {
            gameReadyOverlay?.dismiss()
            gameReadyOverlay = null
        }

        val returningPackage = pendingGameVisitPackage
        if (returningPackage != null && pendingGameVisitPaused) {
            val shouldPrepare = pendingGameVisitForPrepare
            pendingGameVisitPackage = null
            pendingGameVisitPaused = false
            pendingGameVisitForPrepare = false
            if (uiState.currentGame?.spec?.packageName == returningPackage) {
                lastReturnedGamePackage = returningPackage
                lastReturnedGameTimeMs = SystemClock.elapsedRealtime()
                if (shouldPrepare) {
                    uiState = uiState.copy(gameReadyConfirmation = true)
                    showMessage("请确认已进入游戏，再继续检测账号。", StatusTone.Neutral)
                }
            }
        }
        lifecycleScope.launch {
            lifecycle.withResumed { resumeLoginRecovery() }
        }
        launchGameAfterOverlaySettings?.let { next ->
            launchGameAfterOverlaySettings = null
            window.decorView.post {
                if (!isFinishing && !isDestroyed &&
                    uiState.currentGame?.spec?.packageName == next.packageName && !uiState.busy) {
                    launchGameForVisit(next, forPrepare = true)
                }
            }
        }
    }

    override fun onDestroy() {
        gameReadyOverlay?.dismiss()
        gameReadyOverlay = null
        session?.close()
        session = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        directorySpec?.let {
            outState.putString("directory_attempt", activeAttempt)
            outState.putString("directory_package", it.packageName)
            outState.putString("directory_name", it.displayName)
            directoryContinuation?.let { task ->
                outState.putBundle("directory_continuation", recoveryBundle(task))
            }
            outState.putBoolean("directory_allows_login_recovery", directoryAllowsLoginRecovery)
        }
        pendingPrepareMode?.let { outState.putString("pending_prepare_mode", it.prefValue) }
        pendingGameVisitPackage?.let {
            outState.putString("pending_game_visit_package", it)
            outState.putBoolean("pending_game_visit_for_prepare", pendingGameVisitForPrepare)
            outState.putBoolean("pending_game_visit_paused", pendingGameVisitPaused)
        }
        loginRecovery?.let { outState.putBundle("login_recovery", recoveryBundle(it)) }
        super.onSaveInstanceState(outState)
    }

    private fun loadInstalledAppsAsync() {
        if (uiState.loadingApps) return
        uiState = uiState.copy(loadingApps = true)
        lifecycleScope.launch {
            val apps = withContext(Dispatchers.IO) {
                GameTarget.listInstalledLauncherApps(this@MainActivity)
            }
            uiState = uiState.copy(
                installedApps = apps,
                confirmedPackages = history.confirmedPackages(apps),
                loadingApps = false
            )
        }
    }

    private fun selectInstalledGame(game: InstalledGame) {
        if (uiState.busy) return
        cancelLoginRecovery()
        pendingGameVisitPackage = null
        pendingGameVisitPaused = false
        pendingGameVisitForPrepare = false
        lastReturnedGamePackage = null
        gameReadyOverlay?.dismiss()
        gameReadyOverlay = null
        val withIcon = GameTarget.inspect(this, game.spec, loadIcon = true)
        history.rememberPackage(withIcon.spec.packageName)
        persistSelectedSpec(withIcon.spec)
        uiState = uiState.copy(
            currentGame = withIcon,
            recentPackages = history.recentPackages(),
            gameReadyConfirmation = false
        )
        refreshFromPrefs(updateStatusMessage = true)
    }

    private fun selectTransportMode(mode: SeedTransportMode?) {
        if (uiState.busy || uiState.gameReadyConfirmation) return
        cancelLoginRecovery()
        val pkg = uiState.currentGame?.spec?.packageName ?: return
        SeedStorage.setTransportMode(this, pkg, mode)
        refreshFromPrefs(updateStatusMessage = true)
    }

    /**
     * Save only the changed preference; an explicit preparation action is still required.
     * Never mutate or delete existing game account records.
     */
    private fun saveCompatibility(nonEmptyToken: Boolean?, rememberAccount: Boolean?) {
        if (uiState.busy || uiState.gameReadyConfirmation) return
        cancelLoginRecovery()
        val game = uiState.currentGame ?: run {
            showMessage("请先选择目标网易游戏。", StatusTone.Warning)
            return
        }
        if (!game.installed) {
            showMessage("目标游戏未安装，无法应用兼容性设置。", StatusTone.Warning)
            return
        }
        val pkg = game.spec.packageName
        val nextNonEmptyToken = nonEmptyToken ?: uiState.nonEmptyToken
        val nextRememberAccount = rememberAccount ?: uiState.rememberAccount
        if (nextNonEmptyToken == uiState.nonEmptyToken &&
            nextRememberAccount == uiState.rememberAccount) return

        if (nonEmptyToken != null) SeedStorage.setNonEmptyTokenEnabled(this, pkg, nextNonEmptyToken)
        if (rememberAccount != null) SeedStorage.setRememberAccountEnabled(this, pkg, nextRememberAccount)
        uiState = uiState.copy(
            nonEmptyToken = nextNonEmptyToken,
            rememberAccount = nextRememberAccount
        )
    }

    private fun revokeCurrentGameDirectory() {
        if (uiState.busy) return
        cancelLoginRecovery()
        val spec = uiState.currentGame?.spec ?: return
        if (uiState.transportMode != SeedTransportMode.SAF_MEDIA) return

        try {
            SeedStorage.revokeDirectoryGrant(this, spec.packageName)
            refreshFromPrefs(updateStatusMessage = false)
            showMessage("已取消「${spec.displayName}」的目录授权，需要使用共享目录时请重新授权。", StatusTone.Neutral)
        } catch (e: SeedStorageException) {
            showMessage(e.message ?: "取消目录授权失败，请重试。", StatusTone.Error)
        } catch (_: Exception) {
            showMessage("取消目录授权失败，请重试。", StatusTone.Error)
        }
    }

    private fun launchDirectoryPicker(spec: GameSpec, allowLoginRecovery: Boolean) {
        if (isFinishing || isDestroyed) return
        val task = snapshotRecovery() ?: run {
            complete("无法确认当前游戏版本，请重新选择游戏。", StatusTone.Warning, result = "cancelled")
            return
        }
        if (task.pkg != spec.packageName || task.mode != SeedTransportMode.SAF_MEDIA) {
            complete("游戏或准备方式已变化，请重新开始。", StatusTone.Warning, result = "cancelled")
            return
        }
        session?.close()
        session = null
        directorySpec = spec
        directoryContinuation = task
        directoryAllowsLoginRecovery = allowLoginRecovery
        uiState = uiState.copy(busy = true)
        showMessage("请选择内部存储 Android/media（或 ${spec.packageName}）目录。", StatusTone.Warning)
        try {
            directoryPicker.launch(SeedStorage.directoryIntent())
        } catch (_: Exception) {
            directorySpec = null
            directoryContinuation = null
            directoryAllowsLoginRecovery = false
            complete("系统目录选择器不可用。", StatusTone.Error)
        }
    }

    private fun loadSavedGameSpec(): GameSpec? {
        val p = MpayBridgeSession.prefs(this)
        val pkg = p.getString("selected_package", null)
            ?.takeIf { BridgeProtocol.isValidPackageName(it) }
            ?: return null
        val name = p.getString("selected_name", pkg) ?: pkg
        return GameSpec(
            packageName = pkg,
            displayName = name
        )
    }

    private fun persistSelectedSpec(spec: GameSpec) {
        MpayBridgeSession.prefs(this).edit()
            .putString("selected_package", spec.packageName)
            .putString("selected_name", spec.displayName)
            .apply()
    }

    private fun openTargetGame() {
        val game = uiState.currentGame ?: return
        launchGameForVisit(game.spec, forPrepare = false)
    }

    /**
     * Default: begin preparation from the foreground helper after the user's
     * explicit tap. The existing native account preflight remains mandatory.
     * The legacy launch-and-confirm path is available only as an opt-in fallback.
     */
    private fun requestPrepareIosLogin(
        withGameConfirmation: Boolean = false,
        allowLoginRecovery: Boolean = true,
        allowDirectoryRecovery: Boolean = true
    ) {
        if (uiState.busy || uiState.gameReadyConfirmation) return
        if (loginRecovery != null) {
            if (!withGameConfirmation) cancelLoginRecovery()
            return
        }
        val game = uiState.currentGame ?: run {
            showMessage("请先选择目标游戏。", StatusTone.Warning)
            return
        }
        if (!game.installed) {
            showMessage("游戏未安装，请先安装或重新选择。", StatusTone.Warning)
            return
        }
        val modeBeforeCheck = uiState.transportMode
        uiState = uiState.copy(currentGame = GameTarget.inspect(this, game.spec, loadIcon = true))
        refreshFromPrefs(updateStatusMessage = false)
        if (uiState.currentGame?.installed != true) {
            showMessage("目标游戏已卸载，请重新选择游戏。", StatusTone.Warning)
            return
        }
        if (!checkTransportSelection(requireDirectory = withGameConfirmation)) return
        if (uiState.transportMode != modeBeforeCheck) {
            showMessage("游戏接口状态已变化，请确认新的准备方式后重试。", StatusTone.Warning)
            return
        }
        if (!withGameConfirmation && uiState.transportMode == SeedTransportMode.SAF_MEDIA && !uiState.safAuthorized) {
            if (allowDirectoryRecovery) launchDirectoryPicker(game.spec, allowLoginRecovery = allowLoginRecovery)
            else showMessage("目录授权仍不可用，请检查目录后重新开始。", StatusTone.Warning)
            return
        }
        if (!withGameConfirmation) {
            // Start from the foreground; do not force a separate game visit.
            // Returning from a game is not proof of account readiness.
            pendingPrepareMode = null
            beginPrepare(allowLoginRecovery = allowLoginRecovery, allowDirectoryRecovery = allowDirectoryRecovery)
            return
        }

        // Explicit compatibility retry only; no automatic retry or permission request.
        if (!Settings.canDrawOverlays(this)) {
            uiState = uiState.copy(overlayPermissionExplanation = true)
        } else {
            launchGameForVisit(game.spec, forPrepare = true)
        }
    }

    private fun checkTransportSelection(requireDirectory: Boolean = true): Boolean {
        if (uiState.transportDetection.bridgeBlocked) {
            showMessage(uiState.transportDetection.summary + "，当前版本可能不支持。", StatusTone.Warning)
            return false
        }
        if (uiState.automaticTransport && uiState.transportDetection.recommendedMode == null) {
            showMessage(uiState.transportDetection.summary + "，请手动确认准备方式。", StatusTone.Warning)
            return false
        }
        if (requireDirectory && uiState.transportMode == SeedTransportMode.SAF_MEDIA && !uiState.safAuthorized) {
            showMessage("请先授权 Android/media 目录。", StatusTone.Warning)
            return false
        }
        return true
    }

    private fun launchGameForVisit(spec: GameSpec, forPrepare: Boolean) {
        if (uiState.busy) return
        if (forPrepare && !checkTransportSelection()) return
        pendingPrepareMode = if (forPrepare) uiState.transportMode else null
        pendingGameVisitPackage = spec.packageName
        pendingGameVisitForPrepare = forPrepare
        pendingGameVisitPaused = false
        uiState = uiState.copy(gameReadyConfirmation = false)
        if (forPrepare) {
            showMessage("进入游戏看到欢迎提示后，返回助手继续。", StatusTone.Neutral)
        }
        val opened = runCatching {
            GameTarget.open(this, spec.packageName)
        }.getOrDefault(false)
        if (!opened) {
            pendingGameVisitPackage = null
            pendingGameVisitForPrepare = false
            showMessage("无法打开「${spec.displayName}」，请手动启动游戏。", StatusTone.Warning)
            return
        }
        if (forPrepare) {
            BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.GAME_LAUNCH_SENT)
        }
        if (forPrepare && Settings.canDrawOverlays(this)) {
            val overlay = GameReadyOverlay(
                activity = this,
                onConfirm = { confirmFromGameOverlay(spec.packageName) },
                onCancel = { cancelFromGameOverlay() }
            )
            if (overlay.show()) {
                gameReadyOverlay = overlay
                BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.OVERLAY_DISPLAYED)
            } else {
                BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.OVERLAY_FALLBACK)
            }
            // On a device that suppresses overlays for this game, the existing
            // return-to-assistant dialog stays available as a fallback.
        } else if (forPrepare) {
            BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.OVERLAY_FALLBACK)
        }
    }

    private fun confirmFromGameOverlay(packageName: String) {
        if (uiState.busy || uiState.currentGame?.spec?.packageName != packageName) return
        // The overlay keeps itself visible briefly while the game-webview bridge
        // launches, then removes itself automatically.
        gameReadyOverlay = null
        pendingGameVisitPackage = null
        pendingGameVisitForPrepare = false
        pendingGameVisitPaused = false
        lastReturnedGamePackage = packageName
        lastReturnedGameTimeMs = SystemClock.elapsedRealtime()
        BridgeDiagnosticLog.record(this, packageName, BridgeLogEvent.OVERLAY_CONFIRMED)
        beginPrepare()
    }

    private fun cancelFromGameOverlay() {
        gameReadyOverlay = null
        pendingGameVisitPackage = null
        pendingGameVisitForPrepare = false
        pendingGameVisitPaused = false
        uiState = uiState.copy(gameReadyConfirmation = false)
        showMessage("已取消准备。", StatusTone.Neutral)
    }

    private fun requestOverlayPermission() {
        val game = uiState.currentGame ?: return
        uiState = uiState.copy(overlayPermissionExplanation = false)
        MpayBridgeSession.prefs(this).edit().putBoolean("game_overlay_prompted", true).apply()
        if (Settings.canDrawOverlays(this)) {
            launchGameForVisit(game.spec, forPrepare = true)
            return
        }
        pendingOverlayPermissionPackage = game.spec.packageName
        try {
            overlayPermissionLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            pendingOverlayPermissionPackage = null
            launchGameForVisit(game.spec, forPrepare = true)
        }
    }

    private fun skipOverlayPermission() {
        uiState = uiState.copy(overlayPermissionExplanation = false)
        MpayBridgeSession.prefs(this).edit().putBoolean("game_overlay_prompted", true).apply()
        val spec = uiState.currentGame?.spec ?: return
        launchGameForVisit(spec, forPrepare = true)
    }

    private fun confirmGameReadyAndPrepare() {
        if (!uiState.gameReadyConfirmation || uiState.busy) return
        val spec = uiState.currentGame?.spec ?: return
        uiState = uiState.copy(gameReadyConfirmation = false)
        BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.ASSISTANT_CONFIRMED)
        // Prepare the local bridge while the assistant is still foreground.
        // The previous implementation posted the entire preparation task to
        // decorView *after* opening the game; Android could defer that view
        // callback for tens of seconds once the assistant was backgrounded.
        // Only after the bridge is ready do we resume the game, then start
        // the same native game WebView bridge used by the overlay path.
        Toast.makeText(this, "已确认，正在切回游戏并启动桥接…", Toast.LENGTH_LONG).show()
        beginPrepare(reopenGameBeforeBridge = true)
    }

    private fun cancelGameReadyPrompt() {
        pendingPrepareMode = null
        uiState = uiState.copy(gameReadyConfirmation = false, overlayPermissionExplanation = false)
        lastReturnedGamePackage = null
        lastReturnedGameTimeMs = 0L
        showMessage("已取消准备，可重新开始。", StatusTone.Neutral)
    }

    private companion object {
        // A soft workflow convenience hint, never a proof that a game is running.
        const val RECENT_GAME_RETURN_MS = 3 * 60 * 1000L
        const val LOGIN_RECOVERY_MS = 10 * 60 * 1000L
    }

    private fun loginRecoveryMatches(task: LoginRecovery): Boolean {
        val game = uiState.currentGame ?: return false
        val age = SystemClock.elapsedRealtime() - task.startedAt
        return age in 0L..LOGIN_RECOVERY_MS &&
            game.installed && task.build > 0L &&
            game.spec.packageName == task.pkg && game.lastUpdateTime == task.build &&
            uiState.transportMode == task.mode && uiState.automaticTransport == task.automatic &&
            uiState.nonEmptyToken == task.nonEmpty && uiState.rememberAccount == task.remember &&
            !uiState.transportDetection.bridgeBlocked &&
            (!uiState.automaticTransport || uiState.transportDetection.recommendedMode != null) &&
            (task.mode != SeedTransportMode.SAF_MEDIA || uiState.safAuthorized)
    }

    private fun snapshotRecovery(): LoginRecovery? {
        val game = uiState.currentGame ?: return null
        if (!game.installed || game.lastUpdateTime <= 0L) return null
        return LoginRecovery(
            game.spec.packageName, game.lastUpdateTime, uiState.transportMode, uiState.automaticTransport,
            uiState.nonEmptyToken, uiState.rememberAccount, SystemClock.elapsedRealtime()
        )
    }

    private fun recoveryBundle(task: LoginRecovery) = Bundle().apply {
        putString("pkg", task.pkg)
        putLong("build", task.build)
        putString("mode", task.mode.prefValue)
        putBoolean("automatic", task.automatic)
        putBoolean("non_empty", task.nonEmpty)
        putBoolean("remember", task.remember)
        putLong("started_at", task.startedAt)
        putBoolean("paused", task.paused)
        putBoolean("needs_initialization", task.needsInitialization)
    }

    private fun readRecovery(saved: Bundle?): LoginRecovery? {
        if (saved == null) return null
        val pkg = saved.getString("pkg") ?: return null
        val mode = SeedTransportMode.entries.firstOrNull { it.prefValue == saved.getString("mode") } ?: return null
        return LoginRecovery(
            pkg, saved.getLong("build"), mode, saved.getBoolean("automatic"),
            saved.getBoolean("non_empty"), saved.getBoolean("remember"),
            saved.getLong("started_at"), saved.getBoolean("paused"),
            saved.getBoolean("needs_initialization")
        )
    }

    private fun showLoginRecovery(task: LoginRecovery) {
        loginRecovery = task
        uiState = uiState.copy(waitingForLogin = true, submittedCurrent = false, unconfirmedCurrent = false)
        val message = if (task.needsInitialization)
            "游戏暂未就绪，请进入游戏主页，再返回助手自动检查一次。"
        else "请在游戏内正常登录，完成后返回助手自动继续。"
        showMessage(message, StatusTone.Warning)
        loginExpiryJob?.cancel()
        loginExpiryJob = lifecycleScope.launch {
            val remaining = LOGIN_RECOVERY_MS - (SystemClock.elapsedRealtime() - task.startedAt)
            delay(remaining.coerceAtLeast(0L) + 1L)
            if (loginRecovery != null) {
                clearLoginRecovery()
                showMessage("等待已超时，请重新开始准备。", StatusTone.Warning)
            }
        }
    }

    private fun restoreLoginRecovery(saved: Bundle?) {
        if (uiState.busy) return
        val task = readRecovery(saved) ?: return
        if (loginRecoveryMatches(task)) showLoginRecovery(task)
        else showMessage("等待已超时或游戏配置已变化，请重新开始准备。", StatusTone.Warning)
    }

    private fun clearLoginRecovery() {
        loginExpiryJob?.cancel()
        loginExpiryJob = null
        loginRecovery = null
        uiState = uiState.copy(waitingForLogin = false)
    }

    private fun cancelLoginRecovery() {
        if (loginRecovery == null) return
        clearLoginRecovery()
        showMessage("已取消等待，可重新开始准备。", StatusTone.Neutral)
    }

    private fun waitForGameLogin(task: LoginRecovery, spec: GameSpec) {
        if (!loginRecoveryMatches(task)) return
        val foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        showLoginRecovery(task.copy(paused = !foreground))
        // The existing game bridge already offers Return to game. Do not launch
        // an Activity from the background or assume the user has logged in.
        if (foreground) {
            val opened = runCatching { GameTarget.open(this, spec.packageName) }.getOrDefault(false)
            if (!opened) {
                showMessage(
                    if (task.needsInitialization) "请手动打开游戏进入主页，再返回助手自动检查一次。"
                    else "请手动打开游戏登录，完成后返回助手自动继续。",
                    StatusTone.Warning
                )
            }
        }
    }

    private fun resumeLoginRecovery() {
        val task = loginRecovery ?: return
        if (!loginRecoveryMatches(task)) {
            cancelLoginRecovery()
            showMessage("等待已超时或游戏配置已变化，请重新开始准备。", StatusTone.Warning)
            return
        }
        if (!task.paused || uiState.busy) return
        // Consume before starting. Only one retry is allowed per explicit tap;
        // a fresh native preflight is still required before any file is written.
        clearLoginRecovery()
        beginPrepare(allowLoginRecovery = false, allowDirectoryRecovery = false)
    }

    private fun beginPrepare(
        reopenGameBeforeBridge: Boolean = false,
        allowLoginRecovery: Boolean = false,
        allowDirectoryRecovery: Boolean = true
    ) {
        if (uiState.busy) return
        val game = uiState.currentGame ?: return
        val modeBeforeCheck = pendingPrepareMode ?: uiState.transportMode
        pendingPrepareMode = null
        refreshFromPrefs(updateStatusMessage = false)
        if (!checkTransportSelection()) return
        if (uiState.transportMode != modeBeforeCheck) {
            showMessage("游戏接口状态已变化，请返回助手确认新的准备方式后重试。", StatusTone.Warning)
            return
        }
        val spec = game.spec
        BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.PREPARE_TAPPED)
        BridgeDiagnosticLog.record(
            this, spec.packageName,
            if (uiState.transportMode == SeedTransportMode.SAF_MEDIA)
                BridgeLogEvent.TRANSPORT_SAF else BridgeLogEvent.TRANSPORT_CACHE
        )
        BridgeDiagnosticLog.record(
            this, spec.packageName,
            if (uiState.nonEmptyToken) BridgeLogEvent.PLACEHOLDER_ON else BridgeLogEvent.PLACEHOLDER_OFF
        )
        BridgeDiagnosticLog.record(
            this, spec.packageName,
            if (uiState.rememberAccount) BridgeLogEvent.LEGACY_REMEMBER_ON
            else BridgeLogEvent.LEGACY_REMEMBER_OFF
        )
        val attempt = UUID.randomUUID().toString()
        activeAttempt = attempt
        history.begin(game, attempt)
        val selectedMode = uiState.transportMode
        val useNonEmptyToken = uiState.nonEmptyToken
        val useRememberAccount = uiState.rememberAccount
        val recovery = if (allowLoginRecovery) snapshotRecovery() else null
        uiState = uiState.copy(
            busy = true,
            submittedCurrent = false,
            unconfirmedCurrent = false,
            statusMessage = if (reopenGameBeforeBridge) {
                "正在准备桥接并切回「${spec.displayName}」…"
            } else {
                "正在检测「${spec.displayName}」游戏账号…"
            },
            statusTone = StatusTone.Neutral
        )

        Thread({
            try {
                val target = GameTarget.verify(this, spec)
                val next = MpayBridgeSession(
                    context = this,
                    target = target,
                    transportMode = selectedMode,
                    nonEmptyToken = useNonEmptyToken,
                    rememberAccount = useRememberAccount,
                    listener = object : MpayBridgeSession.Listener {
                        override fun onSubmitted(gameId: String, confirmed: Boolean, usedSaf: Boolean, callbackReason: String) {
                            if (!ownsAttempt(attempt)) return
                            val localWrite = if (usedSaf) {
                                "共享目录文件已写入且读回校验通过。"
                            } else {
                                "缓存临时文件已写入，未单独验证游戏端可读取。"
                            }
                            val modeNote = if (useNonEmptyToken) "本次使用兼容模式。" else ""
                            val status = when {
                                confirmed -> "游戏登录组件已接收。"
                                callbackReason == "manual_return" ->
                                    "在 SDK 返回结果前关闭了桥接页，无法确认游戏端是否接受。"
                                callbackReason == "unrecognized_callback" ->
                                    "收到未知格式的 SDK 回调，无法确认游戏端是否接受。"
                                callbackReason == "host_timeout" ->
                                    "桥接会话超时，但文件已写入且 SDK 加载请求已发出；结果仍待游戏内核对。"
                                else ->
                                    "等待 30 秒未收到可确认的 SDK 回调，不能判断最终登录平台。"
                            }
                            val outcome = if (confirmed) status else "请求已发送。$status"
                            val text = "${outcome}请返回游戏重新登录并核对区服和角色。$modeNote$localWrite"
                            complete(
                                result = if (confirmed) "submitted" else "unconfirmed",
                                text = text,
                                tone = if (confirmed) StatusTone.Success else StatusTone.Neutral
                            )
                        }

                        override fun onFailed(message: String, reason: MpayBridgeSession.FailureReason) {
                            if (!ownsAttempt(attempt)) return
                            complete(text = message, tone = StatusTone.Error)
                            if (recovery != null && reason != MpayBridgeSession.FailureReason.OTHER) {
                                waitForGameLogin(
                                    recovery.copy(
                                        startedAt = SystemClock.elapsedRealtime(),
                                        needsInitialization = reason != MpayBridgeSession.FailureReason.LOGIN_REQUIRED
                                    ),
                                    spec
                                )
                            }
                        }
                    }
                )
                runOnUiThread {
                    if (!ownsAttempt(attempt)) {
                        next.close()
                        return@runOnUiThread
                    }
                    session?.close()
                    session = next
                    refreshFromPrefs(updateStatusMessage = false)
                    if (reopenGameBeforeBridge) {
                        val opened = runCatching {
                            GameTarget.open(this, spec.packageName)
                        }.getOrDefault(false)
                        if (!opened) {
                            next.close()
                            complete(
                                "无法重新打开「${spec.displayName}」，本次未启动桥接。",
                                StatusTone.Error
                            )
                            return@runOnUiThread
                        }
                        BridgeDiagnosticLog.record(
                            this, spec.packageName, BridgeLogEvent.GAME_REOPENED_BEFORE_BRIDGE
                        )
                    }
                    next.start()
                }
            } catch (_: PackageManager.NameNotFoundException) {
                runOnUiThread {
                    if (ownsAttempt(attempt)) complete("未找到已安装的「${spec.displayName}」。", StatusTone.Error)
                }
            } catch (_: DirectoryAccessRequired) {
                BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.STORAGE_ERROR)
                runOnUiThread {
                    if (!ownsAttempt(attempt)) return@runOnUiThread
                    if (allowDirectoryRecovery) {
                        launchDirectoryPicker(spec, allowLoginRecovery = allowLoginRecovery)
                    } else {
                        complete("目录授权仍不可用，请检查目录后重新开始。", StatusTone.Warning)
                    }
                }
            } catch (e: SeedStorageException) {
                BridgeDiagnosticLog.record(this, spec.packageName, BridgeLogEvent.STORAGE_ERROR)
                runOnUiThread {
                    if (ownsAttempt(attempt)) complete(e.message ?: "准备文件通道不可用。", StatusTone.Error)
                }
            } catch (_: IllegalStateException) {
                runOnUiThread {
                    if (ownsAttempt(attempt)) complete("「${spec.displayName}」不支持此登录方式。", StatusTone.Warning)
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (ownsAttempt(attempt)) complete("准备失败，请检查目录授权或剩余空间后重试。", StatusTone.Error)
                }
            }
        }, "NeteaseBridgeSetup").apply {
            isDaemon = true
            start()
        }
    }

    private fun ownsAttempt(attempt: String) =
        !isFinishing && !isDestroyed && activeAttempt == attempt

    private fun complete(text: String, tone: StatusTone, result: String = "failed") {
        val attempt = activeAttempt
        val pkg = uiState.currentGame?.spec?.packageName
        if (attempt != null && pkg != null) {
            val error = if (result == "failed" || result == "cancelled") text else null
            if (!history.finish(pkg, attempt, result, error, text)) {
                activeAttempt = null
                session?.close()
                session = null
                uiState = uiState.copy(busy = false)
                refreshFromPrefs(updateStatusMessage = true)
                return
            }
        }
        activeAttempt = null
        session?.close()
        session = null
        uiState = uiState.copy(busy = false)
        refreshFromPrefs(updateStatusMessage = false)
        showMessage(text, tone)
    }

    private fun refreshDiagnosticLog() {
        val pkg = uiState.currentGame?.spec?.packageName
        uiState = uiState.copy(
            diagnosticEvents = if (pkg == null) emptyList() else BridgeDiagnosticLog.entries(this, pkg)
        )
    }

    private fun clearDiagnosticLog() {
        val pkg = uiState.currentGame?.spec?.packageName ?: return
        BridgeDiagnosticLog.clear(this, pkg)
        refreshDiagnosticLog()
    }

    private fun showMessage(text: String, tone: StatusTone) {
        uiState = uiState.copy(
            statusMessage = text,
            statusTone = tone
        )
    }

    private fun refreshFromPrefs(updateStatusMessage: Boolean) {
        val current = uiState.currentGame
        if (current == null) {
            uiState = uiState.copy(
                detectedGameId = null,
                submittedCurrent = false,
                unconfirmedCurrent = false,
                automaticTransport = true,
                transportDetection = GameTransportDetection(),
                transportMode = SeedTransportMode.STANDARD,
                nonEmptyToken = false,
                rememberAccount = false,
                safAuthorized = false,
                diagnosticEvents = emptyList(),
                statusMessage = if (updateStatusMessage && !uiState.busy) "请先选择目标网易游戏。" else uiState.statusMessage,
                statusTone = if (updateStatusMessage && !uiState.busy) StatusTone.Neutral else uiState.statusTone
            )
            return
        }

        val pkg = current.spec.packageName
        val gameName = current.spec.displayName
        val p = MpayBridgeSession.prefs(this)
        val detectedGid = p.getString("last_game_id_$pkg", null)
        val state = history.result(pkg)
        val sameBuild = history.sameBuild(current)
        val submittedCurrent = sameBuild && state == "submitted"
        val unconfirmedCurrent = sameBuild && state == "unconfirmed"
        val overrideMode = SeedStorage.getTransportOverride(this, pkg)
        val detection = if (current.installed) GameTarget.detectTransport(this, current.spec)
            else GameTransportDetection()
        val mode = overrideMode ?: detection.recommendedMode ?: SeedTransportMode.STANDARD
        val nonEmptyToken = SeedStorage.isNonEmptyTokenEnabled(this, pkg)
        val rememberAccount = SeedStorage.isRememberAccountEnabled(this, pkg)
        val safAuthorized = SeedStorage.hasValidDirectoryGrant(this, pkg)

        var message = uiState.statusMessage
        var tone = uiState.statusTone

        if (updateStatusMessage && !uiState.busy) {
            when {
                !current.installed -> {
                    message = "「$gameName」已卸载，请重新选择游戏。"
                    tone = StatusTone.Warning
                }

                detection.bridgeBlocked -> {
                    message = detection.summary + "，当前游戏版本可能不支持。"
                    tone = StatusTone.Warning
                }

                overrideMode == null && detection.recommendedMode == null -> {
                    message = detection.summary + "，请确认准备方式。"
                    tone = StatusTone.Warning
                }

                state != null && !sameBuild -> {
                    val last = when (state) {
                        "submitted" -> "组件已确认接收"
                        "unconfirmed" -> "已发送，待核对"
                        else -> "未完成"
                    }
                    message = "当前游戏安装版本待确认。上次结果仅供参考（$last）。"
                    tone = StatusTone.Neutral
                }

                submittedCurrent -> {
                    message = history.diagnostic(pkg)
                        ?: "上次准备时，游戏登录组件已接收。请在游戏内核对区服和角色。"
                    tone = StatusTone.Success
                }

                unconfirmedCurrent -> {
                    message = history.diagnostic(pkg)
                        ?: "上次请求已发送，待游戏内核对。请回「$gameName」核对区服和角色。"
                    tone = StatusTone.Neutral
                }

                state == "failed" || state == "cancelled" -> {
                    message = history.error(pkg) ?: "操作未完成，请重试。"
                    tone = if (state == "failed") StatusTone.Error else StatusTone.Warning
                }

                state == "preparing" -> {
                    message = "操作未完成；若已离开网页，请关闭网页后重试。"
                    tone = StatusTone.Warning
                }

                else -> {
                    message = when {
                        overrideMode != null -> detection.summary
                        detection.recommendedMode == SeedTransportMode.STANDARD ->
                            "检测到开放的缓存接口，推荐标准缓存。"
                        detection.recommendedMode == SeedTransportMode.SAF_MEDIA ->
                            "未检测到缓存接口，推荐共享目录。"
                        else -> detection.summary
                    }
                    tone = if (detection.recommendedMode == null ||
                        (mode == SeedTransportMode.SAF_MEDIA && !safAuthorized)) {
                        StatusTone.Warning
                    } else {
                        StatusTone.Neutral
                    }
                }
            }
        }

        uiState = uiState.copy(
            detectedGameId = detectedGid,
            confirmedPackages = history.confirmedPackages(uiState.installedApps),
            submittedCurrent = submittedCurrent,
            unconfirmedCurrent = unconfirmedCurrent,
            transportMode = mode,
            automaticTransport = overrideMode == null,
            transportDetection = detection,
            nonEmptyToken = nonEmptyToken,
            rememberAccount = rememberAccount,
            safAuthorized = safAuthorized,
            diagnosticEvents = BridgeDiagnosticLog.entries(this, pkg),
            statusMessage = message,
            statusTone = tone
        )
    }
}
