package com.aicode.feature.loghunter.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.aicode.R

/** 纯代码搭建设置界面的通用控件（保证纯中文、风格统一）。 */

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

/** 用 FileProvider 分享文件 */
fun shareFile(ctx: Context, file: java.io.File, mime: String = "text/plain") {
    try {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            ctx, com.aicode.feature.loghunter.common.Const.FILE_AUTHORITY, file
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(
            android.content.Intent.createChooser(intent, "分享日志").apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    } catch (t: Throwable) {
        android.widget.Toast.makeText(ctx, "分享失败：${t.message}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

fun copyToClipboard(ctx: Context, text: String, tip: String = "已复制") {
    try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("日志猎手", text))
        android.widget.Toast.makeText(ctx, "$tip（${text.length} 字符）", android.widget.Toast.LENGTH_SHORT).show()
    } catch (t: Throwable) {
        android.widget.Toast.makeText(ctx, "复制失败：${t.message}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

fun Context.colorAttr(attr: Int): Int {
    val tv = TypedValue()
    theme.resolveAttribute(attr, tv, true)
    return tv.data
}

fun sectionTitle(ctx: Context, text: String): TextView = TextView(ctx).apply {
    this.text = text
    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
    setPadding(0, ctx.dp(6f), 0, ctx.dp(2f))
}

fun sectionHint(ctx: Context, text: String): TextView = TextView(ctx).apply {
    this.text = text
    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
    setPadding(0, 0, 0, ctx.dp(6f))
}

fun sectionCard(ctx: Context, title: String, vararg children: View): MaterialCardView {
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(16f), ctx.dp(14f), ctx.dp(16f), ctx.dp(10f))
    }
    box.addView(sectionTitle(ctx, title))
    children.forEach { box.addView(it) }
    return MaterialCardView(ctx).apply {
        setCardBackgroundColor(ctx.colorAttr(com.google.android.material.R.attr.colorSurface))
        radius = ctx.dp(14f).toFloat()
        cardElevation = ctx.dp(1f).toFloat()
        addView(box, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ctx.dp(10f) }
    }
}

fun switchRow(
    ctx: Context, title: String, summary: String = "", checked: Boolean,
    onChange: (Boolean) -> Unit
): View {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, ctx.dp(4f), 0, ctx.dp(4f))
    }
    val texts = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val t = TextView(ctx).apply {
        text = title
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
    }
    texts.addView(t)
    if (summary.isNotEmpty()) {
        texts.addView(TextView(ctx).apply {
            text = summary
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        })
    }
    row.addView(texts)
    val sw = MaterialSwitch(ctx).apply {
        isChecked = checked
        setOnCheckedChangeListener { _, v -> onChange(v) }
    }
    row.addView(sw)
    return row
}

fun editRow(
    ctx: Context, title: String, value: String, hint: String = "",
    multiline: Boolean = false, onChange: (String) -> Unit
): View {
    val layout = TextInputLayout(ctx).apply {
        setHint(title)
        isHintEnabled = true
        isHintAnimationEnabled = true
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ctx.dp(6f) }
    }
    val edit = TextInputEditText(ctx).apply {
        setText(value)
        textSize = 14f
        if (multiline) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            gravity = Gravity.TOP
        } else {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (hint.isNotEmpty()) {
            // 通过 hint 无法同时保留标题，改用 textSize 提示
        }
    }
    edit.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) { onChange(s?.toString() ?: "") }
    })
    layout.addView(edit)
    return layout
}

fun clickRow(ctx: Context, title: String, summary: String, onClick: () -> Unit): View {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(8f), 0, ctx.dp(8f))
        isClickable = true
        isFocusable = true
        val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        try {
            background = ta.getDrawable(0)
        } finally {
            ta.recycle()
        }
        setOnClickListener { onClick() }
    }
    row.addView(TextView(ctx).apply {
        text = title
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
    })
    row.addView(TextView(ctx).apply {
        text = summary
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
    })
    return row
}

fun buttonsRow(ctx: Context, vararg buttons: Pair<String, () -> Unit>): View {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, ctx.dp(6f), 0, ctx.dp(4f))
    }
    buttons.forEach { (text, cb) ->
        val b = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            textSize = 13f
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ctx.dp(4f)
                marginStart = ctx.dp(4f)
            }
            setOnClickListener { cb() }
        }
        row.addView(b)
    }
    return row
}

fun sliderRow(
    ctx: Context, title: String, from: Float, to: Float, value: Float, step: Float = 1f,
    format: (Float) -> String = { it.toInt().toString() }, onChange: (Float) -> Unit
): View {
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(4f), 0, ctx.dp(4f))
    }
    val label = TextView(ctx).apply {
        text = "$title：${format(value)}"
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
    }
    box.addView(label)
    val slider = Slider(ctx).apply {
        valueFrom = from
        valueTo = to
        stepSize = step
        this.value = value.coerceIn(from, to)
        addOnChangeListener { _, v, _ ->
            label.text = "$title：${format(v)}"
            onChange(v)
        }
    }
    box.addView(slider)
    return box
}

fun spinnerRow(ctx: Context, title: String, items: List<String>, selected: String, onChange: (String) -> Unit): View {
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(4f), 0, ctx.dp(4f))
    }
    box.addView(TextView(ctx).apply {
        text = title
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
    })
    val group = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    val buttons = ArrayList<MaterialButton>()
    items.forEach { item ->
        val b = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = item
            textSize = 12f
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(ctx.dp(8f), 0, ctx.dp(8f), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = ctx.dp(4f) }
            setOnClickListener {
                buttons.forEach { it.isChecked = false }
                isChecked = true
                onChange(item)
            }
        }
        b.isChecked = item == selected
        buttons.add(b)
        group.addView(b)
    }
    val scroll = android.widget.HorizontalScrollView(ctx).apply { addView(group) }
    box.addView(scroll)
    return box
}
