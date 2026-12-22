package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.Opcodes

class ReplyDrawerInitializationTest {
    @Test fun momentsOptionsInitializeOnceAfterEveryHomeAndMoreControl() {
        val type = ClassNode()
        val resource = "dev/jev/wechatmood/hook/ReplyDrawerView.class"
        ClassReader(requireNotNull(javaClass.classLoader!!.getResourceAsStream(resource)))
            .accept(type, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val dependencies = setOf("momentsTargetPicker", "momentsLengthPicker", "toneChipButtons",
            "moreToneChipButtons", "moreMomentsLengthPicker", "moreMomentsDensityButton", "momentsDensityButton")
        val methodsUsingControls = setOf("updateMomentsOptions", "setMomentsControlsEnabled",
            "setMomentsTone", "setMomentsLength", "setMomentsComment", "setMomentsScope", "setMomentsDensity")
        var initializations = 0
        type.methods.filter { it.name == "<init>" }.forEach { constructor ->
            val assigned = mutableSetOf<String>()
            constructor.instructions.forEach { instruction ->
                if (instruction is FieldInsnNode && instruction.owner == type.name && instruction.opcode == Opcodes.PUTFIELD)
                    assigned += instruction.name
                if (instruction is MethodInsnNode && instruction.owner == type.name && instruction.name in methodsUsingControls) {
                    assertTrue("${instruction.name} called before controls were initialized: ${dependencies - assigned}",
                        assigned.containsAll(dependencies))
                    if (instruction.name == "updateMomentsOptions") initializations++
                }
            }
        }
        assertEquals("Construction must initialize Moments option labels exactly once", 1, initializations)
    }
}
