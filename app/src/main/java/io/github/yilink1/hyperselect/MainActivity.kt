package io.github.yilink1.hyperselect

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var dotStatus: View
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvTextActionBadge: TextView
    private lateinit var tvShareActionBadge: TextView
    private lateinit var tvOpenWithActionBadge: TextView
    private lateinit var tvShortcutActionBadge: TextView
    private lateinit var tvTileActionBadge: TextView

    private val exportConfigLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val config = RuleStore.load(this)
        val tileBackups = TileBackupStore.loadBackups(this)
        val json = ConfigBackup.exportToJson(config, tileBackups)
        val success = runCatching {
            val stream = runCatching { contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                ?: contentResolver.openOutputStream(uri)
            stream?.use { os ->
                os.write(json.toByteArray(Charsets.UTF_8))
                true
            } == true
        }.getOrDefault(false)
        Toast.makeText(
            this,
            if (success) R.string.toast_config_export_success else R.string.toast_export_failed,
            Toast.LENGTH_SHORT
        ).show()
    }

    private val importConfigLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val json = readUtf8TextBounded(uri)
        val data = json?.let { ConfigBackup.importFromJson(it, getString(R.string.snapshot_unnamed)) }
        if (data == null) {
            Toast.makeText(this, R.string.toast_config_import_invalid, Toast.LENGTH_SHORT).show()
        } else {
            showImportConfirmDialog(data)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupHyperEdgeToEdge()
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.mainRoot)
        val mainScroll = findViewById<ScrollView>(R.id.mainScroll)
        val tvCollapsedTitle = findViewById<TextView>(R.id.tvCollapsedTitle)
        val tvLargeTitle = findViewById<TextView>(R.id.tvLargeTitle)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.hyperSystemAndCutoutInsets()
            view.setPadding(bars.left, bars.top, bars.right, 0)
            mainScroll.setPadding(
                mainScroll.paddingLeft,
                mainScroll.paddingTop,
                mainScroll.paddingRight,
                bars.bottom
            )
            insets
        }

        // 澎湃风大标题随滚动平滑收起到顶栏
        val collapseDistance = dp(48).toFloat()
        tvCollapsedTitle.translationY = dp(6).toFloat()
        mainScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val progress = (scrollY / collapseDistance).coerceIn(0f, 1f)
            tvLargeTitle.alpha = (1f - progress * 1.25f).coerceIn(0f, 1f)
            val titleProgress = ((progress - 0.35f) / 0.65f).coerceIn(0f, 1f)
            tvCollapsedTitle.alpha = titleProgress
            tvCollapsedTitle.translationY = dp(6) * (1f - titleProgress)
        }

        dotStatus = findViewById(R.id.dotStatus)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvTextActionBadge = findViewById(R.id.tvTextActionBadge)
        tvShareActionBadge = findViewById(R.id.tvShareActionBadge)
        tvOpenWithActionBadge = findViewById(R.id.tvOpenWithActionBadge)
        tvShortcutActionBadge = findViewById(R.id.tvShortcutActionBadge)
        tvTileActionBadge = findViewById(R.id.tvTileActionBadge)

        findViewById<View>(R.id.cardTextAction).apply {
            attachHyperPressEffect(0.988f)
            setOnClickListener { startActivity(Intent(this@MainActivity, TextActionActivity::class.java)) }
        }
        findViewById<View>(R.id.cardShareAction).apply {
            attachHyperPressEffect(0.988f)
            setOnClickListener { startActivity(Intent(this@MainActivity, ShareActionActivity::class.java)) }
        }
        findViewById<View>(R.id.cardOpenWithAction).apply {
            attachHyperPressEffect(0.988f)
            setOnClickListener { startActivity(Intent(this@MainActivity, OpenWithActionActivity::class.java)) }
        }
        findViewById<View>(R.id.cardShortcutAction).apply {
            attachHyperPressEffect(0.988f)
            setOnClickListener { startActivity(Intent(this@MainActivity, ShortcutActionActivity::class.java)) }
        }
        findViewById<View>(R.id.cardTileAction).apply {
            attachHyperPressEffect(0.988f)
            setOnClickListener { startActivity(Intent(this@MainActivity, TileManageActivity::class.java)) }
        }
        findViewById<View>(R.id.cardModuleStatus).apply {
            attachHyperPressEffect(0.975f)
            setOnClickListener { startActivity(Intent(this@MainActivity, IntroActivity::class.java)) }
        }
        findViewById<View>(R.id.btnMenu).setOnClickListener { anchor ->
            showPopupMenu(
                anchor,
                listOf(
                    Pair(getString(R.string.action_backup_restore)) { showBackupRestoreDialog() },
                    Pair(getString(R.string.action_about_hyperselect)) { startActivity(Intent(this, AboutActivity::class.java)) }
                )
            )
        }

        // 首次安装显示教学引导页
        val sp = getSharedPreferences("hyper_select_prefs", MODE_PRIVATE)
        if (!sp.getBoolean("intro_shown", false)) {
            startActivity(Intent(this, IntroActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatusAndCounts()
    }

    private fun updateStatusAndCounts() {
        if (RuleStore.isModuleActiveSinceBoot(this)) {
            dotStatus.setBackgroundResource(R.drawable.bg_status_circle_ok)
            tvStatusTitle.setText(R.string.status_module_active)
        } else {
            dotStatus.setBackgroundResource(R.drawable.bg_status_circle_fail)
            tvStatusTitle.setText(R.string.status_module_inactive)
        }

        val config = RuleStore.load(this)
        tvTextActionBadge.text = hiddenLabel(config.blacklist.size)
        tvShareActionBadge.text = hiddenLabel(config.shareBlacklist.size)
        tvOpenWithActionBadge.text = hiddenLabel(config.openWithBlacklist.size)
        tvShortcutActionBadge.text = hiddenLabel(config.shortcutBlacklist.size)
        tvTileActionBadge.text = hiddenLabel(config.tileBlacklist.size)
    }

    private fun hiddenLabel(count: Int): String = if (count > 0) getString(R.string.format_hidden_count, count) else "—"

    private fun showBackupRestoreDialog() {
        val options = listOf(
            getString(R.string.action_export_config),
            getString(R.string.action_import_config)
        )
        showHyperOptionSheet(getString(R.string.action_backup_restore), options) { which ->
            when (which) {
                0 -> exportConfig()
                1 -> importConfigLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
            }
        }
    }

    private fun exportConfig() {
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        exportConfigLauncher.launch("HyperSelect_Config_$dateStr.json")
    }

    private fun readUtf8TextBounded(uri: Uri, maxBytes: Int = 2 * 1024 * 1024): String? = runCatching {
        contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return@runCatching null
                out.write(buf, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }.getOrNull()

    private fun showImportConfirmDialog(data: ConfigBackupData) {
        val summary = buildImportSummary(data)
        val message = getString(R.string.dialog_import_config_desc) + "\n\n" + summary
        showHyperConfirmSheet(
            title = getString(R.string.dialog_import_config_title),
            message = message,
            positiveText = getString(R.string.dialog_import_config_action)
        ) {
            val current = RuleStore.load(this)
            RuleStore.save(this, data.config.copy(debugLogging = current.debugLogging))
            contentResolver.notifyChange(ConfigProvider.CONTENT_URI, null)
            val mergedSnapshots = if (data.tileBackups.isNotEmpty()) {
                TileBackupStore.mergeBackups(this, data.tileBackups)
            } else {
                0
            }
            updateStatusAndCounts()
            val toastText = if (mergedSnapshots > 0) {
                getString(R.string.toast_config_import_success_with_snapshots, mergedSnapshots)
            } else {
                getString(R.string.toast_config_import_success)
            }
            Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildImportSummary(data: ConfigBackupData): String {
        val cfg = data.config
        val lines = ArrayList<String>(6)

        fun addSection(titleRes: Int, hidden: Int, secondary: Int = 0, secondaryRes: Int = 0) {
            val parts = ArrayList<String>(2)
            if (hidden > 0) parts.add(getString(R.string.format_import_section_hidden, hidden))
            if (secondary > 0 && secondaryRes != 0) parts.add(getString(secondaryRes, secondary))
            if (parts.isNotEmpty()) {
                lines.add(getString(R.string.format_import_section_line, getString(titleRes), parts.joinToString(" · ")))
            }
        }

        addSection(R.string.title_text_selection, cfg.blacklist.size, cfg.customOrder.size, R.string.format_import_section_order)
        addSection(R.string.title_system_share, cfg.shareBlacklist.size, cfg.shareCustomOrder.size, R.string.format_import_section_pinned)
        addSection(R.string.title_open_with, cfg.openWithBlacklist.size, cfg.openWithCustomOrder.size, R.string.format_import_section_pinned)
        addSection(R.string.title_shortcut, cfg.shortcutBlacklist.size)
        addSection(R.string.title_tile_manage, cfg.tileBlacklist.size)
        if (data.tileBackups.isNotEmpty()) {
            lines.add(getString(R.string.format_import_snapshots_line, data.tileBackups.size))
        }
        if (lines.isEmpty()) {
            lines.add(getString(R.string.dialog_import_config_default_summary))
        }
        return lines.joinToString("\n")
    }
}
