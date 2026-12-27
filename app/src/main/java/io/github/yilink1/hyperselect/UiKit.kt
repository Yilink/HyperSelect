package io.github.yilink1.hyperselect

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.ByteArrayOutputStream

/** dp -> px（取整）。 */
internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/** 自定义 View 里直接用 dp()。 */
internal fun View.dp(value: Int): Int = context.dp(value)

/** 有字节上限的 UTF-8 文本读取，防止通过文件选择器误选大文件导致主线程卡死或 OOM。 */
internal fun Context.readUtf8TextBounded(uri: Uri, maxBytes: Int = 2 * 1024 * 1024): String? = runCatching {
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

internal val HYPER_EASE_OUT = PathInterpolator(0.2f, 0f, 0f, 1f)
private val HYPER_PRESS_INTERPOLATOR = DecelerateInterpolator()

/** 启用真正的 Edge-to-Edge 沉浸布局，由各页面按需处理状态栏与导航栏内边距。 */
internal fun Activity.setupHyperEdgeToEdge() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
}

/** 统一取系统栏与挖孔安全区，保证横屏左右避让。 */
internal fun WindowInsetsCompat.hyperSystemAndCutoutInsets(): Insets =
    getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())

/** 澎湃风轻度按压缩放反馈（适用于独立按钮/悬浮胶囊，不拦截原有点击事件与涟漪）。 */
@SuppressLint("ClickableViewAccessibility")
internal fun View.attachHyperPressEffect(pressedScale: Float = 0.982f) {
    var isPressedDown = false
    fun release(v: View) {
        if (!isPressedDown) return
        isPressedDown = false
        v.animate().cancel()
        v.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(170L)
            .setInterpolator(HYPER_EASE_OUT)
            .start()
    }
    setOnTouchListener { v, event ->
        if (!v.isEnabled) {
            release(v)
            return@setOnTouchListener false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressedDown = true
                v.animate().cancel()
                v.animate()
                    .scaleX(pressedScale)
                    .scaleY(pressedScale)
                    .setDuration(100L)
                    .setInterpolator(HYPER_PRESS_INTERPOLATOR)
                    .start()
            }
            MotionEvent.ACTION_MOVE -> {
                if (isPressedDown &&
                    (event.x < 0f || event.x > v.width || event.y < 0f || event.y > v.height)
                ) {
                    release(v)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release(v)
        }
        false
    }
}

internal data class PopupMenuItem(
    val label: String,
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val action: () -> Unit
)

/**
 * 统一的下拉菜单：圆角面板 + 若干文字项，右对齐锚点。
 * 首页与管理页共用，避免各页面样式割裂。
 */
internal fun Activity.showPopupMenu(anchor: View, items: List<Pair<String, () -> Unit>>) {
    showPopupMenuItems(anchor, items.map { PopupMenuItem(label = it.first, action = it.second) })
}

@SuppressLint("RtlHardcoded")
internal fun Activity.showPopupMenuItems(
    anchor: View,
    items: List<PopupMenuItem>,
    touchX: Float? = null
) {
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_menu_popup)
        clipToOutline = true
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    val popupWidth = dp(200)
    val popup = PopupWindow(content, popupWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
        elevation = dp(16).toFloat()
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        isOutsideTouchable = true
        animationStyle = 0
    }

    val textColor = ContextCompat.getColor(this, R.color.hyper_text_primary)
    val accentColor = ContextCompat.getColor(this, R.color.hyper_accent)
    val dangerColor = ContextCompat.getColor(this, R.color.hyper_danger)
    val sidePadding = dp(14)
    for (item in items) {
        val checked = item.checked
        val resolvedColor = when {
            item.destructive -> dangerColor
            checked == true -> accentColor
            else -> textColor
        }
        val row: View = if (checked == null) {
            TextView(this).apply {
                text = item.label
                textSize = 15f
                setTextColor(resolvedColor)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(sidePadding, 0, sidePadding, 0)
            }
        } else {
            val labelView = TextView(this).apply {
                text = item.label
                textSize = 15f
                setTextColor(resolvedColor)
                isSingleLine = true
            }
            val checkView = ImageView(this).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(accentColor)
                visibility = if (checked) View.VISIBLE else View.INVISIBLE
            }
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(sidePadding, 0, sidePadding, 0)
                addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    checkView,
                    LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
                )
            }
        }
        row.apply {
            isEnabled = item.enabled
            alpha = if (item.enabled) 1f else 0.38f
            if (item.enabled) {
                setBackgroundResource(R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popup.dismiss()
                    item.action()
                }
            } else {
                isClickable = false
                isFocusable = false
            }
        }
        content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
    }

    val clampedXOff = touchX?.let { x ->
        (x - popupWidth / 2f).toInt().coerceIn(0, (anchor.width - popupWidth).coerceAtLeast(0))
    }

    content.alpha = 0f
    content.scaleX = 0.92f
    content.scaleY = 0.92f
    content.doOnPreDraw {
        val isRtl = anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL
        content.pivotX = if (touchX != null && clampedXOff != null) {
            (touchX - clampedXOff).coerceIn(
                dp(16).toFloat(),
                (content.width - dp(16)).coerceAtLeast(dp(16)).toFloat()
            )
        } else {
            if (isRtl) 0f else content.width.toFloat()
        }
        content.pivotY = if (popup.isAboveAnchor) content.height.toFloat() else 0f
        content.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(155L)
            .setInterpolator(HYPER_EASE_OUT)
            .start()
    }

    if (clampedXOff != null) {
        popup.showAsDropDown(anchor, clampedXOff, dp(4), Gravity.TOP or Gravity.LEFT)
    } else {
        popup.showAsDropDown(anchor, 0, dp(4), Gravity.END)
    }
}

internal data class HelpFeatureItem(
    val iconRes: Int,
    val title: String,
    val subtitle: String
)

private fun Activity.createSheetContainer(showHandle: Boolean = true): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(24), if (showHandle) dp(14) else dp(22), dp(24), dp(22))
    if (showHandle) {
        addView(
            View(this@createSheetContainer).apply {
                setBackgroundResource(R.drawable.bg_handle_bar)
            },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )
    }
}

private fun Activity.wrapSheetScroll(content: View): ScrollView = ScrollView(this).apply {
    setBackgroundResource(R.drawable.bg_dialog_modern)
    clipToOutline = true
    isVerticalScrollBarEnabled = false
    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    addView(
        content,
        ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    )
}

/**
 * 统一展示澎湃风底部圆角弹窗：
 * 先在 show() 前配置透明背景、底部对齐与进场动画，避免进场仍走系统默认 Dialog 动画。
 */
internal fun Activity.showHyperSheet(dialog: AlertDialog, enableIme: Boolean = false) {
    dialog.window?.let { window ->
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setDimAmount(0.45f)
        window.setGravity(Gravity.BOTTOM)
        window.setWindowAnimations(android.R.style.Animation_InputMethod)
        if (enableIme) {
            @Suppress("DEPRECATION")
            window.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
    }
    dialog.show()
    dialog.window?.let { window ->
        val margin = dp(16)
        val metrics = windowManager.currentWindowMetrics
        val horizontalInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
        )
        val availableWidth = (metrics.bounds.width() - horizontalInsets.left - horizontalInsets.right - margin * 2)
            .coerceAtLeast(dp(240))
        window.setLayout(
            availableWidth.coerceAtMost(dp(520)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val lp = window.attributes
        lp.y = margin
        window.attributes = lp
        if (enableIme) {
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
        }
    }
}

/** 统一展示澎湃风居中圆角弹窗（适合从顶栏菜单触发的选项列表，手指无需跨越半屏去够底边）。 */
internal fun Activity.showHyperCenterDialog(dialog: AlertDialog) {
    dialog.window?.let { window ->
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setDimAmount(0.45f)
        window.setGravity(Gravity.CENTER)
        window.setWindowAnimations(android.R.style.Animation_Dialog)
    }
    dialog.show()
    dialog.window?.let { window ->
        val margin = dp(24)
        val metrics = windowManager.currentWindowMetrics
        val horizontalInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()
        )
        val availableWidth = (metrics.bounds.width() - horizontalInsets.left - horizontalInsets.right - margin * 2)
            .coerceAtLeast(dp(240))
        window.setLayout(
            availableWidth.coerceAtMost(dp(400)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }
}

private fun Activity.createSheetPillButton(
    label: String,
    backgroundRes: Int,
    textColor: Int,
    bold: Boolean = true,
    onClick: () -> Unit
): TextView = TextView(this).apply {
    text = label
    textSize = 15.5f
    setTextColor(textColor)
    if (bold) typeface = Typeface.DEFAULT_BOLD
    gravity = Gravity.CENTER
    setBackgroundResource(backgroundRes)
    isClickable = true
    isFocusable = true
    attachHyperPressEffect(0.975f)
    setOnClickListener { onClick() }
}

/** 底部圆角说明面板（图文卡片式）。 */
internal fun Activity.showFeatureHelpSheet(title: String, items: List<HelpFeatureItem>, footerHint: String? = null) {
    val dialogView = layoutInflater.inflate(R.layout.dialog_feature_help, null)
    val dialog = AlertDialog.Builder(this).setView(dialogView).create()

    dialogView.findViewById<TextView>(R.id.tvHelpTitle)?.text = title
    val container = dialogView.findViewById<LinearLayout>(R.id.llHelpItems)
    container?.removeAllViews()

    val rowTopMargin = if (items.size <= 3) dp(22) else dp(16)
    items.forEach { item ->
        val row = layoutInflater.inflate(R.layout.item_dialog_help_row, container, false)
        (row.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = rowTopMargin
        val accent = ContextCompat.getColor(this, R.color.hyper_accent)
        row.findViewById<ImageView>(R.id.ivHelpIcon).apply {
            setImageResource(item.iconRes)
            setColorFilter(accent)
        }
        row.findViewById<TextView>(R.id.tvHelpItemTitle).text = item.title
        row.findViewById<TextView>(R.id.tvHelpItemSub).text = item.subtitle
        container?.addView(row)
    }

    dialogView.findViewById<TextView>(R.id.tvHelpFooterHint)?.apply {
        if (footerHint != null) {
            text = footerHint
            visibility = View.VISIBLE
        } else {
            visibility = View.GONE
        }
    }

    dialogView.findViewById<View>(R.id.btnHelpConfirm).apply {
        attachHyperPressEffect(0.975f)
        setOnClickListener { dialog.dismiss() }
    }

    showHyperSheet(dialog)
}

/** 澎湃风底部圆角确认/详情弹窗（替代原生 AlertDialog）。 */
internal fun Activity.showHyperConfirmSheet(
    title: String? = null,
    message: String? = null,
    icon: Drawable? = null,
    positiveText: String? = null,
    negativeText: String = getString(R.string.action_cancel),
    destructive: Boolean = false,
    onPositive: (() -> Unit)? = null
) {
    val root = createSheetContainer()
    val dialog = AlertDialog.Builder(this).setView(wrapSheetScroll(root)).create()

    if (!title.isNullOrBlank() || icon != null) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (icon != null) {
            header.addView(
                ImageView(this).apply {
                    setImageDrawable(icon)
                },
                LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    marginEnd = dp(12)
                }
            )
        }
        if (!title.isNullOrBlank()) {
            header.addView(
                TextView(this).apply {
                    text = title
                    textSize = 19f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ContextCompat.getColor(this@showHyperConfirmSheet, R.color.hyper_text_primary))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
        }
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    if (!message.isNullOrBlank()) {
        root.addView(
            TextView(this).apply {
                text = message
                textSize = 14.5f
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@showHyperConfirmSheet, R.color.hyper_desc_text))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (title.isNullOrBlank() && icon == null) dp(2) else dp(10)
            }
        )
    }

    val cancelBtn = createSheetPillButton(
        label = negativeText,
        backgroundRes = R.drawable.bg_btn_sheet_neutral,
        textColor = ContextCompat.getColor(this, R.color.hyper_text_primary),
        bold = false
    ) {
        dialog.dismiss()
    }

    if (!positiveText.isNullOrBlank() && onPositive != null) {
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val confirmBtn = createSheetPillButton(
            label = positiveText,
            backgroundRes = if (destructive) R.drawable.bg_btn_sheet_danger else R.drawable.bg_intro_btn,
            textColor = Color.WHITE,
            bold = true
        ) {
            dialog.dismiss()
            onPositive()
        }
        buttonRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) }
        )
        buttonRow.addView(
            confirmBtn,
            LinearLayout.LayoutParams(0, dp(46), 1f)
        )
        root.addView(
            buttonRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(22)
            }
        )
    } else {
        root.addView(
            cancelBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(22)
            }
        )
    }

    showHyperSheet(dialog)
}

/** 澎湃风居中圆角选项列表弹窗（替代 AlertDialog.setItems，适合顶栏菜单二级选项）。 */
internal fun Activity.showHyperOptionSheet(
    title: String,
    options: List<String>,
    onSelect: (Int) -> Unit
) {
    val root = createSheetContainer(showHandle = false)
    val dialog = AlertDialog.Builder(this).setView(wrapSheetScroll(root)).create()

    root.addView(
        TextView(this).apply {
            text = title
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@showHyperOptionSheet, R.color.hyper_text_primary))
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        }
    )

    val textColor = ContextCompat.getColor(this, R.color.hyper_text_primary)
    val dividerColor = ContextCompat.getColor(this, R.color.hyper_divider)
    options.forEachIndexed { index, label ->
        if (index > 0) {
            root.addView(
                View(this).apply { setBackgroundColor(dividerColor) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (0.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1))
            )
        }
        val row = TextView(this).apply {
            text = label
            textSize = 15.5f
            setTextColor(textColor)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(14), dp(8), dp(14))
            setBackgroundResource(R.drawable.bg_item_ripple)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                onSelect(index)
            }
        }
        root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    val cancelBtn = createSheetPillButton(
        label = getString(R.string.action_cancel),
        backgroundRes = R.drawable.bg_btn_sheet_neutral,
        textColor = textColor,
        bold = false
    ) {
        dialog.dismiss()
    }.apply {
        textSize = 15f
    }
    root.addView(
        cancelBtn,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(43)).apply {
            topMargin = dp(14)
        }
    )

    showHyperCenterDialog(dialog)
}

/** 澎湃风底部圆角输入弹窗（带自动聚焦与输入法顶起）。 */
internal fun Activity.showHyperInputSheet(
    title: String,
    initial: String,
    hint: String? = null,
    multiLine: Boolean = false,
    positiveText: String = getString(android.R.string.ok),
    onConfirm: (String) -> Unit
) {
    val root = createSheetContainer()
    val dialog = AlertDialog.Builder(this).setView(wrapSheetScroll(root)).create()

    root.addView(
        TextView(this).apply {
            text = title
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@showHyperInputSheet, R.color.hyper_text_primary))
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        }
    )

    val editText = EditText(this).apply {
        setText(initial)
        setSelection(initial.length)
        if (!hint.isNullOrBlank()) setHint(hint)
        textSize = 15.5f
        setTextColor(ContextCompat.getColor(this@showHyperInputSheet, R.color.hyper_text_primary))
        setHintTextColor(ContextCompat.getColor(this@showHyperInputSheet, R.color.hyper_text_secondary))
        setBackgroundResource(R.drawable.bg_input_field)
        setPadding(dp(16), dp(13), dp(16), dp(13))
        if (multiLine) {
            minLines = 3
            maxLines = 6
            isVerticalScrollBarEnabled = true
            gravity = Gravity.TOP or Gravity.START
        } else {
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
        }
    }
    root.addView(editText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

    val buttonRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val cancelBtn = createSheetPillButton(
        label = getString(R.string.action_cancel),
        backgroundRes = R.drawable.bg_btn_sheet_neutral,
        textColor = ContextCompat.getColor(this, R.color.hyper_text_primary),
        bold = false
    ) {
        dialog.dismiss()
    }
    val confirmBtn = createSheetPillButton(
        label = positiveText,
        backgroundRes = R.drawable.bg_intro_btn,
        textColor = Color.WHITE,
        bold = true
    ) {
        val value = editText.text.toString().trim()
        dialog.dismiss()
        onConfirm(value)
    }
    buttonRow.addView(
        cancelBtn,
        LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) }
    )
    buttonRow.addView(
        confirmBtn,
        LinearLayout.LayoutParams(0, dp(46), 1f)
    )
    root.addView(
        buttonRow,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
        }
    )

    showHyperSheet(dialog, enableIme = true)
    editText.requestFocus()
    editText.post {
        dialog.window?.let { win ->
            WindowCompat.getInsetsController(win, editText).show(WindowInsetsCompat.Type.ime())
        }
    }
}

internal data class HyperMultiSelectItem(
    val icon: Drawable?,
    val title: String,
    val subtitle: String,
    val tag: String? = null
)

/** 澎湃风多选底部弹窗（带图标、原因标签、全选切换与底部撤销联动）。 */
internal fun Activity.showHyperMultiSelectSheet(
    title: String,
    subtitle: String? = null,
    items: List<HyperMultiSelectItem>,
    initialChecked: Boolean = true,
    confirmTextProvider: (selectedCount: Int) -> String,
    onConfirm: (selectedIndices: List<Int>) -> Unit
) {
    if (items.isEmpty()) return

    val root = createSheetContainer().apply {
        setBackgroundResource(R.drawable.bg_dialog_modern)
        clipToOutline = true
    }
    val dialog = AlertDialog.Builder(this).setView(root).create()

    val checked = BooleanArray(items.size) { initialChecked }
    val primaryColor = ContextCompat.getColor(this, R.color.hyper_text_primary)
    val secondaryColor = ContextCompat.getColor(this, R.color.hyper_text_secondary)
    val accentColor = ContextCompat.getColor(this, R.color.hyper_accent)
    val uncheckedStrokeColor = ContextCompat.getColor(this, R.color.hyper_switch_off)
    val dividerColor = ContextCompat.getColor(this, R.color.hyper_divider)
    val tagTextColor = ContextCompat.getColor(this, R.color.hyper_pill_grey_text)

    val titleRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    titleRow.addView(
        TextView(this).apply {
            text = title
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    )
    val toggleAllBtn = TextView(this).apply {
        textSize = 13.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(accentColor)
        setPadding(dp(8), dp(4), dp(2), dp(4))
        isClickable = true
        isFocusable = true
    }
    titleRow.addView(toggleAllBtn)
    root.addView(
        titleRow,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    )

    if (!subtitle.isNullOrBlank()) {
        root.addView(
            TextView(this).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        )
    }

    lateinit var confirmBtn: TextView
    fun syncControls() {
        val count = checked.count { it }
        toggleAllBtn.text = getString(
            if (count == items.size) R.string.action_deselect_all else R.string.action_select_all
        )
        confirmBtn.text = confirmTextProvider(count)
        confirmBtn.isEnabled = count > 0
        confirmBtn.alpha = if (count > 0) 1f else 0.45f
    }

    class RowHolder(
        val row: LinearLayout,
        val ivIcon: ImageView,
        val tvTitle: TextView,
        val tvTag: TextView,
        val tvSub: TextView,
        val checkBox: FrameLayout,
        val ivCheck: ImageView,
        val divider: View
    ) : RecyclerView.ViewHolder(row)

    val sheetAdapter = object : RecyclerView.Adapter<RowHolder>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val container = LinearLayout(this@showHyperMultiSelectSheet).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val content = LinearLayout(this@showHyperMultiSelectSheet).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(11), dp(6), dp(11))
                setBackgroundResource(R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
            }
            val ivIcon = ImageView(this@showHyperMultiSelectSheet).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            content.addView(
                ivIcon,
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) }
            )

            val textCol = LinearLayout(this@showHyperMultiSelectSheet).apply {
                orientation = LinearLayout.VERTICAL
            }
            val topLine = LinearLayout(this@showHyperMultiSelectSheet).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val tvTitle = TextView(this@showHyperMultiSelectSheet).apply {
                textSize = 15f
                setTextColor(primaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvTag = TextView(this@showHyperMultiSelectSheet).apply {
                textSize = 11f
                setTextColor(tagTextColor)
                setBackgroundResource(R.drawable.bg_btn_pill_neutral)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                maxLines = 1
            }
            topLine.addView(
                tvTitle,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            )
            topLine.addView(tvTag)
            textCol.addView(
                topLine,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            val tvSub = TextView(this@showHyperMultiSelectSheet).apply {
                textSize = 12f
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(
                tvSub,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            )
            content.addView(
                textCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            )

            val checkBox = FrameLayout(this@showHyperMultiSelectSheet)
            val ivCheck = ImageView(this@showHyperMultiSelectSheet).apply {
                setImageResource(R.drawable.ic_check)
            }
            checkBox.addView(
                ivCheck,
                FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER)
            )
            content.addView(checkBox, LinearLayout.LayoutParams(dp(22), dp(22)))

            val divider = View(this@showHyperMultiSelectSheet).apply {
                setBackgroundColor(dividerColor)
            }
            container.addView(
                content,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            container.addView(
                divider,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = dp(48)
                }
            )
            return RowHolder(container, ivIcon, tvTitle, tvTag, tvSub, checkBox, ivCheck, divider)
        }

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val item = items[position]
            val isChecked = checked[position]
            holder.ivIcon.setImageDrawable(item.icon)
            holder.tvTitle.text = item.title
            holder.tvSub.text = item.subtitle
            if (item.tag.isNullOrBlank()) {
                holder.tvTag.visibility = View.GONE
            } else {
                holder.tvTag.visibility = View.VISIBLE
                holder.tvTag.text = item.tag
            }

            holder.checkBox.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (isChecked) {
                    setColor(accentColor)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1) + 1, uncheckedStrokeColor)
                }
            }
            holder.ivCheck.visibility = if (isChecked) View.VISIBLE else View.INVISIBLE
            holder.divider.visibility = if (position == items.lastIndex) View.GONE else View.VISIBLE

            holder.row.getChildAt(0).setOnClickListener { v ->
                val idx = holder.bindingAdapterPosition
                if (idx == RecyclerView.NO_POSITION) return@setOnClickListener
                checked[idx] = !checked[idx]
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                notifyItemChanged(idx)
                syncControls()
            }
        }
    }

    val list = RecyclerView(this).apply {
        layoutManager = LinearLayoutManager(this@showHyperMultiSelectSheet)
        adapter = sheetAdapter
        itemAnimator = null
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
    }
    val maxListHeight = (windowManager.currentWindowMetrics.bounds.height() * 0.58f).toInt()
    val estimatedHeight = items.size * dp(60)
    val listHeight = if (estimatedHeight > maxListHeight) maxListHeight else ViewGroup.LayoutParams.WRAP_CONTENT
    root.addView(
        list,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight).apply {
            topMargin = dp(12)
        }
    )

    val buttonRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val cancelBtn = createSheetPillButton(
        label = getString(R.string.action_cancel),
        backgroundRes = R.drawable.bg_btn_sheet_neutral,
        textColor = primaryColor,
        bold = false
    ) {
        dialog.dismiss()
    }
    confirmBtn = createSheetPillButton(
        label = confirmTextProvider(items.size),
        backgroundRes = R.drawable.bg_intro_btn,
        textColor = Color.WHITE,
        bold = true
    ) {
        val selected = checked.indices.filter { checked[it] }
        if (selected.isEmpty()) return@createSheetPillButton
        dialog.dismiss()
        onConfirm(selected)
    }
    buttonRow.addView(
        cancelBtn,
        LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) }
    )
    buttonRow.addView(
        confirmBtn,
        LinearLayout.LayoutParams(0, dp(46), 1f)
    )
    root.addView(
        buttonRow,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        }
    )

    toggleAllBtn.setOnClickListener {
        val target = checked.count { it } < items.size
        checked.fill(target)
        @SuppressLint("NotifyDataSetChanged")
        sheetAdapter.notifyDataSetChanged()
        syncControls()
    }

    syncControls()
    showHyperSheet(dialog)
}
