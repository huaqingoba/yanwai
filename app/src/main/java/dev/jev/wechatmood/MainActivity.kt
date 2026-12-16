package dev.jev.wechatmood

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import android.widget.TextView
import android.widget.SeekBar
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
import dev.jev.wechatmood.analysis.ChatAnalysis
import dev.jev.wechatmood.analysis.JevHttpClient
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.AnalysisMedia
import dev.jev.wechatmood.core.ApiSettings
import dev.jev.wechatmood.core.CardOpacity
import dev.jev.wechatmood.core.CardOpacityEdit
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.ApiProfiles
import dev.jev.wechatmood.core.ApiCredentials
import dev.jev.wechatmood.core.JevProvider
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.Diagnostics
import dev.jev.wechatmood.core.ReplyEnvironment
import dev.jev.wechatmood.core.SettingsProvider
import dev.jev.wechatmood.databinding.ActivityMainBinding
import dev.jev.wechatmood.reply.ReplyKnowledgeMode
import dev.jev.wechatmood.privacy.PrivacyBackupCodec
import dev.jev.wechatmood.privacy.PrivacyBackupManager
import dev.jev.wechatmood.privacy.PrivacyExportOptions
import dev.jev.wechatmood.privacy.PrivacyImportOptions
import dev.jev.wechatmood.ui.ProbeState
import dev.jev.wechatmood.ui.ReportListActivity
import dev.jev.wechatmood.ui.SetupPresenter
import dev.jev.wechatmood.ui.SettingsStatus
import dev.jev.wechatmood.ui.StatusTone
import kotlinx.coroutines.*
import androidx.core.widget.doAfterTextChanged
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var weatherJob: Job? = null
    private val updateWeatherAge = Runnable { if (currentPage == R.id.tabReply) renderWeather() }
    private var syncingSwitches = false
    private var selectedProvider = JevProvider.TYPESAFE
    private var bindingInputs = false
    private var probeState = ProbeState.UNTESTED
    private val pagePositions = mutableMapOf<Int, Int>()
    private var currentPage = R.id.tabHome
    private var modelsReturnPage = R.id.tabEmotion
    private var roleManagerUi: dev.jev.wechatmood.ui.ReplyRoleManagerUi? = null
    private var voiceProfileUi: dev.jev.wechatmood.ui.VoiceProfileUi? = null
    private var intentSettingsUi: dev.jev.wechatmood.ui.IntentSettingsUi? = null
    private var usageStatsUi: dev.jev.wechatmood.ui.UsageStatsUi? = null
    private var opacityEdit: CardOpacityEdit? = null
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
        binding.root.post(refreshAfterSettings)
    }
    // No data class: accidental logging must not print a key. Drafts never cross channels.
    private class ApiDraft(val endpoint: String, val key: String, val model: String)
    private val drafts = mutableMapOf<JevProvider, ApiDraft>()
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
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.title = getString(R.string.app_title_version, BuildConfig.VERSION_NAME)
        onBackPressedDispatcher.addCallback(this, backToHome)
        dev.jev.wechatmood.ui.ReplySettingsUi(this, binding.replySettings, uiScope, ::openHelp)
        dev.jev.wechatmood.ui.MemorySettingsUi(this, binding.memoryModelSettings, uiScope)
        binding.navigation.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }
        val selectedTab = savedInstanceState?.getInt("selected_tab")
            ?.takeIf { it in listOf(R.id.tabHome, R.id.tabEmotion, R.id.tabReply, R.id.tabAbout) }
            ?: if (intent.getBooleanExtra("reply_tab", false)) R.id.tabReply else R.id.tabHome
        binding.navigation.selectedItemId = selectedTab
        binding.entryAnalysis.setOnClickListener { binding.navigation.selectedItemId = R.id.tabEmotion }
        binding.entryReply.setOnClickListener { binding.navigation.selectedItemId = R.id.tabReply }
        binding.entryDisplay.setOnClickListener {
            binding.navigation.selectedItemId = R.id.tabAbout
            scrollTo(binding.showIntent)
        }
        binding.entryUsage.setOnClickListener { openUsage() }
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
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this).setTitle("狗头军师 · MIT License")
                .setMessage(assets.open("goutoujunshi/LICENSE").bufferedReader().use { it.readText() })
                .setPositiveButton("关闭", null).show()
                .findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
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
        bindWeatherSettings()
        bindAnalysisMediaSettings()
        SettingsProvider.publish(this)
        roleManagerUi = dev.jev.wechatmood.ui.ReplyRoleManagerUi(this, binding.roleManager, uiScope, ::scrollTo)
        voiceProfileUi = dev.jev.wechatmood.ui.VoiceProfileUi(this, binding.voiceProfile, uiScope, ::scrollTo)
        if (currentPage == R.id.tabReply) { roleManagerUi?.onShown(); voiceProfileUi?.onShown() }
        val savedEndpoint = prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT).orEmpty()
        selectedProvider = JevProvider.resolve(prefs.getString(ModulePrefs.KEY_API_PROVIDER, null), savedEndpoint)
        drafts[selectedProvider] = ApiDraft(savedEndpoint, ApiCredentials.getString(prefs, ModulePrefs.KEY_API_KEY, "").orEmpty(),
            prefs.getString(ModulePrefs.KEY_API_MODEL, "").orEmpty())
        binding.inputProvider.setSimpleItems(JevProvider.entries.map { it.label }.toTypedArray())
        showProvider()
        intentSettingsUi = dev.jev.wechatmood.ui.IntentSettingsUi(this, binding.intentSettings,
            binding.analysisModelSettings, uiScope, ::openHelp,
            { openModels(R.id.modelReply) }, { openModels(R.id.modelJev) }) { renderOverview() }
        usageStatsUi = dev.jev.wechatmood.ui.UsageStatsUi(this, binding.usageStats, uiScope)
        binding.modelTabs.addOnButtonCheckedListener { _, id, checked -> if (checked) showModelTab(id) }
        binding.openReplyModel.setOnClickListener { openModels(R.id.modelReply) }
        binding.openAllModels.setOnClickListener { openModels(R.id.modelJev) }
        binding.openReports.setOnClickListener { startActivity(Intent(this, ReportListActivity::class.java)) }
        binding.openAgreements.setOnClickListener { startActivity(Intent(this, dev.jev.wechatmood.ui.AgreementRadarActivity::class.java)) }
        binding.toolbar.setNavigationOnClickListener { backToHome.handleOnBackPressed() }
        showModelTab(savedInstanceState?.getInt("model_tab", R.id.modelJev) ?: R.id.modelJev)
        if (savedInstanceState?.getBoolean("models_open") == true) {
            modelsReturnPage = selectedTab
            showPage(R.id.modelsPanel)
        }
        binding.inputProvider.setOnItemClickListener { _, _, position, _ ->
            drafts[selectedProvider] = ApiDraft(binding.inputApiBase.text.toString(), binding.inputApiKey.text.toString(),
                binding.inputApiModel.text.toString())
            selectedProvider = JevProvider.entries[position]
            showProvider()
        }
        binding.buttonGetKey.setOnClickListener { selectedProvider.keyUrl?.let(::openHelp) }
        binding.buttonProviderDocs.setOnClickListener { openHelp(selectedProvider.docsUrl) }
        listOf(binding.inputApiBase, binding.inputApiKey, binding.inputApiModel).forEach { field ->
            field.doAfterTextChanged {
                if (!bindingInputs) {
                    probeState = ProbeState.UNTESTED
                    binding.textTestResult.visibility = View.GONE
                    renderOverview()
                }
            }
        }
        binding.switchExplore.isChecked = prefs.getBoolean(ModulePrefs.KEY_EXPLORE, false)
        binding.switchExplore.setOnCheckedChangeListener { _, value ->
            if (!syncingSwitches) {
                save(ModulePrefs.KEY_EXPLORE, value)
                Toast.makeText(this, "重新启动微信后生效", Toast.LENGTH_SHORT).show()
            }
        }
        binding.buttonDebug.setOnClickListener {
            val open = binding.debugPanel.visibility != View.VISIBLE
            binding.debugPanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.buttonDebug.text = if (open) "收起详细排查信息" else "查看详细排查信息"
            if (open) binding.textLog.text = Diagnostics.collect(this)
        }
        binding.buttonProviderHelp.setOnClickListener {
            val open = binding.providerHelpPanel.visibility != View.VISIBLE
            binding.providerHelpPanel.visibility = if (open) View.VISIBLE else View.GONE
            binding.buttonProviderHelp.text = if (open) "收起 Key 获取方法" else "没有 Key？查看获取方法"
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
        binding.buttonTestModel.setOnClickListener { testModel() }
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
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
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
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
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
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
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

    private fun showProvider() {
        bindingInputs = true
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val draft = drafts[selectedProvider] ?: ApiDraft(
            prefs.getString("channel_${selectedProvider.id}_endpoint", selectedProvider.endpoint).orEmpty(),
            ApiCredentials.getString(prefs, "channel_${selectedProvider.id}_key", "").orEmpty(),
            prefs.getString("channel_${selectedProvider.id}_model", selectedProvider.model).orEmpty())
        val custom = selectedProvider == JevProvider.CUSTOM
        binding.inputProvider.setText(selectedProvider.label, false)
        binding.inputApiBase.setText(if (custom) draft.endpoint else selectedProvider.endpoint)
        binding.inputApiModel.setText(if (custom) draft.model else selectedProvider.model)
        binding.inputApiKey.setText(draft.key)
        binding.layoutApiBase.isEnabled = custom
        binding.layoutApiBase.visibility = if (custom) View.VISIBLE else View.GONE
        binding.layoutApiBase.helperText = if (custom) "请填写完整 Jev 兼容接口地址，不会自动补路径。" else "已按渠道匹配，无需手动修改。"
        binding.layoutApiModel.visibility = if (custom) View.VISIBLE else View.GONE
        binding.textProviderGuide.text = selectedProvider.guide
        binding.textProviderSummary.text = if (custom) "填写支持 Jev 协议的完整地址、模型名和 Key。" else
            "${selectedProvider.label} 的地址和模型已匹配，只需填写对应 Key。"
        binding.buttonGetKey.visibility = if (selectedProvider.keyUrl == null) View.GONE else View.VISIBLE
        binding.layoutApiBase.error = null
        binding.layoutApiKey.error = null
        binding.layoutApiModel.error = null
        binding.textTestResult.visibility = View.GONE
        probeState = ProbeState.UNTESTED
        bindingInputs = false
        renderOverview()
    }

    private fun openHelp(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "未找到浏览器，请先安装浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveApiSettings(): Boolean {
        binding.layoutApiBase.error = null
        binding.layoutApiKey.error = null
        binding.layoutApiModel.error = null
        val endpoint = binding.inputApiBase.text?.toString().orEmpty()
        val key = binding.inputApiKey.text?.toString().orEmpty()
        val model = binding.inputApiModel.text?.toString().orEmpty()
        try { ApiSettings.fromInput(endpoint, "", selectedProvider.id) } catch (e: IllegalArgumentException) {
            binding.layoutApiBase.error = e.message
            binding.inputApiBase.requestFocus()
            return false
        }
        try { ApiSettings.fromInput(endpoint, "", selectedProvider.id, model) } catch (e: IllegalArgumentException) {
            binding.layoutApiModel.error = e.message
            binding.inputApiModel.requestFocus()
            return false
        }
        val settings = try { ApiSettings.fromInput(endpoint, key, selectedProvider.id, model) } catch (e: IllegalArgumentException) {
            binding.layoutApiKey.error = e.message
            binding.inputApiKey.requestFocus()
            return false
        }
        MoodLog.protect(settings.apiKey)
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val values = ApiProfiles.valuesToSave(settings) { ApiCredentials.getString(prefs, it) }
        val saved = SettingsProvider.save(this) {
            values.forEach { (name, value) -> putString(name, value) }
        }
        if (!saved) {
            showResult("配置未保存\n请重试；若仍失败，可在「更多 → 遇到问题」中导出日志。", StatusTone.ERROR)
            return false
        }
        bindingInputs = true
        binding.inputApiBase.setText(settings.endpoint)
        binding.inputApiModel.setText(settings.model)
        bindingInputs = false
        binding.textTestResult.visibility = View.GONE
        ModulePrefs.reload(force = true)
        refresh()
        return true
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (currentPage == R.id.tabReply) { roleManagerUi?.onShown(); voiceProfileUi?.onShown() }
    }

    override fun onStart() {
        super.onStart()
        getSharedPreferences(SettingsProvider.RUNTIME_FILE, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
        getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE).registerOnSharedPreferenceChangeListener(stateListener)
    }

    override fun onStop() {
        opacityEdit?.finish()
        weatherJob?.cancel()
        binding.weatherStatus.removeCallbacks(updateWeatherAge)
        binding.root.removeCallbacks(refreshAfterSettings)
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
        binding.analysisMediaEnabled.isChecked = AnalysisMedia.enabled { prefs.all[it] }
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
        renderOverview()
    }

    private fun testModel() {
        if (probeState == ProbeState.CHECKING) return
        if (!saveApiSettings()) return
        if (ModulePrefs.apiKey.isBlank()) {
            binding.layoutApiKey.error = "请先填写 API Key"
            binding.inputApiKey.requestFocus()
            return
        }
        val testedSettings = ModulePrefs.analysisSettings() ?: return
        binding.buttonTestModel.isEnabled = false
        binding.layoutProvider.isEnabled = false
        binding.layoutApiBase.isEnabled = false
        binding.layoutApiKey.isEnabled = false
        binding.layoutApiModel.isEnabled = false
        probeState = ProbeState.CHECKING
        binding.progressModel.visibility = View.VISIBLE
        showResult("正在使用示例消息检测\n不会读取你的微信聊天，请稍等。", StatusTone.NEUTRAL)
        renderOverview()
        uiScope.launch {
            try {
                // Test this connector only, even if the user has an unsaved route change.
                val sample = dev.jev.wechatmood.core.AnalysisInput("这还差不多。", "sample", listOf(
                    dev.jev.wechatmood.core.ContextMessage("对方", "你是不是忘了周末吃饭的事？"),
                    dev.jev.wechatmood.core.ContextMessage("我", "记得，这次我来安排，明天把餐厅和时间告诉你。")))
                val client = JevHttpClient()
                val mood = ChatAnalysis.analyzeSuspending(sample, testedSettings.api.model,
                    { payload -> client.exchangeSuspending(payload, testedSettings.api) })
                if (!sameJevSettings(testedSettings.api)) {
                    return@launch
                }
                probeState = ProbeState.PASSED
                showResult("JEV 检测通过\n${mood.detail}\n\n仅验证 JEV 连接；微信模块状态见首页。", StatusTone.SUCCESS)
                MoodLog.i("模型连接检测成功")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sameJevSettings(testedSettings.api)) {
                    return@launch
                }
                probeState = ProbeState.FAILED
                showResult("检测失败\n${e.message}\n\n修正配置或检查网络后，点击「保存并检测」重试。", StatusTone.ERROR)
                MoodLog.e("模型连接检测失败：${e.message}")
            } finally {
                if (!sameJevSettings(testedSettings.api)) {
                    probeState = ProbeState.UNTESTED
                    showResult("配置已变化，请重新检测。", StatusTone.WARNING)
                }
                binding.buttonTestModel.isEnabled = true
                binding.layoutProvider.isEnabled = true
                binding.layoutApiBase.isEnabled = selectedProvider == JevProvider.CUSTOM
                binding.layoutApiKey.isEnabled = true
                binding.layoutApiModel.isEnabled = true
                binding.progressModel.visibility = View.GONE
                refresh()
            }
        }
    }

    private fun sameJevSettings(tested: ApiSettings): Boolean {
        val current = ModulePrefs.analysisSettings()?.api ?: return false
        return current.endpoint == tested.endpoint && current.apiKey == tested.apiKey &&
            current.model == tested.model && current.provider == tested.provider
    }

    private fun draftDirty(): Boolean {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val draft = runCatching { ApiSettings.fromInput(binding.inputApiBase.text.toString(),
            binding.inputApiKey.text.toString(), selectedProvider.id, binding.inputApiModel.text.toString()) }.getOrNull() ?: return true
        val saved = runCatching { ApiSettings.fromInput(prefs.getString(ModulePrefs.KEY_API_BASE, ApiSettings.DEFAULT_ENDPOINT).orEmpty(),
            ApiCredentials.getString(prefs, ModulePrefs.KEY_API_KEY, "").orEmpty(), prefs.getString(ModulePrefs.KEY_API_PROVIDER, null),
            prefs.getString(ModulePrefs.KEY_API_MODEL, "").orEmpty()) }.getOrNull() ?: return true
        return draft.endpoint != saved.endpoint || draft.apiKey != saved.apiKey || draft.model != saved.model || draft.provider != saved.provider
    }

    private fun renderOverview() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        val dirty = draftDirty()
        val hasKey = !ApiCredentials.getString(prefs, ModulePrefs.KEY_API_KEY, "").isNullOrBlank()
        val state = SetupPresenter.resolve(hasKey, dirty, probeState, 0, System.currentTimeMillis())
        binding.textModelStatus.text = "JEV · ${state.modelLabel}"
        tintStatus(binding.textModelStatus, state.modelTone)
        if (probeState == ProbeState.CHECKING) SettingsStatus.show(binding.textModelStatus, "JEV · 正在检测", R.color.status_info)
        val reply = ModulePrefs.replySettings()
        SettingsStatus.show(binding.replySummary, if (reply.isConfigured) "当前模型：" + reply.model else "先连接回复模型", if (reply.isConfigured) R.color.status_neutral else R.color.status_warning)
    }

    private fun showPage(id: Int) {
        if (currentPage == R.id.tabAbout && id != currentPage) opacityEdit?.finish()
        pagePositions[currentPage] = binding.pageScroll.scrollY
        currentFocus?.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
        currentPage = id
        val fullScreen = id == R.id.modelsPanel || id == R.id.usageStats
        backToHome.isEnabled = id != R.id.tabHome
        if (id == R.id.tabEmotion) intentSettingsUi?.onShown()
        if (id == R.id.tabReply) { roleManagerUi?.onShown(); voiceProfileUi?.onShown() }
        binding.homePanel.visibility = if (id == R.id.tabHome) View.VISIBLE else View.GONE
        binding.emotionPanel.visibility = if (id == R.id.tabEmotion) View.VISIBLE else View.GONE
        binding.replyPanel.visibility = if (id == R.id.tabReply) View.VISIBLE else View.GONE
        if (id == R.id.tabReply) renderWeather()
        binding.modelsPanel.visibility = if (id == R.id.modelsPanel) View.VISIBLE else View.GONE
        binding.usageStats.root.visibility = if (id == R.id.usageStats) View.VISIBLE else View.GONE
        binding.navigation.visibility = if (fullScreen) View.GONE else View.VISIBLE
        binding.toolbar.navigationIcon = if (fullScreen) androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_back) else null
        binding.toolbar.navigationContentDescription = "返回上一页"
        if (id == R.id.modelsPanel) intentSettingsUi?.onShown()
        if (id == R.id.usageStats) usageStatsUi?.onShown()
        binding.aboutPanel.visibility = if (id == R.id.tabAbout) View.VISIBLE else View.GONE
        binding.pageScroll.post { if (currentPage == id) binding.pageScroll.scrollTo(0, pagePositions[id] ?: 0) }
    }

    private fun bindAnalysisMediaSettings() {
        val prefs = getSharedPreferences(ModulePrefs.FILE_NAME, MODE_PRIVATE)
        binding.analysisMediaEnabled.isChecked = AnalysisMedia.enabled { prefs.all[it] }
        binding.analysisMediaEnabled.setOnCheckedChangeListener { _, enabled ->
            if (syncingSwitches || enabled == AnalysisMedia.enabled { prefs.all[it] }) return@setOnCheckedChangeListener
            if (!SettingsProvider.save(this) { putBoolean(AnalysisMedia.KEY, enabled) }) {
                syncingSwitches = true
                binding.analysisMediaEnabled.isChecked = AnalysisMedia.enabled { prefs.all[it] }
                syncingSwitches = false
                Toast.makeText(this, "图片分析开关保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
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
        fun showOpacity(value: Int) {
            binding.cardOpacityValue.text = "卡片不透明度：$value%"
            ViewCompat.setStateDescription(binding.cardOpacity, "$value%")
        }
        binding.cardOpacity.keyProgressIncrement = 1
        binding.cardOpacity.min = CardOpacity.MIN
        binding.cardOpacity.max = CardOpacity.MAX
        binding.cardOpacity.progress = CardOpacity.load { prefs.all[it] }
        showOpacity(binding.cardOpacity.progress)
        val edit = CardOpacityEdit(binding.cardOpacity.progress,
            save = { value -> SettingsProvider.save(this) { putInt(CardOpacity.KEY, value) } },
            preview = { value ->
                binding.cardOpacity.progress = value
                showOpacity(value)
                binding.cardOpacity.invalidate()
            }, result = { saved ->
                SettingsStatus.show(binding.cardOpacityStatus,
                    if (saved) "已保存，聊天卡片已更新。" else "保存失败，请重试。",
                    if (saved) R.color.status_success else R.color.status_error)
            })
        opacityEdit = edit
        binding.cardOpacity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                showOpacity(progress)
                if (!fromUser) return
                edit.change(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = edit.start()
            override fun onStopTrackingTouch(seekBar: SeekBar) = edit.finish()
        })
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

    private fun tintStatus(view: TextView, tone: StatusTone) {
        val color = when (tone) {
            StatusTone.SUCCESS -> R.color.status_success
            StatusTone.WARNING -> R.color.status_warning
            StatusTone.ERROR -> R.color.status_error
            StatusTone.NEUTRAL -> R.color.status_neutral
        }
        SettingsStatus.show(view, view.text.toString(), color)
    }

    private fun showResult(message: String, tone: StatusTone) {
        binding.textTestResult.text = message
        binding.textTestResult.visibility = View.VISIBLE
        tintStatus(binding.textTestResult, tone)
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
        val tab = id.takeIf { it in listOf(R.id.modelJev, R.id.modelAnalysis, R.id.modelReply) } ?: R.id.modelJev
        if (binding.modelTabs.checkedButtonId != tab) binding.modelTabs.check(tab)
        binding.jevModelPage.visibility = if (tab == R.id.modelJev) View.VISIBLE else View.GONE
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
