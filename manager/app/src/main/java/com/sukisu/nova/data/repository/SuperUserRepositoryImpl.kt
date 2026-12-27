package com.sukisu.nova.data.repository

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.sukisu.zako.IKsuInterface
import com.sukisu.nova.Natives
import com.sukisu.nova.data.model.AppInfo
import com.sukisu.nova.data.model.AppList
import com.sukisu.nova.data.model.InstalledPackage
import com.sukisu.nova.data.model.WEBVIEW_ZYGOTE_PROFILE_KEY
import com.sukisu.nova.data.model.WEBVIEW_ZYGOTE_UID
import com.sukisu.nova.ksuApp
import com.sukisu.nova.ui.KsuService
import com.sukisu.nova.ui.util.KsuCli
import java.util.Locale
import kotlin.coroutines.resume

class SuperUserRepositoryImpl : SuperUserRepository {

    companion object {
        private const val TAG = "SuperUserRepository"
        private const val KSU_SERVICE_TIMEOUT_MS = 12_000L
        private val scanMutex = Mutex()
        private val packageGeneration = MutableStateFlow(0L)
        private var cachedScan: AppScan? = null

        /** Moves on every package change, so a list already on screen knows to rescan. */
        val appListGeneration: StateFlow<Long> = packageGeneration.asStateFlow()

        fun invalidateAppList() {
            packageGeneration.update { it + 1 }
        }
    }

    private data class AppScan(
        val appList: AppList,
        val locales: String,
        val generation: Long,
    )

    override suspend fun getAppList(force: Boolean): Result<AppList> = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            val generation = packageGeneration.value
            val locales = ksuApp.resources.configuration.locales.toLanguageTags() + ":" + Locale.getDefault().toLanguageTag()
            val cached = cachedScan
            if (!force && cached != null && cached.generation == generation && cached.locales == locales) {
                return@withLock refreshProfiles(cached.appList.suApps).map { cached.appList.copy(suApps = it) }
            }
            scanAppList().onSuccess { appList ->
                if (packageGeneration.value == generation) {
                    cachedScan = AppScan(appList, locales, generation)
                }
            }
        }
    }

    private suspend fun scanAppList(): Result<AppList> = withContext(Dispatchers.IO) {
        runCatching {
            try {
                scanWithKsuService()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!Natives.isLegacyKernel) throw e
                Log.w(TAG, "KsuService scan failed on legacy kernel; using PackageManager", e)
                scanWithPackageManager()
            }
        }
    }

    private suspend fun scanWithKsuService(): AppList {
        check(KsuCli.SHELL.isRoot) { "Root access is required" }
        val initial = withTimeoutOrNull(KSU_SERVICE_TIMEOUT_MS) {
            connectKsuService { Log.w(TAG, "KsuService disconnected") }
        } ?: throw IllegalStateException("KsuService connection timed out")
        val (initialBinder, initialConnection) = initial
        var currentBinder = initialBinder
        var currentConnection = initialConnection
        try {
            suspend fun reconnect(): IKsuInterface {
                withContext(Dispatchers.Main) { RootService.unbind(currentConnection) }
                val retry = withTimeoutOrNull(KSU_SERVICE_TIMEOUT_MS) {
                    connectKsuService { Log.w(TAG, "KsuService disconnected") }
                } ?: throw IllegalStateException("KsuService reconnect timed out")
                currentBinder = retry.first
                currentConnection = retry.second
                return IKsuInterface.Stub.asInterface(currentBinder)
            }

            val start = SystemClock.elapsedRealtime()
            var iface = IKsuInterface.Stub.asInterface(currentBinder)
            val idsArray = try {
                iface.userIds
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                iface = reconnect()
                iface.userIds
            }
            val slice = try {
                iface.getPackages(0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                iface = reconnect()
                iface.getPackages(0)
            }
            val appList = buildAppList(slice.list, idsArray.toList())
            Log.i(TAG, "load cost: ${SystemClock.elapsedRealtime() - start}")
            return appList
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                RootService.unbind(currentConnection)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun scanWithPackageManager(): AppList {
        val pm = ksuApp.packageManager
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getInstalledPackages(0)
        }
        return buildAppList(packages, listOf(0))
    }

    private fun buildAppList(packages: List<PackageInfo>, userIds: List<Int>): AppList {
        val pm = ksuApp.packageManager
        val webUIPackages = mutableListOf<InstalledPackage>()
        val suApps = mutableListOf<AppInfo>()
        for (pkg in packages) {
            val app = pkg.applicationInfo ?: continue
            val hasCode = (app.flags and ApplicationInfo.FLAG_HAS_CODE) != 0
            if (!hasCode && app.isResourceOverlay) continue

            val installed = InstalledPackage(pkg, app, pm)
            webUIPackages += installed

            if (!hasCode || app.uid == WEBVIEW_ZYGOTE_UID) continue
            suApps += AppInfo(
                label = installed.label,
                packageInfo = pkg,
                profile = Natives.getAppProfile(pkg.packageName, app.uid),
            )
        }

        // WebView Zygote is a single system UID, not a per-user package. Reuse the system icon.
        val systemInfo = ApplicationInfo(pm.getApplicationInfo("android", 0)).apply {
            uid = WEBVIEW_ZYGOTE_UID
        }
        val placeholder = PackageInfo().apply {
            packageName = ""
            applicationInfo = systemInfo
        }
        suApps += AppInfo(
            label = "WebView Zygote",
            packageInfo = placeholder,
            profile = Natives.getAppProfile(WEBVIEW_ZYGOTE_PROFILE_KEY, WEBVIEW_ZYGOTE_UID),
            profileKey = WEBVIEW_ZYGOTE_PROFILE_KEY,
            special = true,
        )
        return AppList(webUIPackages, suApps, userIds)
    }

    override suspend fun refreshProfiles(currentApps: List<AppInfo>): Result<List<AppInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            if (currentApps.isEmpty()) return@runCatching emptyList()

            currentApps.map {
                val profile = Natives.getAppProfile(it.profileKey, it.uid)
                it.copy(profile = profile)
            }
        }
    }

    private suspend inline fun connectKsuService(
        crossinline onDisconnect: () -> Unit = {}
    ): Pair<IBinder, ServiceConnection> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val connection = object : ServiceConnection {
                override fun onServiceDisconnected(name: ComponentName?) {
                    onDisconnect()
                }

                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (cont.isActive) {
                        cont.resume(binder as IBinder to this)
                    }
                }
            }

            cont.invokeOnCancellation {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    RootService.unbind(connection)
                } else {
                    Handler(Looper.getMainLooper()).post {
                        RootService.unbind(connection)
                    }
                }
            }

            val intent = Intent(ksuApp, KsuService::class.java)

            val task = RootService.bindOrTask(
                intent,
                Shell.EXECUTOR,
                connection,
            )
            val shell = KsuCli.SHELL
            task?.let { shell.execTask(it) }
        }
    }
}
