package dev.jev.wechatmood

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.graphics.Color
import android.provider.Settings
import android.view.View
import android.widget.Toast
import android.widget.TextView
import android.widget.EditText
import android.text.InputType
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.jev.wechatmood.glass.LiquidGlassDialogBuilder
import dev.jev.wechatmood.glass.LiquidGlass
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.ChatAntiRecallSettings
import dev.jev.wechatmood.core.AnalysisSettings
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.GlassMaterialEdit
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.LogLevelPolicy
import dev.jev.wechatmood.core.Diagnostics
import dev.jev.wechatmood.core.ReplyEnvironment
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.core.HookHealth
import dev.jev.wechatmood.core.HookHealthPresentation
import androidx.core.content.ContextCompat
import dev.jev.wechatmood.databinding.ActivityMainBinding
import dev.jev.wechatmood.reply.ReplyKnowledgeMode
import dev.jev.wechatmood.privacy.PrivacyBackupCodec
import dev.jev.wechatmood.privacy.PrivacyBackupManager
import dev.jev.wechatmood.privacy.PrivacyExportOptions
import dev.jev.wechatmood.privacy.PrivacyImportOptions
import dev.jev.wechatmood.ui.ProbeState
import dev.jev.wechatmood.ui.ReportListActivity
import dev.jev.wechatmood.ui.SetupPresenter
import dev.jev.wechatmood.ui.AnalysisContextSelectionUi
import dev.jev.wechatmood.ui.SettingsStatus
import dev.jev.wechatmood.ui.StatusTone
import kotlinx.coroutines.*
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var weatherJob: Job? = null
    private val updateWeatherAge = Runnable { if (currentPage == R.id.tabReply) renderWeather() }
    private var syncingSwitches = false
    private val pagePositions = mutableMapOf<Int, Int>()
    private var currentPage = R.id.tabHome
    private var systemBottomInset = 0
    private var modelsReturnPage = R.id.tabEmotion
    private var roleManagerUi: dev.jev.wechatmood.ui.ReplyRoleManagerUi? = null
    private var voiceProfileUi: dev.jev.wechatmood.ui.VoiceProfileUi? = null
    private var archiveContactsUi: dev.jev.wechatmood.ui.ArchiveContactsUi? = null
    private var intentSettingsUi: dev.jev.wechatmood.ui.IntentSettingsUi? = null
    private var usageStatsUi: dev.jev.wechatmood.ui.UsageStatsUi? = null
    private var glassMaterialEdit: GlassMaterialEdit? = null
    private var healthJob: Job? = null
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when (currentPage) {
                R.id.modelsPanel -> showPage(modelsReturnPage)
                R.id.usageStats -> showPage(R.id.tabHome)
                else -> binding.navigation.selectedItemId = R.id.tabHome
            }
        }
    }

    private val refreshAfterSettings = Runnable { if (!isFinishing && !isDestroyed) refresh() }
    private val stateListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        // Saving one profile updates several keys. Render once after the entire edit.
        binding.root.removeCallbacks(refreshAfterSettings)
        healthJob?.cancel()
        binding.root.post(refreshAfterSettings)
    }
    private var pendingPrivacyImport: String? = null
    private val createPrivacyBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        val raw = pendingPrivacyImport ?: return@registerForActivityResult
        pendingPrivacyImport = null
        uiScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8).use { writer ->
                    checkNotNull(writer) { "无法写入备份文件" }
                    writer.write(raw)
                }
            }.onSuccess {
                withContext(Dispatchers.Main) { binding.privacyBackupStatus.text = "备份已导出。文件由你负责保管。" }
            }.onFailure { error ->
                withContext(Dispatchers.Main) { binding.privacyBackupStatus.text = "导出失败：${error.message.orEmpty()}" }
            }
        }
    }
    private val openPrivacyBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        uiScope.launch(Dispatchers.IO) {
            val raw = runCatching {
                contentResolver.openInputStream(uri)?.use(::readPrivacyBytes)
                    ?.toString(StandardCharsets.UTF_8) ?: error("无法读取备份文件")
            }
            withContext(Dispatchers.Main) {
                raw.onSuccess(::showPrivacyPreview).onFailure { error ->
                    binding.privacyBackupStatus.text = "导入失败：${error.message.orEmpty()}"
                }
            }
        }
    }

    private fun readPrivacyBytes(input: java.io.InputStream): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= PrivacyBackupCodec.MAX_BYTES) { "备份文件过大" }
            result.write(buffer, 0, count)
        }
        return result.toByteArray()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        val darkBars = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkBars
            isAppearanceLightNavigationBars = !darkBars
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.navigation.bindBackdrop(binding.pageScroll)
        binding.toolbar.title = getString(R.string.app_title_version, BuildConfig.VERSION_NAME)
        onBackPressedDispatcher.addCallback(this, backToHome)
        dev.jev.wechatmood.ui.ReplySettingsUi(this, binding.replySettings, uiScope, ::openHelp)
        dev.jev.wechatmood.ui.MemorySettingsUi(this, binding.memoryModelSettings, uiScope)
        binding.navigation.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }
        val selectedTab = savedInstanceState?.getInt("selected_tab")
            ?.takeIf { it in listOf(R.id.tabHome, R.id.tabEmotion, R.id.tabReply, R.id.tabArchive, R.id.tabAbout) }
            ?: if (intent.getBooleanExtra("reply_tab", false)) R.id.tabReply else R.id.tabHome
        binding.navigation.selectedItemId = selectedTab
        binding.entryAnalysis.setOnClickListener { binding.navigation.selectedItemId = R.id.tabEmotion }
        binding.entryReply.setOnClickListener { binding.navigation.selectedItemId = R.id.tabReply }
        binding.entryArchive.setOnClickListener { binding.navigation.selectedItemId = R.id.tabArchive }
        binding.entryDisplay.setOnClickListener {
            binding.navigation.selectedItemId = R.id.tabAbout
            scrollTo(binding.showIntent)
        }
        binding.entryUsage.setOnClickListener { openUsage() }
        binding.entryHealth.setOnClickListener { startActivity(Intent(this, dev.jev.wechatmood.ui.AdapterHealthActivity::class.java)) }
        bindDisplaySettings()
        val repository = getString(R.string.project_repository)
        binding.sourceDetails.text = getString(R.string.about_source_details, BuildConfig.VERSION_NAME, repository)
        binding.buttonOpenSource.setOnClickListener { openHelp(repository) }
        binding.toggleSource.setOnClickListener {
            val open = binding.sourcePanel.visibility != View.VISIBLE
            binding.sourcePanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.toggleSource.text = if (open) "免费与开源  ▴" else "免费与开源  ▾"
        }
        binding.knowledgeLicense.setOnClickListener {
            LiquidGlassDialogBuilder(this).setTitle("狗头军师 · MIT License")
                .setMessage(assets.open("goutoujunshi/LICENSE").bufferedReader().use { it.readText() })
                .setPositiveButton("关闭", null).show()
                .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            binding.navigation.updateSystemBottomInset(bars.bottom)
            systemBottomInset = bars.bottom
            updatePageScrollBottomPadding(isPrimaryTab(currentPage))
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
        MoodLog.init(this)
        MoodLog.i("ENVIRONMENT\n${Diagnostics.environment(this)}")
        // Makes the settings provider visible to WeChat on Android 11+.
        // The provider validates the caller UID before sharing settings with WeChat.
        runCatching {
            grantUriPermission("com.tencent.mm", SettingsProvider.URI, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onSuccess { MoodLog.i("BRIDGE_VISIBILITY_GRANTED 微信读取授权已授予") }
            .onFailure { MoodLog.e("BRIDGE_VISIBILITY_GRANT_FAILED", it) }
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        ApiCredentials.migrate(prefs)
        ModulePrefs.init(this)
        bindGlassMaterialSettings()
        bindWeatherSettings()
        bindAnalysisMediaSettings()
        bindLocalFtsSettings()
        SettingsProvider.publish(this)
        roleManagerUi = dev.jev.wechatmood.ui.ReplyRoleManagerUi(this, binding.roleManager, uiScope, ::scrollTo)
        voiceProfileUi = dev.jev.wechatmood.ui.VoiceProfileUi(this, binding.voiceProfile, uiScope, ::scrollTo)
        archiveContactsUi = dev.jev.wechatmood.ui.ArchiveContactsUi(this, binding.archiveContacts, uiScope) { query ->
            voiceProfileUi?.setSearchQuery(query)
        }
        if (currentPage == R.id.tabReply) roleManagerUi?.onShown()
        if (currentPage == R.id.tabArchive) { archiveContactsUi?.onShown(); voiceProfileUi?.onShown() }
        intentSettingsUi = dev.jev.wechatmood.ui.IntentSettingsUi(this, binding.intentSettings,
            binding.analysisModelSettings, uiScope, ::openHelp,
            { openModels(R.id.modelAnalysis) })
        usageStatsUi = dev.jev.wechatmood.ui.UsageStatsUi(this, binding.usageStats, uiScope)
        binding.modelTabs.addOnButtonCheckedListener { _, id, checked -> if (checked) showModelTab(id) }
        binding.openReplyModel.setOnClickListener { openModels(R.id.modelReply) }
        binding.openAllModels.setOnClickListener { openModels(R.id.modelAnalysis) }
        binding.openReports.setOnClickListener { startActivity(Intent(this, ReportListActivity::class.java)) }
        binding.openAgreements.setOnClickListener { startActivity(Intent(this, dev.jev.wechatmood.ui.AgreementRadarActivity::class.java)) }
        binding.toolbar.setNavigationOnClickListener { backToHome.handleOnBackPressed() }
        showModelTab(savedInstanceState?.getInt("model_tab", R.id.modelAnalysis) ?: R.id.modelAnalysis)
        if (savedInstanceState?.getBoolean("models_open") == true) {
            modelsReturnPage = selectedTab
            showPage(R.id.modelsPanel)
        }
        binding.switchExplore.isChecked = prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false)
        binding.switchExplore.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) {
                save(ModulePrefs.KEY_EXPLORE, value)
                Toast.makeText(this, "重新启动微信后生效", Toast.LENGTH_SHORT).show()
            }
        }
        binding.switchMomentsAntiDelete.isChecked = prefs.getBoolean(ModulePrefs.KEY_MOMENTS_ANTI_DELETE, false)
        binding.switchMomentsAntiDelete.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) save(ModulePrefs.KEY_MOMENTS_ANTI_DELETE, value)
        }
        binding.switchWeChatTabBarGlass.isChecked = prefs.getBoolean(
            ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, false)
        binding.switchWeChatTabBarGlass.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) save(ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, value)
        }
        syncingSwitches = true
        renderChatAntiRecallSettings(prefs)
        syncingSwitches = false
        binding.switchChatAntiRecall.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) save(ModulePrefs.KEY_CHAT_ANTI_RECALL, value)
        }
        binding.switchChatAntiRecallOutgoing.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) save(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, value)
        }
        binding.chatAntiRecallBadgeGroup.addOnButtonCheckedListener { _, id, checked ->
            if (checked && !syncingSwitches) save(ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE,
                if (id == R.id.chatAntiRecallBadgeText) "text" else "icon")
        }
        val storedLogLevel = LogLevelPolicy.Level.parse(getSharedPreferences(
            MoodLog.LEVEL_PREFERENCES, MODE_PRIVATE).getString(MoodLog.LEVEL_KEY, null))
        binding.logLevelGroup.check(when (storedLogLevel) {
            LogLevelPolicy.Level.DEBUG -> R.id.logLevelDebug
            LogLevelPolicy.Level.INFO -> R.id.logLevelInfo
            LogLevelPolicy.Level.OFF -> R.id.logLevelOff
        })
        binding.logLevelGroup.addOnButtonCheckedListener { _, checkedId, checked ->
            if (checked) MoodLog.setLevel(this, when (checkedId) {
                R.id.logLevelDebug -> LogLevelPolicy.Level.DEBUG
                R.id.logLevelOff -> LogLevelPolicy.Level.OFF
                else -> LogLevelPolicy.Level.INFO
            })
        }
        binding.buttonDebug.setOnClickListener {
            val open = binding.debugPanel.visibility != View.VISIBLE
            binding.debugPanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.buttonDebug.text = if (open) "收起详细排查信息" else "查看详细排查信息"
            if (open) binding.textLog.text = Diagnostics.collect(this)
        }
        binding.buttonSetupGuide.setOnClickListener {
            val open = binding.setupGuidePanel.visibility != View.VISIBLE
            showSetupGuide(open)
            if (open) scrollTo(binding.setupGuidePanel)
        }
        binding.buttonOpenWechat.setOnClickListener { openWechat() }
        binding.buttonRefreshLog.setOnClickListener { refresh() }
        binding.buttonCopyLog.setOnClickListener { Diagnostics.copy(this) }
        binding.buttonExportLog.setOnClickListener { Diagnostics.export(this) }
        binding.buttonExportPrivacy.setOnClickListener { exportPrivacy(includeKeys = false) }
        binding.buttonExportPrivacyEncrypted.setOnClickListener { confirmEncryptedExport() }
        binding.buttonExportPrivacyKeys.setOnClickListener { confirmKeyExport() }
        binding.buttonImportPrivacy.setOnClickListener { openPrivacyBackup.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
    }

    private fun exportPrivacy(includeKeys: Boolean, password: String? = null, encryptWholeBackup: Boolean = false) {
        uiScope.launch(Dispatchers.IO) {
            runCatching { PrivacyBackupManager.export(this@MainActivity,
                PrivacyExportOptions(includeApiKeys = includeKeys, password = password, encryptWholeBackup = encryptWholeBackup)) }
                .onSuccess { raw ->
                    withContext(Dispatchers.Main) {
                        pendingPrivacyImport = raw
                        createPrivacyBackup.launch("yanwai-privacy-${System.currentTimeMillis()}.json")
                    }
                }.onFailure { error ->
                    withContext(Dispatchers.Main) { binding.privacyBackupStatus.text = "导出失败：${error.message.orEmpty()}" }
                }
        }
    }

    private fun confirmEncryptedExport() = requestBackupPassword(
        title = "导出密码加密备份",
        message = "整个备份文件会使用密码加密。请妥善保管文件和密码；本次不包含 API Key。",
        includeKeys = false)

    private fun confirmKeyExport() {
        requestBackupPassword(
            title = "导出 API Key？",
            message = "只有单独确认后才会包含 API Key。密钥区会单独加密，整个备份文件也会加密。请妥善保管备份文件和密码。",
            includeKeys = true)
    }

    private fun requestBackupPassword(title: String, message: String, includeKeys: Boolean) {
        val input = EditText(this).apply {
            hint = "备份密码（8–256 个字符）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        LiquidGlassDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("继续导出", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                        val password = input.text.toString()
                        if (password.length !in 8..PrivacyBackupCodec.MAX_PASSWORD_LENGTH) {
                            input.error = "密码需为 8–256 个字符"
                            return@setOnClickListener
                        }
                        dialog.dismiss()
                        exportPrivacy(includeKeys = includeKeys, password = password, encryptWholeBackup = true)
                    }
                }
                dialog.show()
            }
    }

    private fun showPrivacyPreview(raw: String) {
        val preview = runCatching { PrivacyBackupManager.preview(raw) }.getOrElse { error ->
            binding.privacyBackupStatus.text = "备份无效：${error.message.orEmpty()}"
            return
        }
        val sectionEntries = preview.sections.entries.toList()
        val selectedSections = sectionEntries.map { it.key }.toMutableSet()
        var selectedCredentials = false
        val importEntries = sectionEntries.map { (section, count) -> "${section.label}（$count）" }.toMutableList()
        val importChecks = BooleanArray(sectionEntries.size + if (preview.encryptedCredentials) 1 else 0) { true }
        if (preview.encryptedCredentials) {
            importEntries += "恢复 API Key（需单独勾选确认）"
            importChecks[importChecks.lastIndex] = false
        }
        val keyLine = when {
            preview.encryptedPayload -> "\n整个文件已加密"
            preview.encryptedCredentials -> "\n密钥区单独加密"
            else -> "\n不包含 API Key"
        }
        LiquidGlassDialogBuilder(this)
            .setTitle("导入备份 · v${preview.version}")
            .setMessage("选择要覆盖的范围。$keyLine\n\n请确认文件来自你本人并由你负责保管。")
            .setMultiChoiceItems(importEntries.toTypedArray(), importChecks) { _, which, checked ->
                    if (which < sectionEntries.size) {
                        if (checked) selectedSections += sectionEntries[which].key else selectedSections -= sectionEntries[which].key
                    } else selectedCredentials = checked
                }
            .setNegativeButton("取消", null)
            .setPositiveButton("继续", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                        dialog.dismiss()
                        val options = PrivacyImportOptions(sections = selectedSections.toSet(), includeApiKeys = selectedCredentials)
                        if (preview.encryptedPayload || selectedCredentials) askImportPassword(raw, options)
                        else restorePrivacy(raw, null, options)
                    }
                }
                dialog.show()
            }
    }

    private fun askImportPassword(raw: String, options: PrivacyImportOptions) {
        val input = EditText(this).apply {
            hint = "备份密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        LiquidGlassDialogBuilder(this)
            .setTitle("解锁 API Key")
            .setMessage("文件的普通配置可以预览；输入备份密码后才会恢复 API Key。")
            .setView(input)
            .setNegativeButton("跳过 API Key") { _, _ ->
                val withoutKeys = options.copy(includeApiKeys = false)
                if (runCatching { PrivacyBackupManager.preview(raw).encryptedPayload }.getOrDefault(false)) {
                    Toast.makeText(this, "此备份整体加密，仍需密码才能解锁其他内容。", Toast.LENGTH_SHORT).show()
                    askImportPassword(raw, withoutKeys)
                } else restorePrivacy(raw, null, withoutKeys)
            }
            .setPositiveButton("解锁并导入", null)
            .create().also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                        val password = input.text.toString()
                        if (password.isBlank()) { input.error = "请输入备份密码"; return@setOnClickListener }
                        dialog.dismiss()
                        restorePrivacy(raw, password, options)
                    }
                }
                dialog.show()
            }
    }

    private fun restorePrivacy(raw: String, password: String?, options: PrivacyImportOptions) {
        uiScope.launch(Dispatchers.IO) {
            runCatching { PrivacyBackupManager.restore(this@MainActivity, raw, password, options) }
                .onSuccess { result -> withContext(Dispatchers.Main) {
                    binding.privacyBackupStatus.text = "已导入：配置 ${result.settings} 项、角色 ${result.roles} 个、档案 ${result.profiles} 个、报告 ${result.reports} 个、密钥 ${result.credentials} 个。"
                }}
                .onFailure { error -> withContext(Dispatchers.Main) {
                    binding.privacyBackupStatus.text = "导入失败：${error.message.orEmpty()}"
                }}
        }
    }

    private fun save(key: String, value: Boolean) {
        if (!SettingsProvider.save(this) { putBoolean(key, value) }) {
            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
        }
        ModulePrefs.reload(force = true)
        refresh()
    }

    private fun save(key: String, value: String) {
        if (!SettingsProvider.save(this) { putString(key, value) }) {
            Toast.makeText(this, "保存失败，请重试", Toast.LENGTH_SHORT).show()
        }
        ModulePrefs.reload(force = true)
        refresh()
    }

    private fun renderChatAntiRecallSettings(prefs: SharedPreferences) {
        binding.switchChatAntiRecall.isChecked = prefs.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL, false)
        binding.switchChatAntiRecallOutgoing.isChecked = prefs.getBoolean(ModulePrefs.KEY_CHAT_ANTI_RECALL_OUTGOING, false)
        binding.chatAntiRecallBadgeGroup.check(
            if (ChatAntiRecallSettings.badge(prefs.all[ModulePrefs.KEY_CHAT_ANTI_RECALL_BADGE]) == "text")
                R.id.chatAntiRecallBadgeText else R.id.chatAntiRecallBadgeIcon)
    }

    private fun openHelp(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "未找到浏览器，请先安装浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        MoodLog.syncLevel(this)
        binding.glassMaterialPreview.refreshBackgroundFromDisk()
        binding.glassMaterialPreviewSource.text = binding.glassMaterialPreview.backgroundSourceLabel()
        refresh()
        if (currentPage == R.id.tabReply) roleManagerUi?.onShown()
        if (currentPage == R.id.tabArchive) { archiveContactsUi?.onShown(); voiceProfileUi?.onShown() }
    }

    override fun onStart() {
        super.onStart()
        getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
    }

    override fun onStop() {
        weatherJob?.cancel()
        binding.weatherStatus.removeCallbacks(updateWeatherAge)
        binding.root.removeCallbacks(refreshAfterSettings)
        healthJob?.cancel()
        getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(stateListener)
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(stateListener)
        super.onStop()
    }

    private fun refresh() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        if (currentPage == R.id.tabReply) renderWeather()
        val knowledgeOption = ReplyKnowledgeMode.global(prefs.all).option
        if (binding.knowledgeMode.text.toString() != knowledgeOption) binding.knowledgeMode.setText(knowledgeOption, false)
        syncingSwitches = true
        binding.switchExplore.isChecked = prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false)
        binding.switchMomentsAntiDelete.isChecked = prefs.getBoolean(ModulePrefs.KEY_MOMENTS_ANTI_DELETE, false)
        binding.switchWeChatTabBarGlass.isChecked = prefs.getBoolean(
            ModulePrefs.KEY_WECHAT_TAB_BAR_GLASS_ENABLED, false)
        renderChatAntiRecallSettings(prefs)
        renderAnalysisSettings(prefs)
        syncingSwitches = false
        val wechat = runCatching {
            @Suppress("DEPRECATION")
            "微信 ${packageManager.getPackageInfo("com.tencent.mm", 0).versionName}"
        }.getOrDefault("未检测到微信")
        val runtime = getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE)
        val last = runtime.getLong("last_seen", 0)
        val evidence = if (last == 0L) "尚未收到运行记录，可查看启用指南。" else
            "最近记录（${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(last))}）：\n${runtime.getString("status", "")}"
        binding.textFrameworkStatus.text = "$wechat\n$evidence\n运行记录不代表微信当前在线。"
        // 预算超支只在首页入口上做一行文字提示，不弹通知、不加角标。
        val budget = dev.jev.wechatmood.usage.BudgetNotifier.lastAlert
        binding.entryUsageDetail.text = budget ?: "token 用量 · 费用估算 · 预算提示"
        binding.entryUsage.contentDescription = "用量与预算，${binding.entryUsageDetail.text}"
        binding.entryUsageDetail.setTextColor(androidx.core.content.ContextCompat.getColor(this,
            if (budget == null) R.color.text_secondary else R.color.status_error))
        val host = SetupPresenter.resolve(false, false, ProbeState.UNTESTED, last, System.currentTimeMillis())
        binding.textHostBadge.text = host.hostLabel
        tintStatus(binding.textHostBadge, if (last == 0L) StatusTone.NEUTRAL else host.hostTone)
        if (binding.debugPanel.visibility == View.VISIBLE) binding.textLog.text = Diagnostics.collect(this)
        refreshHealthSummary()
        renderOverview()
    }

    private fun refreshHealthSummary() {
        healthJob?.cancel()
        healthJob = uiScope.launch(Dispatchers.IO) {
            val snapshot = HookHealth.read(this@MainActivity)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                val failures = snapshot.displayEntries().count { !it.ok }
                val summary = HookHealthPresentation.homeSummary(snapshot)
                binding.entryHealthDetail.text = summary
                binding.entryHealth.contentDescription = "微信适配自检，$summary"
                binding.entryHealthDetail.setTextColor(ContextCompat.getColor(this@MainActivity,
                    if (snapshot.entries.isNotEmpty() && failures > 0) R.color.status_error else R.color.text_secondary))
            }
        }
    }

    private fun renderOverview() {
        val reply = ModulePrefs.replySettings()
        SettingsStatus.show(binding.replySummary, if (reply.isConfigured) "当前模型：" + reply.model else "先连接回复模型", if (reply.isConfigured) R.color.status_neutral else R.color.status_warning)
    }

    private fun showPage(id: Int) {
        pagePositions[currentPage] = binding.pageScroll.scrollY
        currentFocus?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
        currentPage = id
        val primaryTab = MainPageNavigationPolicy.isPrimaryTab(id, setOf(
            R.id.tabHome, R.id.tabEmotion, R.id.tabReply, R.id.tabArchive, R.id.tabAbout,
        ))
        updatePageScrollBottomPadding(primaryTab)
        backToHome.isEnabled = id != R.id.tabHome
        if (id == R.id.tabEmotion) intentSettingsUi?.onShown()
        if (id == R.id.tabReply) roleManagerUi?.onShown()
        if (id == R.id.tabArchive) { archiveContactsUi?.onShown(); voiceProfileUi?.onShown() }
        binding.homePanel.visibility = if (id == R.id.tabHome) View.VISIBLE else View.GONE
        binding.emotionPanel.visibility = if (id == R.id.tabEmotion) View.VISIBLE else View.GONE
        binding.replyPanel.visibility = if (id == R.id.tabReply) View.VISIBLE else View.GONE
        binding.archivePanel.visibility = if (id == R.id.tabArchive) View.VISIBLE else View.GONE
        if (id == R.id.tabReply) renderWeather()
        binding.modelsPanel.visibility = if (id == R.id.modelsPanel) View.VISIBLE else View.GONE
        binding.usageStats.root.visibility = if (id == R.id.usageStats) View.VISIBLE else View.GONE
        binding.navigation.visibility = if (primaryTab) View.VISIBLE else View.GONE
        binding.toolbar.navigationIcon = if (primaryTab) null else androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_back)
        binding.toolbar.navigationContentDescription = "返回上一页"
        if (id == R.id.modelsPanel) intentSettingsUi?.onShown()
        if (id == R.id.usageStats) usageStatsUi?.onShown()
        binding.aboutPanel.visibility = if (id == R.id.tabAbout) View.VISIBLE else View.GONE
        binding.pageScroll.post { if (currentPage == id) binding.pageScroll.scrollTo(0, pagePositions[id] ?: 0) }
    }

    private fun isPrimaryTab(id: Int) = MainPageNavigationPolicy.isPrimaryTab(id, setOf(
        R.id.tabHome, R.id.tabEmotion, R.id.tabReply, R.id.tabArchive, R.id.tabAbout,
    ))

    private fun updatePageScrollBottomPadding(primaryTab: Boolean) {
        val geometry = dev.jev.wechatmood.glass.FloatingNavigationGeometry
        val bottom = if (primaryTab) geometry.contentBottomPaddingPx(resources.displayMetrics.density, systemBottomInset)
            else geometry.pageBottomPaddingPx(resources.displayMetrics.density, systemBottomInset)
        binding.pageScroll.setPadding(binding.pageScroll.paddingLeft, binding.pageScroll.paddingTop,
            binding.pageScroll.paddingRight, bottom)
    }

    private fun bindAnalysisMediaSettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        renderAnalysisSettings(prefs)
        bindAnalysisSwitch(binding.analysisImageEnabled, AnalysisSettings.IMAGE_KEY, "图片分析开关保存失败，请重试")
        bindAnalysisSwitch(binding.analysisEmojiEnabled, AnalysisSettings.EMOJI_KEY, "表情分析开关保存失败，请重试")
        bindAnalysisSwitch(binding.analysisLocationEnabled, AnalysisSettings.LOCATION_KEY, "位置分析开关保存失败，请重试")
        bindAnalysisSwitch(binding.analysisMomentsLocationEnabled, AnalysisSettings.MOMENTS_LOCATION_KEY, "朋友圈位置开关保存失败，请重试")
        bindAnalysisSwitch(binding.analysisContextEnabled, AnalysisSettings.CONTEXT_KEY, "上下文开关保存失败，请重试")
        binding.analysisContextBefore.setOnClickListener {
            val current = AnalysisSettings.read { prefs.all[it] }.contextBefore
            AnalysisContextSelectionUi.show(this, binding.analysisContextBefore, "往上", current) { count ->
                saveAnalysisCount(AnalysisSettings.CONTEXT_BEFORE_KEY, count)
            }
        }
        binding.analysisContextAfter.setOnClickListener {
            val current = AnalysisSettings.read { prefs.all[it] }.contextAfter
            AnalysisContextSelectionUi.show(this, binding.analysisContextAfter, "往下", current) { count ->
                saveAnalysisCount(AnalysisSettings.CONTEXT_AFTER_KEY, count)
            }
        }
    }

    private fun bindLocalFtsSettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        binding.switchLocalFts.isChecked = prefs.getBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, false)
        binding.switchLocalFts.setOnCheckedChangeListener { _, enabled ->
            if (syncingSwitches || enabled == prefs.getBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, false)) return@setOnCheckedChangeListener
            if (!SettingsProvider.save(this) { putBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, enabled) }) {
                syncingSwitches = true
                binding.switchLocalFts.isChecked = prefs.getBoolean(ModulePrefs.KEY_LOCAL_FTS_ENABLED, false)
                syncingSwitches = false
                Toast.makeText(this, "本地全文检索开关保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
            ModulePrefs.reload(force = true)
        }
    }

    private fun renderAnalysisSettings(prefs: SharedPreferences = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)) {
        val value = AnalysisSettings.read { prefs.all[it] }
        syncingSwitches = true
        binding.analysisImageEnabled.isChecked = value.imageEnabled
        binding.analysisEmojiEnabled.isChecked = value.emojiEnabled
        binding.analysisLocationEnabled.isChecked = value.locationEnabled
        binding.analysisMomentsLocationEnabled.isChecked = value.momentsLocationEnabled
        binding.analysisContextEnabled.isChecked = value.contextEnabled
        syncingSwitches = false
        binding.analysisContextBefore.text = AnalysisContextSelectionUi.label("往上", value.contextBefore)
        binding.analysisContextAfter.text = AnalysisContextSelectionUi.label("往下", value.contextAfter)
        binding.analysisContextBefore.contentDescription = "分析往上读取 ${value.contextBefore} 条消息，点击更改"
        binding.analysisContextAfter.contentDescription = "分析往下读取 ${value.contextAfter} 条消息，点击更改"
    }

    private fun bindAnalysisSwitch(button: com.google.android.material.materialswitch.MaterialSwitch,
        key: String, failure: String) {
        button.setOnCheckedChangeListener { _, enabled ->
            val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
            if (syncingSwitches || AnalysisSettings.read { prefs.all[it] }.let {
                    when (key) {
                        AnalysisSettings.IMAGE_KEY -> it.imageEnabled
                        AnalysisSettings.EMOJI_KEY -> it.emojiEnabled
                        AnalysisSettings.LOCATION_KEY -> it.locationEnabled
                        AnalysisSettings.MOMENTS_LOCATION_KEY -> it.momentsLocationEnabled
                        else -> it.contextEnabled
                    }
                } == enabled) return@setOnCheckedChangeListener
            if (!SettingsProvider.save(this) { putBoolean(key, enabled) }) {
                renderAnalysisSettings(prefs)
                Toast.makeText(this, failure, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveAnalysisCount(key: String, count: Int) {
        if (!SettingsProvider.save(this) { putInt(key, count.coerceIn(0, AnalysisSettings.MAX_CONTEXT_COUNT)) }) {
            renderAnalysisSettings()
            Toast.makeText(this, "上下文条数保存失败，请重试", Toast.LENGTH_SHORT).show()
        } else renderAnalysisSettings()
    }

    private fun bindWeatherSettings() {
        binding.useLocalWeather.setOnCheckedChangeListener { _, enabled ->
            if (enabled == ModulePrefs.weatherEnabled) return@setOnCheckedChangeListener
            if (!SettingsProvider.save(this) { putBoolean(ModulePrefs.KEY_WEATHER_ENABLED, enabled) }) {
                Toast.makeText(this, "天气开关保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
            renderWeather()
        }
        binding.refreshWeather.setOnClickListener { fetchWeather() }
        binding.manageWeatherPermission.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } catch (_: ActivityNotFoundException) {
                showWeatherPermissionPath()
            }
        }
    }

    private fun renderWeather() {
        val enabled = ModulePrefs.weatherEnabled
        if (!enabled) weatherJob?.cancel()
        binding.useLocalWeather.isChecked = enabled
        val busy = weatherJob?.isActive == true
        binding.refreshWeather.isEnabled = enabled && !busy
        binding.refreshWeather.text = if (busy) "获取中…" else "获取/刷新天气"
        val granted = ReplyEnvironment.permitted(this)
        val ambient = if (enabled && granted) ReplyEnvironment.snapshot(this) else null
        val weather = ambient?.weather
        binding.weatherStatus.removeCallbacks(updateWeatherAge)
        binding.weatherStatus.text = when {
            !granted -> "未授权"
            weather == null -> "已授权无数据"
            else -> {
                val age = (System.currentTimeMillis() - weather.time).coerceAtLeast(0)
                val minutes = age / 60_000
                val time = if (minutes == 0L) "刚刚" else "$minutes 分钟前"
                val city = ambient.city.removeSuffix("市").ifBlank { "附近" }
                val conditions = listOfNotNull(weather.condition, "${weather.temperatureC.roundToInt()}°C").joinToString(" ")
                if (currentPage == R.id.tabReply && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    binding.weatherStatus.postDelayed(updateWeatherAge, 60_000 - age % 60_000)
                }
                "$city · $conditions · $time"
            }
        }
    }

    private fun fetchWeather() {
        if (!ModulePrefs.weatherEnabled || weatherJob?.isActive == true) return
        if (!ReplyEnvironment.permitted(this)) {
            val prefs = getPreferences(MODE_PRIVATE)
            if (prefs.getBoolean(WEATHER_PERMISSION_ASKED, false)) {
                showWeatherPermissionPath()
            } else {
                prefs.edit().putBoolean(WEATHER_PERMISSION_ASKED, true).apply()
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), WEATHER_PERMISSION_REQUEST)
            }
            return
        }
        weatherJob = uiScope.launch {
            try {
                if (!ModulePrefs.weatherEnabled || !ReplyEnvironment.permitted(this@MainActivity)) return@launch
                if (!ReplyEnvironment.refresh(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "未能刷新天气，请稍后重试", Toast.LENGTH_SHORT).show()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, "未能刷新天气，请稍后重试", Toast.LENGTH_SHORT).show()
            } finally {
                if (weatherJob === coroutineContext.job) weatherJob = null
                renderWeather()
            }
        }
        renderWeather()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != WEATHER_PERMISSION_REQUEST) return
        val granted = ReplyEnvironment.permitted(this)
        if (granted || grantResults.isEmpty()) getPreferences(MODE_PRIVATE).edit().remove(WEATHER_PERMISSION_ASKED).apply()
        if (ModulePrefs.weatherEnabled) {
            if (granted) fetchWeather() else if (grantResults.isNotEmpty()) showWeatherPermissionPath()
        }
        renderWeather()
    }

    private fun showWeatherPermissionPath() {
        Toast.makeText(this, "系统设置 → 应用 → 言外 → 权限 → 位置信息", Toast.LENGTH_LONG).show()
    }

    private fun bindDisplaySettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        binding.knowledgeMode.setSimpleItems(ReplyKnowledgeMode.entries.map { it.option }.toTypedArray())
        binding.knowledgeMode.setOnItemClickListener { _, _, position, _ ->
            val mode = ReplyKnowledgeMode.entries[position]
            if (!SettingsProvider.save(this) { putInt(ReplyKnowledgeMode.KEY, mode.id) }) {
                binding.knowledgeMode.setText(ReplyKnowledgeMode.global(prefs.all).option, false)
                Toast.makeText(this, "知识库档位保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
        binding.cardPalette.setSimpleItems(CardPalette.entries.map { it.label }.toTypedArray())
        binding.cardPalette.setText(CardPalette.load { prefs.all[it] }.label, false)
        binding.cardPalette.setOnItemClickListener { _, _, position, _ ->
            val palette = CardPalette.entries[position]
            val saved = SettingsProvider.save(this) { putString(CardPalette.KEY, palette.id) }
            if (!saved) binding.cardPalette.setText(CardPalette.load { prefs.all[it] }.label, false)
            SettingsStatus.show(binding.cardPaletteStatus,
                if (saved) "已保存，聊天卡片已更新。" else "保存失败，请重试。",
                if (saved) R.color.status_success else R.color.status_error)
        }
    }

    private fun bindGlassMaterialSettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val initial = GlassMaterialSettings.read { prefs.all[it] }
        var syncing = false
        fun label(view: TextView, title: String, value: Int) { view.text = "$title：$value >" }
        fun render(value: GlassMaterialSettings) {
            syncing = true
            binding.glassMaterialPreview.setMaterial(value)
            binding.navigation.setMaterial(value)
            label(binding.glassMaterialTransparencyValue, "通透度", value.transparency)
            label(binding.glassMaterialBlurValue, "模糊度", value.blur)
            label(binding.glassMaterialOpacityValue, "背景不透明度", value.backgroundOpacity)
            label(binding.glassMaterialRefractionValue, "折射强度", value.refraction)
            label(binding.glassMaterialThicknessValue, "折射厚度", value.thickness)
            label(binding.glassMaterialHighlightValue, "高光强度", value.highlight)
            label(binding.glassMaterialPressValue, "按压折射增强", value.press)
            binding.glassMaterialTransparency.progress = value.transparency
            binding.glassMaterialBlur.progress = value.blur
            binding.glassMaterialOpacity.progress = value.backgroundOpacity
            binding.glassMaterialRefraction.progress = value.refraction
            binding.glassMaterialThickness.progress = value.thickness
            binding.glassMaterialHighlight.progress = value.highlight
            binding.glassMaterialPress.progress = value.press
            binding.glassMaterialDispersion.isChecked = value.dispersion
            binding.glassMaterialAdvanced.isChecked = value.advanced
            binding.glassMaterialAdvancedGroup.visibility = if (value.advanced) View.VISIBLE else View.GONE
            syncing = false
        }
        val edit = GlassMaterialEdit(initial,
            save = { value -> SettingsProvider.save(this) { value.write(this) } },
            preview = ::render,
            result = { saved ->
                SettingsStatus.show(binding.glassMaterialStatus,
                    if (saved) "已保存，微信玻璃材质已更新。" else "保存失败，已回滚预览。",
                    if (saved) R.color.status_success else R.color.status_error)
            })
        glassMaterialEdit = edit
        render(initial)
        fun bindSlider(seekBar: android.widget.SeekBar, change: (GlassMaterialSettings, Int) -> GlassMaterialSettings) {
            seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                    if (!syncing && fromUser) edit.change(change(edit.value, progress))
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) { if (!syncing) edit.start() }
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) { if (!syncing) edit.finish() }
            })
        }
        bindSlider(binding.glassMaterialTransparency) { value, progress -> value.copy(transparency = progress) }
        bindSlider(binding.glassMaterialBlur) { value, progress -> value.copy(blur = progress) }
        bindSlider(binding.glassMaterialOpacity) { value, progress -> value.copy(backgroundOpacity = progress) }
        bindSlider(binding.glassMaterialRefraction) { value, progress -> value.copy(refraction = progress) }
        bindSlider(binding.glassMaterialThickness) { value, progress -> value.copy(thickness = progress) }
        bindSlider(binding.glassMaterialHighlight) { value, progress -> value.copy(highlight = progress) }
        bindSlider(binding.glassMaterialPress) { value, progress -> value.copy(press = progress) }
        binding.glassMaterialDispersion.setOnCheckedChangeListener { _, checked ->
            if (!syncing) edit.change(edit.value.copy(dispersion = checked))
        }
        binding.glassMaterialAdvanced.setOnCheckedChangeListener { _, checked ->
            if (!syncing) edit.change(edit.value.copy(advanced = checked))
        }
    }

    private fun tintStatus(view: TextView, tone: StatusTone) {
        val color = when (tone) {
            StatusTone.SUCCESS -> R.color.status_success
            StatusTone.WARNING -> R.color.status_warning
            StatusTone.ERROR -> R.color.status_error
            StatusTone.NEUTRAL -> R.color.status_neutral
        }
        SettingsStatus.show(view, view.text.toString(), color)
    }

    private fun scrollTo(view: View) {
        binding.pageScroll.post {
            val content = binding.pageScroll.getChildAt(0) as android.view.ViewGroup
            val bounds = Rect()
            view.getDrawingRect(bounds)
            content.offsetDescendantRectToMyCoords(view, bounds)
            binding.pageScroll.smoothScrollTo(0, bounds.top)
        }
    }

    private fun openUsage() {
        pagePositions[R.id.usageStats] = 0
        showPage(R.id.usageStats)
    }

    private fun openModels(tab: Int) {
        if (currentPage != R.id.modelsPanel) modelsReturnPage = currentPage
        showModelTab(tab)
        pagePositions[R.id.modelsPanel] = 0
        showPage(R.id.modelsPanel)
    }

    private fun showModelTab(id: Int) {
        val tab = id.takeIf { it in listOf(R.id.modelAnalysis, R.id.modelReply) } ?: R.id.modelAnalysis
        if (binding.modelTabs.checkedButtonId != tab) binding.modelTabs.check(tab)
        binding.analysisModelSettings.root.visibility = if (tab == R.id.modelAnalysis) View.VISIBLE else View.GONE
        binding.replySettings.root.visibility = if (tab == R.id.modelReply) View.VISIBLE else View.GONE
        currentFocus?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
        binding.pageScroll.post { if (currentPage == R.id.modelsPanel) binding.pageScroll.scrollTo(0, 0) }
    }

    private fun showSetupGuide(open: Boolean) {
        binding.setupGuidePanel.visibility = if (open) View.VISIBLE else View.GONE
        binding.buttonSetupGuide.text = if (open) "收起使用指南" else "使用指南"
    }

    private fun openWechat() {
        runCatching {
            startActivity(requireNotNull(packageManager.getLaunchIntentForPackage("com.tencent.mm")) { "未找到当前空间的微信" })
        }.onFailure {
            showSetupGuide(true)
            binding.navigation.selectedItemId = R.id.tabHome
            scrollTo(binding.setupGuidePanel)
            Toast.makeText(this, "无法打开微信，请检查是否安装在同一空间", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected_tab", binding.navigation.selectedItemId)
        outState.putBoolean("models_open", currentPage == R.id.modelsPanel)
        outState.putInt("model_tab", binding.modelTabs.checkedButtonId)
        super.onSaveInstanceState(outState)
    }
    override fun onDestroy() { uiScope.cancel(); super.onDestroy() }

    private companion object {
        const val WEATHER_PERMISSION_REQUEST = 31
        const val WEATHER_PERMISSION_ASKED = "weather_location_permission_asked"
    }
}
