package io.github.yilink1.hyperselect

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat

class MainActivity : AppCompatActivity() {

    private lateinit var dotStatus: View
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvTextActionBadge: TextView
    private lateinit var tvShareActionBadge: TextView
    private lateinit var tvOpenWithActionBadge: TextView
    private lateinit var tvShortcutActionBadge: TextView
    private lateinit var tvTileActionBadge: TextView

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
                    Pair(getString(R.string.action_feature_demo)) { startActivity(Intent(this, IntroActivity::class.java)) },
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
}
