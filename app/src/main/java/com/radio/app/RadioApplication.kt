package com.radio.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.Environment
import com.radio.app.models.AppSettings
import com.radio.app.utils.PreferenceManager
import java.io.File

class RadioApplication : Application() {

    // v3.1.136: 播放服务实例引用，供各Activity/Fragment获取播放计划
    @Volatile
    var playbackService: com.radio.app.services.RadioPlaybackService? = null

    companion object {
        const val CHANNEL_ID = "radio_playback_channel"
        const val NOTIFICATION_ID = 1

        // v2.4.138: Global application instance for services/singletons that need a Context.
        lateinit var instance: RadioApplication
            private set

        @Volatile private var logDirCache: File? = null
        @Volatile private var crashLogDirCache: File? = null
        @Volatile private var cacheRootDirCache: File? = null

        /**
         * v2.1.0: External cache root: /sdcard/RadioApp/
         * 所有缓存文件(pcm_cache, episodes, audio_cache)统一放在此目录下，
         * 与 logs/ 同级，方便用户管理和备份。
         * Fallback: getExternalFilesDir(null)/RadioApp/
         */
        fun getCacheRootDir(context: android.content.Context): File {
            cacheRootDirCache?.let { return it }
            val sdcardDir = File(Environment.getExternalStorageDirectory(), "RadioApp")
            try {
                if (!sdcardDir.exists()) sdcardDir.mkdirs()
                val testFile = File(sdcardDir, ".write_test")
                testFile.writeText("test")
                testFile.delete()
                cacheRootDirCache = sdcardDir
                return sdcardDir
            } catch (_: Exception) {
                val fallback = File(context.getExternalFilesDir(null), "RadioApp")
                if (!fallback.exists()) fallback.mkdirs()
                cacheRootDirCache = fallback
                return fallback
            }
        }

        /**
         * v2.1.0: PCM cache dir: /sdcard/RadioApp/pcm_cache/
         */
        fun getPcmCacheDir(context: android.content.Context): File {
            val dir = File(getCacheRootDir(context), "pcm_cache")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        /**
         * v3.0.4: 水印指纹 PCM 保存目录：/sdcard/RadioApp/watermark_pcm/
         */
        fun getWatermarkPcmDir(context: android.content.Context): File {
            val dir = File(getCacheRootDir(context), "watermark_pcm")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        /**
         * v2.1.0: Episodes cache dir: /sdcard/RadioApp/episodes/
         */
        fun getEpisodesCacheDir(context: android.content.Context): File {
            val dir = File(getCacheRootDir(context), "episodes")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        fun getLogDir(context: android.content.Context): File {
            logDirCache?.let { return it }
            // Prefer /sdcard/RadioApp/logs/ (user-accessible)
            val sdcardDir = File(Environment.getExternalStorageDirectory(), "RadioApp/logs")
            try {
                if (!sdcardDir.exists()) sdcardDir.mkdirs()
                val testFile = File(sdcardDir, ".write_test")
                testFile.writeText("test")
                testFile.delete()
                logDirCache = sdcardDir
                return sdcardDir
            } catch (_: Exception) {
                // 权限不足，回退到应用私有目录
                val fallback = File(context.getExternalFilesDir(null), "RadioApp/logs")
                if (!fallback.exists()) fallback.mkdirs()
                logDirCache = fallback
                return fallback
            }
        }

        fun getCrashLogDir(): File {
            crashLogDirCache?.let { return it }
            // Use /sdcard/RadioApp/logs/crash/ (user-accessible)
            val crashDir = File(Environment.getExternalStorageDirectory(), "RadioApp/logs/crash")
            try {
                if (!crashDir.exists()) crashDir.mkdirs()
                val testFile = File(crashDir, ".write_test")
                testFile.writeText("test")
                testFile.delete()
                crashLogDirCache = crashDir
                return crashDir
            } catch (_: Exception) {
                // 权限不足，回退到应用私有目录
                val fallback = File(Environment.getExternalStorageDirectory(), "RadioApp/logs/crash")
                if (!fallback.exists()) fallback.mkdirs()
                crashLogDirCache = fallback
                return fallback
            }
        }

        // v2.4.149: Central helper so every log line can tag the current APK version
        // without hard-coding a version string.
        @JvmStatic
        fun appVersionTag(): String {
            return try {
                "[v${instance.packageManager.getPackageInfo(instance.packageName, 0).versionName}]"
            } catch (_: Exception) {
                "[v?]"
            }
        }

        // v2.4.147: Delete all existing log files so each new APK version starts with clean logs.
        fun clearAllLogs(context: android.content.Context) {
            try {
                val logDir = getLogDir(context)
                logDir.walkBottomUp().forEach { file ->
                    if (file != logDir) file.delete()
                }
                android.util.Log.w("RadioApplication", "v2.4.147: Cleared all logs under ${logDir.absolutePath}")
            } catch (e: Exception) {
                android.util.Log.e("RadioApplication", "v2.4.147: clearAllLogs failed: ${e.message}")
            }
        }

        // v2.4.147: Write a version marker to every .log file so we can always tell which APK
        // produced the log, even if the file was not cleared.
        fun writeVersionMarkers(context: android.content.Context, versionName: String) {
            try {
                val logDir = getLogDir(context)
                val marker = "=== RadioApp v$versionName ===\n"
                if (logDir.exists()) {
                    logDir.walk().maxDepth(2).filter { it.isFile && it.extension == "log" }.forEach { file ->
                        try {
                            file.appendText(marker)
                        } catch (_: Exception) { }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("RadioApplication", "v2.4.147: writeVersionMarkers failed: ${e.message}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Init crash handler first
        com.radio.app.utils.CrashHandler.getInstance().init(this)
        createNotificationChannel()
        // v3.1.8: 初始化指纹匹配测试通知通道
        com.radio.app.utils.FingerprintTestNotificationHelper.initChannel(this)
        // v2.4.150: 不再自动清空旧版本日志，保留历史记录便于跨版本排查问题。
        // 改为在每个日志文件头部写入版本标记，保证混合日志也能识别出处。
        val currentVersionName = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "" } ?: ""
        val logVersionPrefs = getSharedPreferences("log_version_prefs", MODE_PRIVATE)
        val storedLogVersion = logVersionPrefs.getString("last_log_version", "") ?: ""
        if (storedLogVersion != currentVersionName && currentVersionName.isNotEmpty()) {
            logVersionPrefs.edit().putString("last_log_version", currentVersionName).apply()
        }
        writeVersionMarkers(this, currentVersionName)
        // v3.2.126: 把 segment_annotations 历史标注复制进 mini_programs 正式表（幂等；旧表只读保留）
        Thread {
            try {
                val n = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                    .migrateSegmentAnnotationsToMiniPrograms()
                if (n > 0) android.util.Log.i("RadioApplication", "小节目迁移: segment_annotations → mini_programs 新增 $n 条")
            } catch (e: Throwable) {
                android.util.Log.w("RadioApplication", "小节目迁移失败: ${e.message}")
            }
        }.start()
        // Warm up log dir
        getLogDir(this)
        // v3.1.161: 应用启动时保存当前logcat快照，用于崩溃后排查
        try {
            com.radio.app.utils.LogcatCapture.dumpLogcat(this, maxLines = 500)
        } catch (_: Exception) {}

        // [v2.1.0] Warm up cache dir + migrate legacy PCM cache
        migrateLegacyPcmCache()

        // v3.1.41: 应用启动时清理过期人工指纹（连续两个月零匹配）
        try {
            val db = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            val deleted = db.cleanupExpiredFingerprints()
            if (deleted > 0) {
                android.util.Log.w("RadioApplication", "v3.1.41: 启动时清理了 $deleted 个过期人工指纹")
            }
        } catch (e: Exception) {
            android.util.Log.e("RadioApplication", "v3.1.41: 过期指纹清理失败: ${e.message}")
        }

        // v3.2.81-fix: 启动时清理"周末日期被构造版污染"的节目（问题2：周日节目单凭空出现
        // 《下班路上-全城娱乐》）。每个版本只扫一次（扫全表统计标题星期分布）。
        try {
            val cleanupPrefs = getSharedPreferences("misdated_cleanup", MODE_PRIVATE)
            if (cleanupPrefs.getString("done_version", "") != currentVersionName) {
                val db2 = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                val removed = db2.cleanupMisdatedConstructedEpisodes()
                cleanupPrefs.edit().putString("done_version", currentVersionName).apply()
                // v3.2.90: 清理会删除 DB 行，必须让持久化的节目列表缓存失效，
                // 否则界面仍显示清理前的旧列表（表现为工作日时段消失、需手动刷新才回来）。
                if (removed > 0) {
                    try {
                        getSharedPreferences("episode_list", MODE_PRIVATE).edit().remove("list").apply()
                        getSharedPreferences("episode_list_cache", MODE_PRIVATE).edit().remove("episodes").apply()
                    } catch (_: Exception) {}
                }
                android.util.Log.w("RadioApplication", "v3.2.81: 启动清理周末污染构造版 $removed 条")
            }
        } catch (e: Exception) {
            android.util.Log.e("RadioApplication", "v3.2.81: 周末污染清理失败: ${e.message}")
        }

        // v3.2.124: 节假日/调休日历——启动写一行数据版本日志，并按新日历重判"自动标记"部分
        // v3.2.125: 表扩到 2016–2027，历史日期参与判定；启动后台全量重判一次，只输出一行汇总。
        //（手动标记/手动取消一律不动；虚拟条目与表外年份不参与）
        try {
            com.radio.app.utils.WorkdayCalendar.ensureStartupLog(this)
            Thread {
                try {
                    val settings = com.radio.app.models.AppSettings.getInstance(this)
                    val candidates = try {
                        com.radio.app.database.RadioDatabaseHelper.getInstance(this).getAllEpisodeIdDates()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val stats = settings.reconcileAllAutoNoPreprocess(this, candidates)
                    com.radio.app.utils.WorkdayCalendar.logReconcileSummary(
                        this, stats.scanned, stats.added, stats.removed
                    )
                } catch (e: Exception) {
                    android.util.Log.e("RadioApplication", "v3.2.125: 全量重判失败: ${e.message}")
                }
            }.start()
        } catch (e: Exception) {
            android.util.Log.e("RadioApplication", "v3.2.124: WorkdayCalendar 初始化失败: ${e.message}")
        }

        // v3.2.132: 节假日表远程更新（三级降级：第三方 API → 仓库 config/holidays.json → 内置表），
        // 全程后台线程，失败不影响启动；拉取结果落本地缓存，离线时直接用缓存。
        try {
            com.radio.app.utils.HolidayRemoteSync.start(this)
        } catch (e: Exception) {
            android.util.Log.e("RadioApplication", "v3.2.132: 节假日表远程更新启动失败: ${e.message}")
        }

        // v2.4.52: Kill :subtitle process if APK version changed.
        // The :subtitle process (SubtitleGeneratorService) survives APK updates.
        // Once .so is loaded, it can't be unloaded. We must kill the process
        // so it reloads the new .so on next start.
        // This runs in the MAIN process, so it can safely kill :subtitle.
        try {
            val flagFile = java.io.File(filesDir, "native_lib_version.txt")
            val storedVersion = if (flagFile.exists()) flagFile.readText().trim().toIntOrNull() ?: 0 else 0
            val currentVersion = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
            if (storedVersion != currentVersion) {
                flagFile.writeText(currentVersion.toString())
                android.util.Log.w("RadioApplication", "v2.4.52: APK version changed ($storedVersion → $currentVersion), killing :subtitle process")
                // Method 1: Try ActivityManager.runningAppProcesses
                var killed = false
                try {
                    val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                    for (pi in am.runningAppProcesses) {
                        if (pi.processName == "$packageName:subtitle") {
                            android.util.Log.w("RadioApplication", "v2.4.52: Found :subtitle process (pid=${pi.pid}), killing via killProcess...")
                            android.os.Process.killProcess(pi.pid)
                            killed = true
                            break
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("RadioApplication", "v2.4.52: runningAppProcesses method failed: ${e.message}")
                }
                // Method 2: If runningAppProcesses didn't find it (Android 9+ may hide it),
                // use killBackgroundProcesses as fallback
                if (!killed) {
                    try {
                        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                        am.killBackgroundProcesses("$packageName:subtitle")
                        android.util.Log.w("RadioApplication", "v2.4.52: Called killBackgroundProcesses for :subtitle")
                    } catch (e: Exception) {
                        android.util.Log.e("RadioApplication", "v2.4.52: killBackgroundProcesses failed: ${e.message}")
                    }
                }
                // Method 3: Force stop the entire app package (kills all processes including :subtitle)
                // This is the most reliable method but also kills the main process.
                // Only use if we couldn't kill :subtitle directly.
                if (!killed) {
                    try {
                        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                        // Use reflection to call hidden forceStopPackage API
                        val method = am.javaClass.getMethod("forceStopPackage", String::class.java)
                        method.invoke(am, packageName)
                        android.util.Log.w("RadioApplication", "v2.4.52: Called forceStopPackage for $packageName")
                    } catch (e: Exception) {
                        android.util.Log.e("RadioApplication", "v2.4.52: forceStopPackage failed: ${e.message}")
                        // Last resort: kill all processes with our UID except ourselves
                        try {
                            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                            for (pi in am.runningAppProcesses) {
                                if (pi.uid == android.os.Process.myUid() && pi.pid != android.os.Process.myPid()) {
                                    android.util.Log.w("RadioApplication", "v2.4.52: Killing related process ${pi.processName} (pid=${pi.pid})")
                                    android.os.Process.killProcess(pi.pid)
                                }
                            }
                        } catch (e2: Exception) {
                            android.util.Log.e("RadioApplication", "v2.4.52: all kill methods failed: ${e2.message}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("RadioApplication", "v2.4.52: Failed to check/kill :subtitle process: ${e.message}")
        }
    }

    /**
     * v2.1.0: Migrate legacy PCM cache from getExternalFilesDir/pcm_cache/ to /sdcard/RadioApp/pcm_cache/
     * v2.1.3: Don't delete _5min_16k.pcm - it's valid 16kHz data from SubtitleGeneratorService.
     *         Rename it to _5min.pcm if the new file doesn't exist or is smaller.
     */
    private fun migrateLegacyPcmCache() {
        try {
            val newDir = getPcmCacheDir(this)
            val oldDir = getExternalFilesDir(null)?.let { File(it, "pcm_cache") }
            if (oldDir == null || !oldDir.exists()) return
            val oldFiles = oldDir.listFiles() ?: return
            var migrated = 0
            var renamed = 0
            for (file in oldFiles) {
                if (file.name.endsWith("_5min_16k.pcm")) {
                    // [v2.1.3] This is valid 16kHz PCM from v2.0.98 SubtitleGeneratorService.
                    // Rename to _5min.pcm (unified name) if target doesn't exist or is smaller.
                    val baseName = file.name.replace("_5min_16k.pcm", "_5min.pcm")
                    val target = File(newDir, baseName)
                    if (!target.exists() || target.length() < file.length()) {
                        target.delete()
                        file.renameTo(target)
                        renamed++
                    } else {
                        file.delete()  // New file is better, delete old
                    }
                } else if (file.name.endsWith("_5min_16k.info")) {
                    // Rename info file to match
                    val baseName = file.name.replace("_5min_16k.info", "_5min.info")
                    val target = File(newDir, baseName)
                    if (!target.exists()) {
                        file.renameTo(target)
                    } else {
                        file.delete()
                    }
                } else if (file.name.endsWith("_5min.pcm") || file.name.endsWith("_5min.info") || file.name.endsWith("_5min.wav")) {
                    // Move valid unified files to new location
                    val target = File(newDir, file.name)
                    if (!target.exists()) {
                        file.renameTo(target)
                        migrated++
                    } else {
                        file.delete()  // Duplicate, keep new one
                    }
                } else if (file.name.endsWith(".pcm") || file.name.endsWith(".info") || file.name.endsWith(".wav")) {
                    // Move other PCM-related files
                    val target = File(newDir, file.name)
                    if (!target.exists()) {
                        file.renameTo(target)
                        migrated++
                    }
                }
            }
            // Clean up empty old dir
            if (oldDir.listFiles()?.isEmpty() == true) oldDir.delete()

            // [v2.1.6] Clean up old-format PCM files (e.g., sijiache-20240712-0700_5min.pcm)
            // These were generated by fetchMoreDaysForPreCache which used URL-based episode IDs.
            // New format uses stationId-based IDs (e.g., henan-private-car-2024-07-12-2_5min.pcm)
            // Old format has date without dashes (20240712), new format has dashes (2024-07-12)
            val dateDashPattern = Regex("\\d{4}-\\d{2}-\\d{2}")
            var deletedOldFormat = 0
            newDir.listFiles()?.forEach { f ->
                if ((f.name.endsWith("_5min.pcm") || f.name.endsWith("_5min.info")) &&
                    !dateDashPattern.containsMatchIn(f.name)) {
                    // Old format: no YYYY-MM-DD pattern in filename
                    f.delete()
                    deletedOldFormat++
                }
            }
            if (deletedOldFormat > 0) {
                android.util.Log.d("RadioApp", "migrateLegacyPcmCache: deleted $deletedOldFormat old-format PCM files")
            }

            if (migrated > 0 || renamed > 0 || deletedOldFormat > 0) {
                android.util.Log.d("RadioApp", "migrateLegacyPcmCache: migrated=$migrated, renamed_16k=$renamed, deletedOldFormat=$deletedOldFormat")
            }
        } catch (_: Exception) {}
    }

    private fun applyTheme() {
        try {
            val prefMgr = PreferenceManager(this)
            val settings = prefMgr.loadSettings()
            val theme = settings.uiTheme
            when {
                AppSettings.THEME_FRESH == theme -> setTheme(R.style.Theme_RadioApp_Fresh)
                AppSettings.THEME_CLASSIC == theme -> setTheme(R.style.Theme_RadioApp_Classic)
                AppSettings.THEME_MINIMAL == theme -> setTheme(R.style.Theme_RadioApp_Minimal)
                else -> setTheme(R.style.Theme_RadioApp)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Radio Playback",
                NotificationManager.IMPORTANCE_MIN
            )
            channel.description = "Radio playback controls"
            channel.setShowBadge(false)
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }
}
