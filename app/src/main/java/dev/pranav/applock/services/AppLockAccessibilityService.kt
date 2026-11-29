package dev.pranav.applock.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Handler
import android.service.dreams.DreamService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.getSystemService
import dev.pranav.applock.core.broadcast.DeviceAdmin
import dev.pranav.applock.core.utils.LogUtils
import dev.pranav.applock.core.utils.appLockRepository
import dev.pranav.applock.core.utils.enableAccessibilityServiceWithShizuku
import dev.pranav.applock.data.repository.AppLockRepository
import dev.pranav.applock.data.repository.BackendImplementation
import dev.pranav.applock.features.lockscreen.ui.LockScreenOverlayManager
import dev.pranav.applock.services.AppLockConstants.ACCESSIBILITY_SETTINGS_CLASSES
import dev.pranav.applock.services.AppLockConstants.EXCLUDED_APPS
import rikka.shizuku.Shizuku

@SuppressLint("AccessibilityPolicy")
class AppLockAccessibilityService : AccessibilityService() {
    private val appLockRepository: AppLockRepository by lazy { applicationContext.appLockRepository() }
    private val keyboardPackages: List<String> by lazy { getKeyboardPackageNames() }

    private var lastForegroundPackage = ""
    private var isRecentsOpen: Boolean = false

    // True while a screensaver (Daydream) is running. A screensaver runs inside the
    // package that provides it (e.g. Google Photos), so without this its window
    // would look like the locked app being opened.
    @Volatile
    private var isDreaming = false

    // Per package that provides a screensaver: the labels of its screensaver services
    // that none of its activities use (a window titled with one is the screensaver),
    // and its activity class names. Null for packages without such a screensaver.
    private class ScreensaverInfo(val labels: Set<String>, val activityClasses: Set<String>)

    private val screensaverInfo = HashMap<String, ScreensaverInfo?>()

    private var overlayManager: LockScreenOverlayManager? = null
    private lateinit var mainHandler: Handler

    enum class BiometricState {
        IDLE, AUTH_STARTED
    }

    companion object {
        private const val TAG = "AppLockAccessibility"
        private const val DEVICE_ADMIN_SETTINGS_PACKAGE = "com.android.settings"
        private const val APP_PACKAGE_PREFIX = "dev.pranav.applock"

        // Since Android 12 every screensaver is hosted in this activity, under the
        // package of the app that provides the dream.
        private const val DREAM_ACTIVITY_CLASS = "android.service.dreams.DreamActivity"
        private const val WINDOW_RECHECK_DELAY_MS = 60L
        // The screensaver's window can take ~3 s to be listed while it fades in.
        private const val WINDOW_RECHECK_MAX_ATTEMPTS = 70

        @Volatile
        var isServiceRunning = false
    }

    private val screenStateReceiver = object: android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                when (intent?.action) {
                    Intent.ACTION_DREAMING_STARTED -> {
                        LogUtils.d(TAG, "Screensaver started. Ignoring its windows.")
                        onScreensaverStarted()
                    }

                    Intent.ACTION_DREAMING_STOPPED -> {
                        LogUtils.d(TAG, "Screensaver stopped.")
                        onScreensaverStopped()
                    }

                    // The device was just unlocked, so no screensaver is running.
                    Intent.ACTION_USER_PRESENT -> isDreaming = false
                }
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    LogUtils.d(TAG, "Screen off detected. Resetting AppLock state.")
                    AppLockManager.isLockScreenShown.set(false)
                    AppLockManager.clearTemporarilyUnlockedApp()
                    AppLockManager.appUnlockTimes.clear()
                }
            } catch (e: Exception) {
                logError("Error in screenStateReceiver", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            isServiceRunning = true
            AppLockManager.currentBiometricState = BiometricState.IDLE
            AppLockManager.isLockScreenShown.set(false)
            startPrimaryBackendService()

            mainHandler = Handler(mainLooper)

            overlayManager = LockScreenOverlayManager(this)

            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_DREAMING_STARTED)
                addAction(Intent.ACTION_DREAMING_STOPPED)
            }
            registerReceiver(screenStateReceiver, filter)
        } catch (e: Exception) {
            logError("Error in onCreate", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            serviceInfo = serviceInfo.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                        AccessibilityEvent.TYPE_WINDOWS_CHANGED
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                packageNames = null
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }

            Log.d(TAG, "Accessibility service connected")
            appLockRepository.setActiveBackend(BackendImplementation.ACCESSIBILITY)
        } catch (e: Exception) {
            logError("Error in onServiceConnected", e)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        try {
            handleAccessibilityEvent(event)
        } catch (e: Exception) {
            logError("Unhandled error in onAccessibilityEvent", e)
        }
    }

    private fun handleAccessibilityEvent(event: AccessibilityEvent) {
        if (appLockRepository.isAntiUninstallEnabled() &&
            event.packageName == DEVICE_ADMIN_SETTINGS_PACKAGE
        ) {
            checkForDeviceAdminDeactivation(event)
        }

        if (!appLockRepository.isProtectEnabled()) {
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            Log.d(TAG, "Windows changed event received. Checking recents state.")
            return
        }

        if (isScreensaverEvent(event)) {
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.text == packageManager.getApplicationInfo(
                    event.packageName.toString(),
                    0
                ).loadLabel(packageManager)
            ) {
                Log.d(TAG, "Ignoring recents bug event: ${event.text}")
                return
            }
            if (!isRecentsOpen && isRecentlyOpened(event)) {
                isRecentsOpen = true
                Log.d(TAG, "Recents opened")
            }
            handleWindowStateChanged(event)
        } else {
            return
        }

        val packageName = event.packageName?.toString() ?: return

        // Skip if device is locked or app is excluded
        if (!isValidPackageForLocking(packageName)) {
            return
        }

        try {
            processPackageLocking(packageName)
        } catch (e: Exception) {
            logError("Error processing package locking for $packageName", e)
        }
    }

    /**
     * Never lock over a screensaver (Daydream). The dream activity is owned by the app
     * that provides the screensaver, so a locked app's screensaver (e.g. Google Photos)
     * would otherwise trigger the lock overlay. The ACTION_DREAMING_STARTED broadcast
     * can arrive seconds after the screensaver's first window events, so the window
     * itself is checked too; recognising it marks the screensaver as running until
     * ACTION_DREAMING_STOPPED. System UI windows (including the dream overlay) are
     * already skipped through EXCLUDED_APPS.
     */
    private fun isScreensaverEvent(event: AccessibilityEvent): Boolean {
        if (isDreaming) return true
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.className?.toString() == DREAM_ACTIVITY_CLASS
        ) {
            onScreensaverStarted()
            return true
        }
        val packageName = event.packageName?.toString() ?: return false
        if (packageName !in appLockRepository.getLockedApps()) return false
        val info = getScreensaverInfo(packageName) ?: return false

        // An activity of the app opened: Activity reports its own class name here, while
        // the screensaver's window reports a view class. Lock without waiting.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.className?.toString() in info.activityClasses
        ) {
            return false
        }

        return when (classifyWindow(info, event.windowId)) {
            WindowKind.SCREENSAVER -> {
                onScreensaverStarted()
                true
            }

            WindowKind.UNKNOWN -> {
                // The window list is updated a moment after the window's first events.
                // Decide once the window is listed instead of locking over a screensaver.
                recheckWindowLater(packageName, event.windowId, attempt = 1)
                true
            }

            WindowKind.APP -> false
        }
    }

    private enum class WindowKind { SCREENSAVER, APP, UNKNOWN }

    /** UNKNOWN while the window is not listed yet. */
    private fun classifyWindow(info: ScreensaverInfo, windowId: Int): WindowKind {
        val window = try {
            windows.firstOrNull { it.id == windowId }
        } catch (e: Exception) {
            null
        } ?: return WindowKind.UNKNOWN
        return if (window.title?.toString() in info.labels) WindowKind.SCREENSAVER else WindowKind.APP
    }

    private var pendingRecheckWindowId = -1

    private fun recheckWindowLater(packageName: String, windowId: Int, attempt: Int) {
        if (attempt == 1) {
            if (pendingRecheckWindowId == windowId) return
            pendingRecheckWindowId = windowId
        }
        mainHandler.postDelayed({
            try {
                if (isDreaming) {
                    pendingRecheckWindowId = -1
                    return@postDelayed
                }
                val info = getScreensaverInfo(packageName)
                val kind = if (info == null) WindowKind.APP else classifyWindow(info, windowId)
                if (kind == WindowKind.UNKNOWN && attempt < WINDOW_RECHECK_MAX_ATTEMPTS) {
                    recheckWindowLater(packageName, windowId, attempt + 1)
                    return@postDelayed
                }
                pendingRecheckWindowId = -1
                if (kind == WindowKind.SCREENSAVER) {
                    onScreensaverStarted()
                } else if (isValidPackageForLocking(packageName)) {
                    // The app itself (or still unknown after the last attempt): lock it.
                    processPackageLocking(packageName)
                }
            } catch (e: Exception) {
                pendingRecheckWindowId = -1
                logError("Error re-checking window for $packageName", e)
            }
        }, WINDOW_RECHECK_DELAY_MS)
    }

    private fun getScreensaverInfo(packageName: String): ScreensaverInfo? {
        return screensaverInfo.getOrPut(packageName) { loadScreensaverInfo(packageName) }
    }

    private fun loadScreensaverInfo(packageName: String): ScreensaverInfo? {
        return try {
            val dreamIntent = Intent(DreamService.SERVICE_INTERFACE).setPackage(packageName)
            val dreamLabels = packageManager.queryIntentServices(dreamIntent, 0)
                .map { it.loadLabel(packageManager).toString() }
                .toSet()
            if (dreamLabels.isEmpty()) return null

            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            val activities = packageManager
                .getPackageInfo(packageName, PackageManager.GET_ACTIVITIES)
                .activities.orEmpty()
            val activityLabels = activities
                .map { it.loadLabel(packageManager).toString() }
                .toSet() + appInfo.loadLabel(packageManager).toString()
            val labels = dreamLabels - activityLabels
            if (labels.isEmpty()) null
            else ScreensaverInfo(labels, activities.map { it.name }.toSet())
        } catch (e: Exception) {
            logError("Error reading screensaver info for $packageName", e)
            null
        }
    }

    /**
     * Marks the screensaver as running and hides a lock screen that was already up
     * (e.g. someone tried to open a locked app and walked away), so it is not drawn on
     * top of the screensaver. The locked app stays covered by the screensaver, and it is
     * locked again when its window comes back after the screensaver ends.
     */
    private fun onScreensaverStarted() {
        if (!isDreaming) LogUtils.d(TAG, "Screensaver detected. Not locking over it.")
        isDreaming = true
        if (AppLockManager.isLockScreenShown.get()) {
            mainHandler.post {
                overlayManager?.removeOverlay()
                AppLockManager.isLockScreenShown.set(false)
            }
        }
    }

    /**
     * When the screensaver ends, lock the app in front if it is a locked app. Its own
     * window events may have been ignored while the stop broadcast was on its way.
     */
    private fun onScreensaverStopped() {
        isDreaming = false
        mainHandler.postDelayed({
            try {
                if (isDreaming || !appLockRepository.isProtectEnabled()) return@postDelayed
                val packageName = rootInActiveWindow?.packageName?.toString()
                    ?: return@postDelayed
                if (isValidPackageForLocking(packageName)) {
                    processPackageLocking(packageName)
                }
            } catch (e: Exception) {
                logError("Error re-checking lock after screensaver", e)
            }
        }, 300)
    }

    private fun handleWindowStateChanged(event: AccessibilityEvent) {
        val isHomeScreen = isHomeScreen(event)

        when {
            isHomeScreenTransition(event) -> {
                LogUtils.d(TAG, "Transitioning to home screen from recents")
                clearTemporarilyUnlockedAppIfNeeded()
                isRecentsOpen = false
            }

            isHomeScreen -> {
                LogUtils.d(TAG, "On home screen")
                clearTemporarilyUnlockedAppIfNeeded()
            }
        }
    }

    @SuppressLint("InlinedApi")
    private fun isRecentlyOpened(event: AccessibilityEvent): Boolean {
        return (event.packageName == getSystemDefaultLauncherPackageName() &&
                event.contentChangeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) && event.className == "" ||
                (event.text.toString().lowercase().contains("recent apps"))
    }

    private fun isHomeScreen(event: AccessibilityEvent): Boolean {
        return event.packageName == getSystemDefaultLauncherPackageName() &&
                event.className == "com.android.launcher3.uioverrides.QuickstepLauncher" &&
                event.text.toString().lowercase().contains("home screen")
    }

    @SuppressLint("InlinedApi")
    private fun isHomeScreenTransition(event: AccessibilityEvent): Boolean {
        return event.contentChangeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED &&
                event.packageName == getSystemDefaultLauncherPackageName()
    }

    private fun clearTemporarilyUnlockedAppIfNeeded(newPackage: String? = null) {
        val shouldClear = newPackage == null ||
                (newPackage != AppLockManager.temporarilyUnlockedApp &&
                        newPackage !in appLockRepository.getTriggerExcludedApps())

        if (shouldClear) {
            LogUtils.d(TAG, "Clearing temporarily unlocked app")
            AppLockManager.clearTemporarilyUnlockedApp()
        }
    }

    private fun isValidPackageForLocking(packageName: String): Boolean {
        // Check if device is locked
        if (applicationContext.isDeviceLocked()) {
            AppLockManager.appUnlockTimes.clear()
            AppLockManager.clearTemporarilyUnlockedApp()
            return false
        }

        // Check if accessibility should handle locking
        if (!shouldAccessibilityHandleLocking()) {
            return false
        }

        // Skip excluded packages
        if (packageName == APP_PACKAGE_PREFIX ||
            packageName in keyboardPackages ||
            packageName in EXCLUDED_APPS
        ) {
            return false
        }

        // Skip known recents classes
        return true
    }

    private fun processPackageLocking(packageName: String) {
        val currentForegroundPackage = packageName
        val triggeringPackage = lastForegroundPackage
        lastForegroundPackage = currentForegroundPackage

        // Skip if triggering package is excluded
        if (triggeringPackage in appLockRepository.getTriggerExcludedApps()) {
            return
        }

        // Fix for "Lock Immediately" not working when switching between apps
        val unlockedApp = AppLockManager.temporarilyUnlockedApp
        if (unlockedApp.isNotEmpty() &&
            unlockedApp != currentForegroundPackage &&
            currentForegroundPackage !in appLockRepository.getTriggerExcludedApps()
        ) {
            LogUtils.d(
                TAG,
                "Switched from unlocked app $unlockedApp to $currentForegroundPackage."
            )
            AppLockManager.setRecentlyLeftApp(unlockedApp)
            AppLockManager.clearTemporarilyUnlockedApp()
        }

        checkAndLockApp(currentForegroundPackage, triggeringPackage, System.currentTimeMillis())
    }

    private fun shouldAccessibilityHandleLocking(): Boolean {
        return appLockRepository.getBackendImplementation() == BackendImplementation.ACCESSIBILITY
    }

    private fun checkAndLockApp(packageName: String, triggeringPackage: String, currentTime: Long) {
        // Return early if lock screen is already shown or biometric auth is in progress
        if (AppLockManager.currentBiometricState == BiometricState.AUTH_STARTED) {
            return
        }

        // Return if package is not locked
        if (packageName !in appLockRepository.getLockedApps()) {
            return
        }

        // Return if app is temporarily unlocked
        if (AppLockManager.isAppTemporarilyUnlocked(packageName)) {
            return
        }

        AppLockManager.clearTemporarilyUnlockedApp()

        val unlockDurationMinutes = appLockRepository.getUnlockTimeDuration()
        val unlockTimestamp = AppLockManager.appUnlockTimes[packageName] ?: 0L

        LogUtils.d(
            TAG,
            "checkAndLockApp: pkg=$packageName, duration=$unlockDurationMinutes min, unlockTime=$unlockTimestamp, currentTime=$currentTime, isLockScreenShown=${AppLockManager.isLockScreenShown.get()}"
        )

        if (unlockDurationMinutes > 0 && unlockTimestamp > 0) {
            if (unlockDurationMinutes >= 10_000) {
                return
            }

            val durationMillis = unlockDurationMinutes.toLong() * 60L * 1000L

            val elapsedMillis = currentTime - unlockTimestamp

            LogUtils.d(
                TAG,
                "Grace period check: elapsed=${elapsedMillis}ms (${elapsedMillis / 1000}s), duration=${durationMillis}ms (${durationMillis / 1000}s)"
            )

            if (elapsedMillis < durationMillis) {
                return
            }

            LogUtils.d(TAG, "Unlock grace period expired for $packageName. Clearing timestamp.")
            AppLockManager.appUnlockTimes.remove(packageName)
            AppLockManager.clearTemporarilyUnlockedApp()
        }

        if (AppLockManager.isLockScreenShown.get() ||
            AppLockManager.currentBiometricState == BiometricState.AUTH_STARTED
        ) {
            LogUtils.d(TAG, "Lock screen already shown or biometric auth in progress, skipping")
            return
        }

        showLockScreenOverlay(packageName, triggeringPackage)
    }

    private fun showLockScreenOverlay(packageName: String, triggeringPackage: String) {
        // Claim the flag before posting: checking it here and setting it inside the
        // posted block let two quick events add two stacked overlays.
        if (!AppLockManager.isLockScreenShown.compareAndSet(false, true)) return

        LogUtils.d(TAG, "Showing overlay for: $packageName")

        mainHandler.post {
            overlayManager?.showOverlay(
                lockedPackageName = packageName,
                triggeringPackageName = triggeringPackage,
                onUnlock = {
                    AppLockManager.isLockScreenShown.set(false)
                    AppLockManager.unlockApp(packageName)
                },
                onExit = {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    Thread.sleep(200)
                    AppLockManager.isLockScreenShown.set(false)
                }
            )
        }
    }

    //private fun showLockScreenOverlay(packageName: String, triggeringPackage: String) {
    //    LogUtils.d(TAG, "Locked app detected: $packageName. Showing overlay.")
    //    AppLockManager.isLockScreenShown.set(true)
    //
    //    val intent = Intent(this, PasswordOverlayActivity::class.java).apply {
    //        flags = Intent.FLAG_ACTIVITY_NEW_TASK or
    //                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
    //                Intent.FLAG_ACTIVITY_NO_ANIMATION or
    //                Intent.FLAG_FROM_BACKGROUND or
    //                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
    //        putExtra("locked_package", packageName)
    //        putExtra("triggering_package", triggeringPackage)
    //    }
    //
    //    try {
    //        startActivity(intent)
    //    } catch (e: Exception) {
    //        logError("Failed to start password overlay", e)
    //        AppLockManager.isLockScreenShown.set(false)
    //    }
    //}

    private fun checkForDeviceAdminDeactivation(event: AccessibilityEvent) {
        Log.d(TAG, "Checking for device admin deactivation for event: $event")

        // Check if user is trying to deactivate the accessibility service
        if (isDeactivationAttempt(event)) {
            Log.d(TAG, "Blocking accessibility service deactivation")
            blockDeactivationAttempt()
            return
        }

        // Check if on device admin page and our app is visible
        val isDeviceAdminPage = isDeviceAdminPage(event)
        //val isOurAppVisible = findNodeWithTextContaining(rootNode, "App Lock") != null ||
        //        findNodeWithTextContaining(rootNode, "AppLock") != null

        LogUtils.d(TAG, "User is on device admin page: $isDeviceAdminPage, $event")

        if (!isDeviceAdminPage) {
            return
        }

        blockDeviceAdminDeactivation()
    }

    private fun isDeactivationAttempt(event: AccessibilityEvent): Boolean {
        val isAccessibilitySettings = event.className in ACCESSIBILITY_SETTINGS_CLASSES &&
                event.text.any { it.contains("App Lock") }
        val isSubSettings = event.className == "com.android.settings.SubSettings" &&
                event.text.any { it.contains("App Lock") }
        val isAlertDialog =
            event.packageName == "com.google.android.packageinstaller" && event.className == "android.app.AlertDialog" && event.text.toString()
                .lowercase().contains("App Lock")

        return isAccessibilitySettings || isSubSettings || isAlertDialog
    }

    @SuppressLint("InlinedApi")
    private fun blockDeactivationAttempt() {
        try {
            performGlobalAction(GLOBAL_ACTION_BACK)
            performGlobalAction(GLOBAL_ACTION_HOME)
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } catch (e: Exception) {
            logError("Error blocking deactivation attempt", e)
        }
    }

    private fun isDeviceAdminPage(event: AccessibilityEvent): Boolean {
        val hasDeviceAdminDescription = event.contentDescription?.toString()?.lowercase()
            ?.contains("Device admin app") == true &&
                event.className == "android.widget.FrameLayout"

        val isAdminConfigClass =
            event.className!!.contains("DeviceAdminAdd") || event.className!!.contains("DeviceAdminSettings")

        return hasDeviceAdminDescription || isAdminConfigClass
    }

    @SuppressLint("InlinedApi")
    private fun blockDeviceAdminDeactivation() {
        try {
            val dpm: DevicePolicyManager? = getSystemService()
            val component = ComponentName(this, DeviceAdmin::class.java)

            if (dpm?.isAdminActive(component) == true) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                performGlobalAction(GLOBAL_ACTION_BACK)
                performGlobalAction(GLOBAL_ACTION_HOME)
                Thread.sleep(100)
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                Toast.makeText(
                    this,
                    "Disable anti-uninstall from AppLock settings to remove this restriction.",
                    Toast.LENGTH_LONG
                ).show()
                Log.w(TAG, "Blocked device admin deactivation attempt.")
            }
        } catch (e: Exception) {
            logError("Error blocking device admin deactivation", e)
        }
    }

    private fun findNodeWithTextContaining(
        node: AccessibilityNodeInfo,
        text: String
    ): AccessibilityNodeInfo? {
        return try {
            if (node.text?.toString()?.contains(text, ignoreCase = true) == true) {
                return node
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val result = findNodeWithTextContaining(child, text)
                if (result != null) return result
            }
            null
        } catch (e: Exception) {
            logError("Error finding node with text: $text", e)
            null
        }
    }

    private fun getKeyboardPackageNames(): List<String> {
        return try {
            getSystemService<InputMethodManager>()?.enabledInputMethodList?.map { it.packageName }
                ?: emptyList()
        } catch (e: Exception) {
            logError("Error getting keyboard package names", e)
            emptyList()
        }
    }

    fun getSystemDefaultLauncherPackageName(): String {
        return try {
            val packageManager = packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }

            val resolveInfoList: List<ResolveInfo> = packageManager.queryIntentActivities(
                homeIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )

            val systemLauncher = resolveInfoList.find { resolveInfo ->
                val isSystemApp = (resolveInfo.activityInfo.applicationInfo.flags and
                        android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                val isOurApp = resolveInfo.activityInfo.packageName == packageName

                isSystemApp && !isOurApp
            }

            systemLauncher?.activityInfo?.packageName?.also {
                if (it.isEmpty()) {
                    Log.w(TAG, "Could not find a clear system launcher package name.")
                }
            } ?: ""
        } catch (e: Exception) {
            logError("Error getting system default launcher package", e)
            ""
        }
    }

    private fun startPrimaryBackendService() {
        try {
            AppLockManager.stopAllOtherServices(this, AppLockAccessibilityService::class.java)

            when (appLockRepository.getBackendImplementation()) {
                BackendImplementation.SHIZUKU -> {
                    Log.d(TAG, "Starting Shizuku service as primary backend")
                    startService(Intent(this, ShizukuAppLockService::class.java))
                }

                BackendImplementation.USAGE_STATS -> {
                    Log.d(TAG, "Starting Experimental service as primary backend")
                    startService(Intent(this, UsageLockService::class.java))
                }

                else -> {
                    Log.d(TAG, "Accessibility service is the primary backend.")
                }
            }
        } catch (e: Exception) {
            logError("Error starting primary backend service", e)
        }
    }

    override fun onInterrupt() {
        try {
            LogUtils.d(TAG, "Accessibility service interrupted")
        } catch (e: Exception) {
            logError("Error in onInterrupt", e)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        return try {
            Log.d(TAG, "Accessibility service unbound")
            isServiceRunning = false

            if (Shizuku.pingBinder() && appLockRepository.isAntiUninstallEnabled()) {
                enableAccessibilityServiceWithShizuku(ComponentName(packageName, javaClass.name))
            }

            super.onUnbind(intent)
        } catch (e: Exception) {
            logError("Error in onUnbind", e)
            super.onUnbind(intent)
        }
    }

    override fun onDestroy() {
        try {
            super.onDestroy()
            isServiceRunning = false
            LogUtils.d(TAG, "Accessibility service destroyed")

            // Drop pending screensaver re-checks so they cannot run after this service is gone.
            if (::mainHandler.isInitialized) mainHandler.removeCallbacksAndMessages(null)
            overlayManager?.removeOverlay()

            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: IllegalArgumentException) {
                // Ignore if not registered
                Log.w(TAG, "Receiver not registered or already unregistered")
            }

            AppLockManager.isLockScreenShown.set(false)
        } catch (e: Exception) {
            logError("Error in onDestroy", e)
        }
    }

    /**
     * Logs errors silently without crashing the service.
     * Only logs to debug level to avoid unnecessary noise in production.
     */
    private fun logError(message: String, throwable: Throwable? = null) {
        Log.e(TAG, message, throwable)
    }
}
