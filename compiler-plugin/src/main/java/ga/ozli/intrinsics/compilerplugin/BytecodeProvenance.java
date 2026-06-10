package ga.ozli.intrinsics.compilerplugin;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/// {@link SourceInterpreter} that tracks direct producer instructions for stack values.
final class BytecodeProvenance {
    private BytecodeProvenance() {}

    static final class Interpreter extends SourceInterpreter {
        Interpreter() {
            super(Opcodes.ASM9);
        }

        @Override
        public SourceValue newOperation(AbstractInsnNode instruction) {
            return withInputs(super.newOperation(instruction), Set.of(instruction));
        }

        @Override
        public SourceValue copyOperation(AbstractInsnNode instruction, SourceValue value) {
            return withInputs(super.copyOperation(instruction, value), Set.of(instruction), value);
        }

        @Override
        public SourceValue unaryOperation(AbstractInsnNode instruction, SourceValue value) {
            return withInputs(super.unaryOperation(instruction, value), Set.of(instruction), value);
        }

        @Override
        public SourceValue binaryOperation(AbstractInsnNode instruction, SourceValue value1, SourceValue value2) {
            return withInputs(super.binaryOperation(instruction, value1, value2), Set.of(instruction), value1, value2);
        }

        @Override
        public SourceValue ternaryOperation(AbstractInsnNode instruction, SourceValue value1, SourceValue value2, SourceValue value3) {
            return withInputs(super.ternaryOperation(instruction, value1, value2, value3), Set.of(instruction), value1, value2, value3);
        }

        @Override
        public SourceValue naryOperation(AbstractInsnNode instruction, List<? extends SourceValue> values) {
            return withInputs(super.naryOperation(instruction, values), Set.of(instruction), values.toArray(SourceValue[]::new));
        }

        @Override
        public SourceValue merge(SourceValue value1, SourceValue value2) {
            if (value1.equals(value2))
                return value1;
            var instructions = Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
            instructions.addAll(value1.insns);
            instructions.addAll(value2.insns);
            var directProducers = Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
            directProducers.addAll(directProducers(value1));
            directProducers.addAll(directProducers(value2));
            return new Value(Math.min(value1.getSize(), value2.getSize()), instructions, directProducers);
        }

        private static SourceValue withInputs(SourceValue result, Set<AbstractInsnNode> directProducers, SourceValue... inputs) {
            var instructions = Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
            if (result.insns != null)
                instructions.addAll(result.insns);
            for (var input : inputs) {
                if (input.insns != null)
                    instructions.addAll(input.insns);
            }
            return new Value(result.getSize(), instructions, directProducers);
        }
    }

    private static final class Value extends SourceValue {
        private final Set<AbstractInsnNode> directProducers;

        private Value(int size, Set<AbstractInsnNode> sources, Set<AbstractInsnNode> directProducers) {
            this.directProducers = directProducers;
            super(size, sources);
        }
    }

    static Set<AbstractInsnNode> directProducers(SourceValue value) {
        if (value instanceof Value provenanceValue)
            return provenanceValue.directProducers;
        return value.insns == null ? Set.of() : value.insns;
    }
}
