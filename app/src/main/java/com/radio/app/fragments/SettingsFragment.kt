package com.radio.app.fragments

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.radio.app.R
import com.radio.app.activities.DislikedEpisodesActivity
import com.radio.app.activities.KeywordSettingsActivity
import com.radio.app.activities.OfflineEngineActivity
import com.radio.app.databinding.FragmentSettingsBinding
import com.radio.app.models.AppSettings
import com.radio.app.services.RadioPlaybackService
import com.radio.app.utils.PreferenceManager
import com.radio.app.utils.ThemeManager
import java.io.File

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefManager: PreferenceManager
    private lateinit var settings: AppSettings
    private var previousTheme: String? = null
    private var suppressListeners = true
    // [v2.0.61] Issue 6 Fix: Track Vosk model directory names for spinner label → dir mapping
    private val voskModelDirs = mutableMapOf<String, String>()  // label → directory name
    // [v2.2.9] Track Whisper model directory names for spinner label → dir mapping
    private val whisperModelDirs = mutableMapOf<String, String>()  // label → directory name
    private var audioTrack: android.media.AudioTrack? = null
    @Volatile private var pcmPlaybackActive = false

    // v3.2.101: 延播 5 分钟测试入口状态（按钮/状态文本，接收服务端进度广播）
    @Volatile private var delayTestRunning = false
    private val delayTestStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val stage = intent.getStringExtra(RadioPlaybackService.EXTRA_DELAY_TEST_STAGE) ?: ""
            val message = intent.getStringExtra(RadioPlaybackService.EXTRA_DELAY_TEST_MESSAGE) ?: ""
            delayTestRunning = stage == "preparing" || stage == "downloading" || stage == "playing"
            val b = _binding ?: return
            if (message.isNotBlank()) b.tvDelayTestStatus.text = message
            b.btnDelayTest.text = if (delayTestRunning) "停止延播测试" else "立即测试延播"
        }
    }

    // v3.2.80: 数据库导出/导入（SAF 文件选择器，无需存储权限）
    private val exportDbLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> if (uri != null) doExportDatabase(uri) }

    private val importDbLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) confirmImportDatabase(uri) }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        prefManager = PreferenceManager(requireContext())
        settings = prefManager.loadSettings()
        previousTheme = settings.uiTheme

        initViews()
        setupListeners()
        updateUI()
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        try {
            LocalBroadcastManager.getInstance(requireContext()).registerReceiver(
                delayTestStatusReceiver,
                IntentFilter(RadioPlaybackService.BROADCAST_DELAY_TEST_STATUS)
            )
        } catch (_: Exception) {}
    }

    override fun onPause() {
        super.onPause()
        try {
            LocalBroadcastManager.getInstance(requireContext()).unregisterReceiver(delayTestStatusReceiver)
        } catch (_: Exception) {}
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // Release any active PCM playback
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
        _binding = null
    }

    private fun initViews() {
        val themeLabels = arrayOf("深色", "清新", "经典", "极简", "自定义")
        val themeAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, themeLabels)
        themeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerTheme.adapter = themeAdapter

        val sizeLabels = arrayOf("小", "中", "大")
        val sizeAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, sizeLabels)
        sizeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerSubtitleSize.adapter = sizeAdapter

        val langLabels = arrayOf("中文", "英文")
        val langAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, langLabels)
        langAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerSubtitleLang.adapter = langAdapter
        binding.spinnerVoiceLang.adapter = langAdapter

        val aiModelLabels = arrayOf("就AI听", "阿里MNN-LLM", "音频分段(VAD+YAMNet)")
        val aiModelAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, aiModelLabels)
        aiModelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerAiModel.adapter = aiModelAdapter

        val asrProviderLabels = mutableListOf<String>()
        val asrProviderAdapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, asrProviderLabels)
        asrProviderAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.spinnerAsrProvider.adapter = asrProviderAdapter

        try {
            addInstalledEnginesToAsrList(asrProviderAdapter)
        } catch (e: Exception) {
            Log.e("SettingsFragment", "addInstalledEngines failed", e)
        }

        
    }

    private fun addInstalledEnginesToAsrList(adapter: ArrayAdapter<String>) {
        try {
            val modelsDir = requireContext().getExternalFilesDir("models")
            if (modelsDir == null || !modelsDir.exists()) return

            // v3.0.0: 仅保留适合手机使用的 Whisper Tiny/Base/Small
            val whisperModels = arrayOf(
                "whisper-tiny" to "本地Whisper Tiny",
                "whisper-base" to "本地Whisper Base",
                "whisper-small" to "本地Whisper Small"
            )
            for ((dir, label) in whisperModels) {
                val modelDir = File(modelsDir, dir)
                if (modelDir.exists()) {
                    val totalSize = calculateDirSize(modelDir)
                    if (totalSize >= 1024 * 1024) {
                        whisperModelDirs[label] = dir  // [v2.2.9] Track label → dir mapping
                        adapter.add(label)
                    }
                }
            }

            // [v2.0.57] Issue 6 Fix: Clear descriptions for Vosk models
            val allDirs = modelsDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            val voskDirs = allDirs.filter {
                it.name.contains("vosk-model", ignoreCase = true)
            }.sortedWith(compareByDescending<File> {
                // Chinese models first, then by size (large before small)
                when {
                    it.name.contains("cn", ignoreCase = true) -> 2
                    it.name.contains("small", ignoreCase = true) -> 0
                    else -> 1
                }
            }.thenBy { it.name })

            // Track used labels to avoid duplicates
            val usedLabels = mutableSetOf<String>()
            for (dir in voskDirs) {
                // [v2.0.56] Validate model directory has am/ and graph/ subdirs
                val amDir = File(dir, "am")
                val graphDir = File(dir, "graph")
                if (!amDir.exists() || !graphDir.exists()) {
                    Log.d("SettingsFragment", "Skipping incomplete Vosk model: ${dir.name} (missing am/ or graph/)")
                    continue
                }
                val totalSize = calculateDirSize(dir)
                if (totalSize >= 1024 * 1024) {
                    // [v2.0.64] Issue 6 Fix: Labels by size as user requested.
                    // "Vosk大模型" / "Vosk小模型" for all models.
                    // Models without "small" in name are large models (vosk-model-cn-0.22 = 2GB).
                    val isSmall = dir.name.contains("small", ignoreCase = true)
                    val isCn = dir.name.contains("cn", ignoreCase = true)
                    val baseLabel = when {
                        isSmall && isCn -> "Vosk中文小模型"
                        isSmall -> "Vosk小模型"
                        isCn -> "Vosk中文大模型"
                        dir.name.contains("en", ignoreCase = true) -> "Vosk英文大模型"
                        dir.name.contains("large", ignoreCase = true) -> "Vosk大模型"
                        else -> "Vosk大模型"
                    }
                    // Make label unique if duplicate exists
                    var label = baseLabel
                    var suffix = 2
                    while (usedLabels.contains(label)) {
                        label = if (isCn) "${baseLabel}(${suffix})" else "${baseLabel}(${dir.name.take(20)})"
                        suffix++
                    }
                    usedLabels.add(label)
                    Log.d("SettingsFragment", "Adding Vosk model: $label (dir=${dir.name})")
                    voskModelDirs[label] = dir.name
                    adapter.add(label)
                }
            }
        } catch (e: Exception) {
            Log.e("SettingsFragment", "addInstalledEngines failed", e)
        }
    }

    private fun setupListeners() {
        binding.switchAutoSkip.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.autoSkipWater = isChecked
            save()
        }
        binding.switchContinuousPlay.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.continuousPlay = isChecked
            save()
        }
        binding.switchDelayPlay5min.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.delayPlayNext5Min = isChecked
            save()
        }
        binding.switchDelayPlayPartial.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.delayPlayDownloadMode = if (isChecked) "partial" else "full"
            save()
        }
        // v3.2.101: 「立即测试延播」——测试中再次点击即停止
        binding.btnDelayTest.setOnClickListener {
            val stopping = delayTestRunning
            val action = if (stopping) RadioPlaybackService.ACTION_DELAY_TEST_STOP
            else RadioPlaybackService.ACTION_DELAY_TEST
            try {
                val intent = Intent(requireContext(), RadioPlaybackService::class.java).apply { this.action = action }
                requireContext().startService(intent)
                binding.tvDelayTestStatus.text = if (stopping) "正在停止延播测试…" else "正在启动延播测试…"
            } catch (e: Exception) {
                binding.tvDelayTestStatus.text = "启动失败：${e.message}"
            }
        }
        // v3.2.102: 长按「立即测试延播」= 强制删除目标缓存并重新走一次 A 下载（验证下载链路）
        binding.btnDelayTest.setOnLongClickListener {
            try {
                val intent = Intent(requireContext(), RadioPlaybackService::class.java).apply {
                    action = RadioPlaybackService.ACTION_DELAY_TEST
                    putExtra(RadioPlaybackService.EXTRA_DELAY_TEST_FORCE, true)
                }
                requireContext().startService(intent)
                binding.tvDelayTestStatus.text = "强制重下：正在删除目标缓存并重新下载…"
                Toast.makeText(requireContext(), "强制重下测试已启动", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                binding.tvDelayTestStatus.text = "启动失败：${e.message}"
            }
            true
        }
        binding.switchAutoDownload.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.autoDownload = isChecked
            save()
        }
        binding.switchAutoCache.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.autoCache = isChecked
            save()
        }
        binding.etPreloadCacheCount.setOnFocusChangeListener { _, hasFocus ->
            if (suppressListeners || hasFocus) return@setOnFocusChangeListener
            val count = binding.etPreloadCacheCount.text.toString().toIntOrNull()
            if (count != null && count > 0 && count <= 100) {
                settings.preloadCacheCount = count
                save()
            } else {
                binding.etPreloadCacheCount.setText(settings.preloadCacheCount.toString())
            }
        }
        // v2.4.175: Pre-cache audio cache max size input
        binding.etPrecacheCacheMaxGb.setOnFocusChangeListener { _, hasFocus ->
            if (suppressListeners || hasFocus) return@setOnFocusChangeListener
            val value = binding.etPrecacheCacheMaxGb.text.toString().toFloatOrNull()
            settings.precacheCacheMaxSizeGb = when {
                value == null -> 10.0f
                value < 1f -> 1f
                value > 50f -> 50f
                else -> value
            }
            updateUI()
            save()
        }
        binding.switchAudioFocus.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.audioFocus = isChecked
            save()
        }
        binding.switchSavePosition.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.savePlaybackPosition = isChecked
            save()
        }
        binding.switchRememberEpisode.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.rememberLastEpisode = isChecked
            save()
        }
        binding.switchWifiPrecache.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.wifiOnlyPreCache = isChecked
            save()
        }
        binding.switchPreprocessing.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.enablePreprocessing = isChecked
            save()
        }
        // v2.4.96: Pre-generate subtitles independent toggle
        binding.switchPreGenerateSubtitles.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.enablePreGenerateSubtitles = isChecked
            save()
            // v2.4.134: 关闭预生成字幕后，立即停止正在运行的字幕生成服务，避免通知栏继续报告进度
            if (!isChecked) {
                try {
                    val intent = Intent(requireContext(), com.radio.app.services.SubtitleGeneratorService::class.java).apply {
                        action = "cancel_all"
                    }
                    requireContext().startService(intent)
                } catch (_: Exception) {}
            }
        }
        // v2.4.149: Patrol full-PCM toggle
        binding.switchPatrolFullPcm.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.patrolGenerateFullPcm = isChecked
            save()
        }
        // v2.4.176: Pre-segment toggle
        binding.switchPreSegment.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            settings.enablePreSegment = isChecked
            save()
        }
        // v2.4.149: PCM cache max size input
        binding.etPcmCacheMaxGb.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val value = binding.etPcmCacheMaxGb.text.toString().toFloatOrNull()
                settings.pcmCacheMaxSizeGb = when {
                    value == null -> 5.0f
                    value < 1f -> 1f
                    value > 10f -> 10f
                    else -> value
                }
                updateUI()
                save()
            }
        }
        binding.spinnerNotificationStyle.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                settings.notificationStyle = when (position) {
                    1 -> "compact"
                    2 -> "minimal"
                    else -> "full"
                }
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerSkipSeconds.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                settings.skipSeconds = when (position) {
                    0 -> 5
                    1 -> 10
                    2 -> 15
                    3 -> 30
                    4 -> 60
                    else -> 15
                }
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // [v2.1.2] Pinduoduo detection interval spinner
        binding.spinnerPinduoduoInterval.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                settings.pinduoduoDetectionInterval = when (position) {
                    0 -> 3
                    1 -> 5
                    2 -> 10
                    3 -> 15
                    4 -> 30
                    else -> 5
                }
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // [v2.4.9] Subtitle scroll pause interval spinner
        binding.spinnerSubtitleScrollPause.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                settings.subtitleScrollPauseSeconds = when (position) {
                    0 -> 5
                    1 -> 10
                    2 -> 15
                    3 -> 20
                    4 -> 30
                    else -> 10
                }
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerTheme.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val themes = arrayOf(
                    AppSettings.THEME_DARK, AppSettings.THEME_FRESH,
                    AppSettings.THEME_CLASSIC, AppSettings.THEME_MINIMAL, AppSettings.THEME_CUSTOM
                )
                val selectedTheme = themes[position]
                if (selectedTheme != settings.uiTheme) {
                    settings.uiTheme = selectedTheme
                    save()
                    applyTheme()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerSubtitleSize.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val sizes = arrayOf(AppSettings.SUBTITLE_SMALL, AppSettings.SUBTITLE_MEDIUM, AppSettings.SUBTITLE_LARGE)
                settings.subtitleSize = sizes[position]
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerSubtitleLang.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val langs = arrayOf(AppSettings.LANG_CN, AppSettings.LANG_EN)
                settings.subtitleLanguage = langs[position]
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerVoiceLang.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val langs = arrayOf(AppSettings.LANG_CN, AppSettings.LANG_EN)
                settings.voiceLanguage = langs[position]
                save()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerAiModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val models = arrayOf(
                    AppSettings.AI_MODEL_JIU_AI_TING,
                    AppSettings.AI_MODEL_MNN_LLM,
                    AppSettings.AI_MODEL_AUDIO_VAD
                )
                settings.aiModel = models[position]
                save()
                Toast.makeText(requireContext(), "AI分段模型已切换: " + parent?.getItemAtPosition(position), Toast.LENGTH_SHORT).show()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerAsrProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressListeners) return
                val selected = binding.spinnerAsrProvider.selectedItem.toString()
                // [v2.0.61] Issue 6 Fix: Correct label → provider mapping
                // IMPORTANT: Check "Whisper在线" BEFORE "本地Whisper" (both start with "Whisper")
                val providerId = when {
                    selected.startsWith("本地Whisper") -> {
                        // [v2.2.9] Save the specific Whisper model directory
                        val dirName = whisperModelDirs[selected] ?: ""
                        settings.whisperModelDir = dirName
                        // [v2.2.9] Reset forceVosk when user explicitly selects Whisper (they want to try again)
                        settings.forceVoskUntil = 0
                        settings.whisperCrashCount = 0
                        "whisper-local"
                    }
                    selected.startsWith("Vosk") -> {
                        // [v2.0.61] Issue 6: Save the specific Vosk model directory
                        val dirName = voskModelDirs[selected] ?: ""
                        settings.voskModelDir = dirName
                        "vosk-local"
                    }
                    else -> {
                        val providers = arrayOf(AppSettings.ASR_VOSK)
                        if (position < providers.size) providers[position] else selected
                    }
                }
                settings.asrProvider = providerId
                save()
                val dirInfo = when {
                    providerId == "vosk-local" -> " (dir=${settings.voskModelDir})"
                    providerId == "whisper-local" -> " (dir=${settings.whisperModelDir})"
                    else -> ""
                }
                Toast.makeText(requireContext(), "字幕生成方案已切换: $selected → $providerId$dirInfo", Toast.LENGTH_SHORT).show()
                // [v2.0.99] Send broadcast to SubtitleGeneratorService to reload ASR settings.
                // The service runs in :subtitle process and its AppSettings singleton is stale.
                // reloadAsrSettings() is called at the start of each subtitle generation,
                // but this broadcast ensures the service picks up the change even if a task
                // is about to start in the next few seconds.
                try {
                    val intent = android.content.Intent("com.radio.app.ASR_PROVIDER_CHANGED")
                    intent.setPackage(requireContext().packageName)
                    intent.putExtra("asr_provider", providerId)
                    if (providerId == "vosk-local") {
                        intent.putExtra("vosk_model_dir", settings.voskModelDir)
                    }
                    if (providerId == "whisper-local") {
                        intent.putExtra("whisper_model_dir", settings.whisperModelDir)  // [v2.2.9]
                    }
                    requireContext().sendBroadcast(intent)
                } catch (_: Exception) {}
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.btnClearCache.setOnClickListener { showClearCacheDialog() }
        binding.btnManagePcmCache.setOnClickListener { showPcmCacheDialog() }
        binding.btnManageOfflineEngine.setOnClickListener {
            startActivity(Intent(requireContext(), OfflineEngineActivity::class.java))
        }
        binding.btnCustomizeColors.setOnClickListener { showColorPickerDialog() }
        binding.tvDislikedEpisodes.setOnClickListener {
            startActivity(Intent(requireContext(), DislikedEpisodesActivity::class.java))
        }
        binding.tvKeywordSettings.setOnClickListener {
            startActivity(Intent(requireContext(), KeywordSettingsActivity::class.java))
        }
        // v3.2.126: 小节目管理入口（形态对齐音频指纹管理）
        binding.tvMiniProgramManagement.setOnClickListener {
            startActivity(Intent(requireContext(), com.radio.app.activities.MiniProgramManagementActivity::class.java))
        }
        binding.tvAbout.setOnClickListener {
            showAboutDialog()
        }
        binding.tvLauncherIcon.setOnClickListener {
            showLauncherIconDialog()
        }
        // v3.2.80: 数据库导出/导入
        binding.btnExportDb.setOnClickListener {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
            exportDbLauncher.launch("radio_app_backup_$stamp.db")
        }
        binding.btnImportDb.setOnClickListener {
            importDbLauncher.launch(arrayOf("*/*"))
        }
        updateLauncherIconDesc()
    }

    // ===== v3.2.80: 数据库导出/导入 =====
    private fun doExportDatabase(uri: Uri) {
        val ctx = context ?: return
        Toast.makeText(ctx, "正在导出数据库...", Toast.LENGTH_SHORT).show()
        Thread {
            var err: String? = null
            try {
                val out = ctx.contentResolver.openOutputStream(uri, "w")
                if (out == null) {
                    err = "无法打开目标文件"
                } else {
                    out.use { com.radio.app.database.RadioDatabaseHelper.exportTo(ctx, it) }
                }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            val message = if (err == null) "数据库导出成功" else "导出失败: $err"
            activity?.runOnUiThread {
                Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun confirmImportDatabase(uri: Uri) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("导入数据库")
            .setMessage("将用所选备份覆盖当前数据库（播放记录、字幕、分段、指纹等），当前数据会丢失且不可撤销。\n\n建议先等待正在进行的分段、字幕任务结束。是否继续？")
            .setPositiveButton("导入") { _, _ -> doImportDatabase(uri) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doImportDatabase(uri: Uri) {
        val ctx = context ?: return
        Toast.makeText(ctx, "正在导入数据库...", Toast.LENGTH_SHORT).show()
        Thread {
            var err: String? = null
            try {
                val input = ctx.contentResolver.openInputStream(uri)
                if (input == null) {
                    err = "无法读取所选文件"
                } else {
                    input.use { err = com.radio.app.database.RadioDatabaseHelper.importFrom(ctx, it) }
                }
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            }
            val message = err ?: "数据库导入成功"
            activity?.runOnUiThread {
                if (err == null) {
                    AlertDialog.Builder(ctx)
                        .setTitle("导入成功")
                        .setMessage("数据库已恢复，重启应用后生效。")
                        .setPositiveButton("立即重启") { _, _ -> restartApp() }
                        .setNegativeButton("稍后", null)
                        .show()
                } else {
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun restartApp() {
        val ctx = context ?: return
        try {
            val intent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                ctx.startActivity(intent)
            }
        } catch (_: Exception) {}
        Runtime.getRuntime().exit(0)
    }

    // ===== v3.2.57: 可切换桌面图标 =====
    private data class LauncherIconOption(
        val key: String,
        val label: String,
        val iconRes: Int,
        val aliasClass: String?
    )

    private val launcherIconOptions = listOf(
        LauncherIconOption("d", "广播塔（默认）", R.mipmap.ic_launcher_d, null),
        LauncherIconOption("a", "耳机声波", R.mipmap.ic_launcher_a, "com.radio.app.activities.MainActivityAliasA"),
        LauncherIconOption("b", "复古收音机", R.mipmap.ic_launcher_b, "com.radio.app.activities.MainActivityAliasB"),
        LauncherIconOption("c", "分段波形", R.mipmap.ic_launcher_c, "com.radio.app.activities.MainActivityAliasC")
    )

    private fun getLauncherIconPref(): String {
        return requireContext().getSharedPreferences("launcher_icon", Context.MODE_PRIVATE)
            .getString("selected", "d") ?: "d"
    }

    private fun updateLauncherIconDesc() {
        val cur = getLauncherIconPref()
        val opt = launcherIconOptions.firstOrNull { it.key == cur } ?: launcherIconOptions[0]
        binding.tvLauncherIconDesc.text = "当前：${opt.label}（更换后桌面图标数秒内刷新）"
    }

    private fun showLauncherIconDialog() {
        val ctx = requireContext()
        val cur = getLauncherIconPref()
        val dm = resources.displayMetrics.density
        val pad = (14 * dm).toInt()
        val iconSize = (56 * dm).toInt()

        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        var selectedKey = cur
        val rows = mutableListOf<Pair<android.widget.LinearLayout, LauncherIconOption>>()

        fun refreshRows() {
            for ((row, opt) in rows) {
                row.setBackgroundColor(
                    if (opt.key == selectedKey) android.graphics.Color.parseColor("#22667EEA")
                    else android.graphics.Color.TRANSPARENT
                )
            }
        }

        for (opt in launcherIconOptions) {
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(pad, pad / 2, pad, pad / 2)
                val iv = android.widget.ImageView(ctx).apply {
                    setImageResource(opt.iconRes)
                    layoutParams = android.widget.LinearLayout.LayoutParams(iconSize, iconSize)
                }
                val tv = android.widget.TextView(ctx).apply {
                    text = opt.label
                    textSize = 15f
                    setPadding(pad, 0, 0, 0)
                }
                addView(iv)
                addView(tv)
                setOnClickListener {
                    selectedKey = opt.key
                    refreshRows()
                }
            }
            rows.add(row to opt)
            container.addView(row)
        }
        refreshRows()

        AlertDialog.Builder(ctx)
            .setTitle("选择应用图标")
            .setView(container)
            .setPositiveButton("应用") { _, _ ->
                if (selectedKey != cur) {
                    applyLauncherIcon(selectedKey)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyLauncherIcon(key: String) {
        val ctx = requireContext().applicationContext
        val pm = ctx.packageManager
        val pkg = ctx.packageName
        val selected = launcherIconOptions.firstOrNull { it.key == key } ?: return
        try {
            // 禁用所有 alias
            for (opt in launcherIconOptions) {
                val alias = opt.aliasClass ?: continue
                pm.setComponentEnabledSetting(
                    android.content.ComponentName(pkg, alias),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
            }
            if (selected.aliasClass != null) {
                // 选 A/B/C：禁用 MainActivity 启动组件，启用所选 alias
                pm.setComponentEnabledSetting(
                    android.content.ComponentName(pkg, "com.radio.app.activities.MainActivity"),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
                pm.setComponentEnabledSetting(
                    android.content.ComponentName(pkg, selected.aliasClass),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
            } else {
                // 选 D（默认）：恢复 MainActivity 默认启用状态
                pm.setComponentEnabledSetting(
                    android.content.ComponentName(pkg, "com.radio.app.activities.MainActivity"),
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
            }
            ctx.getSharedPreferences("launcher_icon", Context.MODE_PRIVATE)
                .edit().putString("selected", key).apply()
            updateLauncherIconDesc()
            android.widget.Toast.makeText(ctx, "桌面图标已切换，数秒内生效", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(ctx, "切换图标失败: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** Issue 14: app version shown in the About dialog */
    private fun getAppVersion(): String {
        return try {
            @Suppress("DEPRECATION")
            val pInfo = requireContext().packageManager.getPackageInfo(requireContext().packageName, 0)
            pInfo.versionName ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
    }

    private fun getAppVersionCode(): Long {
        return try {
            @Suppress("DEPRECATION")
            val pInfo = requireContext().packageManager.getPackageInfo(requireContext().packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode.toLong()
            }
        } catch (e: Exception) {
            0L
        }
    }

    private fun showAboutDialog() {
        // v3.1.245: 应用名由"电台回放助手"改为"就AI听"，并增加"详细帮助"入口
        val ctx = requireContext()
        val aboutText = "就AI听\n版本: ${getAppVersion()}\n版本号: ${getAppVersionCode()}\n\n「就AI听」是一款电台回放助手，帮您轻松回听河南地方电台节目，自动分段、跳过水段、并生成字幕。"

        val helpText = buildString {
            appendLine("一、节目单（首页「往期节目」）")
            appendLine("· 顶部可选择电台与日期，「今天」按钮快速回到当日，「刷新」重新拉取节目单")
            appendLine("· 每条节目显示：标题、播出时间、时长（X分钟），分段生成后追加显示片段数（Y片段）")
            appendLine("· 节目行状态徽标：不喜欢、已缓存、缓存 5 分钟、缓存异常、完整字幕/部分字幕、无需预处理、正在播放")
            appendLine("· 点击节目：有音频则进入播放页；直播尚未结束的节目会提示稍后再试")
            appendLine("· 标记为「不喜欢」的节目弱化显示，且不进入自动播放计划")
            appendLine()
            appendLine("二、播放页")
            appendLine("· 主进度条拖拽定位，下方细条显示缓存进度")
            appendLine("· 中央控制区：上一片段 / -15秒 / 播放暂停 / +15秒 / 下一片段")
            appendLine("  快进快退秒数可在设置中调整（5/10/15/30/60 秒）")
            appendLine("· 节目导航：上一节目 / 下一节目，按播放计划切换")
            appendLine("· 「下一片段」：跳到当前分段结尾；处于最后一个分段时自动跨到下一节目首个干货段")
            appendLine("· 开启「自动跳过水分」后，点播水货段也会自动跳到下一干货段")
            appendLine("· 片段列表右侧入口可查看播放计划 / 播放历史 / 切换字幕显示")
            appendLine()
            appendLine("三、自动分段（三层分段）")
            appendLine("· 节目音频就绪后自动分析，把整期节目切成连续分段：")
            appendLine("  干货段：主持人讲话等正片内容；水货段：歌曲、广告、片花、静音等")
            appendLine("· 第一层：音频指纹滑动窗口快筛（相似度 0.70），直接命中已知水货片段；")
            appendLine("  无指纹库时回退到 VAD+YAMNet 全流程")
            appendLine("· 后续层：Silero VAD 粗分语音/静音，YAMNet 对语音区间密集分类、")
            appendLine("  静音区间稀疏采样，指纹二次判定召回（阈值 0.82），窗口精修边界（±1.5秒）")
            appendLine("· 已针对背景音乐大小做防误判：取消频谱比值一票判干、")
            appendLine("  提高强语音保护门槛、分析失败的区间不再默认判干货")
            appendLine()
            appendLine("四、长按节目管理菜单")
            appendLine("· 标记/取消不喜欢：同名节目弱化显示、不进播放计划")
            appendLine("· 删除字幕：清除该节目字幕，下次播放时重新生成")
            appendLine("· 删除缓存：删除该节目已下载的音频文件")
            appendLine("· 标记/取消无需预处理：该节目不再自动缓存、分段、生成字幕")
            appendLine("· 删除分段：清除该节目全部分段与分析数据，需要时自动重新生成")
            appendLine("· 各菜单项按节目当前状态出现（如未缓存的节目不出现删除缓存）")
            appendLine()
            appendLine("五、自动跳过水段与连播")
            appendLine("· 自动跳过水分：播放到水货段自动跳到下一干货段")
            appendLine("· 连续播放：当前节目播完自动按播放计划续播下一节目")
            appendLine("· 播放计划：以当前节目为起点排出后续待播清单；手动或自动切换节目后")
            appendLine("  计划都会跟随重建，本地缺当日节目单时自动联网补拉当日及后续3天")
            appendLine("· 播放历史：可查看最近听过的节目并一键续播")
            appendLine()
            appendLine("六、延播 5 分钟（设置 → 延播 5 分钟）")
            appendLine("· 开启后，当前节目播完、下一档是「不喜欢」且它是「喜欢节目之后紧接的那一档」时，")
            appendLine("  自动播放该档前 5 分钟，再按播放计划接下一档；连续多个不喜欢里只处理第一个")
            appendLine("· 延播节目不进播放计划、不写播放进度，但会记入播放历史")
            appendLine("· 延播期间不自动生成 PCM/字幕/分段；手动点「生成字幕」「AI分段」仍可正常执行")
            appendLine("· 预缓存巡逻会提前准备节目单里所有「喜欢→不喜欢」切换点；开启「只下载前 5 分钟」")
            appendLine("  约 8MB，不占普通预缓存名额；关闭则下载整档并占用名额；5 分钟播完即删除缓存")
            appendLine("· 「立即测试延播」：点按用现有缓存试播 5 分钟，长按删除缓存重新下载再测；")
            appendLine("  测试不写进度、不进历史，结束自动回到原节目与原位置")
            appendLine("· 延播中「下一段」= 结束延播并直接接下一档，「上一段」= 回到这 5 分钟开头")
            appendLine("· 网络不稳定或播放异常时，可关闭「只下载前 5 分钟」改用整档下载")
            appendLine()
            appendLine("七、启动续播")
            appendLine("· 开启设置中的「播放记忆」后，启动 App 弹出「是否继续播放上次的节目《标题》？」")
            appendLine("  选择「继续播放」直接进入播放页，「取消」留在首页")
            appendLine()
            appendLine("八、音频指纹管理（设置 → 音频指纹管理）")
            appendLine("· 页面顶部显示当前指纹数量统计")
            appendLine("· 批量测试：对全部指纹执行 PCM 匹配测试，验证指纹可用性")
            appendLine("· 指纹分组管理：查看自动聚类的指纹分组，可「重新计算分组」")
            appendLine("· 指纹分类管理：维护指纹的类别归属")
            appendLine("· 指纹素材来自分段过程中「添加为水分指纹」保存的重复片段（片头、广告等），")
            appendLine("  用于三层分段第一层快筛与二次判定，提升跨节目识别准确率")
            appendLine()
            appendLine("九、缓存与预处理")
            appendLine("· 启用预缓存：自动下载节目音频；「WiFi预缓存」限定仅 WiFi 下载")
            appendLine("· 预缓存数量：控制后台预缓存的节目个数；预缓存音频缓存上限（GB）超限自动清理最旧")
            appendLine("· 音频预处理：播放前提前完成音频解码，即点即播")
            appendLine("· 预分段：提前生成三层分段，播放页立即显示分段条")
            appendLine("· 预先生成字幕：提前生成字幕文件")
            appendLine("· 巡逻预生成完整版PCM：后台巡逻补齐分段分析所需的 PCM 数据；")
            appendLine("  PCM 缓存上限（GB）超限自动清理")
            appendLine("· 设置页底部显示缓存总大小，可「清理缓存」，也可进入「PCM解码缓存管理」单独处理")
            appendLine()
            appendLine("十、其他设置")
            appendLine("· AI分段模型 / 字幕生成方案：选择分段与字幕使用的引擎")
            appendLine("· 音频焦点：电话或其他应用发声时自动暂停，结束后恢复")
            appendLine("· 通知样式：播放通知可选 标准/紧凑/极简")
            appendLine("· 界面风格：主题切换；「自定义颜色」精细调整界面配色")
            appendLine("· 应用图标：4 款桌面图标可选（广播塔/耳机声波/复古收音机/分段波形），切换后数秒生效")
            appendLine()
            appendLine("十一、常见问题")
            appendLine("· 节目显示「已缓存」但无片段数：音频已下载、分段尚未生成或刚被删除，")
            appendLine("  播放或预处理时会自动生成；生成后节目单自动刷新显示")
            appendLine("· 相邻同类型分段会自动合并：干货段上限 10 分钟、水货段上限 10 分钟，")
            appendLine("  水货段间隔不超过 20 秒也会合并；过短碎段并入相邻段，属正常现象")
            appendLine("· 偶尔分段与听感不符：电台是人声与背景音乐的混音，声学判定存在误差")
            appendLine("· 删除分段/字幕/缓存后不可恢复，需要重新生成或下载")
        }

        val scroll = android.widget.ScrollView(ctx).apply {
            val tv = android.widget.TextView(context).apply {
                text = helpText
                textSize = 14f
                setLineSpacing(4f, 1.08f)
                setPadding(44, 28, 44, 28)
            }
            addView(tv)
        }

        AlertDialog.Builder(ctx)
            .setTitle("关于")
            .setMessage(aboutText)
            .setPositiveButton("确定", null)
            .setNeutralButton("详细帮助") { _, _ ->
                AlertDialog.Builder(ctx)
                    .setTitle("使用帮助")
                    .setView(scroll)
                    .setPositiveButton("知道了", null)
                    .show()
            }
            .show()
    }

    private fun updateUI() {
        binding.switchAutoSkip.isChecked = settings.autoSkipWater
        binding.switchContinuousPlay.isChecked = settings.continuousPlay
        binding.switchDelayPlay5min.isChecked = settings.delayPlayNext5Min
        binding.switchDelayPlayPartial.isChecked = settings.delayPlayDownloadMode != "full"
        binding.switchAutoDownload.isChecked = settings.autoDownload
        binding.switchAutoCache.isChecked = settings.autoCache
        binding.switchAudioFocus.isChecked = settings.audioFocus
        binding.switchSavePosition.isChecked = settings.savePlaybackPosition
        binding.switchRememberEpisode.isChecked = settings.rememberLastEpisode
        binding.switchWifiPrecache.isChecked = settings.wifiOnlyPreCache
        binding.switchPreprocessing.isChecked = settings.enablePreprocessing
        binding.switchPreGenerateSubtitles.isChecked = settings.enablePreGenerateSubtitles  // v2.4.96
        binding.switchPatrolFullPcm.isChecked = settings.patrolGenerateFullPcm  // v2.4.149
        binding.etPcmCacheMaxGb.setText(String.format("%.1f", settings.pcmCacheMaxSizeGb))  // v2.4.149
        binding.switchPreSegment.isChecked = settings.enablePreSegment  // v2.4.176
        binding.etPrecacheCacheMaxGb.setText(String.format("%.1f", settings.precacheCacheMaxSizeGb))  // v2.4.175
        val notificationStyle = settings.notificationStyle
        val notificationIndex = when (notificationStyle) {
            "compact" -> 1
            "minimal" -> 2
            else -> 0
        }
        binding.spinnerNotificationStyle.setSelection(notificationIndex)
        binding.etPreloadCacheCount.setText(settings.preloadCacheCount.toString())

        // 快进快退时间
        val skipSecondsIndex = when (settings.skipSeconds) {
            5 -> 0; 10 -> 1; 15 -> 2; 30 -> 3; 60 -> 4
            else -> 2
        }
        binding.spinnerSkipSeconds.setSelection(skipSecondsIndex)

        // [v2.1.2] Pinduoduo detection interval
        val pinduoduoIntervalIndex = when (settings.pinduoduoDetectionInterval) {
            3 -> 0; 5 -> 1; 10 -> 2; 15 -> 3; 30 -> 4
            else -> 1
        }
        binding.spinnerPinduoduoInterval.setSelection(pinduoduoIntervalIndex)

        // [v2.4.9] Subtitle scroll pause interval
        val scrollPauseIndex = when (settings.subtitleScrollPauseSeconds) {
            5 -> 0; 10 -> 1; 15 -> 2; 20 -> 3; 30 -> 4
            else -> 1
        }
        binding.spinnerSubtitleScrollPause.setSelection(scrollPauseIndex)

        suppressListeners = true

        val themeListener = binding.spinnerTheme.onItemSelectedListener
        binding.spinnerTheme.onItemSelectedListener = null
        val themes = arrayOf(AppSettings.THEME_DARK, AppSettings.THEME_FRESH, AppSettings.THEME_CLASSIC, AppSettings.THEME_MINIMAL, AppSettings.THEME_CUSTOM)
        themes.indexOfFirst { it == settings.uiTheme }.takeIf { it >= 0 }?.let { binding.spinnerTheme.setSelection(it) }
        binding.spinnerTheme.onItemSelectedListener = themeListener

        val sizeListener = binding.spinnerSubtitleSize.onItemSelectedListener
        binding.spinnerSubtitleSize.onItemSelectedListener = null
        val sizes = arrayOf(AppSettings.SUBTITLE_SMALL, AppSettings.SUBTITLE_MEDIUM, AppSettings.SUBTITLE_LARGE)
        sizes.indexOfFirst { it == settings.subtitleSize }.takeIf { it >= 0 }?.let { binding.spinnerSubtitleSize.setSelection(it) }
        binding.spinnerSubtitleSize.onItemSelectedListener = sizeListener

        val langListener = binding.spinnerSubtitleLang.onItemSelectedListener
        binding.spinnerSubtitleLang.onItemSelectedListener = null
        val langs = arrayOf(AppSettings.LANG_CN, AppSettings.LANG_EN)
        langs.indexOfFirst { it == settings.subtitleLanguage }.takeIf { it >= 0 }?.let { binding.spinnerSubtitleLang.setSelection(it) }
        binding.spinnerSubtitleLang.onItemSelectedListener = langListener

        val voiceLangListener = binding.spinnerVoiceLang.onItemSelectedListener
        binding.spinnerVoiceLang.onItemSelectedListener = null
        langs.indexOfFirst { it == settings.voiceLanguage }.takeIf { it >= 0 }?.let { binding.spinnerVoiceLang.setSelection(it) }
        binding.spinnerVoiceLang.onItemSelectedListener = voiceLangListener

        val aiModelListener = binding.spinnerAiModel.onItemSelectedListener
        binding.spinnerAiModel.onItemSelectedListener = null
        val aiModels = arrayOf(AppSettings.AI_MODEL_JIU_AI_TING, AppSettings.AI_MODEL_MNN_LLM, AppSettings.AI_MODEL_AUDIO_VAD)
        aiModels.indexOfFirst { it == settings.aiModel }.takeIf { it >= 0 }?.let { binding.spinnerAiModel.setSelection(it) }
        binding.spinnerAiModel.onItemSelectedListener = aiModelListener

        val asrProviderListener = binding.spinnerAsrProvider.onItemSelectedListener
        binding.spinnerAsrProvider.onItemSelectedListener = null
        val asrProviders = arrayOf(AppSettings.ASR_VOSK)
        val savedProvider = settings.asrProvider
        val savedVoskDir = settings.voskModelDir  // [v2.0.61] Issue 6: Use saved Vosk model dir
        val savedWhisperDir = settings.whisperModelDir  // [v2.2.9] Use saved Whisper model dir
        val index = asrProviders.indexOfFirst { it == savedProvider }
        val adapter = binding.spinnerAsrProvider.adapter as? ArrayAdapter<*>
        if (index >= 0) {
            binding.spinnerAsrProvider.setSelection(index)
        } else if (savedProvider == "whisper-local") {
            // [v2.2.9] Match the SPECIFIC Whisper model by saved directory name
            val whisperLabel = whisperModelDirs.entries.find { it.value == savedWhisperDir }?.key
            val whisperIndex = if (whisperLabel != null) {
                (0 until (adapter?.count ?: 0)).indexOfFirst {
                    adapter?.getItem(it)?.toString() == whisperLabel
                }
            } else {
                // Fallback: find first 本地Whisper label
                (0 until (adapter?.count ?: 0)).indexOfFirst {
                    val item = adapter?.getItem(it)?.toString() ?: ""
                    item.startsWith("本地Whisper")
                }
            }
            if (whisperIndex >= 0) binding.spinnerAsrProvider.setSelection(whisperIndex)
        } else if (savedProvider == "vosk-local") {
            // [v2.0.61] Issue 6 Fix: Match the SPECIFIC Vosk model by saved directory name
            // Find the label that maps to the saved directory, not just the first Vosk label
            val voskLabel = voskModelDirs.entries.find { it.value == savedVoskDir }?.key
            val voskIndex = if (voskLabel != null) {
                (0 until (adapter?.count ?: 0)).indexOfFirst {
                    adapter?.getItem(it)?.toString() == voskLabel
                }
            } else {
                // Fallback: find first Vosk label
                (0 until (adapter?.count ?: 0)).indexOfFirst {
                    val item = adapter?.getItem(it)?.toString() ?: ""
                    item.startsWith("Vosk")
                }
            }
            if (voskIndex >= 0) binding.spinnerAsrProvider.setSelection(voskIndex)
        }
        binding.spinnerAsrProvider.onItemSelectedListener = asrProviderListener

        val cacheSize = calculateCacheSize()
        binding.tvCacheSize.text = "缓存大小: " + formatSize(cacheSize)

        binding.root.postDelayed({
            suppressListeners = false
        }, 500)
    }

    private val AUDIO_EXTENSIONS = setOf(
        ".mp3", ".mp4", ".m4a", ".aac", ".ogg", ".flac", ".wma",
        ".m3u8", ".ts", ".m3u", ".opus", ".amr", ".mid", ".midi"
    )
    // .wav and .pcm files are excluded from cache clear - they are managed in PCM cache dialog

    private fun calculateCacheSize(): Long {
        var size = 0L
        // [v2.1.1] Include centralized RadioApp cache dir (episodes + pcm_cache)
        size += calculateAudioDirSize(com.radio.app.RadioApplication.getEpisodesCacheDir(requireContext()))
        size += calculateAudioDirSize(com.radio.app.RadioApplication.getPcmCacheDir(requireContext()))
        // Also scan legacy dirs for any remaining files
        size += calculateAudioDirSize(requireContext().cacheDir)
        requireContext().externalCacheDir?.let { size += calculateAudioDirSize(it) }
        requireContext().filesDir?.let { size += calculateAudioDirSize(it) }
        requireContext().getExternalFilesDir(null)?.let { size += calculateAudioDirSize(it) }
        return size
    }

    private fun calculateAudioDirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0
        var size = 0L
        val files = dir.listFiles()
        if (files != null) {
            for (file in files) {
                size += if (file.isDirectory) calculateAudioDirSize(file)
                else if (isAudioFile(file.name)) file.length()
                else 0
            }
        }
        return size
    }

    private fun isAudioFile(name: String): Boolean {
        val lower = name.lowercase()
        return AUDIO_EXTENSIONS.any { lower.endsWith(it) }
    }

    private fun calculateDirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0
        var size = 0L
        val files = dir.listFiles()
        if (files != null) {
            for (file in files) {
                size += if (file.isDirectory) calculateDirSize(file) else file.length()
            }
        }
        return size
    }

    private fun showClearCacheDialog() {
        val allFiles = mutableListOf<File>()
        // [v2.1.1] Scan centralized RadioApp cache dirs first
        scanAudioFilesRecursive(com.radio.app.RadioApplication.getEpisodesCacheDir(requireContext()), allFiles)
        scanAudioFilesRecursive(com.radio.app.RadioApplication.getPcmCacheDir(requireContext()), allFiles)
        // Also scan legacy dirs for any remaining files
        scanAudioFilesRecursive(requireContext().cacheDir, allFiles)
        requireContext().externalCacheDir?.let { scanAudioFilesRecursive(it, allFiles) }
        requireContext().filesDir?.let { scanAudioFilesRecursive(it, allFiles) }
        requireContext().getExternalFilesDir(null)?.let { scanAudioFilesRecursive(it, allFiles) }

        if (allFiles.isEmpty()) {
            Toast.makeText(requireContext(), "暂无缓存文件", Toast.LENGTH_SHORT).show()
            return
        }

        // v3.0.1: 按文件名称排序
        allFiles.sortBy { it.name }
        val files = allFiles.toTypedArray()
        val radioAppPath = com.radio.app.RadioApplication.getCacheRootDir(requireContext()).absolutePath
        val cachePath = requireContext().cacheDir.absolutePath
        val extCachePath = requireContext().externalCacheDir?.absolutePath ?: ""
        val filesPath = requireContext().filesDir?.absolutePath ?: ""
        val extFilesPath = requireContext().getExternalFilesDir(null)?.absolutePath ?: ""
        val fileNames = Array(files.size) { i ->
            val path = files[i].absolutePath
            val shortPath = when {
                path.startsWith(radioAppPath) -> "[RadioApp]" + path.replace(radioAppPath, "...")
                extCachePath.isNotEmpty() && path.startsWith(extCachePath) -> "[外缓存]" + path.replace(extCachePath, "...")
                path.startsWith(cachePath) -> "[内缓存]" + path.replace(cachePath, "...")
                extFilesPath.isNotEmpty() && path.startsWith(extFilesPath) -> "[外文件]" + path.replace(extFilesPath, "...")
                filesPath.isNotEmpty() && path.startsWith(filesPath) -> "[内文件]" + path.replace(filesPath, "...")
                else -> path
            }
            shortPath + " (" + formatSize(files[i].length()) + ")"
        }
        val checked = BooleanArray(files.size) { true }
        showClearCacheDialogWithButtons(files, fileNames, checked)
    }

    // Issue 10: 自定义多选列表适配器，允许文件名换行显示多行并省略结尾，
    // 避免长缓存文件名被系统默认布局单行截断而看不全。
    // [v2.0.98] Increased maxLines from 2 to 4 to show full file name + size.
    private fun createMultiChoiceAdapter(fileNames: Array<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(requireContext(), android.R.layout.simple_list_item_multiple_choice, fileNames) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                view.findViewById<TextView>(android.R.id.text1)?.apply {
                    maxLines = 4
                    ellipsize = null
                    textSize = 11f
                }
                return view
            }
        }
    }

    private fun showClearCacheDialogWithButtons(files: Array<File>, fileNames: Array<String>, checked: BooleanArray) {
        // 创建垂直布局：按钮在顶部（固定可见），列表在下方（可滚动）
        val contentView = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 按钮行（始终固定在顶部）
        val btnContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(10, 8, 10, 8)
        }
        val btnClearAll = Button(requireContext()).apply {
            text = "清空全部(${files.size}个)"
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xFFE53935.toInt())
            textSize = 13f
        }
        val btnSelectAll = Button(requireContext()).apply { text = "全选"; textSize = 13f }
        val btnSelectNone = Button(requireContext()).apply { text = "全不选"; textSize = 13f }
        val btnInvert = Button(requireContext()).apply { text = "反选"; textSize = 13f }
        val btnDislikeFilter = Button(requireContext()).apply {
            text = "不喜欢"
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xFFFF9800.toInt())
            textSize = 13f
        }
        btnContainer.addView(btnSelectAll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnSelectNone, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnInvert, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnDislikeFilter, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnClearAll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        contentView.addView(btnContainer)

        // ListView（可滚动，位于按钮下方）
        val listView = android.widget.ListView(requireContext()).apply {
            choiceMode = android.widget.AbsListView.CHOICE_MODE_MULTIPLE
            adapter = createMultiChoiceAdapter(fileNames)
            for (i in checked.indices) { setItemChecked(i, checked[i]) }
        }
        contentView.addView(listView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("选择要删除的缓存文件 (${files.size}个)")
            .setView(contentView)
            .setPositiveButton("删除选中") { _, _ ->
                var deletedSize = 0L
                for (i in files.indices) {
                    if (checked[i] && files[i].delete()) deletedSize += files[i].length()
                }
                Toast.makeText(requireContext(), "已删除 " + formatSize(deletedSize), Toast.LENGTH_SHORT).show()
                updateUI()
            }
            .setNegativeButton("取消", null)
            .create()

        // 点击列表项时同步 checked 数组
        listView.setOnItemClickListener { _, _, position, _ ->
            checked[position] = listView.isItemChecked(position)
        }

        // 清空全部按钮：直接删除所有文件
        btnClearAll.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("确认清空全部缓存")
                .setMessage("将删除全部${files.size}个缓存文件，此操作不可撤销。")
                .setPositiveButton("确认清空") { _, _ ->
                    var deletedSize = 0L
                    for (f in files) { if (f.delete()) deletedSize += f.length() }
                    Toast.makeText(requireContext(), "已清空全部缓存 " + formatSize(deletedSize), Toast.LENGTH_SHORT).show()
                    updateUI()
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        btnSelectAll.setOnClickListener {
            for (i in checked.indices) { checked[i] = true; listView.setItemChecked(i, true) }
        }
        btnSelectNone.setOnClickListener {
            for (i in checked.indices) { checked[i] = false; listView.setItemChecked(i, false) }
        }
        btnInvert.setOnClickListener {
            for (i in checked.indices) { checked[i] = !checked[i]; listView.setItemChecked(i, checked[i]) }
        }
        btnDislikeFilter.setOnClickListener {
            // First deselect all
            for (i in checked.indices) { checked[i] = false; listView.setItemChecked(i, false) }

            val context = requireContext()
            Thread {
                val startTime = System.currentTimeMillis()
                val gson = com.google.gson.Gson()

                val cacheMappingPrefs = context.getSharedPreferences("cache_episode_mapping", Context.MODE_PRIVATE)
                val allEpPrefs = context.getSharedPreferences("all_episodes", Context.MODE_PRIVATE)
                val precacheListPrefs = context.getSharedPreferences("precache_list", Context.MODE_PRIVATE)
                val epListCachePrefs = context.getSharedPreferences("episode_list_cache", Context.MODE_PRIVATE)

                // Pre-compile regexes
                val suffixRegex = Regex("(_30min|_16k)?\\.(mp4|pcm|wav|m4a|aac|mp3)$")
                val minRegex = Regex("_\\d+min$")
                val hourRegex = Regex("_(\\d{2})\\d{2}_")
                val hourRangeRegex = Regex("_(\\d{2})\\d{2}_(\\d{2})\\d{2}")
                val dateRangeRegex = Regex("(\\d{8})_(\\d{4})_(\\d{4})")
                val stationPrefixRegex = Regex("^([a-zA-Z\\-]+)_")
                val urlSuffixRegex = Regex("\\.(mp4|m4a|aac|mp3|ts|m3u8)$")
                val keywordRegex = Regex("[\\s\\-·]")
                val bracketRegex = Regex("^《|》$")
                val normalizeRegex = Regex("[《》·\\-—（）()\\[】【]")

                // 1) cache_episode_mapping -> Map<String, Episode>
                val cacheEpisodeMap = mutableMapOf<String, com.radio.app.models.Episode>()
                for ((k, v) in cacheMappingPrefs.all) {
                    if (v !is String) continue
                    try {
                        val ep = gson.fromJson(v, com.radio.app.models.Episode::class.java)
                        if (ep != null) cacheEpisodeMap[k] = ep
                    } catch (_: Exception) { /* skip */ }
                }

                // episode_list_cache: timeSlotToEpisode + indexes by audioUrl/id
                val timeSlotToEpisode = mutableMapOf<String, Pair<String, String>>()
                val episodeListByAudioUrl = mutableMapOf<String, org.json.JSONObject>()
                val episodeListById = mutableMapOf<String, org.json.JSONObject>()
                val episodeListObjects = mutableListOf<org.json.JSONObject>()
                try {
                    val episodesJson = epListCachePrefs.getString("episodes", null)
                    if (episodesJson != null) {
                        val arr = org.json.JSONArray(episodesJson)
                        for (i in 0 until arr.length()) {
                            try {
                                val obj = arr.getJSONObject(i)
                                episodeListObjects.add(obj)
                                val id = obj.optString("id", "")
                                val title = obj.optString("title", "")
                                val stationId = obj.optString("station_id", "")
                                val broadcastAt = obj.optString("broadcast_at", "")
                                val audioUrl = obj.optString("audio_url", "")
                                if (id.isNotBlank()) episodeListById[id] = obj
                                if (audioUrl.isNotBlank()) episodeListByAudioUrl[audioUrl] = obj
                                if (title.isNotBlank() && stationId.isNotBlank() && broadcastAt.length >= 13) {
                                    val hour = broadcastAt.substring(11, 13)
                                    val urlFileName = audioUrl.substringAfterLast("/").substringBefore("_")
                                    if (urlFileName.isNotBlank()) {
                                        timeSlotToEpisode["$urlFileName:$hour"] = Pair(title, stationId)
                                    }
                                }
                            } catch (_: Exception) { /* skip */ }
                        }
                    }
                } catch (_: Exception) { /* skip */ }

                // all_episodes -> Map<String, Episode>
                val allEpMap = mutableMapOf<String, com.radio.app.models.Episode>()
                for ((k, v) in allEpPrefs.all) {
                    if (v !is String) continue
                    try {
                        val ep = gson.fromJson(v, com.radio.app.models.Episode::class.java)
                        if (ep != null) allEpMap[k] = ep
                    } catch (_: Exception) { /* skip */ }
                }

                // precache_list -> Map<String, Episode>
                val precacheMap = mutableMapOf<String, com.radio.app.models.Episode>()
                for ((k, v) in precacheListPrefs.all) {
                    if (v !is String) continue
                    try {
                        val ep = gson.fromJson(v, com.radio.app.models.Episode::class.java)
                        if (ep != null) precacheMap[k] = ep
                    } catch (_: Exception) { /* skip */ }
                }

                val settings = com.radio.app.models.AppSettings.getInstance(context)

                // Pre-compute dislike sets
                val dislikedIdSet = settings.dislikedEpisodes.toHashSet()
                val dislikedTitleKeySet = settings.dislikedEpisodes.toHashSet()
                val dislikedNormMap = mutableMapOf<String, MutableSet<String>>()
                for (key in settings.dislikedEpisodes) {
                    if (!key.contains("::")) continue
                    val station = key.substringBefore("::")
                    val rawTitle = key.substringAfter("::")
                    val stripped = rawTitle.replace(bracketRegex, "")
                    val norm = stripped.replace(normalizeRegex, "")
                    if (norm.isNotBlank()) {
                        dislikedNormMap.getOrPut(station) { mutableSetOf() }.add(norm)
                    }
                }

                fun isDislikedFast(episodeId: String?, stationId: String?, title: String?): Boolean {
                    if (!episodeId.isNullOrBlank() && episodeId in dislikedIdSet) return true
                    if (stationId.isNullOrBlank() || title.isNullOrBlank()) return false

                    val key = "$stationId::$title"
                    if (key in dislikedTitleKeySet) return true

                    val strippedTitle = title.replace(bracketRegex, "")
                    if (strippedTitle != title && "$stationId::$strippedTitle" in dislikedTitleKeySet) return true

                    val wrappedTitle = "《$title》"
                    if ("$stationId::$wrappedTitle" in dislikedTitleKeySet) return true

                    val normTitle = title.replace(normalizeRegex, "")
                    val normStripped = strippedTitle.replace(normalizeRegex, "")
                    val norms = dislikedNormMap[stationId] ?: return false
                    if (normTitle in norms || normStripped in norms) return true
                    for (n in norms) {
                        if (n + "重播" == normTitle || n + "重播" == normStripped) return true
                    }
                    return false
                }

                val dislikedFileNames = mutableSetOf<String>()
                // [v2.0.96] Track files whose episodes were resolved by direct ID matching.
                // Steps 5 and 6 must skip these files to prevent false positives.
                val resolvedFileNames = mutableSetOf<String>()

                for (file in files) {
                    val fileName = file.name
                    val episodeId = fileName.replace(suffixRegex, "").replace(minRegex, "")
                    var found = false
                    // [v2.0.95] Track if file's episode was resolved by direct ID matching.
                    // If resolved (even if NOT disliked), skip time-slot matching to prevent
                    // false positives where a disliked show at the same hour on a different date
                    // causes liked episodes to be selected.
                    var episodeResolved = false

                    // 1) cache_episode_mapping (direct mapping)
                    for (key in listOf(fileName, "$episodeId.mp4", "$episodeId.m4a", "$episodeId.aac")) {
                        val ep = cacheEpisodeMap[key]
                        if (ep != null) {
                            episodeResolved = true
                            if (isDislikedFast(ep.id, ep.stationId, ep.title)) {
                                dislikedFileNames.add(fileName)
                                found = true
                                break
                            }
                        }
                    }
                    if (found) continue

                    // [v2.0.95] MOVED: Time-slot matching moved to AFTER direct ID matching (step 4).
                    // Previously at step 1.5, it matched by hour only, ignoring the date.
                    // This caused false positives: a disliked show at 7:00 on date A
                    // would select ALL files at 7:00 on ANY date, even liked episodes.

                    // 2) all_episodes (by episodeId in audioUrl)
                    for ((audioUrl, ep) in allEpMap) {
                        if (audioUrl.contains(episodeId)) {
                            episodeResolved = true
                            if (isDislikedFast(ep.id, ep.stationId, ep.title)) {
                                dislikedFileNames.add(fileName)
                                found = true
                                break
                            }
                        }
                    }
                    if (found) continue

                    // 3) precache_list (by episodeId)
                    for ((key, ep) in precacheMap) {
                        if (key.contains(episodeId)) {
                            episodeResolved = true
                            if (isDislikedFast(ep.id, ep.stationId, ep.title)) {
                                dislikedFileNames.add(fileName)
                                found = true
                                break
                            }
                        }
                    }
                    if (found) continue

                    // 4) episode_list_cache (by episodeId in JSON)
                    val idObj = episodeListById[episodeId]
                    if (idObj != null) {
                        episodeResolved = true
                        if (isDislikedFast(
                                idObj.optString("id", ""),
                                idObj.optString("station_id", ""),
                                idObj.optString("title", "")
                        )) {
                            dislikedFileNames.add(fileName)
                            continue
                        }
                    }
                    for ((audioUrl, obj) in episodeListByAudioUrl) {
                        if (audioUrl.contains(episodeId)) {
                            episodeResolved = true
                            if (isDislikedFast(
                                    obj.optString("id", ""),
                                    obj.optString("station_id", ""),
                                    obj.optString("title", "")
                            )) {
                                dislikedFileNames.add(fileName)
                                found = true
                                break
                            }
                        }
                    }
                    if (found) continue

                    // [v2.0.95] Time-slot matching — only if episode was NOT resolved by direct ID matching.
                    // This prevents false positives where a disliked show at the same hour on a different date
                    // causes liked episodes to be selected.
                    if (!episodeResolved) {
                        val hourMatch = hourRegex.find(fileName)
                        val stationPrefix = fileName.substringBefore("_")
                        if (hourMatch != null && stationPrefix.isNotBlank()) {
                            val hourStr = hourMatch.groupValues[1]
                            val ep = timeSlotToEpisode["$stationPrefix:$hourStr"]
                            if (ep != null && isDislikedFast(null, ep.second, ep.first)) {
                                dislikedFileNames.add(fileName)
                                found = true
                            }
                        }
                        if (!found) {
                            val timeRangeMatch = hourRangeRegex.find(fileName)
                            if (timeRangeMatch != null) {
                                val startHour = timeRangeMatch.groupValues[1].toIntOrNull() ?: -1
                                val endHour = timeRangeMatch.groupValues[2].toIntOrNull() ?: -1
                                for (h in startHour until endHour) {
                                    val slotKey = "$stationPrefix:${String.format("%02d", h)}"
                                    val ep = timeSlotToEpisode[slotKey]
                                    if (ep != null && isDislikedFast(null, ep.second, ep.first)) {
                                        dislikedFileNames.add(fileName)
                                        found = true
                                        break
                                    }
                                }
                            }
                        }
                    }
                    // [v2.0.96] Track resolved files for steps 5/6
                    if (episodeResolved) {
                        resolvedFileNames.add(fileName)
                    }
                }

                // 5) episode_list_cache: scan ALL episodes (not just matching by episodeId)
                // [v2.0.96] Skip files whose episodes were already resolved by direct ID matching.
                try {
                    for (file in files) {
                        if (file.name in dislikedFileNames) continue
                        if (file.name in resolvedFileNames) continue  // [v2.0.96] Skip resolved files
                        val fileName = file.name
                        val timeRangeMatch = dateRangeRegex.find(fileName)
                        val stationPrefix = stationPrefixRegex.find(fileName)?.groupValues?.get(1) ?: ""

                        for (obj in episodeListObjects) {
                            val title = obj.optString("title", "")
                            val stationId = obj.optString("station_id", "")
                            val broadcastAt = obj.optString("broadcast_at", "")
                            val audioUrl = obj.optString("audio_url", "")
                            val epId = obj.optString("id", "")

                            if (!isDislikedFast(epId, stationId, title)) continue

                            if (timeRangeMatch != null) {
                                val dateStr = timeRangeMatch.groupValues[1]
                                val startTimeStr = timeRangeMatch.groupValues[2]
                                val formattedDate = "${dateStr.substring(0, 4)}-${dateStr.substring(4, 6)}-${dateStr.substring(6, 8)}"
                                if (broadcastAt.contains(formattedDate) && broadcastAt.contains(startTimeStr.substring(0, 2))) {
                                    dislikedFileNames.add(fileName)
                                    break
                                }
                            }

                            if (stationPrefix.isNotBlank() && stationId.isNotBlank() &&
                                (stationId.lowercase().contains(stationPrefix.lowercase()) || stationPrefix.lowercase().contains(stationId.lowercase()))) {
                                val keywords = title.split(keywordRegex).filter { it.length >= 2 }
                                if (keywords.any { fileName.lowercase().contains(it.lowercase()) }) {
                                    dislikedFileNames.add(fileName)
                                    break
                                }
                            }

                            if (audioUrl.isNotBlank()) {
                                val urlFileName = audioUrl.substringAfterLast("/").substringBefore("?")
                                val urlBase = urlFileName.replace(urlSuffixRegex, "")
                                if (urlBase.isNotBlank() && fileName.contains(urlBase)) {
                                    dislikedFileNames.add(fileName)
                                    break
                                }
                            }

                            val keywords = title.split(keywordRegex).filter { it.length >= 2 }
                            if (keywords.isNotEmpty() && keywords.any { fileName.lowercase().contains(it.lowercase()) } &&
                                (stationPrefix.isBlank() || stationId.isBlank() ||
                                    stationId.lowercase().contains(stationPrefix.lowercase()) || stationPrefix.lowercase().contains(stationId.lowercase()))) {
                                dislikedFileNames.add(fileName)
                                break
                            }
                        }
                    }
                } catch (_: Exception) { /* skip */ }

                // Final fallback: scan all_episodes for any disliked title, match by stationId + file name keywords
                // [v2.0.94] Fix cross-station false positive: previously used || (OR) which matched
                // files from ANY station if they contained title keywords. Now uses && (AND) to
                // require BOTH stationId AND keyword match, preventing liked episodes on other
                // stations from being selected for deletion.
                // [v2.0.96] Also skip files whose episodes were already resolved by direct ID matching.
                try {
                    for ((_, ep) in allEpMap) {
                        if (!isDislikedFast(ep.id, ep.stationId, ep.title)) continue
                        val title = ep.title
                        val keywords = title.split(keywordRegex).filter { it.length >= 2 }
                        if (keywords.isEmpty()) continue
                        for (file in files) {
                            if (file.name in dislikedFileNames) continue
                            if (file.name in resolvedFileNames) continue  // [v2.0.96] Skip resolved files
                            val fname = file.name.lowercase()
                            // [v2.0.94] Require BOTH stationId match AND keyword match
                            if (fname.contains(ep.stationId.lowercase()) &&
                                keywords.any { fname.contains(it.lowercase()) }) {
                                dislikedFileNames.add(file.name)
                            }
                        }
                    }
                } catch (_: Exception) { /* skip */ }

                // [v2.0.95] Detailed per-file analysis log for debugging dislike filter
                try {
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(context), "dislike")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = java.io.File(logDir, "dislike.log")
                    val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                    val elapsed = System.currentTimeMillis() - startTime
                    val sb = StringBuilder()
                    sb.append("[$ts] === DISLIKE FILTER REPORT ${com.radio.app.RadioApplication.appVersionTag()} ===\n")
                    sb.append("  Total files: ${files.size}, Selected: ${dislikedFileNames.size}, elapsedMs=$elapsed\n")
                    sb.append("  Disliked episodes: ${settings.dislikedEpisodes}\n")
                    sb.append("--- PER-FILE ANALYSIS ---\n")
                    for (file in files) {
                        val fname = file.name
                        val isSelected = fname in dislikedFileNames
                        val episodeId = fname.replace(suffixRegex, "").replace(minRegex, "")
                        var titleFound = ""
                        var stationIdFound = ""
                        var epIdFound = ""
                        var isDislikedResult = false
                        var matchSource = ""

                        // Check cache_episode_mapping
                        for (key in listOf(fname, "$episodeId.mp4", "$episodeId.m4a", "$episodeId.aac")) {
                            val ep = cacheEpisodeMap[key]
                            if (ep != null) {
                                titleFound = ep.title ?: ""
                                stationIdFound = ep.stationId ?: ""
                                epIdFound = ep.id ?: ""
                                isDislikedResult = isDislikedFast(ep.id, ep.stationId, ep.title)
                                matchSource = "cache_episode_mapping"
                                break
                            }
                        }
                        // Check all_episodes
                        if (matchSource.isEmpty()) {
                            for ((audioUrl, ep) in allEpMap) {
                                if (audioUrl.contains(episodeId)) {
                                    titleFound = ep.title ?: ""
                                    stationIdFound = ep.stationId ?: ""
                                    epIdFound = ep.id ?: ""
                                    isDislikedResult = isDislikedFast(ep.id, ep.stationId, ep.title)
                                    matchSource = "all_episodes"
                                    break
                                }
                            }
                        }
                        // Check episode_list_cache by id
                        if (matchSource.isEmpty()) {
                            val idObj = episodeListById[episodeId]
                            if (idObj != null) {
                                titleFound = idObj.optString("title", "")
                                stationIdFound = idObj.optString("station_id", "")
                                epIdFound = idObj.optString("id", "")
                                isDislikedResult = isDislikedFast(epIdFound, stationIdFound, titleFound)
                                matchSource = "episode_list_cache"
                            }
                        }

                        sb.append("  FILE: $fname (${if (isSelected) "SELECTED" else "NOT SELECTED"})\n")
                        if (matchSource.isNotEmpty()) {
                            sb.append("    Source: $matchSource, Title: '$titleFound', StationId: $stationIdFound, ID: $epIdFound\n")
                            sb.append("    isDislikedFast: $isDislikedResult\n")
                        } else {
                            sb.append("    Title: NOT FOUND in any source\n")
                        }
                        if (isSelected && !isDislikedResult && matchSource.isNotEmpty()) {
                            sb.append("    WARNING: SELECTED but isDislikedFast=false! Matched by Final fallback or keyword\n")
                        }
                        sb.append("\n")
                    }
                    sb.append("--- END REPORT: ${dislikedFileNames.size}/${files.size} files selected ---\n")
                    java.io.FileWriter(logFile, true).use { it.append(sb.toString()) }
                    com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                } catch (_: Exception) { /* skip */ }

                // One-line summary log
                try {
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(context), "dislike")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = java.io.File(logDir, "dislike.log")
                    val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                    val elapsed = System.currentTimeMillis() - startTime
                    val summary = "[$ts] files=${files.size}, selected=${dislikedFileNames.size}, elapsedMs=$elapsed, " +
                            "cacheMapping=${cacheEpisodeMap.size}, timeSlots=${timeSlotToEpisode.size}, " +
                            "allEpisodes=${allEpMap.size}, precache=${precacheMap.size}, " +
                            "epListByAudioUrl=${episodeListByAudioUrl.size}, epListById=${episodeListById.size}\n"
                    java.io.FileWriter(logFile, true).use { it.append(summary) }
                    com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                } catch (_: Exception) { /* skip */ }

                val selectedCount = dislikedFileNames.size
                activity?.runOnUiThread {
                    for (i in files.indices) {
                        if (files[i].name in dislikedFileNames) {
                            checked[i] = true
                            listView.setItemChecked(i, true)
                        }
                    }
                    Toast.makeText(context, "已选中${selectedCount}个不喜欢节目的缓存", Toast.LENGTH_SHORT).show()
                } ?: return@Thread
            }.start()
        }

        dialog.show()
        dialog.window?.setLayout(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private var mediaPlayer: android.media.MediaPlayer? = null

    // v3.1.12: PCM播放进度条相关
    @Volatile
    private var pcmPlaybackSeekRequested: Long = -1L
    @Volatile
    private var pcmPlaybackCurrentPositionMs: Long = 0L
    private var pcmPlaybackTotalMs: Long = 0L
    private var pcmPlaybackFile: File? = null
    private val pcmSeekBarHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pcmSeekBarUpdateRunnable: Runnable? = null

    private fun playPcmFile(pcmFile: File) {
        val totalDurationMs = pcmFile.length() / (16000 * 2) * 1000
        pcmPlaybackFile = pcmFile
        pcmPlaybackTotalMs = totalDurationMs
        pcmPlaybackCurrentPositionMs = 0L
        pcmPlaybackSeekRequested = -1L
        pcmPlaybackActive = false

        // 构建SeekBar对话框
        val dialogBuilder = androidx.appcompat.app.AlertDialog.Builder(requireContext())
        val dialogLayout = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }

        val timeLayout = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val tvCurrent = android.widget.TextView(requireContext()).apply {
            text = "00:00"
            textSize = 12f
        }
        val tvTotal = android.widget.TextView(requireContext()).apply {
            text = formatDurationMs(totalDurationMs)
            textSize = 12f
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.END }
        }
        val spacer = android.widget.Space(requireContext()).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(0, 0, 1f)
        }
        timeLayout.addView(tvCurrent)
        timeLayout.addView(spacer)
        timeLayout.addView(tvTotal)
        dialogLayout.addView(timeLayout)

        val seekBar = android.widget.SeekBar(requireContext()).apply {
            max = totalDurationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            progress = 0
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        tvCurrent.text = formatDurationMs(progress.toLong())
                    }
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    val seekPos = sb?.progress?.toLong() ?: return
                    pcmPlaybackSeekRequested = seekPos
                }
            })
        }
        dialogLayout.addView(seekBar)

        val btnClose = android.widget.Button(requireContext()).apply {
            text = "停止"
            setOnClickListener {
                stopPcmPlayback()
            }
        }
        dialogLayout.addView(btnClose)

        dialogBuilder.setTitle("PCM播放 - ${pcmFile.name}")
        dialogBuilder.setView(dialogLayout)
        dialogBuilder.setCancelable(false)
        val dialog = dialogBuilder.show()

        // 启动播放
        try {
            val sampleRate = 16000
            val channelMask = android.media.AudioFormat.CHANNEL_OUT_MONO
            val bufferSize = maxOf(
                android.media.AudioTrack.getMinBufferSize(sampleRate, channelMask, android.media.AudioFormat.ENCODING_PCM_16BIT),
                8192
            )

            audioTrack = android.media.AudioTrack(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                android.media.AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(channelMask)
                    .build(),
                bufferSize,
                android.media.AudioTrack.MODE_STREAM,
                android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            audioTrack?.play()

            pcmPlaybackActive = true
            Thread {
                try {
                    var currentSeek = pcmPlaybackSeekRequested
                    pcmPlaybackSeekRequested = -1L
                    var fis = java.io.FileInputStream(pcmFile)
                    // v3.1.14: 改用累计字节数计算位置，避免整数除法精度丢失
                    var totalBytesRead = 0L
                    if (currentSeek > 0) {
                        val seekBytes = (currentSeek * 16000L * 2L / 1000L).coerceAtMost(pcmFile.length())
                        fis.skip(seekBytes)
                        pcmPlaybackCurrentPositionMs = currentSeek
                    }
                    val buf = ByteArray(bufferSize)
                    while (!Thread.currentThread().isInterrupted && pcmPlaybackActive) {
                        val seekReq = pcmPlaybackSeekRequested
                        if (seekReq >= 0) {
                            pcmPlaybackSeekRequested = -1L
                            currentSeek = seekReq
                            fis.close()
                            fis = java.io.FileInputStream(pcmFile)
                            val seekBytes = (seekReq * 16000L * 2L / 1000L).coerceAtMost(pcmFile.length())
                            fis.skip(seekBytes)
                            pcmPlaybackCurrentPositionMs = seekReq
                            totalBytesRead = 0L  // 重置累计字节数
                            try { audioTrack?.pause() } catch (_: Exception) {}
                            try { audioTrack?.flush() } catch (_: Exception) {}
                            try { audioTrack?.play() } catch (_: Exception) {}
                        }
                        val read = fis.read(buf)
                        if (read <= 0) break
                        try {
                            val track = audioTrack ?: break
                            track.write(buf, 0, read)
                            totalBytesRead += read
                            // v3.1.14: 用累计字节数计算位置，避免 read/32000=0 的问题
                            pcmPlaybackCurrentPositionMs = currentSeek + totalBytesRead * 1000L / (16000L * 2L)
                        } catch (e: Exception) { break }
                    }
                    fis.close()
                } catch (e: Exception) {
                    android.util.Log.e("SettingsFragment", "PCM playback error: ${e.message}")
                } finally {
                    try { audioTrack?.stop() } catch (_: Exception) {}
                    try { audioTrack?.release() } catch (_: Exception) {}
                    audioTrack = null
                    pcmPlaybackActive = false
                    try { if (dialog.isShowing) dialog.dismiss() } catch (_: Exception) {}
                }
            }.apply { start() }

            // 定期更新SeekBar
            pcmSeekBarUpdateRunnable = object : Runnable {
                override fun run() {
                    // v3.1.13: 移除 audioTrack != null 检查，仅以 pcmPlaybackActive 和 dialog 状态为准
                    if (dialog.isShowing && pcmPlaybackActive) {
                        val pos = pcmPlaybackCurrentPositionMs.coerceAtMost(totalDurationMs)
                        seekBar.progress = pos.toInt()
                        tvCurrent.text = formatDurationMs(pos)
                        pcmSeekBarUpdateRunnable?.let { pcmSeekBarHandler.postDelayed(this, 500) }
                    }
                }
            }
            pcmSeekBarHandler.postDelayed(pcmSeekBarUpdateRunnable!!, 500)
        } catch (e: Exception) {
            pcmPlaybackActive = false
            try { dialog.dismiss() } catch (_: Exception) {}
            Toast.makeText(requireContext(), "播放失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000).toInt()
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format("%02d:%02d", min, sec)
    }

    private fun stopPcmPlayback() {
        pcmPlaybackActive = false
        pcmSeekBarUpdateRunnable?.let { pcmSeekBarHandler.removeCallbacks(it) }
        pcmSeekBarUpdateRunnable = null
        try { audioTrack?.stop() } catch (_: Exception) {}
        try { audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { mediaPlayer?.stop() } catch (_: Exception) {}
        try { mediaPlayer?.release() } catch (_: Exception) {}
        mediaPlayer = null
        android.widget.Toast.makeText(requireContext(), "已停止播放", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun showPcmCacheDialog() {
        val allFiles = mutableListOf<File>()
        // [v2.1.0] Use centralized cache dir from RadioApplication
        val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(requireContext())
        scanFilesRecursive(pcmCacheDir, allFiles)

        if (allFiles.isEmpty()) {
            Toast.makeText(requireContext(), "暂无PCM解码缓存文件", Toast.LENGTH_SHORT).show()
            return
        }

        // v3.0.1: 按文件名称排序
        allFiles.sortBy { it.name }
        val files = allFiles.toTypedArray()
        val pcmPath = pcmCacheDir?.absolutePath ?: ""
        val fileNames = Array(files.size) { i ->
            val path = files[i].absolutePath
            val shortPath = path.replace(pcmPath, "...")
            shortPath + " (" + formatSize(files[i].length()) + ")"
        }
        val checked = BooleanArray(files.size) { true }

        showPcmCacheDialogWithButtons(files, fileNames, checked, pcmCacheDir)
    }

    private fun showPcmCacheDialogWithButtons(files: Array<File>, fileNames: Array<String>, checked: BooleanArray, pcmCacheDir: File?) {
        val totalSize = files.sumOf { it.length() }
        // 创建垂直布局：按钮在顶部（固定可见），列表在下方（可滚动）
        val contentView = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 按钮行1（始终固定在顶部）：清空全部
        val btnRow1 = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(10, 8, 10, 8)
        }
        val btnClearAll = Button(requireContext()).apply {
            text = "清空全部(${files.size}个, ${formatSize(totalSize)})"
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xFFE53935.toInt())
            textSize = 13f
        }
        btnRow1.addView(btnClearAll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        contentView.addView(btnRow1)

        // 按钮行2（始终固定在顶部）：全选/全不选/反选/播放/停止
        val btnContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(10, 0, 10, 8)
        }
        val btnSelectAll = Button(requireContext()).apply { text = "全选"; textSize = 13f }
        val btnSelectNone = Button(requireContext()).apply { text = "全不选"; textSize = 13f }
        val btnInvert = Button(requireContext()).apply { text = "反选"; textSize = 13f }
        val btnPlay = Button(requireContext()).apply { text = "播放选中"; textSize = 13f }
        val btnStop = Button(requireContext()).apply { text = "停止播放"; textSize = 13f }
        btnContainer.addView(btnSelectAll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnSelectNone, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnInvert, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnPlay, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnContainer.addView(btnStop, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        contentView.addView(btnContainer)

        // ListView（可滚动，位于按钮下方）
        val listView = android.widget.ListView(requireContext()).apply {
            choiceMode = android.widget.AbsListView.CHOICE_MODE_MULTIPLE
            adapter = createMultiChoiceAdapter(fileNames)
            for (i in checked.indices) { setItemChecked(i, checked[i]) }
        }
        contentView.addView(listView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val titleText = "选择要删除的PCM缓存文件 (${files.size}个, 共${formatSize(totalSize)})"
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(titleText)
            .setView(contentView)
            .setPositiveButton("删除选中") { _, _ ->
                var deletedSize = 0L
                for (i in files.indices) {
                    if (checked[i] && files[i].delete()) deletedSize += files[i].length()
                }
                Toast.makeText(requireContext(), "已删除 " + formatSize(deletedSize), Toast.LENGTH_SHORT).show()
                updateUI()
            }
            .setNegativeButton("取消", null)
            .create()

        // 点击列表项时同步 checked 数组
        listView.setOnItemClickListener { _, _, position, _ ->
            checked[position] = listView.isItemChecked(position)
        }

        btnClearAll.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("确认清空全部PCM缓存")
                .setMessage("将删除全部${files.size}个PCM缓存文件(共${formatSize(totalSize)})，此操作不可撤销。")
                .setPositiveButton("确认清空") { _, _ ->
                    var deletedSize = 0L
                    for (f in files) { if (f.delete()) deletedSize += f.length() }
                    Toast.makeText(requireContext(), "已清空全部PCM缓存 " + formatSize(deletedSize), Toast.LENGTH_SHORT).show()
                    updateUI()
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        }
        btnSelectAll.setOnClickListener {
            for (i in checked.indices) { checked[i] = true; listView.setItemChecked(i, true) }
        }
        btnSelectNone.setOnClickListener {
            for (i in checked.indices) { checked[i] = false; listView.setItemChecked(i, false) }
        }
        btnInvert.setOnClickListener {
            for (i in checked.indices) { checked[i] = !checked[i]; listView.setItemChecked(i, checked[i]) }
        }
        btnPlay.setOnClickListener {
            val selectedFiles = files.filterIndexed { i, _ -> checked[i] }
            if (audioTrack != null && audioTrack?.playState == android.media.AudioTrack.PLAYSTATE_PLAYING) {
                stopPcmPlayback()
            } else {
                if (selectedFiles.isNotEmpty()) {
                    playPcmFile(selectedFiles.first())
                } else {
                    Toast.makeText(requireContext(), "请先选择一个文件", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnStop.setOnClickListener {
            stopPcmPlayback()
        }

        dialog.show()
        dialog.window?.setLayout(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private fun scanFilesRecursive(dir: File?, result: MutableList<File>) {
        val files = dir?.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) scanFilesRecursive(f, result)
            else result.add(f)
        }
    }

    private fun scanAudioFilesRecursive(dir: File?, result: MutableList<File>) {
        val files = dir?.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) scanAudioFilesRecursive(f, result)
            else if (isAudioFile(f.name)) result.add(f)
        }
    }

    private fun formatSize(size: Long): String {
        if (size < 1024) return "$size B"
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0)
        return String.format("%.1f MB", size / (1024.0 * 1024))
    }

    private fun showColorPickerDialog() {
        var colors = settings.customColors
        if (colors == null) colors = AppSettings.CustomColors()

        val layout = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 20)
        }

        val labels = arrayOf("主色", "强调色", "背景色", "文字色", "卡片色", "边框色", "成功色", "警告色")
        val values = arrayOf(colors.primary, colors.accent, colors.background, colors.text, colors.card, colors.border, colors.success, colors.warning)
        val edits = Array<EditText>(labels.size) { EditText(requireContext()) }

        // 获取主题文字颜色
        val typedValue = android.util.TypedValue()
        val theme = requireContext().theme
        val textPrimaryColor = if (theme.resolveAttribute(R.attr.appTextPrimary, typedValue, true)) typedValue.data else 0xFF000000.toInt()

        for (i in labels.indices) {
            val tv = TextView(requireContext()).apply {
                text = labels[i]
                setTextColor(textPrimaryColor)
            }
            layout.addView(tv)

            edits[i] = EditText(requireContext()).apply {
                setText(values[i])
                setTextColor(textPrimaryColor)
            }
            layout.addView(edits[i])

            val presetRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
            val presets = arrayOf(
                arrayOf("#FF5722", "#E91E63", "#9C27B0", "#673AB7"),
                arrayOf("#3F51B5", "#2196F3", "#03A9F4", "#00BCD4"),
                arrayOf("#009688", "#4CAF50", "#8BC34A", "#CDDC39"),
                arrayOf("#FFEB3B", "#FFC107", "#FF9800", "#795548")
            )
            for (row in presets) {
                for (color in row) {
                    val btn = Button(requireContext()).apply {
                        layoutParams = LinearLayout.LayoutParams(80, 80)
                        setBackgroundColor(Color.parseColor(color))
                        setOnClickListener { edits[i].setText(color) }
                    }
                    presetRow.addView(btn)
                }
            }
            layout.addView(presetRow)
        }

        val finalColors = colors
        AlertDialog.Builder(requireContext())
            .setTitle("自定义颜色 - 点击色块快速选择")
            .setView(layout)
            .setPositiveButton("应用") { _, _ ->
                finalColors.primary = edits[0].text.toString()
                finalColors.accent = edits[1].text.toString()
                finalColors.background = edits[2].text.toString()
                finalColors.text = edits[3].text.toString()
                finalColors.card = edits[4].text.toString()
                finalColors.border = edits[5].text.toString()
                finalColors.success = edits[6].text.toString()
                finalColors.warning = edits[7].text.toString()
                settings.customColors = finalColors
                settings.uiTheme = AppSettings.THEME_CUSTOM
                save()
                previousTheme = "_force_"
                applyTheme()
                Toast.makeText(requireContext(), "颜色已应用", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyTheme() {
        prefManager.saveSettings(settings)
        activity?.let { act ->
            val themeValue = settings.uiTheme
            ThemeManager.setTheme(act, themeValue)
            val intent = android.content.Intent(act, com.radio.app.activities.MainActivity::class.java)
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            act.startActivity(intent)
            act.finish()
            act.overridePendingTransition(0, 0)
        }
    }

    private fun save() {
        prefManager.saveSettings(settings)
        // 同步关键字段到 radio_app_settings，让 RadioPlaybackService 的热切换监听器生效
        // （PreferenceManager 使用 radio_app_prefs 文件，而服务监听器注册在 radio_app_settings 上）
        try {
            requireContext().getSharedPreferences("radio_app_settings", Context.MODE_PRIVATE)
                .edit()
                .putString("notification_style", settings.notificationStyle)
                .putInt("skip_seconds", settings.skipSeconds)
                .putInt("pinduoduo_detection_interval", settings.pinduoduoDetectionInterval)  // [v2.1.2]
                .putInt("subtitle_scroll_pause_seconds", settings.subtitleScrollPauseSeconds)  // [v2.4.9]
                .putBoolean("preload_cache", settings.autoCache)
                .putBoolean("auto_cache", settings.autoCache)
                .putBoolean("enable_preprocessing", settings.enablePreprocessing)
                .putInt("preload_cache_count", settings.preloadCacheCount)
                .putFloat("precache_cache_max_size_gb", settings.precacheCacheMaxSizeGb)  // v2.4.175
                .putBoolean("continuous_play", settings.continuousPlay)
                .putBoolean("wifi_only_precache", settings.wifiOnlyPreCache)
                // [v2.0.89] Issue 4 Fix: Sync asr_provider and vosk_model_dir to radio_app_settings.
                // Without this, AppSettings.load() reads the OLD asr_provider from radio_app_settings
                // (e.g., "whisper-local") even after user changed to "vosk-local" in Settings UI.
                // This was the root cause of "user selected Vosk but got Whisper prompts".
                .putString("asr_provider", settings.asrProvider)
                .putString("vosk_model_dir", settings.voskModelDir)
                .putString("whisper_model_dir", settings.whisperModelDir)  // [v2.2.9]
                .putLong("force_vosk_until", settings.forceVoskUntil)  // [v2.2.9] Sync reset
                .putInt("whisper_crash_count", settings.whisperCrashCount)  // [v2.2.9] Sync reset
                .apply()
            Log.d("SettingsFragment", "Synced settings to radio_app_settings for hot-switch (incl. asr_provider=${settings.asrProvider})")
        } catch (e: Exception) {
            Log.e("SettingsFragment", "Failed to sync to radio_app_settings", e)
        }
    }
}
