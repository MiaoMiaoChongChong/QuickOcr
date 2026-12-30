package com.zcode.quickocr

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 悬浮层控制器：
 * 阶段一 = 冻结屏幕 + 精密标尺框选 / 全屏识别；
 * 阶段二 = 逐字选择 / 按行勾选 / 快速编辑 + 重选区域，关闭即回到原应用。
 */
object OverlayController {

    private const val TAB_CHAR = 0
    private const val TAB_LINE = 1
    private const val TAB_EDIT = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var currentRoot: View? = null
    private var screenshot: Bitmap? = null
    private var cropView: CropView? = null
    private var cropImageView: ImageView? = null
    private var lastCropNormRect: RectF? = null
    private var ocrJob: Job? = null

    /** 在入口的主线程协程中接管截图，退出时同步关闭当前会话。 */
    fun startCrop(context: Context, bitmap: Bitmap) {
        val ctx = context.applicationContext
        closeSession()
        screenshot = bitmap
        showCropInternal(ctx, bitmap, initialNormRect = null)
    }

    /** 从主界面的内存历史记录直接打开结果面板，可继续逐字选择或复制。 */
    fun openFromHistory(context: Context, lines: List<String>) {
        if (lines.isEmpty()) return
        val ctx = context.applicationContext
        closeSession()
        showResult(ctx, lines, canRecrop = false)
    }

    private fun showCropInternal(ctx: Context, bitmap: Bitmap, initialNormRect: RectF?) {
        if (bitmap.isRecycled) return
        dismissOverlayWindowOnly()

        val dp = ctx.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).roundToInt()
        val topInset = getTopSafeInset(ctx)
        val bottomInset = getBottomSafeInset(ctx)

        val root = FrameLayout(ctx).apply {
            alpha = 0f
        }
        val iv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageBitmap(bitmap)
        }
        cropImageView = iv
        root.addView(iv, FrameLayout.LayoutParams(-1, -1))

        val cv = CropView(ctx, bitmap, initialNormRect)
        cropView = cv
        root.addView(cv, FrameLayout.LayoutParams(-1, -1))

        val hint = TextView(ctx).apply {
            text = "拖动标尺框住要提取的文字"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            background = roundedWithStroke(0xCC141720.toInt(), 0x29FFFFFF, d(20).toFloat(), d(1))
            setPadding(d(14), d(7), d(14), d(7))
        }
        root.addView(hint, FrameLayout.LayoutParams(
            -2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = topInset + d(12) })

        val close = TextView(ctx).apply {
            text = "✕ 关闭"
            setTextColor(Color.WHITE)
            textSize = 14f
            background = rippleRounded(0xCC141720.toInt(), d(18).toFloat(), strokeColor = 0x29FFFFFF, strokePx = d(1))
            setPadding(d(13), d(7), d(13), d(7))
            setOnClickListener { closeSession() }
        }
        root.addView(close, FrameLayout.LayoutParams(
            -2, -2, Gravity.TOP or Gravity.END
        ).apply { topMargin = topInset + d(12); rightMargin = d(16) })

        // 识别中遮罩提示胶囊
        val loadingPill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedWithStroke(0xE6141720.toInt(), 0x33FFFFFF, d(24).toFloat(), d(1))
            setPadding(d(18), d(12), d(20), d(12))
            visibility = View.GONE
        }
        val spinner = ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(0xFF4F8CFF.toInt())
        }
        val loadingTv = TextView(ctx).apply {
            text = "正在离线识别…"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(10), 0, 0, 0)
        }
        loadingPill.addView(spinner, LinearLayout.LayoutParams(d(22), d(22)))
        loadingPill.addView(loadingTv)
        root.addView(loadingPill, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // 底部胶囊操作栏：取消 | 全屏识别 | 识别
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedWithStroke(0xE6181C24.toInt(), 0x2EFFFFFF, d(24).toFloat(), d(1))
            setPadding(d(8), d(8), d(8), d(8))
        }
        val btnCancel = bigButton(ctx, "取消", 0xFF2B3140.toInt(), small = true)
        val btnFull = bigButton(ctx, "全屏识别", 0xFF2B3140.toInt(), small = true)
        val btnOk = bigButton(ctx, "识 别", 0xFF4F8CFF.toInt(), small = true)

        fun setBusy(busy: Boolean) {
            cv.setLocked(busy)
            loadingPill.visibility = if (busy) View.VISIBLE else View.GONE
            btnCancel.isEnabled = !busy
            btnFull.isEnabled = !busy
            btnOk.isEnabled = !busy
            bar.alpha = if (busy) 0.55f else 1f
        }

        btnCancel.setOnClickListener { closeSession() }
        btnFull.setOnClickListener {
            cv.selectFullImage()
            doRecognize(ctx) { busy -> setBusy(busy) }
        }
        btnOk.setOnClickListener {
            doRecognize(ctx) { busy -> setBusy(busy) }
        }
        bar.addView(btnCancel)
        bar.addView(btnFull, marginStart(d(8)))
        bar.addView(btnOk, marginStart(d(8)))

        root.addView(bar, FrameLayout.LayoutParams(
            -2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = bottomInset + d(20) })

        addOverlay(root, bottomAligned = false, edgeBack = true, onBack = { closeSession() })
        root.animate().alpha(1f).setDuration(140L).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun marginStart(v: Int): LinearLayout.LayoutParams {
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.marginStart = v
        return lp
    }

    private fun doRecognize(ctx: Context, onBusy: (Boolean) -> Unit) {
        val cv = cropView ?: return
        val shot = screenshot
        if (shot == null || shot.isRecycled) {
            ctx.toast("截图已失效，请重新截取")
            closeSession()
            return
        }
        if (ocrJob?.isCompleted == false) return
        val norm = cv.normalizedSelection() ?: return
        lastCropNormRect = norm
        val left = (norm.left * shot.width).roundToInt().coerceIn(0, shot.width - 1)
        val top = (norm.top * shot.height).roundToInt().coerceIn(0, shot.height - 1)
        val region = Rect(
            left, top,
            (norm.right * shot.width).roundToInt().coerceIn(left + 1, shot.width),
            (norm.bottom * shot.height).roundToInt().coerceIn(top + 1, shot.height)
        )
        onBusy(true)
        ocrJob = scope.launch {
            val lines = try {
                OcrClient.recognize(ctx, shot, region)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("QOCR-Overlay", "识别失败", e)
                null
            }
            withContext(Dispatchers.Main) {
                if (screenshot !== shot || currentRoot == null) return@withContext
                if (lines.isNullOrEmpty()) {
                    ctx.toast(if (lines == null) "识别失败" else "未识别到文字，可拖动选框重试")
                    onBusy(false)
                } else {
                    OcrHistory.add(lines)
                    showResult(ctx, lines, canRecrop = true)
                }
            }
        }
    }

    private fun showResult(ctx: Context, initialLines: List<String>, canRecrop: Boolean) {
        dismissOverlayWindowOnly()
        val dp = ctx.resources.displayMetrics.density
        fun d(v: Int) = (v * dp).roundToInt()
        val screenH = ctx.resources.displayMetrics.heightPixels
        val bottomInset = getBottomSafeInset(ctx)

        var currentLines = initialLines
        var activeTab = if (Prefs.charSelectMode(ctx)) TAB_CHAR else TAB_LINE
        var withBreaks = Prefs.lineBreak(ctx)

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedTop(0xF5141720.toInt(), d(22).toFloat(), strokeColor = 0x22FFFFFF, strokePx = d(1))
            translationY = 40f * dp
            alpha = 0f
        }

        // 顶部拖拽把手条
        val handleBar = View(ctx).apply {
            background = rounded(0x44FFFFFF, d(2).toFloat())
        }
        panel.addView(handleBar, LinearLayout.LayoutParams(d(38), d(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = d(10)
        })

        // 标题行：标题 + 重选 + 关闭
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(18), d(10), d(14), d(6))
        }
        val titleTv = TextView(ctx).apply {
            text = "识别结果 · ${currentLines.size} 行"
            setTextColor(Color.WHITE)
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
        }
        header.addView(titleTv, LinearLayout.LayoutParams(0, -2, 1f))

        if (canRecrop && screenshot != null && !screenshot!!.isRecycled) {
            val btnRecrop = TextView(ctx).apply {
                text = "重选区域"
                setTextColor(0xFFD6E2FF.toInt())
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                background = rippleRounded(0xFF232838.toInt(), d(10).toFloat())
                setPadding(d(10), d(5), d(10), d(5))
                setOnClickListener {
                    val shot = screenshot
                    if (shot != null && !shot.isRecycled) {
                        showCropInternal(ctx, shot, lastCropNormRect)
                    } else {
                        ctx.toast("原截图已释放，请重新截屏")
                    }
                }
            }
            header.addView(btnRecrop, LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = d(8)
            })
        }

        val closeBtn = TextView(ctx).apply {
            text = "✕ 关闭"
            setTextColor(0xFF9EA5B5.toInt())
            textSize = 14.5f
            background = rippleRounded(Color.TRANSPARENT, d(10).toFloat())
            setPadding(d(8), d(5), d(8), d(5))
            setOnClickListener { closeSession() }
        }
        header.addView(closeBtn)
        panel.addView(header, LinearLayout.LayoutParams(-1, -2))

        // 模式分段条（逐字 | 按行 | 编辑） + 换行勾选
        val subBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16), d(2), d(16), d(6))
        }

        val modeSwitch = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(0xFF212633.toInt(), d(10).toFloat())
            setPadding(d(3), d(3), d(3), d(3))
        }
        val tabChar = TextView(ctx).apply {
            text = "逐字"
            textSize = 12.5f
            setPadding(d(11), d(5), d(11), d(5))
        }
        val tabLine = TextView(ctx).apply {
            text = "按行"
            textSize = 12.5f
            setPadding(d(11), d(5), d(11), d(5))
        }
        val tabEdit = TextView(ctx).apply {
            text = "编辑"
            textSize = 12.5f
            setPadding(d(11), d(5), d(11), d(5))
        }
        modeSwitch.addView(tabChar)
        modeSwitch.addView(tabLine)
        modeSwitch.addView(tabEdit)
        subBar.addView(modeSwitch)

        val spacer = View(ctx)
        subBar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val lineBreakCb = CheckBox(ctx).apply {
            text = "每行换行"
            setTextColor(0xFFB9C0CE.toInt())
            buttonTintList = ColorStateList.valueOf(0xFF4F8CFF.toInt())
            textSize = 12.5f
            isChecked = withBreaks
        }
        subBar.addView(lineBreakCb)
        panel.addView(subBar, LinearLayout.LayoutParams(-1, -2))

        // ---------------- 模式 0：逐字选择 ----------------
        val charGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val controlBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(14), d(2), d(14), d(6))
        }

        val hintIdle = TextView(ctx).apply {
            text = "直接划选文字，或点起点再点终点；拖动水滴可微调"
            setTextColor(0xFF8E96A4.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, d(3), 0, d(3))
        }

        val nudgeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val btnStartMinus = smallNudgeBtn(ctx, "起点 ◀")
        val btnStartPlus = smallNudgeBtn(ctx, "▶")
        val selCountTv = TextView(ctx).apply {
            setTextColor(0xFF8AB4FF.toInt())
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val btnEndMinus = smallNudgeBtn(ctx, "◀")
        val btnEndPlus = smallNudgeBtn(ctx, "▶ 终点")
        nudgeRow.addView(btnStartMinus)
        nudgeRow.addView(btnStartPlus, marginStart(d(5)))
        nudgeRow.addView(selCountTv, LinearLayout.LayoutParams(0, -2, 1f))
        nudgeRow.addView(btnEndMinus)
        nudgeRow.addView(btnEndPlus, marginStart(d(5)))

        val selPreviewTv = TextView(ctx).apply {
            setTextColor(0xFFD0D5DF.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(6), d(4), d(6), 0)
            visibility = View.GONE
        }

        controlBox.addView(hintIdle)
        controlBox.addView(nudgeRow)
        controlBox.addView(selPreviewTv)
        charGroup.addView(controlBox, LinearLayout.LayoutParams(-1, -2))

        val charScroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            background = roundedWithStroke(0xFF1B1F2A.toInt(), 0x1AFFFFFF, d(12).toFloat(), d(1))
        }
        val charView = CharSelectableTextView(ctx).apply {
            text = buildJoinedText(currentLines, withBreaks)
            attachScrollView(charScroll)
        }
        charScroll.addView(charView, FrameLayout.LayoutParams(-1, -2))
        charGroup.addView(charScroll, LinearLayout.LayoutParams(-1, (screenH * 0.38f).toInt()).apply {
            leftMargin = d(12)
            rightMargin = d(12)
            bottomMargin = d(6)
        })

        btnStartMinus.setOnClickListener { charView.nudgeStart(-1) }
        btnStartPlus.setOnClickListener { charView.nudgeStart(1) }
        btnEndMinus.setOnClickListener { charView.nudgeEnd(-1) }
        btnEndPlus.setOnClickListener { charView.nudgeEnd(1) }

        // ---------------- 模式 1：按行勾选 ----------------
        val lineGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val lineScroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = true }
        lineScroll.layoutParams = LinearLayout.LayoutParams(-1, (screenH * 0.40f).toInt())

        val lineContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(12), d(4), d(12), d(8))
        }
        val checks = mutableListOf<CheckBox>()

        fun rebuildLineRows() {
            lineContainer.removeAllViews()
            checks.clear()
            currentLines.forEachIndexed { i, lineText ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rippleRounded(0xFF1F2430.toInt(), d(10).toFloat())
                    setPadding(d(10), d(8), d(12), d(8))
                }
                val cb = CheckBox(ctx).apply {
                    isClickable = false
                    buttonTintList = ColorStateList.valueOf(0xFF4F8CFF.toInt())
                }
                val tv = TextView(ctx).apply {
                    this.text = lineText
                    setTextColor(Color.WHITE)
                    textSize = 15.5f
                    setPadding(d(8), d(2), d(4), d(2))
                }
                row.addView(cb)
                row.addView(tv, LinearLayout.LayoutParams(0, -2, 1f))
                row.setOnClickListener { cb.toggle() }
                row.setOnLongClickListener {
                    row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    copyText(ctx, lineText)
                    ctx.toast("已复制：${lineText.take(20)}${if (lineText.length > 20) "…" else ""}")
                    true
                }
                lineContainer.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = if (i > 0) d(6) else 0
                })
                checks.add(cb)
            }
        }
        lineScroll.addView(lineContainer)
        lineGroup.addView(lineScroll)

        val lineFootHint = TextView(ctx).apply {
            text = "长按任意一行可直接复制该行"
            setTextColor(0xFF7D8596.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, d(6))
        }
        lineGroup.addView(lineFootHint, LinearLayout.LayoutParams(-1, -2))

        // ---------------- 模式 2：快捷编辑纠错 ----------------
        val editGroup = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val editBox = EditText(ctx).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF6B7280.toInt())
            hint = "在此修改错别字后直接复制"
            textSize = 15.5f
            gravity = Gravity.TOP or Gravity.START
            background = roundedWithStroke(0xFF1B1F2A.toInt(), 0x264F8CFF, d(12).toFloat(), d(1))
            setPadding(d(14), d(12), d(14), d(12))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isVerticalScrollBarEnabled = true
        }
        editGroup.addView(editBox, LinearLayout.LayoutParams(-1, (screenH * 0.36f).toInt()).apply {
            leftMargin = d(12)
            rightMargin = d(12)
            bottomMargin = d(6)
        })
        val editHint = TextView(ctx).apply {
            text = "修改后的内容会自动同步到逐字与按行视图"
            setTextColor(0xFF7D8596.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, d(6))
        }
        editGroup.addView(editHint, LinearLayout.LayoutParams(-1, -2))

        // ---------------- 底部操作栏 ----------------
        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(d(12), d(6), d(12), bottomInset + d(14))
        }
        val btnAll = bigButton(ctx, "全选", 0xFF313746.toInt(), small = true)
        val btnCopy = bigButton(ctx, "复制选中", 0xFF4F8CFF.toInt(), small = true)
        val btnCopyAll = bigButton(ctx, "复制全部", 0xFF2B5B9E.toInt(), small = true)

        fun updateCharUi() {
            val totalLen = charView.text?.length ?: 0
            if (activeTab == TAB_CHAR && charView.hasSelection()) {
                val selected = charView.getSelectedText()
                hintIdle.visibility = View.GONE
                nudgeRow.visibility = View.VISIBLE
                selPreviewTv.visibility = View.VISIBLE
                selCountTv.text = "已选 ${selected.length} 字"
                val previewClean = if (selected.length <= 20) {
                    selected.replace('\n', '↵')
                } else {
                    "${selected.take(9).replace('\n', '↵')} … ${selected.takeLast(9).replace('\n', '↵')}"
                }
                selPreviewTv.text = "「$previewClean」"
                val fullSelected = totalLen > 0 && charView.selStart == 0 && charView.selEnd == totalLen
                btnAll.text = if (fullSelected) "清空" else "全选"
            } else {
                hintIdle.visibility = View.VISIBLE
                nudgeRow.visibility = View.GONE
                selPreviewTv.visibility = View.GONE
                btnAll.text = "全选"
            }
        }

        fun syncEditsBackToLines() {
            val edited = editBox.text?.toString() ?: ""
            if (edited == buildJoinedText(currentLines, withBreaks)) return
            val updated = edited.split('\n').filter { it.isNotEmpty() }
            currentLines = if (updated.isEmpty() && edited.isNotBlank()) listOf(edited) else updated
            titleTv.text = "识别结果 · ${currentLines.size} 行"
            charView.setTextPreservingSelection(buildJoinedText(currentLines, withBreaks), null)
            lineContainer.removeAllViews()
            checks.clear()
        }

        fun styleTab(tab: TextView, selected: Boolean) {
            tab.background = if (selected) rounded(0xFF4F8CFF.toInt(), d(8).toFloat()) else null
            tab.setTextColor(if (selected) Color.WHITE else 0xFF9EA5B5.toInt())
            tab.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }

        fun applyTabUi() {
            if (activeTab == TAB_LINE && checks.isEmpty()) rebuildLineRows()
            charGroup.visibility = if (activeTab == TAB_CHAR) View.VISIBLE else View.GONE
            lineGroup.visibility = if (activeTab == TAB_LINE) View.VISIBLE else View.GONE
            editGroup.visibility = if (activeTab == TAB_EDIT) View.VISIBLE else View.GONE
            lineBreakCb.visibility = if (activeTab == TAB_EDIT) View.INVISIBLE else View.VISIBLE

            styleTab(tabChar, activeTab == TAB_CHAR)
            styleTab(tabLine, activeTab == TAB_LINE)
            styleTab(tabEdit, activeTab == TAB_EDIT)

            if (activeTab == TAB_EDIT) {
                btnAll.visibility = View.GONE
                btnCopy.visibility = View.GONE
                btnCopyAll.text = "复制修改结果"
                editBox.requestFocus()
            } else {
                btnAll.visibility = View.VISIBLE
                btnCopy.visibility = View.VISIBLE
                btnCopyAll.text = "复制全部"
                hideIme(ctx, editBox)
            }
            updateCharUi()
        }

        fun switchTab(nextTab: Int) {
            if (activeTab == nextTab) return
            if (activeTab == TAB_EDIT) {
                syncEditsBackToLines()
            } else if (nextTab == TAB_EDIT) {
                editBox.setText(buildJoinedText(currentLines, withBreaks))
                editBox.setSelection(editBox.text?.length ?: 0)
            }
            activeTab = nextTab
            if (nextTab == TAB_CHAR) Prefs.setCharSelectMode(ctx, true)
            if (nextTab == TAB_LINE) Prefs.setCharSelectMode(ctx, false)
            applyTabUi()
        }

        charView.onSelectionChanged = { _, _ -> updateCharUi() }
        tabChar.setOnClickListener { switchTab(TAB_CHAR) }
        tabLine.setOnClickListener { switchTab(TAB_LINE) }
        tabEdit.setOnClickListener { switchTab(TAB_EDIT) }

        lineBreakCb.setOnCheckedChangeListener { _, checked ->
            val prev = withBreaks
            withBreaks = checked
            Prefs.setLineBreak(ctx, checked)
            val newText = buildJoinedText(currentLines, checked)
            charView.setTextPreservingSelection(newText) { off ->
                remapOffsetBetweenBreakModes(currentLines, off, prev, checked)
            }
        }

        btnAll.setOnClickListener {
            if (activeTab == TAB_CHAR) {
                val totalLen = charView.text?.length ?: 0
                if (totalLen > 0 && charView.selStart == 0 && charView.selEnd == totalLen) {
                    charView.clearSelection()
                } else {
                    charView.selectAll()
                }
            } else if (activeTab == TAB_LINE) {
                val anyUnchecked = checks.any { !it.isChecked }
                checks.forEach { it.isChecked = anyUnchecked }
            }
        }

        btnCopy.setOnClickListener {
            if (activeTab == TAB_CHAR) {
                val sel = charView.getSelectedText()
                if (sel.isEmpty()) {
                    ctx.toast("先划选文字，或点击起点与终点字符")
                } else {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    copyText(ctx, sel)
                    ctx.toast("已复制 ${sel.length} 字")
                    closeSession()
                }
            } else if (activeTab == TAB_LINE) {
                val sel = currentLines.filterIndexed { i, _ -> checks[i].isChecked }
                if (sel.isEmpty()) {
                    ctx.toast("先勾选文字，或点「全选」")
                } else {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    copyText(ctx, sel.joinToString(if (withBreaks) "\n" else ""))
                    ctx.toast("已复制 ${sel.size} 行")
                    closeSession()
                }
            }
        }

        btnCopyAll.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (activeTab == TAB_EDIT) {
                val edited = editBox.text?.toString() ?: ""
                if (edited.isEmpty()) {
                    ctx.toast("当前内容为空")
                } else {
                    copyText(ctx, edited)
                    ctx.toast("已复制 ${edited.length} 字")
                    closeSession()
                }
            } else {
                val full = buildJoinedText(currentLines, withBreaks)
                copyText(ctx, full)
                ctx.toast(if (activeTab == TAB_CHAR) "已复制全部 ${full.length} 字" else "已复制全部 ${currentLines.size} 行")
                closeSession()
            }
        }

        footer.addView(btnAll)
        footer.addView(btnCopy, marginStart(d(10)))
        footer.addView(btnCopyAll, marginStart(d(10)))

        panel.addView(charGroup, LinearLayout.LayoutParams(-1, -2))
        panel.addView(lineGroup, LinearLayout.LayoutParams(-1, -2))
        panel.addView(editGroup, LinearLayout.LayoutParams(-1, -2))
        panel.addView(footer, LinearLayout.LayoutParams(-1, -2))

        applyTabUi()
        addOverlay(panel, bottomAligned = true, edgeBack = false, onBack = { closeSession() })
        panel.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(170L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun buildJoinedText(lines: List<String>, withBreaks: Boolean): String =
        lines.joinToString(if (withBreaks) "\n" else "")

    private fun remapOffsetBetweenBreakModes(
        lines: List<String>,
        offset: Int,
        fromBreak: Boolean,
        toBreak: Boolean
    ): Int {
        if (fromBreak == toBreak || lines.isEmpty()) return offset
        var fromPos = 0
        var toPos = 0
        for (i in lines.indices) {
            val len = lines[i].length
            if (offset <= fromPos + len) {
                return toPos + (offset - fromPos)
            }
            fromPos += len
            toPos += len
            if (i < lines.lastIndex) {
                val fromSep = if (fromBreak) 1 else 0
                val toSep = if (toBreak) 1 else 0
                if (offset <= fromPos + fromSep) {
                    return toPos + (if (offset > fromPos) toSep else 0)
                }
                fromPos += fromSep
                toPos += toSep
            }
        }
        return toPos
    }

    private fun smallNudgeBtn(ctx: Context, label: String): TextView {
        val dp = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            background = rippleRounded(0xFF2B3140.toInt(), 8f * dp)
            setPadding((9f * dp).roundToInt(), (5f * dp).roundToInt(), (9f * dp).roundToInt(), (5f * dp).roundToInt())
        }
    }

    private fun addOverlay(
        content: View,
        bottomAligned: Boolean,
        edgeBack: Boolean,
        onBack: () -> Unit
    ) {
        val v: View = if (edgeBack) {
            EdgeBackFrameLayout(content.context, onBack).apply {
                addView(content, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
            }
        } else {
            BackDispatchFrameLayout(content.context, onBack).apply {
                addView(content, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ))
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            if (bottomAligned) WindowManager.LayoutParams.WRAP_CONTENT else WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        if (bottomAligned) {
            params.gravity = Gravity.BOTTOM
            @Suppress("DEPRECATION")
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        if (!Settings.canDrawOverlays(content.context)) {
            content.context.toast("请先开启悬浮窗权限")
            closeSession()
            return
        }
        try {
            v.context.getSystemService(WindowManager::class.java).addView(v, params)
        } catch (e: RuntimeException) {
            Log.e("QOCR-Overlay", "悬浮窗显示失败", e)
            content.context.toast("无法显示选区，请检查悬浮窗权限")
            closeSession()
            return
        }
        currentRoot = v
        v.isFocusableInTouchMode = true
        v.requestFocus()
        v.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
                onBack()
                true
            } else false
        }
    }

    /** 仅移除当前悬浮视图，保留 screenshot（供 Crop <-> Result 重选区域切换复用）。 */
    private fun dismissOverlayWindowOnly() {
        val v = currentRoot
        currentRoot = null
        cropView = null
        cropImageView?.setImageDrawable(null)
        cropImageView = null
        if (v != null) {
            hideIme(v.context, v)
            try {
                v.context.getSystemService(WindowManager::class.java).removeView(v)
            } catch (_: Exception) {}
        }
    }

    /** 彻底结束本次识别会话：取消后台任务、移除视图并回收全屏截图 Bitmap。 */
    fun closeSession() {
        val job = ocrJob
        job?.cancel()
        ocrJob = null
        OcrClient.close()
        dismissOverlayWindowOnly()
        val shot = screenshot
        screenshot = null
        lastCropNormRect = null
        if (shot != null) {
            // 等待后台选区复制与发送完成，避免在读取时回收原图。
            if (job == null) shot.recycle() else job.invokeOnCompletion { shot.recycle() }
        }
    }

    private fun hideIme(ctx: Context, view: View) {
        try {
            val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
    }

    /** 确保容器内任意子控件拿到焦点后，实体/手势返回键仍能可靠关闭悬浮层。 */
    private open class BackDispatchFrameLayout(
        context: Context,
        protected val onBack: () -> Unit
    ) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    /**
     * 覆盖 MIUI/HyperOS 全面屏侧滑返回：系统手势有时不把 KEYCODE_BACK 发给 overlay 窗口，
     * 这里在 dispatchTouchEvent 里识别「从左右边缘起始的水平滑动」直接关闭本层。
     */
    private class EdgeBackFrameLayout(
        context: Context,
        onBack: () -> Unit
    ) : BackDispatchFrameLayout(context, onBack) {
        private var startX = 0f
        private var startY = 0f
        private var fromEdge = false

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = ev.rawX
                    startY = ev.rawY
                    val edge = 16f * resources.displayMetrics.density
                    fromEdge = (ev.x < edge || ev.x > width - edge) &&
                        cropView?.hitsSelection(ev.x, ev.y) != true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (fromEdge) {
                        val dx = ev.rawX - startX
                        val dy = ev.rawY - startY
                        if (abs(dx) > 90f * resources.displayMetrics.density &&
                            abs(dx) > abs(dy) * 1.4f
                        ) {
                            fromEdge = false
                            onBack()
                            return true
                        }
                    }
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private fun copyText(ctx: Context, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ocr", text))
    }

    private fun Context.toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun getTopSafeInset(ctx: Context): Int {
        val wmSys = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wmSys.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
        ).top
    }

    private fun getBottomSafeInset(ctx: Context): Int {
        val wmSys = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wmSys.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.navigationBars()
        ).bottom
    }

    private fun bigButton(ctx: Context, label: String, bg: Int, small: Boolean = false): TextView {
        val dp = ctx.resources.displayMetrics.density
        val padH = ((if (small) 18f else 30f) * dp).roundToInt()
        val padV = ((if (small) 9f else 12f) * dp).roundToInt()
        return TextView(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = if (small) 14f else 16f
            setTypeface(typeface, Typeface.BOLD)
            background = rippleRounded(bg, (if (small) 14f else 16f) * dp)
            setPadding(padH, padV, padH, padV)
        }
    }

    private fun rippleRounded(
        color: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
        strokePx: Int = 0
    ): RippleDrawable {
        val content = if (strokePx > 0) {
            roundedWithStroke(color, strokeColor, radiusPx, strokePx)
        } else {
            rounded(color, radiusPx)
        }
        val mask = rounded(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), content, mask)
    }

    private fun rounded(color: Int, radiusPx: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
        }
    }

    private fun roundedWithStroke(color: Int, strokeColor: Int, radiusPx: Float, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx
            setStroke(strokePx, strokeColor)
        }
    }

    private fun roundedTop(color: Int, radiusPx: Float, strokeColor: Int = 0, strokePx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadii = floatArrayOf(
                radiusPx, radiusPx, radiusPx, radiusPx,
                0f, 0f, 0f, 0f
            )
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }
    }
}
