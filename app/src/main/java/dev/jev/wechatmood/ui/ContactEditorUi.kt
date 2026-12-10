package dev.jev.wechatmood.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import dev.jev.wechatmood.hook.AppDialog
import dev.jev.wechatmood.memory.FactEdit
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray

/** Platform widgets work with both the settings activity's theme and the host's resources. */
internal class ContactEditorUi(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val store: suspend (String, Bundle) -> Bundle?,
    private val onSaved: () -> Unit = {},
) {
    private var dialog: Editor? = null
    private var reading: Job? = null

    fun show(track: LearningTrack, title: String, button: TextView? = null) {
        val label = if (track == LearningTrack.STYLE) "口吻" else "档案"
        reading = scope.readContactEditor(track, transport = {
            store("memory_edit_get", Bundle().apply { putString("track", track.name) })?.let { data ->
                ContactReadReply(data.getBoolean("enabled", true),
                    data.getString(if (track == LearningTrack.STYLE) "style" else "facts"))
            }
        }, ownsDrawer = current, setEnabled = { enabled ->
            button?.isEnabled = enabled
            if (!enabled) {
                button?.text = "查看"
                button?.contentDescription = "查看${label}"
            }
        }) { result ->
            when (result) {
                is ContactRead.Style -> style(Editor(title).also { dialog = it }, result.text)
                is ContactRead.Profile -> profile(Editor(title).also { dialog = it }, result.facts)
                ContactRead.Problem.DISABLED -> toast("请先打开「口吻与档案」总开关")
                ContactRead.Problem.CONNECTION, ContactRead.Problem.FORMAT -> {
                    val message = if (result == ContactRead.Problem.FORMAT) "${label}数据格式错误" else "${label}暂时不可读，设置服务连接失败"
                    button?.text = "重试"
                    button?.contentDescription = "${message}，点按重试"
                    toast("${message}，请点「${button?.text ?: "查看"}」重试")
                }
            }
        }
    }

    fun dismiss() { reading?.cancel(); dialog?.dismiss() }

    private suspend fun request(method: String, args: Bundle) = store(method, args) ?: error("设置服务暂时不可用")

    private fun style(editor: Editor, original: String) {
        val input = editor.input(original, MemoryStorage.STYLE_MAX_CHARS, "我的口吻").apply {
            minLines = 4
            maxLines = 8
        }
        val count = TextView(editor.context).apply {
            gravity = Gravity.END
            editor.style?.bodyText(this, secondary = true)
        }
        fun countChars() { count.text = "${input.length()} / ${MemoryStorage.STYLE_MAX_CHARS} 字" }
        countChars()
        input.doAfterTextChanged { countChars() }
        editor.body.addView(input)
        editor.body.addView(count)
        fun dirty() = input.text.toString() != original
        editor.open("保存", ::dirty) {
            if (!dirty()) { editor.dismiss(); return@open }
            val text = input.text.toString()
            editor.confirm("保存口吻", SAVE_MESSAGE, "保存") {
                editor.write({
                    val result = request("memory_style_save", Bundle().apply {
                        putString("expected", original)
                        putString("text", text)
                    })
                    requireNotNull(result.getString("style")) { "未收到保存结果" }
                }) { saved ->
                    toast("口吻已保存，共 ${saved.length} 字")
                    editor.dismiss()
                }
            }
        }
    }

    private class FactRow(var fact: MemoryFact, val input: EditText, val view: LinearLayout) {
        fun changed() = input.text.toString() != fact.text
    }

    private fun profile(editor: Editor, facts: List<MemoryFact>) {
        val rows = mutableListOf<FactRow>()
        val empty = TextView(editor.context).apply {
            text = "还没有整理出档案。"
            editor.style?.bodyText(this, secondary = true)
        }
        editor.body.addView(empty)
        fun updateCount() {
            empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            editor.setTitle("${editor.heading}（${rows.size} 条）")
        }
        fun commit(edits: List<FactEdit>) {
            editor.write({
                val args = Bundle().apply { putString("edits", JSONArray(edits.map { it.json() }).toString()) }
                check(request("memory_facts_save", args).getBoolean("saved")) { "未收到保存结果" }
            }) {
                for (edit in edits) {
                    val row = rows.first { it.fact.key == edit.expected.key }
                    val value = edit.replacement
                    if (value == null) {
                        editor.body.removeView(row.view)
                        rows.remove(row)
                    } else {
                        row.fact = value
                        row.input.setText(value.text)
                    }
                }
                updateCount()
                toast(if (edits.singleOrNull()?.text == null && edits.size == 1) "已删除这条档案" else "已保存 ${edits.size} 条档案")
            }
        }
        fun save(changed: List<FactRow>) {
            val invalid = changed.firstOrNull { it.input.text.toString().trim().length !in 1..FactEdit.MAX_CHARS }
            if (invalid != null) {
                invalid.input.requestFocus()
                invalid.input.error = "请输入 1～${FactEdit.MAX_CHARS} 字，移除条目请点「删除」"
                return
            }
            val edits = changed.map { FactEdit(it.fact, it.input.text.toString()) }
            editor.confirm("保存 ${edits.size} 条档案", SAVE_MESSAGE, "保存") { commit(edits) }
        }
        for (fact in facts.sortedWith(compareByDescending<MemoryFact> { it.time }.thenByDescending { it.messageId })) {
            val view = LinearLayout(editor.context).apply { orientation = LinearLayout.VERTICAL }
            val topic = if (fact.speaker.startsWith("群成员 · ")) "${fact.topic}（${fact.speaker}）" else fact.topic
            view.addView(TextView(editor.context).apply { text = topic; editor.style?.bodyText(this) })
            val input = editor.input(fact.text, FactEdit.MAX_CHARS, topic)
            view.addView(input)
            val row = FactRow(fact, input, view)
            rows.add(row)
            val actions = LinearLayout(editor.context).apply { gravity = Gravity.END }
            actions.addView(editor.button("删除", destructive = true) {
                editor.confirm("删除这条档案？", "$topic：${row.fact.text}", "删除", destructive = true) {
                    commit(listOf(FactEdit(row.fact, null)))
                }
            })
            actions.addView(editor.button("保存") { if (row.changed()) save(listOf(row)) })
            view.addView(actions)
            editor.body.addView(view)
        }
        updateCount()
        editor.open("保存全部", { rows.any { it.changed() } }) {
            val changed = rows.filter { it.changed() }
            if (changed.isEmpty()) editor.dismiss() else save(changed)
        }
    }

    private inner class Editor(val heading: String, val style: AppDialog? = AppDialog.forHost(activity)) :
        AlertDialog(activity, style?.platformTheme ?: 0) {
        private val header = style?.title(heading)
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (style == null) {
                val pad = (20 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad / 2, pad, 0)
            } else style.spaceItems(this)
            isFocusableInTouchMode = true
        }
        private var dirty: () -> Boolean = { false }
        private var confirmation: AlertDialog? = null
        private var writing = false

        init {
            setTitle(heading)
            header?.let(::setCustomTitle)
            val scroll = ScrollView(context).apply { addView(body) }
            setView(style?.content(scroll) ?: scroll)
            setOnDismissListener { confirmation?.dismiss() }
        }

        override fun setTitle(title: CharSequence?) {
            super.setTitle(title)
            header?.text = title
        }

        fun input(original: String, max: Int, label: String) = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            gravity = Gravity.TOP or Gravity.START
            textSize = 14f
            contentDescription = label
            isSaveEnabled = false
            setText(original)
            filters = arrayOf(InputFilter.LengthFilter(max))
            style?.input(this)
        }

        fun button(label: String, destructive: Boolean = false, action: () -> Unit) =
            Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                style?.button(this, destructive)
                setOnClickListener { action() }
            }

        fun open(action: String, hasChanges: () -> Boolean, save: () -> Unit) {
            dirty = hasChanges
            setButton(BUTTON_POSITIVE, action, null as DialogInterface.OnClickListener?)
            setButton(BUTTON_NEGATIVE, "关闭", null as DialogInterface.OnClickListener?)
            setCanceledOnTouchOutside(true)
            style?.decorate(this)
            show()
            getButton(BUTTON_POSITIVE).setOnClickListener { save() }
            getButton(BUTTON_NEGATIVE).setOnClickListener { cancel() }
        }

        // Android routes both Back and touches outside a cancelable dialog through cancel().
        override fun cancel() {
            if (writing) return
            if (!dirty()) dismiss()
            else confirm("放弃本次修改？", null, "放弃", destructive = true) { dismiss() }
        }

        fun confirm(title: String, message: String?, action: String, destructive: Boolean = false, confirmed: () -> Unit) {
            if (writing || confirmation?.isShowing == true || !current()) return
            confirmation = AppDialog.builder(context, destructive).setTitle(title).setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton(action) { _, _ -> if (isShowing && current()) confirmed() }.show()
        }

        private fun enable(view: View, enabled: Boolean) {
            if (view is ViewGroup) for (i in 0 until view.childCount) enable(view.getChildAt(i), enabled)
            else if (view is EditText || view is Button) view.isEnabled = enabled
        }

        fun <T> write(operation: suspend () -> T, success: (T) -> Unit) {
            if (writing) return
            writing = true
            enable(body, false)
            getButton(BUTTON_POSITIVE).isEnabled = false
            getButton(BUTTON_NEGATIVE).isEnabled = false
            scope.launch {
                try {
                    val result = operation()
                    if (isShowing && current()) { success(result); onSaved() }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (isShowing) toast("保存失败：${e.message ?: "写入本地存储失败"}") }
                finally {
                    writing = false
                    if (isShowing) {
                        enable(body, true)
                        getButton(BUTTON_POSITIVE).isEnabled = true
                        getButton(BUTTON_NEGATIVE).isEnabled = true
                    }
                }
            }
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    private companion object {
        const val SAVE_MESSAGE = "保存后立即生效，并会用于后续生成的回复。确定保存吗？"
    }
}
