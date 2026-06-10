package ga.ozli.intrinsics.compilerplugin;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.lang.constant.ConstantDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DynamicConstantDesc;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Set;

/// Applies recorded `LdcPlan`s to ASM method bodies.
///
/// Each intrinsic call is lowered by discarding the runtime-built `ConstantDesc`
/// object and replacing it with an `ldc` of the constant it describes.
final class IntrinsicsBytecodeRewriter {
    private static final String INTRINSICS_INTERNAL_NAME = "ga/ozli/intrinsics/api/Intrinsics";

    private IntrinsicsBytecodeRewriter() {}

    static MethodVisitor rewritingVisitor(MethodVisitor downstream, String ownerInternalName, int access, String name, String descriptor, String signature, String[] exceptions, List<LdcPlan> plans) {
        return new MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions) {
            @Override
            public void visitEnd() {
                super.visitEnd();
                rewrite(this, ownerInternalName, plans);
                accept(downstream);
            }
        };
    }

    private static void rewrite(MethodNode methodNode, String ownerInternalName, List<LdcPlan> plans) {
        Deque<LdcPlan> ldcPlans = new ArrayDeque<>();
        Deque<LdcPlan.InvokeDynamic> invokeDynamicPlans = new ArrayDeque<>();
        for (var plan : plans) {
            if (plan instanceof LdcPlan.InvokeDynamic invokeDynamic)
                invokeDynamicPlans.add(invokeDynamic);
            else
                ldcPlans.add(plan);
        }

        for (var instruction : methodNode.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode intrinsicCall) || !isIntrinsicCall(intrinsicCall))
                continue;
            if (methodNode.instructions.indexOf(intrinsicCall) < 0)
                continue;

            LdcPlan plan = isIntrinsicsInvokeDynamic(intrinsicCall)
                    ? invokeDynamicPlans.pollFirst()
                    : ldcPlans.pollFirst();
            if (plan == null)
                continue;

            MethodBytecodeAnalysis analysis;
            try {
                analysis = MethodBytecodeAnalysis.analyze(ownerInternalName, methodNode);
            } catch (AnalyzerException exception) {
                final class BytecodeRewriteException extends IllegalStateException {
                    /// Raised when bytecode rewriting cannot complete (e.g. ASM stack analysis failure).
                    private BytecodeRewriteException(String message, Throwable cause) {
                        super(message, cause);
                    }
                }

                throw new BytecodeRewriteException("Failed to analyze bytecode while rewriting intrinsics in " + ownerInternalName, exception);
            }
            replaceIntrinsicCall(methodNode, analysis, intrinsicCall, plan);
        }
    }

    private static void replaceIntrinsicCall(MethodNode methodNode, MethodBytecodeAnalysis analysis, MethodInsnNode ldcCall, LdcPlan plan) {
        switch (plan) {
            case LdcPlan.PassThroughArgument _ -> methodNode.instructions.remove(ldcCall);
            case LdcPlan.InvokeDynamic invokeDynamic -> replaceInvokeDynamicCall(methodNode, analysis, ldcCall, invokeDynamic);
            case LdcPlan.EmitConstant emitConstant -> {
                ConstantDesc emittedConstant = emitConstant.constantForBytecode();
                if (!removeConsumedProducerBytecode(methodNode, analysis, ldcCall))
                    methodNode.instructions.insertBefore(ldcCall, new InsnNode(Opcodes.POP));
                var replacement = new LdcInsnNode(AsmConstantUtils.toAsmConstant(emittedConstant));
                methodNode.instructions.set(ldcCall, replacement);
                var primitiveAdapter = emitConstant.primitiveAdapter();
                if (emitConstant.requiresPrimitiveCleanup() && primitiveAdapter != null)
                    removePrimitiveRequestAdaptation(methodNode, replacement, emitConstant.constant(), primitiveAdapter);
                else
                    foldReferenceCheckcastIntoConstant(methodNode, replacement, emittedConstant);
            }
        }
    }

    private static void removePrimitiveRequestAdaptation(MethodNode methodNode, AbstractInsnNode constantInstruction, ConstantDesc primitiveConstant, LdcPlan.PrimitiveAdapter primitiveAdapter) {
        var checkcast = nextRealInstruction(constantInstruction);
        if (!(checkcast instanceof TypeInsnNode typeInsnNode)
                || typeInsnNode.getOpcode() != Opcodes.CHECKCAST
                || !typeInsnNode.desc.equals(primitiveAdapter.wrapperInternalName()))
            return;

        var unbox = nextRealInstruction(checkcast);
        if (!(unbox instanceof MethodInsnNode unboxCall)
                || unboxCall.getOpcode() != Opcodes.INVOKEVIRTUAL
                || !unboxCall.owner.equals(primitiveAdapter.wrapperInternalName())
                || !unboxCall.name.equals(primitiveAdapter.unboxMethodName())
                || !unboxCall.desc.equals("()" + primitiveAdapter.primitiveDescriptor()))
            return;

        var rebox = nextRealInstruction(unbox);
        if (rebox instanceof MethodInsnNode reboxCall && matchesBoxingCall(reboxCall, primitiveAdapter)) {
            var boxedConstant = AsmConstantUtils.adaptConstant(
                    primitiveConstant,
                    primitiveAdapter.primitiveClassDesc(),
                    primitiveAdapter.wrapperClassDesc()
            );
            methodNode.instructions.set(constantInstruction, new LdcInsnNode(AsmConstantUtils.toAsmConstant(boxedConstant)));
            methodNode.instructions.remove(checkcast);
            methodNode.instructions.remove(unbox);
            methodNode.instructions.remove(reboxCall);
            return;
        }

        methodNode.instructions.remove(checkcast);
        methodNode.instructions.remove(unbox);
    }

    private static boolean matchesBoxingCall(MethodInsnNode methodInsnNode, LdcPlan.@Nullable PrimitiveAdapter primitiveAdapter) {
        if (primitiveAdapter != null)
            return primitiveAdapter.wrapperInternalName().equals(methodInsnNode.owner)
                    && "valueOf".equals(methodInsnNode.name)
                    && methodInsnNode.desc.equals('(' + primitiveAdapter.primitiveDescriptor() + ")L" + primitiveAdapter.wrapperInternalName() + ';')
                    && methodInsnNode.getOpcode() == Opcodes.INVOKESTATIC;
        return LdcPlan.PrimitiveAdapter.forBoxingCall(methodInsnNode.owner, methodInsnNode.name, methodInsnNode.desc) != null
                && methodInsnNode.getOpcode() == Opcodes.INVOKESTATIC;
    }

    private static void foldReferenceCheckcastIntoConstant(MethodNode methodNode, AbstractInsnNode constantInstruction, ConstantDesc emittedConstant) {
        var next = nextRealInstruction(constantInstruction);
        if (!(next instanceof TypeInsnNode typeInsnNode) || typeInsnNode.getOpcode() != Opcodes.CHECKCAST)
            return;

        var sourceType = AsmConstantUtils.constantType(emittedConstant);
        if (!AsmConstantUtils.isReferenceType(sourceType))
            return;

        var targetType = AsmConstantUtils.fromCheckcastDescriptor(typeInsnNode.desc);
        if (sourceType.equals(targetType)) {
            methodNode.instructions.remove(typeInsnNode);
            return;
        }

        if (!(emittedConstant instanceof DynamicConstantDesc<?>))
            return;

        var adaptedConstant = AsmConstantUtils.adaptConstant(emittedConstant, sourceType, targetType);
        methodNode.instructions.set(constantInstruction, new LdcInsnNode(AsmConstantUtils.toAsmConstant(adaptedConstant)));
        methodNode.instructions.remove(typeInsnNode);
    }

    private static void replaceInvokeDynamicCall(MethodNode methodNode, MethodBytecodeAnalysis analysis, MethodInsnNode invokeDynamicCall, LdcPlan.InvokeDynamic plan) {
        var invokeFrame = analysis.frameAt(invokeDynamicCall, methodNode);
        if (invokeFrame == null || invokeFrame.getStackSize() < 2)
            return;

        var rewrittenArguments = rewriteInvokeDynamicArguments(
                methodNode,
                analysis.framesByInstruction(),
                invokeDynamicCall,
                invokeFrame,
                plan
        );
        if (rewrittenArguments == null)
            return;

        var argumentStart = rewrittenArguments.startInstruction();
        var argumentStartFrame = analysis.framesByInstruction().get(argumentStart);
        if (argumentStartFrame != null) {
            removeInstructions(methodNode, findProducerRange(
                    analysis.framesByInstruction(),
                    previousRealInstruction(argumentStart),
                    argumentStartFrame.getStackSize() - 1
            ));
        }
        removeInstructions(methodNode, rewrittenArguments.instructionsToRemove());
        methodNode.instructions.insertBefore(invokeDynamicCall, rewrittenArguments.instructions());

        var invokeDynamicInsn = AsmConstantUtils.toInvokeDynamicInsn(plan.bootstrap());
        methodNode.instructions.set(invokeDynamicCall, invokeDynamicInsn);
        removeRedundantCheckcast(methodNode, invokeDynamicInsn, Type.getReturnType(plan.bootstrap().invocationType().descriptorString()));
    }

    private static @Nullable RewrittenInvokeDynamicArguments rewriteInvokeDynamicArguments(
            MethodNode methodNode,
            IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> framesByInstruction,
            MethodInsnNode invokeDynamicCall,
            Frame<SourceValue> invokeFrame,
            LdcPlan.InvokeDynamic plan
    ) {
        var arrayRange = findInlineObjectArrayBuilderRange(invokeDynamicCall);
        if (!arrayRange.isEmpty()) {
            Type[] argumentTypes = Type.getArgumentTypes(plan.bootstrap().invocationType().descriptorString());
            var dynamicInstructions = cloneDynamicArgumentInstructions(framesByInstruction, arrayRange, plan, argumentTypes);
            if (dynamicInstructions == null)
                return null;
            return new RewrittenInvokeDynamicArguments(dynamicInstructions, arrayRange, arrayRange.getFirst());
        }

        Type[] argumentTypes = Type.getArgumentTypes(plan.bootstrap().invocationType().descriptorString());
        if (argumentTypes.length != 1)
            return null;

        var argumentValue = invokeFrame.getStack(invokeFrame.getStackSize() - 1);
        var argumentRange = findProducerRange(framesByInstruction, previousRealInstruction(invokeDynamicCall), invokeFrame.getStackSize() - 1);
        if (argumentRange.isEmpty() && argumentValue.insns != null)
            argumentRange = trackedInstructionsInOrder(methodNode, argumentValue.insns);
        if (argumentRange.isEmpty())
            argumentRange = trackedInstructionsInOrder(methodNode, BytecodeProvenance.directProducers(argumentValue));
        if (argumentRange.isEmpty())
            return null;

        var dynamicInstructions = cloneFixedArityDynamicArgumentInstructions(argumentRange, argumentTypes[0]);
        if (dynamicInstructions == null)
            return null;
        return new RewrittenInvokeDynamicArguments(dynamicInstructions, argumentRange, argumentRange.getFirst());
    }

    private static boolean removeConsumedProducerBytecode(MethodNode methodNode, MethodBytecodeAnalysis analysis, MethodInsnNode ldcCall) {
        int callIndex = methodNode.instructions.indexOf(ldcCall);
        if (callIndex < 0)
            return false;

        var frame = analysis.frames()[callIndex];
        if (frame.getStackSize() == 0)
            return false;

        var argument = frame.getStack(frame.getStackSize() - 1);
        if (argument.insns == null || argument.insns.isEmpty())
            return false;

        var removed = removeProducerRange(methodNode, analysis.framesByInstruction(), previousRealInstruction(ldcCall), frame.getStackSize() - 1);
        if (removed.isEmpty())
            removed = removeTrackedInstructions(methodNode, argument.insns);
        if (removed.isEmpty())
            return false;

        collapseSingleUseAliases(methodNode, analysis, removed);
        return true;
    }

    private static Set<AbstractInsnNode> removeProducerRange(MethodNode methodNode, IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> framesByInstruction, @Nullable AbstractInsnNode endInclusive, int baselineStackSize) {
        return removeInstructions(methodNode, findProducerRange(framesByInstruction, endInclusive, baselineStackSize));
    }

    private static List<AbstractInsnNode> findProducerRange(IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> framesByInstruction, @Nullable AbstractInsnNode endInclusive, int baselineStackSize) {
        if (endInclusive == null || baselineStackSize < 0)
            return List.of();

        var start = endInclusive;
        while (start != null) {
            var frame = framesByInstruction.get(start);
            if (frame == null)
                return List.of();
            if (frame.getStackSize() == baselineStackSize)
                break;
            start = previousRealInstruction(start);
        }
        if (start == null)
            return List.of();

        var range = new ArrayList<AbstractInsnNode>();
        for (var instruction = start; instruction != null; instruction = nextRealInstruction(instruction)) {
            range.add(instruction);
            if (instruction == endInclusive)
                break;
        }
        return range;
    }

    private static Set<AbstractInsnNode> removeInstructions(MethodNode methodNode, List<AbstractInsnNode> instructions) {
        if (instructions.isEmpty())
            return Set.of();

        var removed = Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
        removed.addAll(instructions);
        for (var instruction : methodNode.instructions.toArray()) {
            if (removed.contains(instruction))
                methodNode.instructions.remove(instruction);
        }
        return removed;
    }

    private static Set<AbstractInsnNode> removeTrackedInstructions(MethodNode methodNode, Set<AbstractInsnNode> trackedInstructions, AbstractInsnNode... extraInstructions) {
        if (trackedInstructions.isEmpty() && extraInstructions.length == 0)
            return Set.of();

        var removable = Collections.newSetFromMap(new IdentityHashMap<AbstractInsnNode, Boolean>());
        for (var instruction : trackedInstructions) {
            if (isRealInstruction(instruction) && methodNode.instructions.indexOf(instruction) >= 0)
                removable.add(instruction);
        }
        for (var instruction : extraInstructions) {
            if (isRealInstruction(instruction) && methodNode.instructions.indexOf(instruction) >= 0)
                removable.add(instruction);
        }
        if (removable.isEmpty())
            return Set.of();

        var ordered = new ArrayList<AbstractInsnNode>();
        for (var instruction : methodNode.instructions.toArray()) {
            if (removable.contains(instruction))
                ordered.add(instruction);
        }
        return removeInstructions(methodNode, ordered);
    }

    private static List<AbstractInsnNode> trackedInstructionsInOrder(MethodNode methodNode, Set<AbstractInsnNode> trackedInstructions) {
        if (trackedInstructions.isEmpty())
            return List.of();

        var ordered = new ArrayList<AbstractInsnNode>();
        for (var instruction : methodNode.instructions.toArray()) {
            if (trackedInstructions.contains(instruction) && isRealInstruction(instruction))
                ordered.add(instruction);
        }
        return ordered;
    }

    private static void collapseSingleUseAliases(MethodNode methodNode, MethodBytecodeAnalysis analysis, Set<AbstractInsnNode> removed) {
        var framesByInstruction = analysis.framesByInstruction();
        var instructionOrder = analysis.instructionOrder();
        var pendingLoads = new ArrayDeque<VarInsnNode>();
        for (var instruction : removed) {
            if (instruction instanceof VarInsnNode varInsnNode && isLoadInstruction(varInsnNode))
                pendingLoads.addLast(varInsnNode);
        }

        while (!pendingLoads.isEmpty()) {
            var load = pendingLoads.removeFirst();
            if (hasOtherLoadUses(methodNode, load))
                continue;

            var store = findDefiningStore(methodNode, instructionOrder, load);
            if (store == null)
                continue;

            var frame = framesByInstruction.get(store);
            if (frame == null || frame.getStackSize() == 0)
                continue;

            var storeRemoved = removeProducerRange(methodNode, framesByInstruction, store, frame.getStackSize() - 1);
            if (storeRemoved.isEmpty()) {
                var storedValue = frame.getStack(frame.getStackSize() - 1);
                storeRemoved = removeTrackedInstructions(methodNode, storedValue.insns == null ? Set.of() : storedValue.insns, store);
            }
            for (var instruction : storeRemoved) {
                if (instruction instanceof VarInsnNode varInsnNode && isLoadInstruction(varInsnNode))
                    pendingLoads.addLast(varInsnNode);
            }
        }
    }

    private static @Nullable AbstractInsnNode previousRealInstruction(AbstractInsnNode instruction) {
        for (var current = instruction.getPrevious(); current != null; current = current.getPrevious()) {
            if (isRealInstruction(current))
                return current;
        }
        return null;
    }

    private static @Nullable AbstractInsnNode nextRealInstruction(AbstractInsnNode instruction) {
        for (var current = instruction.getNext(); current != null; current = current.getNext()) {
            if (isRealInstruction(current))
                return current;
        }
        return null;
    }

    private static boolean hasOtherLoadUses(MethodNode methodNode, VarInsnNode targetLoad) {
        for (var instruction : methodNode.instructions.toArray()) {
            if (instruction == targetLoad)
                continue;
            if (instruction instanceof VarInsnNode varInsnNode
                    && varInsnNode.var == targetLoad.var
                    && varInsnNode.getOpcode() == targetLoad.getOpcode())
                return true;
        }
        return false;
    }

    private static @Nullable VarInsnNode findDefiningStore(MethodNode methodNode, IdentityHashMap<AbstractInsnNode, Integer> instructionOrder, VarInsnNode load) {
        int storeOpcode = switch (load.getOpcode()) {
            case Opcodes.ILOAD -> Opcodes.ISTORE;
            case Opcodes.LLOAD -> Opcodes.LSTORE;
            case Opcodes.FLOAD -> Opcodes.FSTORE;
            case Opcodes.DLOAD -> Opcodes.DSTORE;
            case Opcodes.ALOAD -> Opcodes.ASTORE;
            default -> -1;
        };
        if (storeOpcode < 0)
            return null;

        Integer loadOrder = instructionOrder.get(load);
        if (loadOrder == null)
            return null;

        VarInsnNode latestStore = null;
        int latestOrder = -1;
        for (var instruction : methodNode.instructions.toArray()) {
            if (instruction instanceof VarInsnNode varInsnNode
                    && varInsnNode.var == load.var
                    && varInsnNode.getOpcode() == storeOpcode) {
                Integer storeOrder = instructionOrder.get(varInsnNode);
                if (storeOrder != null && storeOrder < loadOrder && storeOrder > latestOrder) {
                    latestStore = varInsnNode;
                    latestOrder = storeOrder;
                }
            }
        }
        return latestStore;
    }

    private static boolean isLoadInstruction(VarInsnNode instruction) {
        return switch (instruction.getOpcode()) {
            case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD -> true;
            default -> false;
        };
    }

    private static @Nullable InsnList cloneDynamicArgumentInstructions(
            IdentityHashMap<AbstractInsnNode, @Nullable Frame<SourceValue>> framesByInstruction,
            List<AbstractInsnNode> arrayRange,
            LdcPlan.InvokeDynamic plan,
            Type[] argumentTypes
    ) {
        var stores = new ArrayList<AbstractInsnNode>();
        for (var instruction : arrayRange) {
            if (instruction.getOpcode() == Opcodes.AASTORE)
                stores.add(instruction);
        }

        var dynamicArguments = plan.dynamicArguments();
        int expectedArrayLength = argumentTypes.length;
        Integer actualArrayLength = arrayLength(arrayRange);
        if (actualArrayLength == null || actualArrayLength != expectedArrayLength)
            throw new IllegalStateException("Intrinsics.invokeDynamic(...) varargs array length must match invocation parameters");
        if (stores.size() != expectedArrayLength)
            throw new IllegalStateException("Intrinsics.invokeDynamic(...) array element count does not match invocation type");

        var instructions = new InsnList();
        for (int index = 0; index < argumentTypes.length; index++) {
            var store = stores.get(index);
            var storeFrame = framesByInstruction.get(store);
            if (storeFrame == null)
                return null;

            var valueRange = findProducerRange(framesByInstruction, previousRealInstruction(store), storeFrame.getStackSize() - 1);
            if (valueRange.isEmpty())
                return null;

            appendDynamicArgumentInstructions(instructions, valueRange, argumentTypes[index]);
        }
        return instructions;
    }

    private static @Nullable InsnList cloneFixedArityDynamicArgumentInstructions(List<AbstractInsnNode> argumentRange, Type expectedType) {
        var trimmedRange = trimFixedArityVarargsBridge(argumentRange, expectedType);
        if (trimmedRange.isEmpty())
            return null;

        var instructions = new InsnList();
        var bridgedConstant = unwrapFixedArityVarargsBridgeConstant(trimmedRange, expectedType);
        if (bridgedConstant != null) {
            var primitiveConstant = unboxPrimitiveConstantIfNeeded(bridgedConstant, expectedType);
            instructions.add(new LdcInsnNode(primitiveConstant != null ? primitiveConstant : bridgedConstant));
            return instructions;
        }

        appendDynamicArgumentInstructions(instructions, trimmedRange, expectedType);
        return instructions;
    }

    private static void appendDynamicArgumentInstructions(InsnList instructions, List<AbstractInsnNode> valueRange, Type expectedType) {
        var constant = loadedConstant(valueRange);
        var primitiveConstant = constant == null ? null : unboxPrimitiveConstantIfNeeded(constant, expectedType);
        if (primitiveConstant != null) {
            instructions.add(new LdcInsnNode(primitiveConstant));
            return;
        }

        for (var instruction : trimBoxingIfNeeded(valueRange, expectedType))
            instructions.add(instruction.clone(new IdentityHashMap<>()));
    }

    private static List<AbstractInsnNode> findInlineObjectArrayBuilderRange(MethodInsnNode invokeDynamicCall) {
        var end = previousRealInstruction(invokeDynamicCall);
        if (end == null)
            return List.of();

        AbstractInsnNode arrayInstruction = null;
        for (var instruction = end; instruction != null; instruction = previousRealInstruction(instruction)) {
            if (instruction instanceof TypeInsnNode typeInsnNode
                    && typeInsnNode.getOpcode() == Opcodes.ANEWARRAY
                    && typeInsnNode.desc.equals("java/lang/Object")) {
                arrayInstruction = instruction;
                break;
            }
        }
        if (arrayInstruction == null)
            return List.of();

        var lengthInstruction = previousRealInstruction(arrayInstruction);
        if (lengthInstruction == null || intConstant(lengthInstruction) == null)
            return List.of();

        var range = new ArrayList<AbstractInsnNode>();
        for (var instruction = lengthInstruction; instruction != null; instruction = nextRealInstruction(instruction)) {
            range.add(instruction);
            if (instruction == end)
                break;
        }
        return range;
    }

    private static @Nullable Integer arrayLength(List<AbstractInsnNode> arrayRange) {
        if (arrayRange.size() < 2)
            return null;
        var newArrayInsn = arrayRange.get(1);
        if (newArrayInsn.getOpcode() != Opcodes.ANEWARRAY && newArrayInsn.getOpcode() != Opcodes.NEWARRAY)
            return null;
        return intConstant(arrayRange.getFirst());
    }

    private static @Nullable Integer intConstant(AbstractInsnNode instruction) {
        return switch (instruction) {
            case InsnNode insnNode -> switch (insnNode.getOpcode()) {
                case Opcodes.ICONST_M1 -> -1;
                case Opcodes.ICONST_0 -> 0;
                case Opcodes.ICONST_1 -> 1;
                case Opcodes.ICONST_2 -> 2;
                case Opcodes.ICONST_3 -> 3;
                case Opcodes.ICONST_4 -> 4;
                case Opcodes.ICONST_5 -> 5;
                default -> null;
            };
            case IntInsnNode intInsnNode -> switch (intInsnNode.getOpcode()) {
                case Opcodes.BIPUSH, Opcodes.SIPUSH -> intInsnNode.operand;
                default -> null;
            };
            case LdcInsnNode ldcInsnNode when ldcInsnNode.cst instanceof Integer integer -> integer;
            default -> null;
        };
    }

    private static List<AbstractInsnNode> trimBoxingIfNeeded(List<AbstractInsnNode> valueRange, Type expectedType) {
        if (valueRange.isEmpty() || expectedType.getSort() == Type.OBJECT || expectedType.getSort() == Type.ARRAY)
            return valueRange;

        var last = valueRange.getLast();
        if (last instanceof MethodInsnNode methodInsnNode && matchesBoxingCall(methodInsnNode, LdcPlan.PrimitiveAdapter.forExpectedAsmType(expectedType)))
            return valueRange.subList(0, valueRange.size() - 1);
        return valueRange;
    }

    private static @Nullable Object loadedConstant(List<AbstractInsnNode> valueRange) {
        if (valueRange.size() != 1 || !(valueRange.getFirst() instanceof LdcInsnNode ldcInsnNode))
            return null;
        return ldcInsnNode.cst;
    }

    private static @Nullable Object unboxPrimitiveConstantIfNeeded(Object constant, Type expectedType) {
        var primitiveAdapter = LdcPlan.PrimitiveAdapter.forPrimitiveDescriptor(expectedType.getDescriptor());
        if (primitiveAdapter == null || !(constant instanceof ConstantDynamic constantDynamic))
            return null;

        if (!constantDynamic.getBootstrapMethod().equals(AsmConstantUtils.toAsmHandle(ConstantDescs.BSM_INVOKE)))
            return null;
        if (!constantDynamic.getDescriptor().equals(primitiveAdapter.wrapperClassDesc().descriptorString()))
            return null;
        if (constantDynamic.getBootstrapMethodArgumentCount() != 2)
            return null;
        if (!(constantDynamic.getBootstrapMethodArgument(0) instanceof Handle handle))
            return null;
        if (!handle.getOwner().equals(primitiveAdapter.wrapperInternalName())
                || !"valueOf".equals(handle.getName())
                || !handle.getDesc().equals('(' + primitiveAdapter.primitiveDescriptor() + ")L" + primitiveAdapter.wrapperInternalName() + ';'))
            return null;

        return constantDynamic.getBootstrapMethodArgument(1);
    }

    private static @Nullable Object unwrapFixedArityVarargsBridgeConstant(List<AbstractInsnNode> valueRange, Type expectedType) {
        if (isObjectArrayType(expectedType))
            return null;

        var constant = loadedConstant(valueRange);
        if (!(constant instanceof ConstantDynamic constantDynamic))
            return null;
        if (!constantDynamic.getBootstrapMethod().equals(AsmConstantUtils.toAsmHandle(ConstantDescs.BSM_EXPLICIT_CAST)))
            return null;
        if (!constantDynamic.getDescriptor().equals("[Ljava/lang/Object;"))
            return null;
        if (constantDynamic.getBootstrapMethodArgumentCount() != 1)
            return null;
        return constantDynamic.getBootstrapMethodArgument(0);
    }

    private static List<AbstractInsnNode> trimFixedArityVarargsBridge(List<AbstractInsnNode> argumentRange, Type expectedType) {
        if (argumentRange.isEmpty())
            return argumentRange;
        if (isObjectArrayType(expectedType))
            return argumentRange;

        var last = argumentRange.getLast();
        if (last instanceof TypeInsnNode typeInsnNode
                && typeInsnNode.getOpcode() == Opcodes.CHECKCAST
                && typeInsnNode.desc.equals("[Ljava/lang/Object;"))
            return argumentRange.subList(0, argumentRange.size() - 1);
        return argumentRange;
    }

    private static boolean isObjectArrayType(Type type) {
        return type.getSort() == Type.ARRAY && type.getDescriptor().equals("[Ljava/lang/Object;");
    }

    private static void removeRedundantCheckcast(MethodNode methodNode, InvokeDynamicInsnNode invokeDynamicInsn, Type returnType) {
        if (returnType.getSort() != Type.OBJECT && returnType.getSort() != Type.ARRAY)
            return;

        var next = nextRealInstruction(invokeDynamicInsn);
        if (!(next instanceof TypeInsnNode typeInsnNode) || typeInsnNode.getOpcode() != Opcodes.CHECKCAST)
            return;

        String expectedDescriptor = returnType.getSort() == Type.ARRAY ? returnType.getDescriptor() : returnType.getInternalName();
        if (typeInsnNode.desc.equals(expectedDescriptor))
            methodNode.instructions.remove(typeInsnNode);
    }

    private static boolean isRealInstruction(AbstractInsnNode instruction) {
        return instruction.getOpcode() >= 0;
    }

    private static boolean isIntrinsicsLdc(MethodInsnNode methodInsnNode) {
        return methodInsnNode.getOpcode() == Opcodes.INVOKESTATIC
                && methodInsnNode.owner.equals(INTRINSICS_INTERNAL_NAME)
                && methodInsnNode.name.equals("ldc")
                && methodInsnNode.desc.equals("(Ljava/lang/constant/ConstantDesc;)Ljava/lang/Object;");
    }

    private static boolean isIntrinsicsInvokeDynamic(MethodInsnNode methodInsnNode) {
        return methodInsnNode.getOpcode() == Opcodes.INVOKESTATIC
                && methodInsnNode.owner.equals(INTRINSICS_INTERNAL_NAME)
                && methodInsnNode.name.equals("invokeDynamic")
                && methodInsnNode.desc.equals("(Ljava/lang/constant/DynamicCallSiteDesc;[Ljava/lang/Object;)Ljava/lang/Object;");
    }

    private static boolean isIntrinsicCall(MethodInsnNode methodInsnNode) {
        return isIntrinsicsLdc(methodInsnNode) || isIntrinsicsInvokeDynamic(methodInsnNode);
    }

    private record RewrittenInvokeDynamicArguments(InsnList instructions, List<AbstractInsnNode> instructionsToRemove, AbstractInsnNode startInstruction) {}
}
