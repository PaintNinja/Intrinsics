package ga.ozli.intrinsics.compilerplugin;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.util.IdentityHashMap;

/// Stack frames for one method body, computed once per rewrite pass.
record MethodBytecodeAnalysis(Frame<SourceValue>[] frames,
                              IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> framesByInstruction,
                              IdentityHashMap<AbstractInsnNode, Integer> instructionOrder) {

    static MethodBytecodeAnalysis analyze(String ownerInternalName, MethodNode methodNode) throws AnalyzerException {
        Frame<SourceValue>[] frames = new Analyzer<>(new BytecodeProvenance.Interpreter()).analyze(ownerInternalName, methodNode);
        return new MethodBytecodeAnalysis(frames, indexFrames(methodNode, frames), indexInstructionOrder(methodNode));
    }

    @Nullable Frame<SourceValue> frameAt(AbstractInsnNode instruction, MethodNode methodNode) {
        int index = methodNode.instructions.indexOf(instruction);
        if (index < 0)
            return null;
        return frames[index];
    }

    private static IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> indexFrames(MethodNode methodNode, Frame<SourceValue>[] frames) {
        var framesByInstruction = new IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>>();
        for (var instruction : methodNode.instructions.toArray()) {
            int index = methodNode.instructions.indexOf(instruction);
            if (index < 0)
                continue;
            framesByInstruction.put(instruction, frames[index]);
        }
        return framesByInstruction;
    }

    private static IdentityHashMap<AbstractInsnNode, Integer> indexInstructionOrder(MethodNode methodNode) {
        var instructionOrder = new IdentityHashMap<AbstractInsnNode, Integer>();
        int index = 0;
        for (var instruction : methodNode.instructions.toArray())
            instructionOrder.put(instruction, index++);
        return instructionOrder;
    }
}
