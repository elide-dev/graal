/* Read JDK 25 class files as data. Never load, initialize or bootstrap the indexed classes. */
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.DynamicConstantPoolEntry;
import java.lang.classfile.constantpool.IntegerEntry;
import java.lang.classfile.constantpool.LongEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MethodTypeEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.oracle.graal.pointsto.flow.RoteAccessRecipe;
import com.oracle.graal.pointsto.flow.RoteFlowRecipe;
import com.oracle.graal.pointsto.flow.RoteLoopRecipe;
import com.oracle.graal.pointsto.flow.RoteValueGraph;

public final class RoteMethods {
    private static final HexFormat HEX = HexFormat.of();
    private static final int MAX_FLOW_BYTES = 32 * 1024 * 1024;
    private final MessageDigest sha;
    private final Map<String, String> graphs = new LinkedHashMap<>();
    private final StringBuilder json = new StringBuilder();
    private final StringBuilder functions = new StringBuilder();
    private final ByteArrayOutputStream methods = new ByteArrayOutputStream();
    private final DataOutputStream templates = new DataOutputStream(methods);
    private final ByteArrayOutputStream flowData = new ByteArrayOutputStream();
    private final DataOutputStream flows = new DataOutputStream(flowData);
    private int flowCount;
    private final BufferedWriter out;

    private RoteMethods(ZipOutputStream zip) throws NoSuchAlgorithmException {
        sha = MessageDigest.getInstance("SHA-256");
        // The template index is independent of the LLVM C ABI and of the large facts stream.
        methods.write(1);
        flowData.write(1);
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

    private void code(CodeAttribute code) {
        json.append(",\"sites\":[");
        int bci = 0;
        boolean comma = false;
        for (var element : code) {
            if (!(element instanceof Instruction ins)) {
                continue;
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

    private static String symbol(PoolEntry entry) {
        return switch (entry) {
            case ClassEntry type -> type.asInternalName();
            case MemberRefEntry member -> member.owner().asInternalName() + "." + member.name().stringValue() + ":" + member.type().stringValue();
            default -> null;
        };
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
                code(body);
                String nodes = null;
                if ((method.flags().flagsMask() & (ClassFile.ACC_STATIC | ClassFile.ACC_SYNCHRONIZED)) == ClassFile.ACC_STATIC &&
                                body.exceptionHandlers().isEmpty() && body.codeLength() <= 256 && descriptor.length() <= 11) {
                    // Only literal integers qualify. Never resolve a dynamic constant or bootstrap.
                    nodes = RoteValueGraph.encode(body.codeArray(), descriptor, cp -> switch (cls.constantPool().entryByIndex(cp)) {
                        case IntegerEntry number -> number.intValue();
                        case LongEntry number -> number.longValue();
                        default -> null;
                    }, null);
                }
                if (nodes != null) {
                    String symbol = RoteValueGraph.symbolPrefix(sha, cls.thisClass().asInternalName(), method.methodName().stringValue(), descriptor + nodes) + index;
                    graphs.putIfAbsent(symbol, descriptor + nodes);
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
                } else if (!method.methodName().equalsString("<clinit>") && body.codeLength() <= 256 &&
                                !method.flags().has(java.lang.reflect.AccessFlag.SYNCHRONIZED) && body.exceptionHandlers().isEmpty()) {
                    boolean isStatic = method.flags().has(java.lang.reflect.AccessFlag.STATIC);
                    byte[] code = body.codeArray();
                    boolean constructor = method.methodName().equalsString("<init>");
                    String template = constructor ? null : RoteAccessRecipe.encode(code, descriptor, isStatic);
                    boolean loop = template == null && isStatic;
                    if (loop) {
                        template = RoteLoopRecipe.encode(code, descriptor);
                    }
                    String key = "L" + cls.thisClass().asInternalName() + ";." + method.methodName().stringValue() + descriptor;
                    if (key.length() <= 4096 && source.length() <= 4096) {
                        if (template != null) {
                            templates.writeByte(loop ? 2 : 1);
                            templates.writeUTF(source);
                            templates.writeUTF(key);
                            templates.writeUTF(template);
                            json.append(",\"template\":");
                            quote(template);
                        } else if (!source.contains("/builder/") && flowCount < 150000 && flowData.size() < MAX_FLOW_BYTES) {
                            // Reserve the SDK flow budget for application-visible code. Builder
                            // implementation classes still have their full declaration and site data.
                            byte[] recipe = RoteFlowRecipe.encode(code, descriptor, isStatic, cp -> symbol(cls.constantPool().entryByIndex(cp)));
                            // Modified UTF-8 takes at most three bytes per UTF-16 code unit.
                            if (recipe != null && flowData.size() + 6 + 3 * (source.length() + key.length()) + recipe.length <= MAX_FLOW_BYTES) {
                                flows.writeUTF(source);
                                flows.writeUTF(key);
                                flows.writeShort(recipe.length);
                                flows.write(recipe);
                                flowCount++;
                                json.append(",\"flow\":true");
                            }
                        }
                    }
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
            entry(zip, "templates.bin");
            producer.methods.writeTo(zip);
            entry(zip, "flows.bin");
            producer.flowData.writeTo(zip);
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
