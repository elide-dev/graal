/* Read JDK 25 class files as data. Never load, initialize or bootstrap the indexed classes. */
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.DynamicConstantPoolEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class RoteMethods {
    private static final HexFormat HEX = HexFormat.of();
    private final MessageDigest sha;
    private final Map<String, String> graphs = new LinkedHashMap<>();
    private final StringBuilder json = new StringBuilder();
    private final StringBuilder functions = new StringBuilder();
    private final BufferedWriter out;

    private RoteMethods(ZipOutputStream zip) throws NoSuchAlgorithmException {
        sha = MessageDigest.getInstance("SHA-256");
        out = new BufferedWriter(new OutputStreamWriter(zip, StandardCharsets.UTF_8));
    }

    private void quote(String s) {
        quote(json, s);
    }

    private static void quote(StringBuilder json, String s) {
        json.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < 32 || c > 126) {
                json.append("\\u").append(HEX.toHexDigits(c));
            } else {
                json.append(c);
            }
        }
        json.append('"');
    }

    private void member(MemberRefEntry ref) {
        quote(ref.owner().asInternalName());
        json.append(',');
        quote(ref.name().stringValue());
        json.append(',');
        quote(ref.type().stringValue());
    }

    // Keep bootstrap inputs symbolic. Constant pool indices preserve nested dynamic constants
    // without recursion through possibly circular bootstrap arguments.
    private void dependency(PoolEntry entry) {
        switch (entry) {
            case MemberRefEntry ref -> member(ref);
            case MethodHandleEntry handle -> {
                json.append(handle.kind()).append(',');
                member(handle.reference());
            }
            case MethodTypeEntry type -> quote(type.descriptor().stringValue());
            case ClassEntry type -> quote(type.asInternalName());
            case DynamicConstantPoolEntry dynamic -> {
                quote(dynamic.name().stringValue());
                json.append(',');
                quote(dynamic.type().stringValue());
                json.append(",[");
                dependency(dynamic.bootstrap().bootstrapMethod());
                json.append("],[");
                boolean comma = false;
                for (var arg : dynamic.bootstrap().arguments()) {
                    if (comma) {
                        json.append(',');
                    }
                    json.append('[').append(arg.index()).append(',').append(arg.tag());
                    if (arg instanceof MethodHandleEntry || arg instanceof MethodTypeEntry || arg instanceof ClassEntry) {
                        json.append(',');
                        dependency(arg);
                    }
                    json.append(']');
                    comma = true;
                }
                json.append(']');
            }
            default -> throw new IllegalArgumentException("Unsupported symbolic reference");
        }
    }

    private void code(CodeAttribute code, Scalar scalar) {
        json.append(",\"sites\":[");
        int bci = 0;
        boolean comma = false;
        for (var element : code) {
            if (!(element instanceof Instruction ins)) {
                continue;
            }
            if (scalar != null) {
                scalar.accept(ins);
            }
            int offset = bci;
            bci += ins.sizeInBytes();
            PoolEntry ref = switch (ins) {
                case InvokeInstruction call -> call.method();
                case InvokeDynamicInstruction call -> call.invokedynamic();
                case FieldInstruction field -> field.field();
                case NewObjectInstruction allocation -> allocation.className();
                case NewReferenceArrayInstruction allocation -> allocation.componentType();
                case NewMultiArrayInstruction allocation -> allocation.arrayType();
                case TypeCheckInstruction check -> check.type();
                case ConstantInstruction.LoadConstantInstruction load -> switch (load.constantEntry()) {
                    case ClassEntry c -> c;
                    case DynamicConstantPoolEntry c -> c;
                    case MethodHandleEntry c -> c;
                    case MethodTypeEntry c -> c;
                    default -> null;
                };
                default -> null;
            };
            if (ref == null && !(ins instanceof NewPrimitiveArrayInstruction || ins instanceof ThrowInstruction ||
                            ins instanceof MonitorInstruction)) {
                continue;
            }
            if (comma) {
                json.append(',');
            }
            comma = true;
            json.append('[').append(offset).append(',');
            quote(ins.opcode().name());
            if (ref != null) {
                json.append(',').append(ref.index()).append(',').append(ref.tag()).append(',');
                dependency(ref);
            }
            if (ins instanceof NewMultiArrayInstruction array) {
                json.append(',').append(array.dimensions());
            } else if (ins instanceof NewPrimitiveArrayInstruction array) {
                json.append(',');
                quote(array.typeKind().name());
            }
            json.append(']');
        }
        if (bci != code.codeLength()) {
            throw new IllegalStateException("Incorrect instruction offsets");
        }
        json.append("],\"handlers\":[");
        comma = false;
        for (var handler : code.exceptionHandlers()) {
            if (comma) {
                json.append(',');
            }
            json.append('[').append(code.labelToBci(handler.tryStart())).append(',').append(code.labelToBci(handler.tryEnd())).append(',')
                            .append(code.labelToBci(handler.handler())).append(',');
            quote(handler.catchType().map(ClassEntry::asInternalName).orElse("*"));
            json.append(']');
            comma = true;
        }
        json.append(']');
    }

    // A portable subset of StructuredGraph. Number value nodes in definition order.
    // No side effects, heap constants, traps, branches, calls or implicit monitors.
    private static final class Scalar {
        private final boolean wide;
        private final ArrayDeque<Integer> stack = new ArrayDeque<>();
        private final Map<Integer, Integer> locals = new HashMap<>();
        private final StringBuilder nodes = new StringBuilder();
        private int next;
        private boolean returned;
        private boolean invalid;

        static Scalar candidate(MethodModel method, CodeAttribute code, String descriptor) {
            int flags = method.flags().flagsMask();
            if ((flags & (ClassFile.ACC_STATIC | ClassFile.ACC_SYNCHRONIZED)) != ClassFile.ACC_STATIC ||
                            !code.exceptionHandlers().isEmpty() || code.codeLength() > 256 || descriptor.length() > 6 ||
                            !(descriptor.endsWith(")I") || descriptor.endsWith(")J"))) {
                return null;
            }
            for (int i = 1; i < descriptor.length() - 2; i++) {
                if ("IJ".indexOf(descriptor.charAt(i)) == -1) {
                    return null;
                }
            }
            return new Scalar(descriptor);
        }

        Scalar(String descriptor) {
            wide = descriptor.endsWith("J");
            int slot = 0;
            for (int i = 1; i < descriptor.length() - 2; i++) {
                nodes.append("\tParameter:").append(next);
                locals.put(slot, next++);
                slot += descriptor.charAt(i) == 'J' ? 2 : 1;
            }
        }

        void accept(Instruction ins) {
            if (invalid || returned) {
                invalid = true;
                return;
            }
            if (ins instanceof LoadInstruction load && locals.containsKey(load.slot())) {
                stack.push(locals.get(load.slot()));
            } else if (ins instanceof StoreInstruction store && !stack.isEmpty()) {
                locals.put(store.slot(), stack.pop());
            } else if (ins instanceof ConstantInstruction c) {
                if (c instanceof ConstantInstruction.LoadConstantInstruction ldc && ldc.constantEntry() instanceof DynamicConstantPoolEntry) {
                    invalid = true;
                    return;
                }
                var value = c.constantValue();
                if (value instanceof Long || value instanceof Integer) {
                    nodes.append(value instanceof Long ? "\tLong:" : "\tInt:").append(value);
                    stack.push(next++);
                } else {
                    invalid = true;
                }
            } else if (ins instanceof ReturnInstruction ret) {
                if (stack.size() != 1 || ret.typeKind() != (wide ? TypeKind.LONG : TypeKind.INT)) {
                    invalid = true;
                } else {
                    nodes.append("\tReturn:").append(stack.pop());
                    returned = true;
                }
            } else {
                String op = switch (ins.opcode()) {
                    case IADD, LADD -> "Add";
                    case ISUB, LSUB -> "Sub";
                    case IMUL, LMUL -> "Mul";
                    case IAND, LAND -> "And";
                    case IOR, LOR -> "Or";
                    case IXOR, LXOR -> "Xor";
                    case ISHL, LSHL -> "LeftShift";
                    case ISHR, LSHR -> "RightShift";
                    case IUSHR, LUSHR -> "UnsignedRightShift";
                    case INEG, LNEG -> "Negate";
                    case I2L -> "SignExtend";
                    case L2I -> "Narrow";
                    default -> null;
                };
                boolean unary = "Negate".equals(op) || "SignExtend".equals(op) || "Narrow".equals(op);
                if (op == null || stack.size() < (unary ? 1 : 2)) {
                    invalid = true;
                    return;
                }
                int last = stack.pop();
                nodes.append('\t').append(op).append(':');
                if (!unary) {
                    nodes.append(stack.pop()).append(':');
                }
                nodes.append(last);
                stack.push(next++);
            }
        }
    }

    private void emit(String source, byte[] bytes) throws IOException {
        var cls = ClassFile.of().parse(bytes);
        String hash = HEX.formatHex(sha.digest(bytes));
        json.setLength(0);
        json.append("{\"source\":");
        quote(source);
        json.append(",\"owner\":");
        quote(cls.thisClass().asInternalName());
        json.append(",\"sha256\":\"").append(hash).append("\",\"super\":");
        quote(cls.superclass().map(ClassEntry::asInternalName).orElse(""));
        json.append(",\"interfaces\":[");
        for (int i = 0; i < cls.interfaces().size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            quote(cls.interfaces().get(i).asInternalName());
        }
        json.append("],\"methods\":[");
        int index = 0;
        for (var method : cls.methods()) {
            if (index > 0) {
                json.append(',');
            }
            String descriptor = method.methodType().stringValue();
            json.append("{\"name\":");
            quote(method.methodName().stringValue());
            json.append(",\"descriptor\":");
            quote(descriptor);
            json.append(",\"flags\":").append(method.flags().flagsMask());
            if (method.code().isPresent()) {
                var body = (CodeAttribute) method.code().get();
                var scalar = Scalar.candidate(method, body, descriptor);
                code(body, scalar);
                if (scalar != null && scalar.returned && !scalar.invalid) {
                    String symbol = "rote_" + hash + "_" + index;
                    graphs.putIfAbsent(symbol, descriptor + scalar.nodes);
                    json.append(",\"graph\":");
                    quote(symbol);
                    // Keep lookup independent of the (much larger) bytecode facts stream.
                    functions.append('[');
                    quote(functions, source);
                    functions.append(',');
                    quote(functions, cls.thisClass().asInternalName());
                    functions.append(',');
                    quote(functions, method.methodName().stringValue());
                    functions.append(',');
                    quote(functions, descriptor);
                    functions.append(',');
                    quote(functions, symbol);
                    functions.append("]\n");
                }
            }
            json.append('}');
            index++;
        }
        json.append("]}\n");
        out.write(json.toString());
    }

    private void jar(String source, Path path) throws IOException {
        try (var jar = new JarFile(path.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            for (var entry : jar.versionedStream().filter(e -> isClass(e.getName())).sorted(
                            (a, b) -> a.getName().compareTo(b.getName())).toList()) {
                try (var in = jar.getInputStream(entry)) {
                    emit(source, in.readAllBytes());
                }
            }
        }
    }

    private static boolean isClass(String name) {
        return name.endsWith(".class") && !name.endsWith("module-info.class") && !name.startsWith("META-INF/");
    }

    private void sdk(Path home) throws IOException {
        var modules = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules");
        try (var walk = Files.walk(modules)) {
            for (Path path : walk.filter(p -> isClass(p.toString())).sorted().toList()) {
                emit(modules.relativize(path).getName(0).toString(), Files.readAllBytes(path));
            }
        }
        try (var walk = Files.walk(home.resolve("lib"))) {
            for (Path path : walk.filter(p -> p.toString().endsWith(".jar")).sorted().toList()) {
                jar(home.relativize(path).toString().replace('\\', '/'), path);
            }
        }
    }

    private static void entry(ZipOutputStream zip, String name) throws IOException {
        var entry = new ZipEntry("META-INF/rote/" + name);
        entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        zip.putNextEntry(entry);
    }

    private static void write(Path target, Path jar) throws Exception {
        try (var zip = new ZipOutputStream(Files.newOutputStream(target, StandardOpenOption.CREATE_NEW))) {
            zip.setLevel(1);
            var producer = new RoteMethods(zip);
            entry(zip, "methods.jsonl");
            if (jar == null) {
                producer.sdk(Path.of(System.getProperty("java.home")));
            } else {
                producer.jar("jar", jar);
            }
            producer.out.flush();
            entry(zip, "functions.jsonl");
            producer.out.write(producer.functions.toString());
            producer.out.flush();
            entry(zip, "graphs.tsv");
            for (var row : producer.graphs.entrySet()) {
                producer.out.write(row.getKey() + "\t" + row.getValue() + "\n");
            }
            producer.out.flush();
        }
    }

    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() != 25 || args.length < 2) {
            throw new IllegalArgumentException("Expected JDK 25 and --sdk output or --jars jar...");
        }
        if (args[0].equals("--sdk") && args.length == 2) {
            write(Path.of(args[1]), null);
        } else if (args[0].equals("--jars")) {
            for (int i = 1; i < args.length; i++) {
                Path jar = Path.of(args[i]);
                String name = jar.getFileName().toString();
                write(jar.resolveSibling(name.substring(0, name.length() - 4) + "-rote-methods.jar"), jar);
            }
        } else {
            throw new IllegalArgumentException("Invalid mode");
        }
    }
}
