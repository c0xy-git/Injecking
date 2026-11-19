package io.injacking.analysis;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import io.injacking.model.*;

import javax.tools.*;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Parse-only, local data-flow analysis. Never compiles or runs inspected code. */
public final class JavaSqlAnalyzer {
    private static final Set<String> JDBC_SINKS = Set.of("execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "addBatch");
    private static final Pattern SQL_START = Pattern.compile("(?is).*\\b(SELECT|INSERT|UPDATE|DELETE|WITH|CALL|MERGE|CREATE|ALTER|DROP)\\b.*");

    public AnalysisResult analyze(Path file, String source) {

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return new AnalysisResult(List.of(), List.of(new ScanIssue(file,
                "Java 구문 분석에는 JDK 17 이상이 필요합니다. JRE 대신 JDK로 실행해 주세요.")));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        List<Finding> findings = new ArrayList<>();
        List<ScanIssue> issues = new ArrayList<>();
        JavaFileObject input = new SimpleJavaFileObject(URI.create("string:///Inspection.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
        };
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none", "-Xlint:none"), null, List.of(input));
            Iterable<? extends CompilationUnitTree> units = task.parse();
            SourcePositions positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : units) {
                new Scanner(file, source, unit, positions, findings).scan(unit, null);
            }
        } catch (IOException | RuntimeException e) {
            issues.add(new ScanIssue(file, "Java 구문 분석 실패: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        } catch (StackOverflowError e) {
            issues.add(new ScanIssue(file, "Java 구문 트리가 너무 깊어 분석을 완료하지 못했습니다. 파일을 나누어 검토하세요."));
        }
        diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).limit(10)
                .forEach(d -> issues.add(new ScanIssue(file, "Java 구문 오류 (" + d.getLineNumber() + "행): "
                        + d.getMessage(Locale.ROOT))));
        return new AnalysisResult(findings, issues);
    }

    private record Part(String text, boolean dynamic) {}
    private record Value(List<Part> parts, List<String> trace, Object constant) {
        Value { parts = List.copyOf(parts); trace = List.copyOf(trace); }
        Value(List<Part> parts, List<String> trace) { this(parts, trace, JavaConstant.UNKNOWN); }
        static Value literal(String text) { return constant(text); }
        static Value constant(Object value) { return new Value(List.of(new Part(String.valueOf(value), false)), List.of(), value); }
        static Value unknown(String expression) { return new Value(List.of(new Part(expression.length() <= 1024 ? expression : expression.substring(0, 1024) + "…", true)), List.of()); }
        boolean dynamic() { return parts.stream().anyMatch(Part::dynamic); }
        String text() {
            StringBuilder text = new StringBuilder();
            for (Part part : parts) text.append(part.dynamic ? "${" + part.text + "}" : part.text);
            return text.toString();
        }
        Value plus(Value other) {
            List<Part> joined = new ArrayList<>(parts); joined.addAll(other.parts);
            List<String> traces = new ArrayList<>(trace); traces.addAll(other.trace);
            if (joined.size() > 150 || joined.stream().mapToLong(p -> p.text().length()).sum() > 65_536) {
                StringBuilder prefix = new StringBuilder();
                for (Part part : joined) {
                    if (prefix.length() < 300) prefix.append(part.text(), 0, Math.min(part.text().length(), 300 - prefix.length()));
                }
                if (!SQL_START.matcher(prefix).matches() && joined.stream().anyMatch(p -> !p.dynamic() && SQL_START.matcher(p.text()).matches())) prefix.append(" /* SELECT */");
                boolean dynamic = joined.stream().anyMatch(Part::dynamic);
                return new Value(List.of(new Part(prefix.toString(), false), new Part(dynamic ? "dynamicSql" : "[고정 문자열 축약]", dynamic)),
                        traces.stream().distinct().limit(12).toList());
            }
            Object joinedConstant = constant != JavaConstant.UNKNOWN && other.constant != JavaConstant.UNKNOWN
                    ? JavaConstant.binary(Tree.Kind.PLUS, String.valueOf(constant), String.valueOf(other.constant)) : JavaConstant.UNKNOWN;
            return new Value(joined, traces.stream().distinct().limit(12).toList(), joinedConstant);
        }
        Value at(String location) {
            List<String> traces = new ArrayList<>(trace); traces.add(location);
            return new Value(parts, traces.stream().distinct().limit(12).toList(), constant);
        }
        static Value merge(Value a, Value b) {
            if (a == null) return b;
            if (b == null) return a;
            if (a.equals(b)) return a;
            if (!a.dynamic() && !b.dynamic()) return new Value(a.parts, a.trace,
                    Objects.equals(a.constant, b.constant) ? a.constant : JavaConstant.UNKNOWN);
            if (a.dynamic() && !b.dynamic()) return a;
            if (!a.dynamic()) return b;
            return a.plus(b);
        }
    }

    private static final class Scanner extends TreePathScanner<Void, Void> {
        private final Path file;
        private final String source;
        private final CompilationUnitTree unit;
        private final SourcePositions positions;
        private final List<Finding> findings;
        private Map<String, Value> values = new HashMap<>();
        private Map<String, String> types = new HashMap<>();
        private Map<String, String> typeBounds = new HashMap<>();
        private Set<String> mutableFields = new HashSet<>();
        Scanner(Path file, String source, CompilationUnitTree unit, SourcePositions positions, List<Finding> findings) {
            this.file = file; this.source = source; this.unit = unit; this.positions = positions; this.findings = findings;
        }

        @Override public Void visitClass(ClassTree node, Void unused) {
            Map<String, String> outerBounds = typeBounds; typeBounds = new HashMap<>(typeBounds);
            node.getTypeParameters().forEach(p -> typeBounds.put(p.getName().toString(), (p.getBounds().isEmpty() ? "Object" : p.getBounds().get(0).toString())));
            Map<String, Value> outerValues = values; Map<String, String> outerTypes = types;
            Set<String> outerFields = mutableFields;
            mutableFields = new HashSet<>(mutableFields);
            values = new HashMap<>(values); types = new HashMap<>(types);
            for (Tree member : node.getMembers()) if (member instanceof VariableTree variable) {
                types.put(variable.getName().toString(), variable.getType().toString());
                if (variable.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.FINAL)) mutableFields.remove(variable.getName().toString());
                else mutableFields.add(variable.getName().toString());
                if (variable.getInitializer() != null) {
                    Value initial = evaluate(variable.getInitializer());
                    values.put(variable.getName().toString(), initial);
                }
            }
            super.visitClass(node, unused);
            values = outerValues; types = outerTypes;
            mutableFields = outerFields;
            typeBounds = outerBounds;
            return null;
        }

        @Override public Void visitMethod(MethodTree node, Void unused) {
            Map<String, String> outerBounds = typeBounds; typeBounds = new HashMap<>(typeBounds);
            node.getTypeParameters().forEach(p -> typeBounds.put(p.getName().toString(), (p.getBounds().isEmpty() ? "Object" : p.getBounds().get(0).toString())));
            Set<String> outerMutableFields = mutableFields; mutableFields = new HashSet<>(mutableFields);
            Map<String, Value> outerValues = values; Map<String, String> outerTypes = types;
            values = new HashMap<>(values); types = new HashMap<>(types);
            for (String field : mutableFields) values.put(field, Value.unknown(field));
            for (VariableTree parameter : node.getParameters()) {
                String name = parameter.getName().toString();
                values.put(name, Value.unknown(name).at(line(parameter) + "행: 메서드 매개변수 " + name));
                types.put(name, parameter.getType().toString());
                mutableFields.remove(name);
            }
            super.visitMethod(node, unused);
            values = outerValues; types = outerTypes;
            mutableFields = outerMutableFields;
            typeBounds = outerBounds;
            return null;
        }

        @Override public Void visitVariable(VariableTree node, Void unused) {
            Value value = node.getInitializer() == null ? null : evaluate(node.getInitializer());
            super.visitVariable(node, unused);
            String name = node.getName().toString();
            TreePath parent = getCurrentPath().getParentPath();
            if (parent != null && parent.getLeaf() instanceof BlockTree) mutableFields.remove(name);
            if (node.getType() != null) {
                String type = node.getType().toString();
                if ("var".equals(type) && node.getInitializer() != null) {
                    type = inferredType(node.getInitializer());
                    if (type.isEmpty() && value != null) type = constantType(value.constant());
                }
                types.put(name, type);
            }
            if (value != null) values.put(name, coerce(value, types.get(name)).at(line(node) + "행: " + name + " 값 구성"));
            else values.put(name, Value.unknown(name).at(line(node) + "행: " + name + " 선언 / 매개변수"));
            return null;
        }

        @Override public Void visitAssignment(AssignmentTree node, Void unused) {
            Value value = evaluate(node.getExpression());
            super.visitAssignment(node, unused);
            values.put(variableName(node.getVariable()), value.at(line(node) + "행: 재할당"));
            return null;
        }

        @Override public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
            String name = variableName(node.getVariable());
            Value left = values.getOrDefault(name, Value.unknown(name));
            Value right = evaluate(node.getExpression());
            Value value = node.getKind() == Tree.Kind.PLUS_ASSIGNMENT ? plus(left, right) : Value.unknown(node.toString());
            super.visitCompoundAssignment(node, unused);
            values.put(name, coerce(value, types.get(name)).at(line(node) + "행: " + name + " 값 누적"));
            return null;
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            if (!node.getArguments().isEmpty() && isSink(node)) {
                Value sql = evaluate(node.getArguments().get(0));
                if (sql.dynamic()) addSql(node, sql);
            }
            super.visitMethodInvocation(node, unused);
            return null;
        }

        private boolean isSink(MethodInvocationTree call) {
            return receiver(call) != null && (JDBC_SINKS.contains(methodName(call)) || methodName(call).equals("prepareStatement"))
                    && SQL_START.matcher(evaluate(call.getArguments().get(0)).text()).matches();
        }

        private String inferredType(ExpressionTree expression) {
            if (expression instanceof IdentifierTree id) return typeOf(id.getName().toString());
            if (expression instanceof LiteralTree literal) return constantType(literal.getValue());
            if (expression instanceof NewClassTree c) return c.getIdentifier().toString();
            if (expression instanceof ParenthesizedTree p) return inferredType(p.getExpression());
            if (expression instanceof TypeCastTree c) return c.getType().toString();
            if (expression instanceof MethodInvocationTree c) return switch (methodName(c)) {
                case "createStatement" -> "java.sql.Statement";
                case "prepareStatement" -> "java.sql.PreparedStatement";
                case "getConnection" -> "java.sql.Connection";
                case "append" -> inferredType(receiver(c));
                default -> "";
            };
            return "";
        }

        private String typeOf(String name) {
            String type = types.getOrDefault(name, "");
            for (int depth = 0; depth < 8 && typeBounds.containsKey(type); depth++) type = typeBounds.get(type);
            return type;
        }
        private static String constantType(Object value) {
            if (value instanceof Integer) return "int";
            if (value instanceof Long) return "long";
            if (value instanceof Float) return "float";
            if (value instanceof Double) return "double";
            if (value instanceof Character) return "char";
            if (value instanceof Boolean) return "boolean";
            if (value instanceof String) return "String";
            return "";
        }
        private static Value coerce(Value value, String type) {
            if (type == null || value.constant() == JavaConstant.UNKNOWN) return value;
            Object converted = JavaConstant.cast(type, value.constant());
            return converted == JavaConstant.UNKNOWN ? value : new Value(List.of(new Part(String.valueOf(converted), false)), value.trace(), converted);
        }
        private static Value plus(Value left, Value right) {
            Object constant = JavaConstant.binary(Tree.Kind.PLUS, left.constant(), right.constant());
            return constant == JavaConstant.UNKNOWN ? left.plus(right) : Value.constant(constant);
        }

        private String variableName(ExpressionTree tree) {
            if (tree instanceof MemberSelectTree select && select.getExpression().toString().equals("this")) return select.getIdentifier().toString();
            return tree.toString();
        }

        private Value evaluate(ExpressionTree expression) {
            return evaluate(expression, 0);
        }
        private Value evaluate(ExpressionTree expression, int depth) {
            if (expression == null) return Value.literal("");
            if (depth > 80) return Value.unknown("complexExpression");
            if (expression instanceof LiteralTree literal) return Value.constant(literal.getValue());
            if (expression instanceof IdentifierTree id) return values.getOrDefault(id.getName().toString(), Value.unknown(id.toString()));
            if (expression instanceof ParenthesizedTree p) return evaluate(p.getExpression(), depth + 1);
            if (expression instanceof BinaryTree b) {
                Value left = evaluate(b.getLeftOperand(), depth + 1), right = evaluate(b.getRightOperand(), depth + 1);
                return b.getKind() == Tree.Kind.PLUS ? left.plus(right) : Value.unknown(b.toString());
            }
            return Value.unknown(expression.toString());
        }

        private void addSql(MethodInvocationTree call, Value sql) {
            findings.add(new Finding(file, line(call), column(call), endLine(call), extract(call), sql.trace()));
        }

        private long start(Tree tree) { return positions.getStartPosition(unit, tree); }
        private int line(Tree tree) { return (int) unit.getLineMap().getLineNumber(Math.max(0, start(tree))); }
        private int column(Tree tree) { return (int) unit.getLineMap().getColumnNumber(Math.max(0, start(tree))); }
        private int endLine(Tree tree) { return (int) unit.getLineMap().getLineNumber(Math.max(0, positions.getEndPosition(unit, tree) - 1)); }
        private String extract(Tree tree) {
            long start = start(tree), end = positions.getEndPosition(unit, tree);
            return start >= 0 && end >= start && end <= source.length() ? source.substring((int) start, (int) end) : tree.toString();
        }
        private static String methodName(MethodInvocationTree call) {
            return call.getMethodSelect() instanceof MemberSelectTree s ? s.getIdentifier().toString() : call.getMethodSelect().toString();
        }
        private static ExpressionTree receiver(MethodInvocationTree call) {
            return call.getMethodSelect() instanceof MemberSelectTree select ? select.getExpression() : null;
        }

    }
}
