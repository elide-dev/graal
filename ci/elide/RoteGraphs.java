/* Experimental reader for the integer subset in RoteMethods. No class loading of indexed inputs. */
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.zip.ZipFile;

import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.ParameterNode;
import jdk.graal.compiler.nodes.ReturnNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.AddNode;
import jdk.graal.compiler.nodes.calc.AndNode;
import jdk.graal.compiler.nodes.calc.BinaryNode;
import jdk.graal.compiler.nodes.calc.LeftShiftNode;
import jdk.graal.compiler.nodes.calc.MulNode;
import jdk.graal.compiler.nodes.calc.NarrowNode;
import jdk.graal.compiler.nodes.calc.NegateNode;
import jdk.graal.compiler.nodes.calc.OrNode;
import jdk.graal.compiler.nodes.calc.RightShiftNode;
import jdk.graal.compiler.nodes.calc.ShiftNode;
import jdk.graal.compiler.nodes.calc.SignExtendNode;
import jdk.graal.compiler.nodes.calc.SubNode;
import jdk.graal.compiler.nodes.calc.UnaryNode;
import jdk.graal.compiler.nodes.calc.UnsignedRightShiftNode;
import jdk.graal.compiler.nodes.calc.XorNode;
import jdk.graal.compiler.options.OptionValues;
import jdk.vm.ci.meta.JavaKind;

/** Rebind each row to new Graal nodes and lower only the supported pure expression to LLVM. */
public final class RoteGraphs {
    private static final OptionValues OPTIONS = new OptionValues(OptionValues.newOptionMap());

    public static StructuredGraph decode(String row) {
        String[] fields = row.split("\t");
        String name = fields[0];
        String descriptor = fields[1];
        if (!name.matches("rote_[0-9a-f]{64}_[0-9]+") || !descriptor.matches("\\([IJ]{0,3}\\)[IJ]")) {
            throw new IllegalArgumentException("Invalid scalar identity");
        }
        var graph = new StructuredGraph.Builder(OPTIONS, DebugContext.disabled(OPTIONS)).name(name).build();
        var values = new ArrayList<ValueNode>();
        int parameters = descriptor.length() - 3;
        for (int i = 2; i < fields.length; i++) {
            String[] node = fields[i].split(":");
            String op = node[0];
            if (i - 2 < parameters) {
                if (!fields[i].equals("Parameter:" + (i - 2))) {
                    throw new IllegalArgumentException("Missing scalar parameter");
                }
                JavaKind kind = descriptor.charAt(i - 1) == 'I' ? JavaKind.Int : JavaKind.Long;
                values.add(graph.addWithoutUnique(new ParameterNode(i - 2, StampPair.createSingle(StampFactory.forKind(kind)))));
            } else if (op.equals("Int") || op.equals("Long")) {
                var kind = op.equals("Int") ? JavaKind.Int : JavaKind.Long;
                values.add(graph.addWithoutUnique(ConstantNode.forIntegerKind(kind, Long.parseLong(node[1]))));
            } else {
                ValueNode x = values.get(Integer.parseInt(node[1]));
                if (op.equals("Return")) {
                    if (i != fields.length - 1 || x.getStackKind() != (descriptor.endsWith("I") ? JavaKind.Int : JavaKind.Long)) {
                        throw new IllegalArgumentException("Invalid scalar result");
                    }
                    graph.start().setNext(graph.add(new ReturnNode(x)));
                    graph.verify();
                    return graph;
                }
                ValueNode y = node.length == 3 ? values.get(Integer.parseInt(node[2])) : null;
                ValueNode value = switch (op) {
                    case "Add" -> new AddNode(x, y);
                    case "Sub" -> new SubNode(x, y);
                    case "Mul" -> new MulNode(x, y);
                    case "Or" -> new OrNode(x, y);
                    case "And" -> new AndNode(x, y);
                    case "Xor" -> new XorNode(x, y);
                    case "LeftShift" -> new LeftShiftNode(x, y);
                    case "RightShift" -> new RightShiftNode(x, y);
                    case "UnsignedRightShift" -> new UnsignedRightShiftNode(x, y);
                    case "Negate" -> new NegateNode(x);
                    case "SignExtend" -> new SignExtendNode(x, 64);
                    case "Narrow" -> new NarrowNode(x, 32);
                    default -> throw new IllegalArgumentException("Unsupported scalar node " + op);
                };
                values.add(graph.addWithoutUnique(value));
            }
        }
        throw new IllegalArgumentException("Missing scalar result");
    }

    /** Serialize the supported graph using node order, with no JVMCI object identities. */
    public static String encode(StructuredGraph graph) {
        var ret = (ReturnNode) graph.start().next();
        var ids = new IdentityHashMap<ValueNode, Integer>();
        var descriptor = new StringBuilder("(");
        var nodes = new StringBuilder();
        for (var node : graph.getNodes()) {
            if (node == graph.start() || node == ret) {
                continue;
            }
            nodes.append('\t');
            if (node instanceof ParameterNode parameter) {
                descriptor.append(parameter.getStackKind().getTypeChar());
                nodes.append("Parameter:").append(parameter.index());
            } else if (node instanceof ConstantNode constant) {
                nodes.append(constant.getStackKind().name()).append(':').append(constant.asJavaConstant().asLong());
            } else if (node instanceof UnaryNode unary) {
                nodes.append(operation(unary)).append(':').append(ids.get(unary.getValue()));
            } else if (node instanceof BinaryNode binary) {
                nodes.append(operation(binary)).append(':').append(ids.get(binary.getX())).append(':').append(ids.get(binary.getY()));
            } else {
                throw new IllegalArgumentException("Unsupported node " + node);
            }
            ids.put((ValueNode) node, ids.size());
        }
        descriptor.append(')').append(ret.result().getStackKind().getTypeChar());
        return graph.name + "\t" + descriptor + nodes + "\tReturn:" + ids.get(ret.result());
    }

    private static String operation(ValueNode node) {
        String name = node.getClass().getSimpleName();
        return name.substring(0, name.length() - "Node".length());
    }

    private static String type(ValueNode value) {
        return value.getStackKind() == JavaKind.Int ? "i32" : "i64";
    }

    // These are expression bodies with the C calling convention, never JVM entry points.
    // Java int/long overflow wraps. Do not set nsw/nuw, and mask every shift count.
    private static String llvm(StructuredGraph graph) {
        var ret = (ReturnNode) graph.start().next();
        var values = new IdentityHashMap<ValueNode, String>();
        var args = new ArrayList<String>();
        var body = new StringBuilder();
        for (var node : graph.getNodes()) {
            String name = "%v" + values.size();
            if (node instanceof ParameterNode parameter) {
                args.add(type(parameter) + " " + name);
                values.put(parameter, name);
            } else if (node instanceof ConstantNode constant) {
                values.put(constant, Long.toString(constant.asJavaConstant().asLong()));
            } else if (node instanceof UnaryNode unary) {
                String x = values.get(unary.getValue());
                String op = switch (unary) {
                    case SignExtendNode _ -> "sext i32 " + x + " to i64";
                    case NarrowNode _ -> "trunc i64 " + x + " to i32";
                    case NegateNode _ -> "sub " + type(unary) + " 0, " + x;
                    default -> throw new IllegalArgumentException("Unexpected unary node");
                };
                body.append("  " + name + " = " + op + "\n");
                values.put(unary, name);
            } else if (node instanceof BinaryNode binary) {
                String x = values.get(binary.getX());
                String y = values.get(binary.getY());
                if (binary instanceof ShiftNode<?>) {
                    boolean wide = binary.getStackKind() == JavaKind.Long;
                    body.append("  " + name + "m = and i32 " + y + (wide ? ", 63\n" : ", 31\n"));
                    y = name + "m";
                    if (wide) {
                        body.append("  " + name + "s = zext i32 " + y + " to i64\n");
                        y = name + "s";
                    }
                }
                String op = switch (binary) {
                    case AddNode _ -> "add";
                    case SubNode _ -> "sub";
                    case MulNode _ -> "mul";
                    case AndNode _ -> "and";
                    case OrNode _ -> "or";
                    case XorNode _ -> "xor";
                    case LeftShiftNode _ -> "shl";
                    case RightShiftNode _ -> "ashr";
                    case UnsignedRightShiftNode _ -> "lshr";
                    default -> throw new IllegalArgumentException("Unexpected binary node");
                };
                body.append("  " + name + " = " + op + " " + type(binary) + " " + x + ", " + y + "\n");
                values.put(binary, name);
            }
        }
        String result = type(ret.result());
        // The same class can occur in the SDK and in several Maven artifacts. Coalesce
        // identical bodies and keep --export-dynamic from retaining every unused method.
        return "define weak_odr hidden " + result + " @" + graph.name + "(" + String.join(", ", args) + ") {\n" + body +
                        "  ret " + result + " " + values.get(ret.result()) + "\n}\n";
    }

    public static void main(String[] args) throws Exception {
        // One JVM for all archives, one module per artifact. The caller owns the output directory.
        for (int i = 1; i < args.length; i++) {
            try (var zip = new ZipFile(args[i]);
                            var input = zip.getInputStream(zip.getEntry("META-INF/rote/graphs.tsv"));
                            var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.US_ASCII));
                            var out = Files.newBufferedWriter(Path.of(args[0], i + ".ll"))) {
                for (String row; (row = reader.readLine()) != null;) {
                    StructuredGraph graph = decode(row);
                    if (!encode(graph).equals(row)) {
                        throw new IllegalStateException("Non-round-tripping graph " + graph.name);
                    }
                    out.write(llvm(graph));
                }
            }
        }
    }
}
