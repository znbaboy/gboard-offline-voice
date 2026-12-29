package app.template.patches.gboard.voice

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.builder.BuilderInstruction

/**
 * Inserts code in front of an instruction so that jumps to that instruction run it too. Plain
 * addInstructions leaves the jump labels on the old instruction, and every jump would skip the new code.
 */
internal fun MutableMethod.insertInPath(index: Int, smali: String) {
    val old = (implementation!!.instructions.elementAt(index) as BuilderInstruction).location
    addInstructions(index, smali)
    val first = (implementation!!.instructions.elementAt(index) as BuilderInstruction).location
    if (first === old) return
    val labels = old.labels.toList()
    old.labels.clear()
    first.labels.addAll(labels)
}

/** The same for code with its own jumps; those may still go straight to the old instruction. */
internal fun MutableMethod.insertInPathWithLabels(index: Int, smali: String, vararg external: ExternalLabel) {
    val old = (implementation!!.instructions.elementAt(index) as BuilderInstruction).location
    val labels = old.labels.toList()
    addInstructionsWithLabels(index, smali, *external)
    val first = (implementation!!.instructions.elementAt(index) as BuilderInstruction).location
    if (first === old) return
    old.labels.removeAll(labels.toSet())
    first.labels.addAll(labels)
}
