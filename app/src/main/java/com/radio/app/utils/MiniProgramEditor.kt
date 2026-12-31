package com.radio.app.utils

import android.app.Activity
import android.content.DialogInterface
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.radio.app.database.MiniProgram
import com.radio.app.database.RadioDatabaseHelper

/**
 * v3.2.126: 小节目编辑界面（PlayerActivity 长按菜单与管理页共用）。
 * 默认起止取当前分段；类型由入口带入（开头只显示开头时间，结尾只显示结尾时间，完整显示两端）；
 * 名称按「节目名 + 起止时间」自动生成，允许修改；时间格式 mm:ss.mmm，也可填纯毫秒。
 */
object MiniProgramEditor {

    fun show(activity: Activity, draft: MiniProgram, onSaved: (Boolean, MiniProgram) -> Unit) {
        val density = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * density).toInt()
        val gray = 0xFF888888.toInt()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(4), px(20), px(4))
        }
        fun label(text: String) {
            root.addView(TextView(activity).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(gray)
                setPadding(0, px(10), 0, px(2))
            })
        }
        fun input(value: String) = EditText(activity).apply {
            setText(value)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val anchor = if (draft.anchor in listOf("start", "end", "both")) draft.anchor else "both"
        val showStart = anchor != "end"
        val showEnd = anchor != "start"
        label("类型")
        root.addView(TextView(activity).apply {
            text = when (anchor) {
                "start" -> "小节目开头（只记起点）"
                "end" -> "小节目结尾（只记终点）"
                else -> "完整小节目（首尾都记）"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        })
        label("名称（留空按「节目名 + 起止时间」自动生成）")
        val etName = input(draft.name.ifBlank {
            MiniProgramFormat.autoName(baseOf(draft), anchor, draft.startMs, draft.endMs ?: draft.startMs)
        })
        root.addView(etName)
        var etStart: EditText? = null
        var etEnd: EditText? = null
        if (showStart) {
            label("开始时间")
            etStart = input(MiniProgramFormat.formatMs(draft.startMs))
            root.addView(etStart)
        }
        if (showEnd) {
            label("结束时间")
            etEnd = input(MiniProgramFormat.formatMs(draft.endMs ?: draft.startMs))
            root.addView(etEnd)
        }
        root.addView(TextView(activity).apply {
            text = "时间格式 mm:ss.mmm（分:秒.毫秒），例如 12:34.567；也可直接填毫秒数。\n" +
                "只填 mm:ss 时按整秒算，保存后精确到毫秒。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(gray)
            setPadding(0, px(8), 0, 0)
        })

        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (draft.id > 0) "编辑小节目" else "新建小节目")
            .setView(root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val start = etStart?.let { MiniProgramFormat.parseMs(it.text.toString()) } ?: draft.startMs
                val end = etEnd?.let { MiniProgramFormat.parseMs(it.text.toString()) } ?: draft.endMs
                if (showStart && (start == null || start < 0)) {
                    Toast.makeText(activity, "开始时间格式不对，示例 12:34.567", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (showEnd && (end == null || end!! < 0)) {
                    Toast.makeText(activity, "结束时间格式不对，示例 12:34.567", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val s = start ?: 0L
                val e = if (showEnd) end else null
                if (anchor == "both" && e != null && e <= s) {
                    Toast.makeText(activity, "结束时间必须晚于开始时间", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val base = baseOf(draft)
                val name = etName.text.toString().trim().ifBlank {
                    MiniProgramFormat.autoName(base, anchor, s, e ?: s)
                }
                val program = draft.copy(
                    anchor = anchor,
                    startMs = s,
                    endMs = if (anchor == "start") null else e,
                    name = name,
                    updatedAt = System.currentTimeMillis()
                )
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
                Thread {
                    val db = RadioDatabaseHelper.getInstance(activity)
                    val ok = if (program.id > 0) db.updateMiniProgram(program)
                    else db.insertMiniProgram(program) > 0
                    val saved = if (ok && program.id <= 0) program.copy(id = 0) else program
                    activity.runOnUiThread {
                        if (ok) {
                            Toast.makeText(activity, "已保存：$name", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            onSaved(true, saved)
                        } else {
                            dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = true
                            Toast.makeText(activity, "保存失败", Toast.LENGTH_SHORT).show()
                            onSaved(false, saved)
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    private fun baseOf(p: MiniProgram): String = when {
        p.programKey.isNotBlank() -> p.programKey.substringBefore("@")
        p.name.isNotBlank() -> p.name.substringBefore(" 开头").substringBefore(" 结尾").substringBefore(" ")
        else -> p.episodeId
    }
}
