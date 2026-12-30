package desu.inugram.helpers.update

import android.os.Build
import desu.inugram.InuConfig
import desu.inugram.helpers.Http
import desu.inugram.helpers.security.ParanoiaHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.BetaUpdate
import org.telegram.messenger.BuildConfig
import org.telegram.messenger.BuildVars
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.tlgen.*
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.LaunchActivity
import java.io.File
import kotlin.concurrent.thread

object UpdateHelper {
    private const val CHECK_INTERVAL_MS = 4L * 60 * 60 * 1000
    private const val INFLIGHT_TIMEOUT_MS = 60L * 1000
    private const val FAILURE_BACKOFF_MS = 30L * 60 * 1000
    private const val PROGRESS_INTERVAL_MS = 200L
    private const val SNOOZE_MS = 24L * 60 * 60 * 1000

    private val commitSuffix = Regex("-([0-9a-f]{7})$")
    private val labelRe = Regex("""-(alpha|beta|rc)\.?(\d+)$""")

    val packageInfo by lazy {
        ApplicationLoader.applicationContext.packageManager.getPackageInfo(
            ApplicationLoader.applicationContext.packageName, 0
        )
    }

    @JvmStatic
    val stockVersionName by lazy { BuildVars.BUILD_VERSION_STRING.replace(commitSuffix, "") }

    val appVersionName by lazy { packageInfo.versionName?.replace(commitSuffix, "") ?: stockVersionName }

    @JvmStatic
    val commitSha: String? by lazy {
        commitSuffix.find(BuildVars.BUILD_VERSION_STRING)?.groupValues?.get(1)
    }

    fun getVersionInfoString(): String {
        // entiny: STOCK_VERSION_CODE is upstream Telegram's build number, not ours -- releases are tagged by packageInfo.versionCode
        val base = LocaleController.formatString(R.string.InuVersion, appVersionName, packageInfo.versionCode)
        val withBeta = if (BuildVars.isBetaApp()) "$base ${LocaleController.getString(R.string.InuVersionBetaSuffix)}" else base
        val commitSuffix = commitSha?.let { " @$it" } ?: ""
        return "$withBeta$commitSuffix [${BuildConfig.INU_BUILD_TYPE}]"
    }

    @JvmStatic
    fun getFullVersionInfo(): String {
        if (ParanoiaHelper.isDisguised()) {
            val abis = Build.SUPPORTED_ABIS
            return "Telegram for Android v${stockVersionName} (${BuildConfig.STOCK_VERSION_CODE})\ndirect ${abis.getOrNull(0)} ${abis.getOrNull(1)}"
        }
        return "${getVersionInfoString()}\nTelegram $stockVersionName\nBuilt on: ${BuildVars.BUILD_DATE}"
    }

    private class Download {
        val cancellation = Http.Cancellation()
    }

    private var inflight = false
    private var inflightSince = 0L
    private var lastFailureMs = 0L
    private val queuedCallbacks = ArrayList<(CheckResult) -> Unit>()

    @Volatile var pendingBetaUpdate: BetaUpdate? = null
        private set

    @Volatile var pendingIsBeta: Boolean = false
        private set

    @Volatile var isPendingStart: Boolean = false
        private set

    @Volatile private var pendingRelease: GithubReleases.Release? = null
    @Volatile private var download: Download? = null
    @Volatile private var lastProgress: Float = 0f

    val pendingLabel: String?
        get() = InuConfig.UPDATE_PENDING_LABEL.value.takeIf { it.isNotEmpty() }

    // entiny: provider_paths.xml exposes only files/cache to the system installer
    private val apkDir: File
        get() = File(ApplicationLoader.applicationContext.filesDir, "cache/updates")

    private fun apkFile(versionCode: Int) = File(apkDir, "$versionCode.apk")

    fun snooze(versionCode: Int) {
        InuConfig.UPDATE_SNOOZE_CODE.value = versionCode
        InuConfig.UPDATE_SNOOZE_UNTIL_MS.value = System.currentTimeMillis() + SNOOZE_MS
    }

    fun isSnoozed(versionCode: Int): Boolean =
        InuConfig.UPDATE_SNOOZE_CODE.value == versionCode && System.currentTimeMillis() < InuConfig.UPDATE_SNOOZE_UNTIL_MS.value

    @JvmStatic
    fun revealPendingUpdate() {
        // entiny: a stale pending entry for the installed version must never pop up
        val pendingVer = pendingVersionCode()
        if (pendingVer != null && pendingVer <= currentVersionCode()) {
            clearPending()
            return
        }
        NotificationCenter.getGlobalInstance()
            .postNotificationName(NotificationCenter.appUpdateAvailable, true)
    }

    fun checkForCustomUpdate(force: Boolean, whenDone: Runnable?) {
        if (!InuConfig.UPDATES_ENABLED.value) { whenDone?.run(); return }
        if (!force && System.currentTimeMillis() - InuConfig.UPDATE_LAST_CHECK_MS.value in 0L until CHECK_INTERVAL_MS) {
            whenDone?.run(); return
        }
        check(manual = force) { whenDone?.run() }
    }

    fun clearPending() {
        pendingBetaUpdate = null
        pendingIsBeta = false
        pendingRelease = null
        isPendingStart = false
        lastProgress = 0f
        InuConfig.UPDATE_PENDING_LABEL.value = ""
        SharedConfig.pendingAppUpdate = null
        SharedConfig.saveConfig()
        NotificationCenter.getGlobalInstance()
            .postNotificationName(NotificationCenter.appUpdateAvailable, false)
    }

    @JvmStatic
    fun clearPendingIfInstalled() {
        val current = currentVersionCode()
        apkDir.listFiles()?.forEach { file ->
            val code = file.name.substringBefore('.').toIntOrNull()
            if (code == null || code <= current) file.delete()
        }
        if (SharedConfig.pendingAppUpdate != null && (pendingVersionCode() ?: 0) <= current) clearPending()
    }

    fun startDownload() {
        if (SharedConfig.pendingAppUpdate == null || isPendingStart || isDownloading()) return
        val release = pendingRelease
        if (release != null) {
            beginDownload(release)
            return
        }
        // entiny: after a restart only the TL object survives, so the asset is looked up again
        isPendingStart = true
        notifyLoading()
        check(manual = true) {
            if (!isPendingStart) return@check
            isPendingStart = false
            val found = pendingRelease
            if (found != null) beginDownload(found) else notifyLoading()
        }
    }

    private fun beginDownload(release: GithubReleases.Release) {
        val apk = release.apk ?: return
        val versionCode = release.versionCode ?: return
        val document = SharedConfig.pendingAppUpdate?.document ?: return
        if (getCompletedApkFile() != null) {
            notifyLoading()
            offerInstall()
            return
        }
        val current = Download()
        download = current
        lastProgress = 0f
        notifyLoading()
        thread(name = "monogram-update") {
            val result = runCatching {
                apkDir.mkdirs()
                val target = apkFile(versionCode)
                apkDir.listFiles()?.forEach { it.delete() }
                var reportedAt = 0L
                GithubReleases.download(apk, target, current.cancellation) { loaded ->
                    val now = System.currentTimeMillis()
                    if (now - reportedAt < PROGRESS_INTERVAL_MS) return@download
                    reportedAt = now
                    AndroidUtilities.runOnUIThread {
                        if (download !== current) return@runOnUIThread
                        lastProgress = (loaded.toFloat() / apk.size).coerceIn(0f, 1f)
                        NotificationCenter.getInstance(UserConfig.selectedAccount).postNotificationName(
                            NotificationCenter.fileLoadProgressChanged, FileLoader.getAttachFileName(document), loaded, apk.size,
                        )
                    }
                }
            }
            AndroidUtilities.runOnUIThread {
                if (download !== current) return@runOnUIThread
                download = null
                lastProgress = 0f
                notifyLoading()
                result.onSuccess { offerInstall() }.onFailure { error ->
                    FileLog.e(error)
                    LaunchActivity.getSafeLastFragment()?.let {
                        BulletinFactory.of(it).createErrorBulletin(LocaleController.getString(R.string.InuUpdateDownloadFailed)).show()
                    }
                }
            }
        }
    }

    private fun offerInstall() {
        val fragment = LaunchActivity.getSafeLastFragment() ?: return
        val activity = fragment.parentActivity ?: return
        fragment.showDialog(
            AlertDialog.Builder(activity)
                .setTitle(listOfNotNull("MonoGram", pendingBetaUpdate?.version).joinToString(" "))
                .setMessage(ApkInstaller.installHint(activity))
                .setPositiveButton(LocaleController.getString(R.string.AppUpdateNow)) { _, _ ->
                    getCompletedApkFile()?.let { ApkInstaller.installUpdate(activity, it) }
                }
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create(),
        )
    }

    fun cancelDownload() {
        isPendingStart = false
        val current = download
        download = null
        lastProgress = 0f
        if (current != null) thread { current.cancellation.cancel { it.disconnect() } }
        notifyLoading()
    }

    private fun notifyLoading() =
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading)

    fun isDownloading(): Boolean = download != null

    fun getDownloadProgress(): Float? = if (isDownloading()) lastProgress else null

    fun getCompletedApkFile(): File? {
        val document = SharedConfig.pendingAppUpdate?.document ?: return null
        val versionCode = pendingVersionCode() ?: return null
        return apkFile(versionCode).takeIf { it.isFile && it.length() == document.size }
    }

    fun check(manual: Boolean, callback: ((CheckResult) -> Unit)?) = AndroidUtilities.runOnUIThread {
        if (!manual && !InuConfig.UPDATES_ENABLED.value) {
            callback?.invoke(CheckResult.Error("updates are disabled"))
            return@runOnUIThread
        }
        if (BuildConfig.INU_BUILD_TYPE == "debug") {
            callback?.invoke(CheckResult.UpToDate)
            return@runOnUIThread
        }
        val now = System.currentTimeMillis()
        // entiny: back off after a failure so offline or censored networks do not retry on every resume
        if (!manual && now - lastFailureMs in 0L until FAILURE_BACKOFF_MS) {
            callback?.invoke(CheckResult.Error("backoff"))
            return@runOnUIThread
        }
        if (callback != null) queuedCallbacks.add(callback)
        if (inflight && now - inflightSince in 0L until INFLIGHT_TIMEOUT_MS) return@runOnUIThread
        inflight = true
        inflightSince = now
        thread(name = "monogram-update-check") {
            val releases = runCatching { GithubReleases.fetch() }
            AndroidUtilities.runOnUIThread {
                releases.fold(::resolveBestUpdate) { error ->
                    FileLog.e(error)
                    lastFailureMs = System.currentTimeMillis()
                    finish(CheckResult.Error(error.message ?: "request failed"))
                }
            }
        }
    }

    private fun resolveBestUpdate(releases: List<GithubReleases.Release>) {
        lastFailureMs = 0L
        val best = releases
            .filter { it.apk != null && it.versionCode != null && (!it.beta || InuConfig.UPDATES_INCLUDE_BETA.value) }
            .maxByOrNull { it.versionCode ?: 0 }
        val apk = best?.apk
        val versionCode = best?.versionCode
        if (apk == null || versionCode == null || versionCode <= currentVersionCode()) {
            clearPending()
            finish(CheckResult.UpToDate)
            return
        }
        applyUpdate(best, apk, versionCode)
        finish(CheckResult.Updated)
    }

    private fun applyUpdate(release: GithubReleases.Release, apk: GithubReleases.Apk, versionCode: Int) {
        val update = TLGen_help_AppUpdate_appUpdate().apply {
            flags = flags or 2
            version = versionCode.toString()
            text = ReleaseNotes.formatForDialog(release.notes)
            entities = ArrayList()
            document = TLRPC.TL_document().apply {
                id = apk.id
                file_reference = ByteArray(0)
                mime_type = "application/vnd.android.package-archive"
                size = apk.size
                attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = apk.name })
            }
        }
        InuConfig.UPDATE_PENDING_LABEL.value =
            labelRe.find(release.version)?.let { "${it.groupValues[1]} ${it.groupValues[2]}" }.orEmpty()
        SharedConfig.pendingAppUpdate = update
        SharedConfig.pendingAppUpdateBuildVersion = currentVersionCode()
        SharedConfig.saveConfig()
        pendingBetaUpdate = BetaUpdate(release.version, versionCode, update.text)
        pendingIsBeta = release.beta
        pendingRelease = release
    }

    private fun finish(result: CheckResult) {
        inflight = false
        if (result !is CheckResult.Error) InuConfig.UPDATE_LAST_CHECK_MS.value = System.currentTimeMillis()
        val callbacks = ArrayList(queuedCallbacks)
        queuedCallbacks.clear()
        callbacks.forEach { it(result) }
    }

    private fun pendingVersionCode(): Int? = SharedConfig.pendingAppUpdate?.version?.toIntOrNull()

    @Suppress("DEPRECATION")
    private fun currentVersionCode(): Int = packageInfo.versionCode

    sealed class CheckResult {
        object UpToDate : CheckResult()
        object Updated : CheckResult()
        data class Error(val message: String) : CheckResult()
    }
}
