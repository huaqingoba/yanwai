package dev.jev.wechatmood.hook

import dev.jev.wechatmood.support.replyDrawerSources
import org.junit.Assert.*
import org.junit.Test

/** Host widget contracts complement file-backed editor state and actual HTTP payload tests. */
class ReplyInstructionWiringTest {
    private fun host() = replyDrawerSources()

    @Test fun instructionButtonsShareRoleActionStyleAndFollowTheEditorOnTheRight() {
        val source = host()
        val style = source.substringAfter("fun styleEditorAction(").substringBefore("val instructionDraft")
        assertTrue(style.contains("textSize = 13f"))
        assertTrue(style.contains("setPadding(dp(4), dp(6), dp(4), dp(6))"))
        val actions = source.substringAfter("val instructionActions =").substringBefore("val generateButton =")
        assertTrue(actions.contains("gravity = Gravity.END or Gravity.CENTER_VERTICAL"))
        assertTrue(actions.contains("listOf(saveInstructionButton, clearInstructionButton)"))
        assertTrue(actions.contains("styleEditorAction(button)"))
        assertTrue(source.indexOf("instructionEditor.addView(instruction,") < source.indexOf("instructionEditor.addView(instructionActions,"))
        val generationActions = source.substringAfter("val generationActions =").substringBefore("results.addView(generationActions")
        assertTrue(generationActions.contains("listOf(saveIdentityButton, generateButton, topicButton)"))
        assertTrue(generationActions.contains("styleEditorAction(button)"))
        assertTrue(source.contains("val saveInstructionButton = action(\"保存\")"))
        assertTrue(source.contains("val clearInstructionButton = action(\"清空\")"))
        assertTrue(source.contains("instructionEditor.visibility = if (instructionExpanded) View.VISIBLE else View.GONE"))
    }

    @Test fun panelLoadsSavedTextConfirmsClearAndKeepsGenerationBoundToLiveEditor() {
        val source = host()
        assertTrue(source.contains("ReplyInstructionDraft(owner.account, selectedTalker,"))
        assertTrue(source.contains("read = { prefs.getString(it, null) }"))
        assertTrue(source.contains("if (value == null) edit.remove(key) else edit.putString(key, value)"))
        assertTrue(source.contains("edit.commit()"))
        assertTrue(source.contains("setText(instructionDraft.text)"))
        assertFalse(source.contains("setText(remembered?.direction"))
        assertTrue(source.contains("saveInstructionButton.isEnabled = !generating && instructionDraft.hasChanges"))
        assertTrue(source.contains("instructionDraft.text = s?.toString().orEmpty()"))
        val clear = source.substringAfter("clearInstructionButton.setOnClickListener").substringBefore("identityBackground.doAfterTextChanged")
        assertTrue(clear.contains("if (instructionDraft.hasContent)"))
        assertTrue(clear.contains(".setTitle(\"清空本次补充？\")"))
        assertTrue(clear.contains(".setNegativeButton(\"取消\", null)"))
        assertTrue(clear.contains(".setPositiveButton(\"清空\") { _, _ -> persistInstruction(clear = true) }"))
        val persistence = source.substringAfter("fun ReplyDrawerView.persistInstruction(").substringBefore("saveInstructionButton.setOnClickListener")
        assertTrue(persistence.contains("check(verifyAccount())"))
        assertTrue(persistence.contains("withContext(Dispatchers.IO)"))
        assertTrue(persistence.contains("if (clear) instructionDraft.clear() else instructionDraft.save()"))
        assertTrue(persistence.contains("toast(if (clear) \"已清空\" else \"本次补充已保存\")"))
        assertTrue(persistence.contains("e.message ?: \"请重试\""))
        assertTrue(source.contains("instructionClearDialog?.dismiss()"))

        val generation = source.substringAfter("fun ReplyDrawerView.generate(direction:").substringBefore("stale.setOnClickListener")
        assertTrue(generation.contains("val notes = instruction.text.toString()"))
        assertTrue(generation.contains("generate(instruction.text.toString().ifBlank"))
        assertTrue(generation.contains("client.findTopics(config, styled, baselineDraft, notes,"))
        assertFalse(generation.contains("instructionDraft.save()") || generation.contains("instructionDraft.hasChanges"))
    }
}
