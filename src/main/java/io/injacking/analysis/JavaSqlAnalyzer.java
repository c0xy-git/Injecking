package io.injacking.analysis;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import io.injacking.model.*;

import javax.tools.*;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parse-only, local data-flow analysis. Never compiles or runs inspected code. */
public final class JavaSqlAnalyzer {
    private static final Set<String> JDBC_SINKS = Set.of("execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "addBatch");
    private static final Set<String> SPRING_SINKS = Set.of("query", "queryForObject", "queryForList",
            "queryForMap", "queryForRowSet", "queryForStream", "update", "batchUpdate", "execute");
    private static final Set<String> CONNECTION_SINKS = Set.of("prepareStatement", "prepareCall");
    private static final Set<String> JPA_SINKS = Set.of("createQuery", "createNativeQuery", "createSQLQuery");
    private static final Set<String> ANNOTATIONS = Set.of("Select", "Update", "Insert", "Delete");
    private static final Pattern SQL_START = Pattern.compile("(?is).*\\b(SELECT|INSERT|UPDATE|DELETE|WITH|CALL|MERGE|CREATE|ALTER|DROP)\\b.*");
    private static final Pattern MYBATIS = Pattern.compile("\\$\\{([^}]+)}");

    public AnalysisResult analyze(Path file, String source) {
        return analyze(file, source, null);
    }

    AnalysisResult analyze(Path file, String source, JavaSourceIndex projectIndex) {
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
                if (!mayContainSqlSite(unit)) continue;
                JavaSourceIndex index = projectIndex == null ? new JavaSourceIndex() : projectIndex;
                if (projectIndex == null && diagnostics.getDiagnostics().stream().noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR)) index.add(unit);
                new Scanner(file, source, unit, positions, findings, index).scan(unit, null);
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

    private static boolean sqlMethod(String name) {
        return JDBC_SINKS.contains(name) || SPRING_SINKS.contains(name)
                || CONNECTION_SINKS.contains(name) || JPA_SINKS.contains(name);
    }

    private static String methodName(MethodInvocationTree call) {
        return call.getMethodSelect() instanceof MemberSelectTree select
                ? select.getIdentifier().toString() : call.getMethodSelect().toString();
    }

    private static String simpleName(String qualified) {
        return qualified.substring(qualified.lastIndexOf('.') + 1);
    }

    private static boolean mayContainSqlSite(CompilationUnitTree unit) {
        class Sites extends TreeScanner<Void, Void> {
            private boolean found;

            @Override public Void scan(Tree tree, Void unused) {
                return found ? null : super.scan(tree, unused);
            }

            @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                found = !call.getArguments().isEmpty() && sqlMethod(methodName(call));
                return found ? null : super.visitMethodInvocation(call, unused);
            }

            @Override public Void visitAnnotation(AnnotationTree annotation, Void unused) {
                found = ANNOTATIONS.contains(simpleName(annotation.getAnnotationType().toString()));
                return found ? null : super.visitAnnotation(annotation, unused);
            }
        }
        Sites sites = new Sites();
        try { sites.scan(unit, null); }
        catch (StackOverflowError ignored) { return true; } // Let the bounded data-flow walker handle deep trees.
        return sites.found;
    }

    private record Part(String text, boolean dynamic) {}
    private record Heap(long id, boolean list, Map<Object, Value> entries, List<Value> items, boolean known) {
        Heap { entries = Collections.unmodifiableMap(new HashMap<>(entries)); items = List.copyOf(items); }
        Heap unknown() { return new Heap(id, list, Map.of(), List.of(), false); }
        static Heap merge(Heap a, Heap b) {
            if (!a.known || !b.known || a.list != b.list) return a.unknown();
            if (a.list) {
                if (a.items.size() != b.items.size()) return a.unknown();
                List<Value> items = new ArrayList<>();
                for (int i = 0; i < a.items.size(); i++) items.add(Value.merge(a.items.get(i), b.items.get(i)));
                return new Heap(a.id, true, Map.of(), items, true);
            }
            Map<Object, Value> entries = new HashMap<>();
            Set<Object> keys = new HashSet<>(a.entries.keySet()); keys.addAll(b.entries.keySet());
            for (Object key : keys) entries.put(key, Value.merge(a.entries.getOrDefault(key, Value.constant(null)), b.entries.getOrDefault(key, Value.constant(null))));
            return new Heap(a.id, false, entries, List.of(), true);
        }
    }
    private record Value(List<Part> parts, List<String> trace, Object constant, Heap heap, String exactType, long builderId) {
        Value { parts = List.copyOf(parts); trace = List.copyOf(trace); }
        Value(List<Part> parts, List<String> trace) { this(parts, trace, JavaConstant.UNKNOWN, null, "", 0); }
        Value(List<Part> parts, List<String> trace, Object constant) { this(parts, trace, constant, null, "", 0); }
        Value(List<Part> parts, List<String> trace, Object constant, Heap heap) { this(parts, trace, constant, heap, "", 0); }
        Value(List<Part> parts, List<String> trace, Object constant, Heap heap, String exactType) { this(parts, trace, constant, heap, exactType, 0); }
        static Value reference(Heap heap) { return new Value(List.of(new Part("collection", true)), List.of(), JavaConstant.UNKNOWN, heap); }
        static Value object(String type) { return new Value(List.of(new Part("object", true)), List.of(), JavaConstant.UNKNOWN, null, type); }
        Value builder(long id) { return new Value(parts, trace, constant, null, "", id); }
        Value immutable() { return new Value(parts, trace, constant); }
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
            return new Value(parts, traces.stream().distinct().limit(12).toList(), constant, heap, exactType, builderId);
        }
        static Value merge(Value a, Value b) {
            if (a == null) return b;
            if (b == null) return a;
            if (a.equals(b)) return a;
            if (a.builderId != 0 || b.builderId != 0) {
                long id = a.builderId == b.builderId ? a.builderId : -1;
                return merge(a.immutable(), b.immutable()).builder(id);
            }
            if (!a.exactType.isEmpty() && a.exactType.equals(b.exactType)) return object(a.exactType);
            if (a.heap != null && b.heap != null && a.heap.id == b.heap.id)
                return new Value(a.parts, a.trace, JavaConstant.UNKNOWN, Heap.merge(a.heap, b.heap));
            if (!a.dynamic() && !b.dynamic()) return new Value(a.parts, a.trace,
                    Objects.equals(a.constant, b.constant) ? a.constant : JavaConstant.UNKNOWN);
            if (a.dynamic() && !b.dynamic()) return a;
            if (!a.dynamic()) return b;
            return a.plus(b);
        }
    }

    private static final class Scanner extends TreePathScanner<Void, Void> {
        private static final class Budget { int remaining = 100_000; int depth; }
        private Budget budget = new Budget();
        private final Path file;
        private final String source;
        private final CompilationUnitTree unit;
        private final SourcePositions positions;
        private final List<Finding> findings;
        private Map<String, Value> values = new HashMap<>();
        private Map<String, String> types = new HashMap<>();
        private Map<String, String> typeBounds = new HashMap<>();
        private Set<String> mutableFields = new HashSet<>();
        private long nextHeapId;
        private final Set<String> emitted = new HashSet<>();
        private boolean mybatisImported;
        private final JavaSourceIndex index;
        private String owner = "";
        private String packageName;
        private List<String> imports;
        private int summaryDepth;
        private int summarySteps;
        private boolean summarizing;
        private enum Flow { NORMAL, RETURN, THROW, BREAK, CONTINUE, STOP }
        private Flow flow = Flow.NORMAL;
        private record ExitScope(boolean loop, List<Map<String, Value>> exits, List<Map<String, Value>> continues) {
            ExitScope(boolean loop, List<Map<String, Value>> exits) { this(loop, exits, new ArrayList<>()); }
        }
        private final Deque<ExitScope> exitScopes = new ArrayDeque<>();
        private Value returned;
        private Set<String> activeSummaries = new HashSet<>();
        private Map<String, Boolean> summaryEffects = new HashMap<>();
        private boolean externalEffects;
        private final Set<String> localClasses = new HashSet<>();

        Scanner(Path file, String source, CompilationUnitTree unit, SourcePositions positions, List<Finding> findings, JavaSourceIndex index) {
            this.file = file; this.source = source; this.unit = unit; this.positions = positions; this.findings = findings;
            this.index = index;
            packageName = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
            imports = unit.getImports().stream().filter(i -> !i.isStatic()).map(i -> i.getQualifiedIdentifier().toString()).toList();
            mybatisImported = unit.getImports().stream().anyMatch(i -> i.getQualifiedIdentifier().toString().startsWith("org.apache.ibatis.annotations."));
        }

        @Override public Void scan(Tree tree, Void unused) {
            if (tree == null) return null;
            if (--budget.remaining < 0) throw new IllegalStateException("파일별 분석 연산 제한을 초과했습니다. 중첩 반복문 또는 복잡한 호출을 별도로 검토하세요.");
            if (++budget.depth > 512) { budget.depth--; throw new IllegalStateException("구문 트리의 깊이 제한을 초과했습니다."); }
            try { return super.scan(tree, unused); }
            finally { budget.depth--; }
        }

        @Override public Void visitClass(ClassTree node, Void unused) {
            if (summarizing) return null;
            TreePath parentPath = getCurrentPath().getParentPath();
            if (parentPath != null && parentPath.getLeaf() instanceof BlockTree) localClasses.add(node.getSimpleName().toString());
            String outerOwner = owner;
            Map<String, String> outerBounds = typeBounds; typeBounds = new HashMap<>(typeBounds);
            node.getTypeParameters().forEach(p -> typeBounds.put(p.getName().toString(), JavaSourceIndex.boundType(p)));
            owner = owner.isEmpty() ? (packageName.isEmpty() ? node.getSimpleName().toString() : packageName + "." + node.getSimpleName()) : owner + "." + node.getSimpleName();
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
                    if (initial.heap() != null || initial.builderId() != 0) mutableFields.add(variable.getName().toString());
                }
            }
            super.visitClass(node, unused);
            values = outerValues; types = outerTypes;
            mutableFields = outerFields;
            owner = outerOwner;
            typeBounds = outerBounds;
            return null;
        }

        @Override public Void visitMethod(MethodTree node, Void unused) {
            Flow outerFlow = flow; flow = Flow.NORMAL;
            Map<String, String> outerBounds = typeBounds; typeBounds = new HashMap<>(typeBounds);
            node.getTypeParameters().forEach(p -> typeBounds.put(p.getName().toString(), JavaSourceIndex.boundType(p)));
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
            flow = outerFlow;
            mutableFields = outerMutableFields;
            typeBounds = outerBounds;
            return null;
        }

        @Override public Void visitBlock(BlockTree node, Void unused) {
            Map<String, Value> beforeValues = new HashMap<>(values);
            Map<String, String> beforeTypes = new HashMap<>(types);
            Set<String> beforeMutableFields = new HashSet<>(mutableFields);
            for (StatementTree statement : node.getStatements()) {
                if (flow != Flow.NORMAL) break;
                if (summarizing && ++summarySteps > 2_000) { returned = Value.unknown("summaryLimit"); flow = Flow.STOP; break; }
                scan(statement, unused);
            }
            // Block-local declarations must not escape or overwrite a same-named outer local.
            for (StatementTree statement : node.getStatements()) if (statement instanceof VariableTree v) {
                String name = v.getName().toString();
                if (beforeValues.containsKey(name)) values.put(name, beforeValues.get(name)); else values.remove(name);
                if (beforeTypes.containsKey(name)) types.put(name, beforeTypes.get(name)); else types.remove(name);
            }
            mutableFields = beforeMutableFields;
            return null;
        }

        @Override public Void visitReturn(ReturnTree node, Void unused) {
            if (summarizing) returned = Value.merge(returned, evaluate(node.getExpression()));
            super.visitReturn(node, unused);
            flow = Flow.RETURN;
            return null;
        }

        @Override public Void visitThrow(ThrowTree node, Void unused) {
            super.visitThrow(node, unused);
            flow = Flow.THROW;
            return null;
        }

        @Override public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) {
            Map<String, Value> outerValues = values; Map<String, String> outerTypes = types;
            Flow outerFlow = flow; Value outerReturned = returned;
            values = new HashMap<>(values); types = new HashMap<>(types); flow = Flow.NORMAL; returned = null;
            super.visitLambdaExpression(node, unused);
            values = outerValues; types = outerTypes; flow = outerFlow; returned = outerReturned;
            return null;
        }

        @Override public Void visitBreak(BreakTree node, Void unused) {
            for (ExitScope scope : exitScopes) {
                scope.exits().add(new HashMap<>(values));
                if (node.getLabel() == null) break;
            }
            flow = Flow.BREAK;
            return null;
        }

        @Override public Void visitContinue(ContinueTree node, Void unused) {
            for (ExitScope scope : exitScopes) if (scope.loop()) {
                scope.continues().add(new HashMap<>(values));
                if (node.getLabel() == null) break;
            }
            flow = Flow.CONTINUE;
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
            if (externalWrite(node.getVariable())) externalEffects = true;
            Value value = evaluate(node.getExpression());
            super.visitAssignment(node, unused);
            if (node.getVariable() instanceof ArrayAccessTree access) {
                Value array = evaluate(access.getExpression());
                if (array.heap() != null && array.heap().known() && array.heap().list()) {
                    List<Value> items = new ArrayList<>(array.heap().items());
                    Object index = evaluate(access.getIndex()).constant();
                    if (index instanceof Integer n && n >= 0 && n < items.size()) items.set(n, value);
                    else for (int i = 0; i < items.size(); i++) items.set(i, Value.merge(items.get(i), value));
                    replaceHeap(array.heap().id(), new Heap(array.heap().id(), true, Map.of(), items, true));
                } else values.replaceAll((name, old) -> old.heap() == null ? old : Value.reference(old.heap().unknown()));
                return null;
            }
            String name = variableName(node.getVariable());
            if (node.getVariable() instanceof MemberSelectTree || mutableFields.contains(name)) {
                escape(value, 0);
                if (value.heap() != null || value.builderId() != 0) value = Value.unknown(name);
            }
            values.put(name, coerce(value, types.get(name)).at(line(node) + "행: " + node.getVariable() + " 재할당"));
            return null;
        }

        @Override public Void visitNewClass(NewClassTree node, Void unused) {
            List<Value> arguments = node.getArguments().stream().map(this::evaluate).toList();
            super.visitNewClass(node, unused);
            String type = node.getIdentifier().toString().replaceAll("<.*>", "");
            boolean standard = standardType(type, "java.lang.StringBuilder") || standardType(type, "java.lang.StringBuffer")
                    || Set.of("java.util.HashMap", "java.util.LinkedHashMap", "java.util.Hashtable", "java.util.ArrayList", "java.util.LinkedList").stream().anyMatch(q -> standardType(type, q));
            standard |= trivialConstruction(node);
            boolean knownInputs = true;
            for (int i = 0; i < arguments.size(); i++) {
                Value value = arguments.get(i); String argumentType = inferredType(node.getArguments().get(i));
                boolean scalar = Set.of("byte", "short", "int", "long", "float", "double", "char", "boolean").contains(argumentType)
                        || standardType(argumentType, "java.lang.String");
                knownInputs &= scalar || value.constant() != JavaConstant.UNKNOWN || value.builderId() != 0 || value.heap() != null && value.heap().known();
            }
            if (!standard || !knownInputs || node.getClassBody() != null) {
                for (Value argument : arguments) escape(argument, 0);
                for (String field : mutableFields) values.put(field, Value.unknown(field));
                externalEffects = true;
            }
            if (node.getClassBody() != null || localClasses.contains(type)) {
                for (Value value : new ArrayList<>(values.values())) escape(value, 0);
            }
            return null;
        }

        @Override public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) {
            if (externalWrite(node.getVariable())) externalEffects = true;
            String name = variableName(node.getVariable());
            Value left = values.getOrDefault(name, Value.unknown(name));
            Value right = evaluate(node.getExpression());
            Value value = node.getKind() == Tree.Kind.PLUS_ASSIGNMENT ? plus(left, right) : Value.unknown(node.toString());
            super.visitCompoundAssignment(node, unused);
            values.put(name, coerce(value, types.get(name)).at(line(node) + "행: " + name + " 값 누적"));
            return null;
        }

        @Override public Void visitUnary(UnaryTree node, Void unused) {
            boolean increment = Set.of(Tree.Kind.PREFIX_INCREMENT, Tree.Kind.POSTFIX_INCREMENT,
                    Tree.Kind.PREFIX_DECREMENT, Tree.Kind.POSTFIX_DECREMENT).contains(node.getKind());
            Value before = increment ? evaluate(node.getExpression()) : null;
            super.visitUnary(node, unused);
            if (increment) {
                if (externalWrite(node.getExpression())) externalEffects = true;
                String name = variableName(node.getExpression());
                Tree.Kind operation = node.getKind() == Tree.Kind.PREFIX_INCREMENT || node.getKind() == Tree.Kind.POSTFIX_INCREMENT ? Tree.Kind.PLUS : Tree.Kind.MINUS;
                Object constant = JavaConstant.binary(operation, before.constant(), 1);
                values.put(name, coerce(constant == JavaConstant.UNKNOWN ? Value.unknown(name) : Value.constant(constant), types.get(name)));
            }
            return null;
        }

        @Override public Void visitBinary(BinaryTree node, Void unused) {
            if (node.getKind() != Tree.Kind.CONDITIONAL_AND && node.getKind() != Tree.Kind.CONDITIONAL_OR)
                return super.visitBinary(node, unused);
            Object left = evaluate(node.getLeftOperand()).constant();
            scan(node.getLeftOperand(), unused);
            if (left instanceof Boolean known) {
                if (known == (node.getKind() == Tree.Kind.CONDITIONAL_AND)) scan(node.getRightOperand(), unused);
            } else {
                Map<String, Value> before = new HashMap<>(values);
                scan(node.getRightOperand(), unused);
                mergePaths(before);
            }
            return null;
        }

        @Override public Void visitConditionalExpression(ConditionalExpressionTree node, Void unused) {
            Object condition = evaluate(node.getCondition()).constant();
            scan(node.getCondition(), unused);
            if (condition instanceof Boolean known) scan(known ? node.getTrueExpression() : node.getFalseExpression(), unused);
            else {
                Map<String, Value> before = new HashMap<>(values);
                scan(node.getTrueExpression(), unused);
                Map<String, Value> yes = new HashMap<>(values);
                values = new HashMap<>(before);
                scan(node.getFalseExpression(), unused);
                for (String name : before.keySet()) values.put(name, Value.merge(yes.get(name), values.get(name)));
            }
            return null;
        }

        @Override public Void visitIf(IfTree node, Void unused) {
            Object condition = evaluate(node.getCondition()).constant();
            scan(node.getCondition(), unused);
            if (condition instanceof Boolean known) {
                scan(known ? node.getThenStatement() : node.getElseStatement(), unused);
                return null;
            }
            Map<String, Value> before = new HashMap<>(values);
            assume(node.getCondition(), true);
            scan(node.getThenStatement(), unused);
            Map<String, Value> thenValues = new HashMap<>(values);
            Flow thenFlow = flow;
            flow = Flow.NORMAL;
            values = new HashMap<>(before);
            assume(node.getCondition(), false);
            scan(node.getElseStatement(), unused);
            Flow elseFlow = flow;
            if (elseFlow != Flow.NORMAL && thenFlow == Flow.NORMAL) values = thenValues;
            else if (thenFlow == Flow.NORMAL) for (String name : before.keySet()) values.put(name, Value.merge(thenValues.get(name), values.get(name)));
            flow = thenFlow == Flow.NORMAL || elseFlow == Flow.NORMAL ? Flow.NORMAL : thenFlow == elseFlow ? thenFlow : Flow.STOP;
            return null;
        }

        private void assume(ExpressionTree condition, boolean truth) {
            if (expressionEffects(condition)) return;
            constraints(condition, truth).forEach((name, value) -> {
                if (!mutableFields.contains(name) && values.containsKey(name)) values.put(name, value.at(line(condition) + "행: 고정 허용 값과의 비교"));
            });
        }

        private Map<String, Value> constraints(ExpressionTree condition, boolean truth) {
            if (condition instanceof ParenthesizedTree p) return constraints(p.getExpression(), truth);
            if (condition instanceof UnaryTree unary && unary.getKind() == Tree.Kind.LOGICAL_COMPLEMENT) return constraints(unary.getExpression(), !truth);
            if (condition instanceof BinaryTree binary && (binary.getKind() == Tree.Kind.CONDITIONAL_AND || binary.getKind() == Tree.Kind.CONDITIONAL_OR)) {
                Map<String, Value> left = new HashMap<>(constraints(binary.getLeftOperand(), truth));
                Map<String, Value> right = constraints(binary.getRightOperand(), truth);
                boolean both = truth == (binary.getKind() == Tree.Kind.CONDITIONAL_AND);
                if (!both) left.keySet().retainAll(right.keySet());
                right.forEach((name, value) -> { if (both || left.containsKey(name)) left.merge(name, value, Value::merge); });
                return left;
            }
            if (truth && condition instanceof MethodInvocationTree call && methodName(call).equals("equals") && pureStringCall(call) && call.getArguments().size() == 1) {
                ExpressionTree target = receiver(call), argument = call.getArguments().get(0);
                if (target instanceof IdentifierTree id && evaluate(argument).constant() instanceof String literal)
                    return Map.of(id.getName().toString(), Value.literal(literal));
                if (argument instanceof IdentifierTree id && evaluate(target).constant() instanceof String literal)
                    return Map.of(id.getName().toString(), Value.literal(literal));
            }
            return Map.of();
        }

        @Override public Void visitWhileLoop(WhileLoopTree node, Void unused) {
            Object condition = evaluate(node.getCondition()).constant();
            scan(node.getCondition(), unused);
            if (Boolean.FALSE.equals(condition)) return null;
            if (Boolean.TRUE.equals(condition) && endsInBreak(node.getStatement())) {
                ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
                scan(node.getStatement(), unused); exitScopes.pop();
                finishExactLoop(scope);
                return null;
            }
            Map<String, Value> before = new HashMap<>(values);
            invalidateLoopWrites(List.of(node.getCondition(), node.getStatement()));
            ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
            scan(node.getStatement(), unused);
            exitScopes.pop();
            mergePaths(before); mergeExits(scope);
            flow = Flow.NORMAL;
            return null;
        }

        @Override public Void visitDoWhileLoop(DoWhileLoopTree node, Void unused) {
            Map<String, Value> before = new HashMap<>(values);
            invalidateLoopWrites(List.of(node.getCondition(), node.getStatement()));
            ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
            scan(node.getStatement(), unused);
            if (flow == Flow.NORMAL || flow == Flow.CONTINUE) { flow = Flow.NORMAL; scan(node.getCondition(), unused); }
            exitScopes.pop(); mergePaths(before); mergeExits(scope); flow = Flow.NORMAL;
            return null;
        }

        @Override public Void visitForLoop(ForLoopTree node, Void unused) {
            Map<String, Value> before = new HashMap<>(values);
            Map<String, String> beforeTypes = new HashMap<>(types);
            scan(node.getInitializer(), unused);
            int exactIterations = boundedIterations(node);
            Object condition = node.getCondition() == null ? true : evaluate(node.getCondition()).constant();
            scan(node.getCondition(), unused);
            if (!Boolean.FALSE.equals(condition)) {
                if (exactIterations >= 0) {
                    ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
                    for (int iteration = 0; iteration < exactIterations; iteration++) {
                        int continueStart = scope.continues().size();
                        scan(node.getStatement(), unused);
                        List<Map<String, Value>> continued = scope.continues().subList(continueStart, scope.continues().size());
                        if (flow != Flow.NORMAL && !continued.isEmpty()) values = new HashMap<>(continued.get(0));
                        mergeStates(continued);
                        if (flow != Flow.NORMAL && continued.isEmpty()) break;
                        flow = Flow.NORMAL; scan(node.getUpdate(), unused);
                    }
                    exitScopes.pop(); finishExactLoop(scope);
                } else {
                    Map<String, Value> entered = new HashMap<>(values);
                    List<Tree> repeated = new ArrayList<>(); repeated.add(node.getStatement());
                    if (node.getCondition() != null) repeated.add(node.getCondition()); repeated.addAll(node.getUpdate());
                    invalidateLoopWrites(repeated);
                    ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
                    scan(node.getStatement(), unused);
                    if (flow == Flow.NORMAL || flow == Flow.CONTINUE) { flow = Flow.NORMAL; scan(node.getUpdate(), unused); }
                    exitScopes.pop(); mergePaths(entered); mergeExits(scope);
                    flow = Flow.NORMAL;
                }
            }
            for (StatementTree initializer : node.getInitializer()) if (initializer instanceof VariableTree v) {
                String name = v.getName().toString();
                if (before.containsKey(name)) values.put(name, before.get(name)); else values.remove(name);
                if (beforeTypes.containsKey(name)) types.put(name, beforeTypes.get(name)); else types.remove(name);
            }
            return null;
        }

        @Override public Void visitEnhancedForLoop(EnhancedForLoopTree node, Void unused) {
            Map<String, Value> before = new HashMap<>(values);
            Map<String, String> beforeTypes = new HashMap<>(types);
            scan(node.getExpression(), unused);
            invalidateLoopWrites(List.of(node.getStatement()));
            Value iterable = evaluate(node.getExpression());
            scan(node.getVariable(), unused);
            if (iterable.heap() != null && iterable.heap().known() && iterable.heap().list()) {
                Value item = null;
                for (Value entry : iterable.heap().items()) item = Value.merge(item, entry);
                if (item != null) values.put(node.getVariable().getName().toString(), item);
            }
            ExitScope scope = new ExitScope(true, new ArrayList<>()); exitScopes.push(scope);
            scan(node.getStatement(), unused);
            exitScopes.pop(); mergePaths(before); mergeExits(scope); flow = Flow.NORMAL;
            String name = node.getVariable().getName().toString();
            if (before.containsKey(name)) values.put(name, before.get(name)); else values.remove(name);
            if (beforeTypes.containsKey(name)) types.put(name, beforeTypes.get(name)); else types.remove(name);
            return null;
        }

        @Override public Void visitTry(TryTree node, Void unused) {
            for (Tree resource : node.getResources()) scan(resource, unused);
            Map<String, Value> before = new HashMap<>(values);
            scan(node.getBlock(), unused);
            Map<String, Value> merged = new HashMap<>(values);
            Flow combinedFlow = flow;
            for (CatchTree caught : node.getCatches()) {
                flow = Flow.NORMAL;
                values = new HashMap<>(before);
                // An exception can occur after any intermediate write, rather than only
                // before the try block or after its final statement.
                invalidateLoopWrites(List.of(node.getBlock()));
                scan(caught, unused);
                combinedFlow = combinedFlow == Flow.NORMAL || flow == Flow.NORMAL ? Flow.NORMAL : combinedFlow == flow ? flow : Flow.STOP;
                for (String name : before.keySet()) merged.put(name, Value.merge(merged.get(name), values.get(name)));
            }
            values = merged;
            flow = Flow.NORMAL;
            scan(node.getFinallyBlock(), unused);
            if (flow == Flow.NORMAL) flow = combinedFlow;
            return null;
        }

        @Override public Void visitCase(CaseTree node, Void unused) {
            if (node.getStatements() == null) scan(node.getBody(), unused);
            else for (StatementTree statement : node.getStatements()) {
                if (flow != Flow.NORMAL) break;
                scan(statement, unused);
            }
            return null;
        }

        @Override public Void visitSwitch(SwitchTree node, Void unused) {
            Object selector = evaluate(node.getExpression()).constant();
            scan(node.getExpression(), unused);
            int selected = selector == JavaConstant.UNKNOWN ? -2 : selectedCase(node.getCases(), selector);
            ExitScope scope = new ExitScope(false, new ArrayList<>()); exitScopes.push(scope);
            if (selected != -2) {
                for (int i = selected; i >= 0 && i < node.getCases().size(); i++) {
                    CaseTree branch = node.getCases().get(i);
                    scan(branch, unused);
                    if (flow != Flow.NORMAL || branch.getCaseKind() == CaseTree.CaseKind.RULE) break;
                }
                exitScopes.pop();
                if (flow == Flow.BREAK) { flow = Flow.NORMAL; mergeExits(scope); }
                return null;
            }
            Map<String, Value> before = new HashMap<>(values);
            boolean hasDefault = node.getCases().stream().anyMatch(this::defaultCase);
            Map<String, Value> merged = hasDefault ? new HashMap<>() : new HashMap<>(before);
            Map<String, Value> fallthrough = null;
            for (int i = 0; i < node.getCases().size(); i++) {
                CaseTree branch = node.getCases().get(i);
                flow = Flow.NORMAL;
                values = new HashMap<>(before);
                if (fallthrough != null) mergePaths(fallthrough);
                scan(branch, unused);
                if (flow == Flow.BREAK || flow == Flow.NORMAL && (branch.getCaseKind() == CaseTree.CaseKind.RULE || i == node.getCases().size() - 1))
                    for (String name : before.keySet()) merged.put(name, Value.merge(merged.get(name), values.get(name)));
                fallthrough = flow == Flow.NORMAL && branch.getCaseKind() == CaseTree.CaseKind.STATEMENT ? new HashMap<>(values) : null;
            }
            for (Map<String, Value> exit : scope.exits()) for (String name : before.keySet())
                merged.put(name, Value.merge(merged.get(name), exit.get(name)));
            values = merged;
            exitScopes.pop(); flow = merged.isEmpty() && hasDefault ? Flow.STOP : Flow.NORMAL;
            return null;
        }

        private void mergeExits(ExitScope scope) {
            mergeStates(scope.exits()); mergeStates(scope.continues());
        }

        private void mergeStates(List<Map<String, Value>> states) {
            for (Map<String, Value> exit : states)
                for (String name : new ArrayList<>(values.keySet())) values.put(name, Value.merge(values.get(name), exit.get(name)));
        }

        private void finishExactLoop(ExitScope scope) {
            if (flow != Flow.NORMAL && !scope.exits().isEmpty()) values = new HashMap<>(scope.exits().get(0));
            mergeStates(scope.exits());
            if (!scope.exits().isEmpty() || flow == Flow.BREAK || flow == Flow.CONTINUE) flow = Flow.NORMAL;
        }

        private boolean endsInBreak(StatementTree statement) {
            List<? extends StatementTree> statements = statement instanceof BlockTree block ? block.getStatements() : List.of(statement);
            if (statements.isEmpty() || !(statements.get(statements.size() - 1) instanceof BreakTree last) || last.getLabel() != null) return false;
            boolean[] continues = {false};
            new TreeScanner<Void, Void>() {
                @Override public Void visitContinue(ContinueTree node, Void unused) { continues[0] = true; return null; }
            }.scan(statement, null);
            return !continues[0];
        }

        private int boundedIterations(ForLoopTree node) {
            if (node.getInitializer().size() != 1 || !(node.getInitializer().get(0) instanceof VariableTree variable)
                    || !variable.getType().toString().equals("int") || node.getUpdate().size() != 1
                    || !(node.getUpdate().get(0).getExpression() instanceof UnaryTree update)
                    || !(update.getExpression() instanceof IdentifierTree counter) || !counter.getName().contentEquals(variable.getName())
                    || !(node.getCondition() instanceof BinaryTree condition) || !(condition.getLeftOperand() instanceof IdentifierTree left)
                    || !left.getName().contentEquals(variable.getName()) || !Set.of(Tree.Kind.LESS_THAN, Tree.Kind.LESS_THAN_EQUAL, Tree.Kind.GREATER_THAN, Tree.Kind.GREATER_THAN_EQUAL).contains(condition.getKind())) return -1;
            int step = switch (update.getKind()) { case PREFIX_INCREMENT, POSTFIX_INCREMENT -> 1; case PREFIX_DECREMENT, POSTFIX_DECREMENT -> -1; default -> 0; };
            if (step == 0 || !(evaluate(variable.getInitializer()).constant() instanceof Integer start)
                    || !(evaluate(condition.getRightOperand()).constant() instanceof Integer bound)) return -1;
            boolean[] unsafe = {false};
            new TreeScanner<Void, Void>() {
                @Override public Void visitIdentifier(IdentifierTree id, Void unused) { unsafe[0] = true; return null; }
            }.scan(condition.getRightOperand(), null);
            new TreeScanner<Void, Void>() {
                private void write(ExpressionTree target) { if (variableName(target).equals(counter.getName().toString())) unsafe[0] = true; }
                @Override public Void visitAssignment(AssignmentTree n, Void v) { write(n.getVariable()); return super.visitAssignment(n, v); }
                @Override public Void visitCompoundAssignment(CompoundAssignmentTree n, Void v) { write(n.getVariable()); return super.visitCompoundAssignment(n, v); }
                @Override public Void visitUnary(UnaryTree n, Void v) { if (Set.of(Tree.Kind.PREFIX_INCREMENT, Tree.Kind.POSTFIX_INCREMENT, Tree.Kind.PREFIX_DECREMENT, Tree.Kind.POSTFIX_DECREMENT).contains(n.getKind())) write(n.getExpression()); return super.visitUnary(n, v); }
            }.scan(node.getStatement(), null);
            if (unsafe[0]) return -1;
            int count = 0;
            while (Boolean.TRUE.equals(JavaConstant.binary(condition.getKind(), start, bound))) {
                if (++count > 8) return -1;
                start += step;
            }
            return count;
        }

        private void invalidateLoopWrites(List<? extends Tree> repeated) {
            Set<String> written = new HashSet<>(); Set<Long> heaps = new HashSet<>(), builders = new HashSet<>();
            boolean[] unknownAlias = {false};
            new TreeScanner<Void, Void>() {
                private void mutate(ExpressionTree expression) {
                    Value value = evaluate(expression);
                    if (value.heap() != null) heaps.add(value.heap().id());
                    else if (value.builderId() != 0) builders.add(value.builderId());
                    else unknownAlias[0] = true;
                }
                private void write(ExpressionTree expression) {
                    if (expression instanceof ArrayAccessTree access) mutate(access.getExpression());
                    else written.add(variableName(expression));
                }
                @Override public Void visitAssignment(AssignmentTree node, Void unused) { write(node.getVariable()); return super.visitAssignment(node, unused); }
                @Override public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) { write(node.getVariable()); return super.visitCompoundAssignment(node, unused); }
                @Override public Void visitUnary(UnaryTree node, Void unused) {
                    if (Set.of(Tree.Kind.PREFIX_INCREMENT, Tree.Kind.POSTFIX_INCREMENT, Tree.Kind.PREFIX_DECREMENT, Tree.Kind.POSTFIX_DECREMENT).contains(node.getKind())) write(node.getExpression());
                    return super.visitUnary(node, unused);
                }
                @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    String name = methodName(call); ExpressionTree target = receiver(call);
                    if (target != null && !Set.of("get", "getOrDefault", "size", "isEmpty", "contains", "containsKey", "containsValue", "length", "charAt", "substring", "toString", "split").contains(name)) {
                        Value object = evaluate(target);
                        if (object.heap() != null || object.builderId() != 0) mutate(target);
                    }
                    for (ExpressionTree argument : call.getArguments()) {
                        Value value = evaluate(argument);
                        if (value.heap() != null || value.builderId() != 0) mutate(argument);
                    }
                    written.addAll(mutableFields);
                    return super.visitMethodInvocation(call, unused);
                }
                @Override public Void visitClass(ClassTree node, Void unused) { return null; }
                @Override public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) { return null; }
            }.scan(repeated, null);
            for (long id : heaps) {
                values.replaceAll((name, value) -> invalidateHeap(value, id, 0));
            }
            for (long id : builders) replaceBuilder(id, Value.unknown("loopMutation"));
            if (unknownAlias[0]) values.replaceAll((name, value) -> value.heap() == null ? value : Value.reference(value.heap().unknown()));
            for (String name : written) if (values.containsKey(name)) values.put(name, Value.unknown(name));
        }

        private Value invalidateHeap(Value value, long id, int depth) {
            if (value.heap() == null) return value;
            Heap heap = value.heap();
            if (heap.id() == id || depth > 12) return Value.reference(heap.unknown());
            Map<Object, Value> entries = new HashMap<>();
            heap.entries().forEach((key, item) -> entries.put(key, invalidateHeap(item, id, depth + 1)));
            List<Value> items = heap.items().stream().map(item -> invalidateHeap(item, id, depth + 1)).toList();
            return Value.reference(new Heap(heap.id(), heap.list(), entries, items, heap.known()));
        }

        private void mergePaths(Map<String, Value> before) {
            for (String name : before.keySet()) values.put(name, Value.merge(before.get(name), values.get(name)));
        }

        @Override public Void visitAnnotation(AnnotationTree node, Void unused) {
            String annotation = node.getAnnotationType().toString();
            if (ANNOTATIONS.contains(simpleName(annotation)) && (mybatisImported || annotation.startsWith("org.apache.ibatis.annotations."))) {
                for (ExpressionTree argument : node.getArguments()) {
                    ExpressionTree expression = argument instanceof AssignmentTree assignment ? assignment.getExpression() : argument;
                    Value sql = Value.literal("");
                    if (expression instanceof NewArrayTree array && array.getInitializers() != null)
                        for (ExpressionTree item : array.getInitializers()) sql = sql.plus(evaluate(item)).plus(Value.literal(" "));
                    else sql = evaluate(expression);
                    if (MYBATIS.matcher(sql.text()).find()) addMyBatis(node, sql);
                }
            }
            return super.visitAnnotation(node, unused);
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            String method = methodName(node);
            ExpressionTree receiver = receiver(node);
            Value appended = "append".equals(method) && receiver != null ? evaluate(node) : null;
            Value receiverBefore = receiver == null ? null : evaluate(receiver);
            List<Value> arguments = node.getArguments().stream().map(this::evaluate).toList();
            String root = rootVariable(receiver);
            boolean builder = root != null && typeOf(root).matches(".*String(Buffer|Builder).*?");
            if (!summarizing && !node.getArguments().isEmpty() && isSink(node)) {
                ExpressionTree argument = node.getArguments().get(0);
                Value sql = evaluate(argument);
                // Callback-style template APIs do not take a SQL string.
                if (sql.dynamic() && !(argument instanceof LambdaExpressionTree) && !(argument instanceof MemberReferenceTree)
                        && !(argument instanceof NewClassTree)) addSql(node, sql);
            }
            super.visitMethodInvocation(node, unused);
            if (builder && !isNestedReceiver() && receiverBefore != null) {
                Value content = appended != null ? appended : Value.unknown("mutatedBuilder");
                if (!Set.of("toString", "length", "charAt", "substring", "capacity", "indexOf", "lastIndexOf", "chars", "codePoints").contains(method))
                    replaceBuilder(receiverBefore.builderId(), content.at(line(node) + "행: " + root + "." + method + " 문자열 누적"));
            }
            Value object = receiver == null ? null : evaluate(receiver);
            if (object != null && object.heap() != null) updateCollection(object.heap(), method, arguments, node);
            else if (root != null && typeOf(root).matches(".*(?:Map|List|Collection)(?:<.*>)?")) {
                if (!Set.of("get", "size", "isEmpty", "contains", "containsKey", "containsValue").contains(method))
                    values.replaceAll((name, value) -> value.heap() == null ? value : Value.reference(value.heap().unknown()));
            }
            // A collection passed to an unknown method may be mutated through an alias.
            for (Value argument : arguments) {
                escape(argument, 0);
            }
            boolean pureString = pureStringCall(node);
            if (!pureString && (receiverBefore == null || receiverBefore.heap() == null && receiverBefore.builderId() == 0)) {
                JavaSourceIndex.SourceMethod target = resolveMethod(node);
                if (target == null || summaryEffects.getOrDefault(summaryKey(target), true)) externalEffects = true;
            }
            if (!pureString) for (String field : mutableFields) values.put(field, Value.unknown(field));
            return null;
        }

        private void escape(Value value, int depth) {
            if (depth > 12) return;
            if (value.heap() != null) {
                Heap heap = value.heap();
                for (Value item : heap.entries().values()) escape(item, depth + 1);
                for (Value item : heap.items()) escape(item, depth + 1);
                replaceHeap(heap.id(), heap.unknown());
            }
            if (value.builderId() != 0) replaceBuilder(value.builderId(), Value.unknown("escapedBuilder"));
        }

        private boolean externalWrite(ExpressionTree expression) {
            if (expression instanceof IdentifierTree || expression instanceof MemberSelectTree select && select.getExpression().toString().equals("this"))
                return mutableFields.contains(variableName(expression));
            if (expression instanceof ArrayAccessTree access) return evaluate(access.getExpression()).heap() == null;
            return true;
        }

        private boolean pureStringCall(MethodInvocationTree call) {
            ExpressionTree target = receiver(call);
            if (target == null) return false;
            String type = inferredType(target);
            return (type.equals("String") || type.equals("java.lang.String")) && standardType(type, "java.lang.String")
                    || target instanceof LiteralTree literal && literal.getValue() instanceof String
                    || standardType(target.toString(), "java.lang.String") && Set.of("format", "valueOf", "join").contains(methodName(call))
                    && call.getArguments().stream().allMatch(a -> evaluate(a).constant() != JavaConstant.UNKNOWN || Set.of("String", "java.lang.String", "byte", "short", "int", "long", "float", "double", "boolean", "char").contains(inferredType(a)));
        }

        private boolean expressionEffects(Tree expression) {
            if (expression == null) return false;
            boolean[] effects = {false};
            new TreeScanner<Void, Void>() {
                @Override public Void visitAssignment(AssignmentTree node, Void unused) { effects[0] = true; return null; }
                @Override public Void visitCompoundAssignment(CompoundAssignmentTree node, Void unused) { effects[0] = true; return null; }
                @Override public Void visitUnary(UnaryTree node, Void unused) {
                    if (Set.of(Tree.Kind.PREFIX_INCREMENT, Tree.Kind.POSTFIX_INCREMENT, Tree.Kind.PREFIX_DECREMENT, Tree.Kind.POSTFIX_DECREMENT).contains(node.getKind())) effects[0] = true;
                    return super.visitUnary(node, unused);
                }
                @Override public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    ExpressionTree target = receiver(call);
                    boolean read = target != null && Set.of("get", "getOrDefault", "size", "isEmpty", "containsKey", "containsValue", "toString", "length", "charAt", "substring", "split").contains(methodName(call))
                            && (evaluate(target).heap() != null || evaluate(target).builderId() != 0);
                    if (!read && !pureStringCall(call)) {
                        JavaSourceIndex.SourceMethod method = resolveMethod(call);
                        if (method == null || summaryEffects.getOrDefault(summaryKey(method), true)) effects[0] = true;
                    }
                    return super.visitMethodInvocation(call, unused);
                }
                @Override public Void visitLambdaExpression(LambdaExpressionTree node, Void unused) { return null; }
                @Override public Void visitClass(ClassTree node, Void unused) { return null; }
                @Override public Void visitNewClass(NewClassTree node, Void unused) {
                    ExpressionTree roundTrip = roundTripInput(node);
                    if (roundTrip != null) return scan(roundTrip, unused);
                    String type = node.getIdentifier().toString().replaceAll("<.*>", "");
                    boolean known = node.getClassBody() == null && (standardType(type, "java.lang.StringBuilder") || standardType(type, "java.lang.StringBuffer")
                            || Set.of("java.util.HashMap", "java.util.LinkedHashMap", "java.util.Hashtable", "java.util.ArrayList", "java.util.LinkedList").stream().anyMatch(q -> standardType(type, q)));
                    known |= trivialConstruction(node);
                    if (!known) effects[0] = true;
                    return super.visitNewClass(node, unused);
                }
            }.scan(expression, null);
            return effects[0];
        }

        private void replaceBuilder(long id, Value content) {
            values.replaceAll((name, value) -> replaceBuilder(value, id, content, 0));
        }

        private Value replaceBuilder(Value value, long id, Value content, int depth) {
            if (value.builderId() != 0 && (id <= 0 || value.builderId() == id)) return content.builder(value.builderId());
            if (value.heap() == null) return value;
            if (depth > 12) return Value.reference(value.heap().unknown());
            Heap heap = value.heap(); Map<Object, Value> entries = new HashMap<>();
            heap.entries().forEach((key, item) -> entries.put(key, replaceBuilder(item, id, content, depth + 1)));
            List<Value> items = heap.items().stream().map(item -> replaceBuilder(item, id, content, depth + 1)).toList();
            return Value.reference(new Heap(heap.id(), heap.list(), entries, items, heap.known()));
        }

        private Value collectionResult(Heap heap, String method, List<Value> args, MethodInvocationTree call) {
            if (!heap.known()) return Value.unknown("collectionContent");
            Object key = args.isEmpty() ? JavaConstant.UNKNOWN : args.get(0).constant();
            if (method.equals("size") && args.isEmpty()) return Value.constant(heap.list() ? heap.items().size() : heap.entries().size());
            if (method.equals("isEmpty") && args.isEmpty()) return Value.constant(heap.list() ? heap.items().isEmpty() : heap.entries().isEmpty());
            if (!heap.list()) {
                if (method.equals("containsKey") && key != JavaConstant.UNKNOWN) return Value.constant(heap.entries().containsKey(key));
                if (Set.of("get", "put", "remove", "replace", "getOrDefault").contains(method) && key != JavaConstant.UNKNOWN)
                    return heap.entries().getOrDefault(key, method.equals("getOrDefault") && args.size() == 2 ? args.get(1) : Value.constant(null));
                if (Set.of("get", "getOrDefault").contains(method) && key == JavaConstant.UNKNOWN && !call.getArguments().isEmpty()
                        && safeCollectionKey(call.getArguments().get(0))) {
                    Value result = method.equals("getOrDefault") && args.size() == 2 ? args.get(1) : Value.constant(null);
                    for (Value item : heap.entries().values()) result = Value.merge(result, item);
                    return result;
                }
            } else if (Set.of("get", "set", "remove").contains(method) && key instanceof Integer index && index >= 0 && index < heap.items().size()) {
                return heap.items().get(index);
            } else if (heap.list() && method.equals("get") && !call.getArguments().isEmpty() && safeCollectionKey(call.getArguments().get(0))) {
                Value result = null;
                for (Value item : heap.items()) result = Value.merge(result, item);
                return result == null ? Value.unknown("emptyCollection") : result;
            }
            return Value.unknown("collectionResult");
        }

        private boolean safeCollectionKey(ExpressionTree key) {
            Object constant = evaluate(key).constant();
            if (constant == null || constant instanceof String || constant instanceof Number || constant instanceof Boolean || constant instanceof Character) return true;
            String type = inferredType(key);
            return Set.of("String", "java.lang.String", "byte", "short", "int", "long", "float", "double", "char", "boolean").contains(type)
                    && (!type.endsWith("String") || standardType(type, "java.lang.String"));
        }

        private void updateCollection(Heap heap, String method, List<Value> args, MethodInvocationTree call) {
            if (!heap.known()) return;
            if (Set.of("get", "getOrDefault", "size", "isEmpty", "containsKey", "containsValue").contains(method)) return;
            Heap next = heap.unknown();
            Object key = args.isEmpty() ? JavaConstant.UNKNOWN : args.get(0).constant();
            if (method.equals("clear") && args.isEmpty()) next = new Heap(heap.id(), heap.list(), Map.of(), List.of(), true);
            else if (!heap.list()) {
                Map<Object, Value> entries = new HashMap<>(heap.entries());
                if ((method.equals("put") || method.equals("replace")) && args.size() == 2 && key != JavaConstant.UNKNOWN && entries.size() < 64) {
                    if (method.equals("put") || entries.containsKey(key)) {
                        Value value = args.get(1);
                        entries.put(key, value.heap() != null && value.heap().id() == heap.id() ? Value.unknown("cyclicCollection") : value);
                    }
                    next = new Heap(heap.id(), false, entries, List.of(), true);
                } else if (method.equals("remove") && args.size() == 1 && key != JavaConstant.UNKNOWN) {
                    entries.remove(key); next = new Heap(heap.id(), false, entries, List.of(), true);
                }
            } else {
                List<Value> items = new ArrayList<>(heap.items());
                if (method.equals("add") && args.size() == 1 && items.size() < 64) {
                    Value value = args.get(0);
                    items.add(value.heap() != null && value.heap().id() == heap.id() ? Value.unknown("cyclicCollection") : value);
                    next = new Heap(heap.id(), true, Map.of(), items, true);
                } else if (key instanceof Integer index && index >= 0) {
                    if (method.equals("add") && args.size() == 2 && index <= items.size() && items.size() < 64) {
                        items.add(index, args.get(1)); next = new Heap(heap.id(), true, Map.of(), items, true);
                    } else if (method.equals("set") && args.size() == 2 && index < items.size()) {
                        items.set(index, args.get(1)); next = new Heap(heap.id(), true, Map.of(), items, true);
                    } else if (method.equals("remove") && args.size() == 1 && index < items.size() && primitiveExpression(call.getArguments().get(0))) {
                        items.remove((int) index); next = new Heap(heap.id(), true, Map.of(), items, true);
                    }
                }
            }
            replaceHeap(heap.id(), next);
        }

        private void replaceHeap(long id, Heap heap) {
            values.replaceAll((name, value) -> replaceHeap(value, id, heap, 0));
        }

        private Value replaceHeap(Value value, long id, Heap replacement, int depth) {
            if (value.heap() == null) return value;
            if (depth > 12) return Value.unknown("nestedCollection");
            Heap heap = value.heap();
            if (heap.id() == id) return new Value(value.parts(), value.trace(), JavaConstant.UNKNOWN, replacement);
            Map<Object, Value> entries = new HashMap<>();
            heap.entries().forEach((key, item) -> entries.put(key, replaceHeap(item, id, replacement, depth + 1)));
            List<Value> items = heap.items().stream().map(item -> replaceHeap(item, id, replacement, depth + 1)).toList();
            return new Value(value.parts(), value.trace(), JavaConstant.UNKNOWN, new Heap(heap.id(), heap.list(), entries, items, heap.known()));
        }

        private boolean isNestedReceiver() {
            TreePath parent = getCurrentPath().getParentPath();
            return parent != null && parent.getLeaf() instanceof MemberSelectTree;
        }

        private boolean isSink(MethodInvocationTree call) {
            String name = methodName(call);
            if (!sqlMethod(name)) return false;
            ExpressionTree receiver = receiver(call);
            if (receiver == null) return false;
            String type = inferredType(receiver);
            String lowerType = type.toLowerCase(Locale.ROOT);
            boolean jdbc = lowerType.matches(".*(?:^|[.$])(?:statement|preparedstatement|callablestatement)$")
                    || type.endsWith("Statement");
            boolean connection = type.endsWith("Connection");
            boolean spring = type.contains("JdbcTemplate") || type.contains("JdbcOperations")
                    || type.contains("NamedParameterJdbc");
            boolean jpa = type.endsWith("EntityManager") || type.endsWith("Session");
            if (JDBC_SINKS.contains(name) && jdbc) return true;
            if (CONNECTION_SINKS.contains(name) && connection) return true;
            if (SPRING_SINKS.contains(name) && spring) return true;
            if (JPA_SINKS.contains(name) && jpa) return true;
            // Unresolved receivers are considered only when the argument itself contains a SQL command.
            return type.isEmpty() && SQL_START.matcher(evaluate(call.getArguments().get(0)).text()).matches();
        }

        private String inferredType(ExpressionTree expression) {
            if (expression instanceof LiteralTree literal) return constantType(literal.getValue());
            if (expression instanceof IdentifierTree id) return typeOf(id.getName().toString());
            if (expression instanceof MemberSelectTree select) {
                if (select.getExpression().toString().equals("this")) return typeOf(select.getIdentifier().toString());
                String receiverType = inferredType(select.getExpression());
                String ownerType = index.resolveType(receiverType.isEmpty() ? select.getExpression().toString() : receiverType, owner, packageName, imports);
                JavaSourceIndex.SourceClass declaring = index.get(ownerType);
                return declaring == null ? "" : declaring.fieldTypes().getOrDefault(select.getIdentifier().toString(), "");
            }
            if (expression instanceof ParenthesizedTree p) return inferredType(p.getExpression());
            if (expression instanceof TypeCastTree cast) return cast.getType().toString();
            if (expression instanceof NewClassTree created) return created.getIdentifier().toString();
            if (expression instanceof BinaryTree binary && binary.getKind() == Tree.Kind.PLUS
                    && (Set.of("String", "java.lang.String").contains(inferredType(binary.getLeftOperand()))
                    || Set.of("String", "java.lang.String").contains(inferredType(binary.getRightOperand())))) return "java.lang.String";
            if (expression instanceof MethodInvocationTree call) return switch (methodName(call)) {
                case "createStatement" -> "java.sql.Statement";
                case "prepareStatement" -> "java.sql.PreparedStatement";
                case "prepareCall" -> "java.sql.CallableStatement";
                case "getConnection" -> "java.sql.Connection";
                case "getJdbcTemplate" -> "JdbcTemplate";
                case "append" -> receiver(call) == null ? "" : inferredType(receiver(call));
                case "length" -> receiver(call) != null && Set.of("String", "java.lang.String").contains(inferredType(receiver(call))) ? "int" : "";
                default -> {
                    JavaSourceIndex.SourceMethod target = declaredMethod(call);
                    yield target == null ? "" : target.method().returnType();
                }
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
        private boolean primitiveExpression(ExpressionTree expression) {
            if (expression instanceof ParenthesizedTree p) return primitiveExpression(p.getExpression());
            if (expression instanceof LiteralTree literal) return literal.getValue() instanceof Number || literal.getValue() instanceof Character || literal.getValue() instanceof Boolean;
            if (expression instanceof IdentifierTree id) return Set.of("byte", "short", "int", "long", "float", "double", "char", "boolean").contains(typeOf(id.getName().toString()));
            if (expression instanceof TypeCastTree cast) return Set.of("byte", "short", "int", "long", "float", "double", "char", "boolean").contains(cast.getType().toString());
            return expression instanceof BinaryTree || expression instanceof UnaryTree
                    || expression instanceof MethodInvocationTree call && Set.of("length", "charAt", "equals", "isEmpty", "equalsIgnoreCase", "contains", "startsWith", "endsWith").contains(methodName(call));
        }
        private int selectedCase(List<? extends CaseTree> cases, Object selector) {
            if (cases.stream().anyMatch(c -> c.getExpressions().isEmpty() && !defaultCase(c))) return -2;
            int fallback = -1;
            for (int i = 0; i < cases.size(); i++) {
                List<? extends ExpressionTree> labels = cases.get(i).getExpressions();
                if (defaultCase(cases.get(i))) fallback = i;
                for (ExpressionTree label : labels) {
                    Object key = evaluate(label).constant();
                    if (Objects.equals(selector, key) || Boolean.TRUE.equals(JavaConstant.binary(Tree.Kind.EQUAL_TO, selector, key))) return i;
                }
            }
            return fallback;
        }
        private boolean defaultCase(CaseTree branch) {
            String text = branch.toString().stripLeading();
            return text.startsWith("default") || Pattern.compile("^case\\s+null\\s*,\\s*default(?:\\s|:|-)").matcher(text).find();
        }
        private String variableName(ExpressionTree tree) {
            if (tree instanceof MemberSelectTree select && select.getExpression().toString().equals("this")) return select.getIdentifier().toString();
            return tree.toString();
        }
        private String rootVariable(ExpressionTree tree) {
            if (tree instanceof IdentifierTree id) return id.getName().toString();
            if (tree instanceof MemberSelectTree select && select.getExpression().toString().equals("this")) return select.getIdentifier().toString();
            if (tree instanceof MethodInvocationTree call) return rootVariable(receiver(call));
            return null;
        }

        private Value evaluate(ExpressionTree expression) {
            return evaluate(expression, 0);
        }
        private Value evaluate(ExpressionTree expression, int depth) {
            if (expression == null) return Value.literal("");
            if (depth > 80) return Value.unknown("complexExpression");
            if (expression instanceof LiteralTree literal) return Value.constant(literal.getValue());
            if (expression instanceof IdentifierTree id) {
                Value local = values.get(id.getName().toString());
                return local == null ? constantField(owner, id.getName().toString()) : local;
            }
            if (expression instanceof ParenthesizedTree p) return evaluate(p.getExpression(), depth + 1);
            if (expression instanceof TypeCastTree cast) return coerce(evaluate(cast.getExpression(), depth + 1), cast.getType().toString());
            if (expression instanceof UnaryTree unary) {
                Object constant = JavaConstant.unary(unary.getKind(), evaluate(unary.getExpression(), depth + 1).constant());
                return constant == JavaConstant.UNKNOWN ? Value.unknown(expression.toString()) : Value.constant(constant);
            }
            if (expression instanceof MemberSelectTree select) {
                if (select.getExpression().toString().equals("this")) return values.getOrDefault(select.getIdentifier().toString(), Value.unknown(select.toString()));
                Value array = evaluate(select.getExpression(), depth + 1);
                if (select.getIdentifier().contentEquals("length") && array.heap() != null && array.heap().list() && array.heap().known())
                    return Value.constant(array.heap().items().size());
                String target = index.resolveType(select.getExpression().toString(), owner, packageName, imports);
                return constantField(target, select.getIdentifier().toString());
            }
            if (expression instanceof ArrayAccessTree access) {
                Value array = evaluate(access.getExpression(), depth + 1);
                if (array.heap() == null || !array.heap().known() || !array.heap().list()) return Value.unknown(expression.toString());
                Object key = evaluate(access.getIndex(), depth + 1).constant();
                if (key instanceof Integer i && i >= 0 && i < array.heap().items().size()) return array.heap().items().get(i);
                Value result = null;
                for (Value item : array.heap().items()) result = Value.merge(result, item);
                return result == null ? Value.unknown("arrayContent") : result;
            }
            if (expression instanceof BinaryTree binary) {
                Value left = evaluate(binary.getLeftOperand(), depth + 1);
                if (binary.getKind() == Tree.Kind.CONDITIONAL_AND && Boolean.FALSE.equals(left.constant())) return Value.constant(false);
                if (binary.getKind() == Tree.Kind.CONDITIONAL_OR && Boolean.TRUE.equals(left.constant())) return Value.constant(true);
                Value right = evaluate(binary.getRightOperand(), depth + 1);
                Object constant = JavaConstant.binary(binary.getKind(), left.constant(), right.constant());
                boolean effects = expressionEffects(binary);
                if (effects) constant = JavaConstant.UNKNOWN;
                if (!effects && constant == JavaConstant.UNKNOWN) {
                    if (binary.getKind() == Tree.Kind.CONDITIONAL_AND && Boolean.FALSE.equals(right.constant())) constant = false;
                    if (binary.getKind() == Tree.Kind.CONDITIONAL_OR && Boolean.TRUE.equals(right.constant())) constant = true;
                }
                if ((binary.getKind() == Tree.Kind.EQUAL_TO || binary.getKind() == Tree.Kind.NOT_EQUAL_TO)
                        && left.constant() != null && right.constant() != null && !primitiveExpression(binary.getLeftOperand()) && !primitiveExpression(binary.getRightOperand())) constant = JavaConstant.UNKNOWN;
                if (constant != JavaConstant.UNKNOWN) return Value.constant(constant);
                return binary.getKind() == Tree.Kind.PLUS && !effects ? left.plus(right) : Value.unknown(expression.toString());
            }
            if (expression instanceof ConditionalExpressionTree conditional) {
                Object condition = evaluate(conditional.getCondition(), depth + 1).constant();
                if (condition instanceof Boolean known) return evaluate(known ? conditional.getTrueExpression() : conditional.getFalseExpression(), depth + 1);
                Map<String, Value> before = values;
                try {
                    values = new HashMap<>(before); assume(conditional.getCondition(), true);
                    Value yes = evaluate(conditional.getTrueExpression(), depth + 1);
                    values = new HashMap<>(before); assume(conditional.getCondition(), false);
                    return Value.merge(yes, evaluate(conditional.getFalseExpression(), depth + 1));
                } finally { values = before; }
            }
            if (expression instanceof SwitchExpressionTree switchExpression) {
                List<ExpressionTree> results = new ArrayList<>();
                Object selector = evaluate(switchExpression.getExpression(), depth + 1).constant();
                int selected = selector == JavaConstant.UNKNOWN ? -1 : selectedCase(switchExpression.getCases(), selector);
                List<? extends CaseTree> branches = selected >= 0 ? List.of(switchExpression.getCases().get(selected)) : switchExpression.getCases();
                for (CaseTree branch : branches) {
                    if (branch.getBody() instanceof ExpressionTree e) results.add(e);
                    else if (branch.getBody() instanceof BlockTree block) for (StatementTree s : block.getStatements())
                        if (s instanceof YieldTree y) results.add(y.getValue());
                    if (branch.getStatements() != null) for (StatementTree s : branch.getStatements())
                        if (s instanceof YieldTree y) results.add(y.getValue());
                }
                Value merged = null;
                for (ExpressionTree e : results) merged = Value.merge(merged, evaluate(e, depth + 1));
                return merged == null ? Value.unknown(expression.toString()) : merged;
            }
            if (expression instanceof NewArrayTree array) {
                List<Value> items = new ArrayList<>(); boolean known = true;
                if (array.getInitializers() != null && array.getInitializers().size() <= 64)
                    for (ExpressionTree item : array.getInitializers()) items.add(evaluate(item, depth + 1));
                else if (array.getDimensions().size() == 1 && evaluate(array.getDimensions().get(0), depth + 1).constant() instanceof Integer n && n >= 0 && n <= 64) {
                    String type = array.getType() == null ? "" : array.getType().toString();
                    Value initial = Value.constant(type.equals("boolean") ? false : Set.of("byte", "short", "char", "int", "long", "float", "double").contains(type) ? 0 : null);
                    for (int i = 0; i < n; i++) items.add(initial);
                } else known = false;
                return Value.reference(new Heap(++nextHeapId, true, Map.of(), items, known));
            }
            if (expression instanceof NewClassTree created && roundTripInput(created) != null) {
                Value original = evaluate(roundTripInput(created), depth + 1);
                // Preserve safety, not exact decoded text: target default character sets may differ.
                return new Value(original.parts(), original.trace(), JavaConstant.UNKNOWN).at(line(created) + "행: 고정 인코딩/디코딩 경로의 입력 값 추적");
            }
            if (expression instanceof NewClassTree created && created.getClassBody() == null
                    && (standardType(created.getIdentifier().toString(), "java.lang.StringBuilder") || standardType(created.getIdentifier().toString(), "java.lang.StringBuffer"))) {
                Value initial = created.getArguments().isEmpty() ? Value.literal("") : evaluate(created.getArguments().get(0), depth + 1);
                if (initial.constant() instanceof Integer || !created.getArguments().isEmpty() && Set.of("byte", "short", "int", "char").contains(inferredType(created.getArguments().get(0)))) initial = Value.literal("");
                return initial.immutable().builder(++nextHeapId);
            }
            if (expression instanceof NewClassTree created) {
                String name = created.getIdentifier().toString().replaceAll("<.*>", "");
                String simple = name.substring(name.lastIndexOf('.') + 1);
                boolean standard = name.startsWith("java.util.") || imports.stream().anyMatch(i -> i.equals("java.util.*") || i.equals("java.util." + simple));
                boolean list = Set.of("ArrayList", "LinkedList").contains(simple);
                if (standard && created.getClassBody() == null && standardType(name, "java.util." + simple)
                        && (list || Set.of("HashMap", "LinkedHashMap", "Hashtable").contains(simple))) {
                    Heap heap = new Heap(++nextHeapId, list, Map.of(), List.of(), true);
                    if (created.getArguments().size() == 1) {
                        Value input = evaluate(created.getArguments().get(0), depth + 1);
                        if (input.heap() != null && input.heap().known() && input.heap().list() == list)
                            heap = new Heap(heap.id(), list, input.heap().entries(), input.heap().items(), true);
                        else if (!(input.constant() instanceof Integer) && !Set.of("byte", "short", "int", "char").contains(inferredType(created.getArguments().get(0)))) heap = heap.unknown();
                    } else if (created.getArguments().size() > 1) heap = heap.unknown();
                    return Value.reference(heap);
                }
                if (created.getClassBody() == null) {
                    String exact = index.resolveType(name, owner, packageName, imports);
                    if (!exact.isEmpty()) return Value.object(exact);
                }
            }
            if (expression instanceof MethodInvocationTree call) {
                String name = methodName(call); ExpressionTree receiver = receiver(call);
                if (expressionEffects(receiver) && !builderChain(receiver) || call.getArguments().stream().anyMatch(this::expressionEffects)) return Value.unknown(call.toString());
                if (name.equals("of") && receiver != null && (standardType(receiver.toString(), "java.util.Map") || standardType(receiver.toString(), "java.util.List"))
                        && call.getArguments().size() <= 64) {
                    List<Value> arguments = call.getArguments().stream().map(arg -> evaluate(arg, depth + 1)).toList();
                    boolean list = receiver.toString().endsWith("List");
                    Map<Object, Value> entries = new HashMap<>(); boolean known = true;
                    if (!list) {
                        known = arguments.size() % 2 == 0;
                        for (int i = 0; i + 1 < arguments.size(); i += 2) {
                            Object key = arguments.get(i).constant();
                            if (key == JavaConstant.UNKNOWN) known = false;
                            else entries.put(key, arguments.get(i + 1));
                        }
                    }
                    return Value.reference(new Heap(++nextHeapId, list, entries, list ? arguments : List.of(), known));
                }
                if (receiver != null) {
                    Value object = evaluate(receiver, depth + 1);
                    if (object.heap() != null) return collectionResult(object.heap(), name, call.getArguments().stream().map(arg -> evaluate(arg, depth + 1)).toList(), call);
                    if (name.equals("split") && object.constant() instanceof String text && call.getArguments().size() == 1) {
                        Object separator = evaluate(call.getArguments().get(0), depth + 1).constant();
                        if (separator instanceof String token && token.matches("[a-zA-Z0-9,;:_ /-]{1,16}") && text.length() < 16_000) {
                            String[] split = text.split(Pattern.quote(token));
                            if (split.length <= 64) return Value.reference(new Heap(++nextHeapId, true, Map.of(), Arrays.stream(split).map(Value::literal).toList(), true));
                        }
                    }
                    Object[] args = new Object[call.getArguments().size()];
                    for (int i = 0; i < args.length; i++) args[i] = evaluate(call.getArguments().get(i), depth + 1).constant();
                    Object constant = JavaConstant.stringCall(name, evaluate(receiver, depth + 1).constant(), args);
                    if (constant != JavaConstant.UNKNOWN) return Value.constant(constant);
                }
                if ("append".equals(name) && receiver != null && inferredType(receiver).matches(".*String(Buffer|Builder)")) {
                    Value value = evaluate(receiver, depth + 1);
                    long id = value.builderId();
                    for (ExpressionTree arg : call.getArguments()) value = value.plus(evaluate(arg, depth + 1));
                    return value.builder(id);
                }
                if ("toString".equals(name) && receiver != null) return evaluate(receiver, depth + 1).immutable();
                if ("concat".equals(name) && receiver != null && !call.getArguments().isEmpty())
                    return evaluate(receiver, depth + 1).plus(evaluate(call.getArguments().get(0), depth + 1));
                if ("format".equals(name) && receiver != null && standardType(receiver.toString(), "java.lang.String")) {
                    List<? extends ExpressionTree> args = call.getArguments();
                    // A format string may be a variable. Only the Locale overload moves it to index 1.
                    String firstType = args.isEmpty() ? "" : inferredType(args.get(0));
                    String firstText = args.isEmpty() ? "" : args.get(0).toString();
                    int formatIndex = firstType.equals("Locale") || firstType.equals("java.util.Locale")
                            || firstText.startsWith("Locale.") || firstText.startsWith("java.util.Locale.") ? 1 : 0;
                    if (args.size() > formatIndex) return format(evaluate(args.get(formatIndex), depth + 1), args.subList(formatIndex + 1, args.size()), depth + 1);
                }
                if ("formatted".equals(name) && receiver != null) return format(evaluate(receiver, depth + 1), call.getArguments(), depth + 1);
                if ("valueOf".equals(name) && receiver != null && standardType(receiver.toString(), "java.lang.String") && !call.getArguments().isEmpty())
                    return evaluate(call.getArguments().get(0), depth + 1);
                JavaSourceIndex.SourceMethod target = resolveMethod(call);
                if (target != null) return summarize(target, call.getArguments().stream().map(arg -> evaluate(arg, depth + 1)).toList());
            }
            return Value.unknown(expression.toString());
        }

        private JavaSourceIndex.SourceMethod resolveMethod(MethodInvocationTree call) {
            ExpressionTree receiver = receiver(call);
            Value object = receiver == null ? null : evaluateReceiver(receiver);
            JavaSourceIndex.SourceMethod target = declaredMethod(call);
            if (target == null) return null;
            Set<javax.lang.model.element.Modifier> flags = target.method().flags();
            boolean exact = object != null && !object.exactType().isEmpty();
            if (!exact && !target.owner().finalType() && !flags.contains(javax.lang.model.element.Modifier.STATIC)
                    && !flags.contains(javax.lang.model.element.Modifier.PRIVATE) && !flags.contains(javax.lang.model.element.Modifier.FINAL)) return null;
            return target;
        }

        private JavaSourceIndex.SourceMethod declaredMethod(MethodInvocationTree call) {
            ExpressionTree receiver = receiver(call);
            Value object = receiver == null ? null : evaluateReceiver(receiver);
            String targetOwner = object != null && !object.exactType().isEmpty() ? object.exactType()
                    : receiver == null || receiver.toString().equals("this") ? owner
                    : index.resolveType(inferredType(receiver).isEmpty() ? receiver.toString() : inferredType(receiver), owner, packageName, imports);
            return index.method(targetOwner, methodName(call), call.getArguments().size());
        }

        private boolean builderChain(ExpressionTree expression) {
            if (expression instanceof ParenthesizedTree p) return builderChain(p.getExpression());
            if (expression instanceof IdentifierTree) return standardType(inferredType(expression), "java.lang.StringBuilder") || standardType(inferredType(expression), "java.lang.StringBuffer");
            if (expression instanceof NewClassTree created) return created.getClassBody() == null
                    && (standardType(created.getIdentifier().toString(), "java.lang.StringBuilder") || standardType(created.getIdentifier().toString(), "java.lang.StringBuffer"))
                    && created.getArguments().stream().noneMatch(this::expressionEffects);
            return expression instanceof MethodInvocationTree call && methodName(call).equals("append") && builderChain(receiver(call))
                    && call.getArguments().stream().noneMatch(this::expressionEffects);
        }

        private ExpressionTree roundTripInput(NewClassTree created) {
            String codec = "org.apache.commons.codec.binary.Base64";
            if (created.getClassBody() != null || !standardType(created.getIdentifier().toString(), "java.lang.String")
                    || created.getArguments().size() != 1 || index.get(codec) != null
                    || !(created.getArguments().get(0) instanceof MethodInvocationTree decode) || !methodName(decode).equals("decodeBase64")
                    || receiver(decode) == null || !standardType(receiver(decode).toString(), codec) || decode.getArguments().size() != 1
                    || !(decode.getArguments().get(0) instanceof MethodInvocationTree encode) || !methodName(encode).equals("encodeBase64")
                    || receiver(encode) == null || !standardType(receiver(encode).toString(), codec) || encode.getArguments().size() != 1
                    || !(encode.getArguments().get(0) instanceof MethodInvocationTree bytes) || !methodName(bytes).equals("getBytes")
                    || !bytes.getArguments().isEmpty() || receiver(bytes) == null || !standardType(inferredType(receiver(bytes)), "java.lang.String")) return null;
            return receiver(bytes);
        }

        private boolean trivialConstruction(NewClassTree created) {
            if (created.getClassBody() != null || !created.getArguments().isEmpty()) return false;
            String type = index.resolveType(created.getIdentifier().toString(), owner, packageName, imports);
            JavaSourceIndex.SourceClass declaration = index.get(type);
            return declaration != null && declaration.trivialConstruction();
        }

        private boolean standardType(String name, String qualified) {
            if (name.equals(qualified)) return true;
            String simple = qualified.substring(qualified.lastIndexOf('.') + 1);
            if (!name.equals(simple) || !index.resolveType(simple, owner, packageName, imports).isEmpty()) return false;
            if (imports.stream().anyMatch(i -> !i.endsWith(".*") && i.endsWith("." + simple) && !i.equals(qualified))) return false;
            return qualified.startsWith("java.lang.") || imports.contains(qualified)
                    || imports.contains(qualified.substring(0, qualified.lastIndexOf('.')) + ".*");
        }

        private Value constantField(String targetOwner, String name) {
            JavaSourceIndex.SourceClass type = index.get(targetOwner);
            if (type == null || summaryDepth >= 8) return Value.unknown(name);
            String key = targetOwner + "#field:" + name;
            if (!activeSummaries.add(key)) return Value.unknown(name);
            try {
                JavaSourceIndex.SourceMethod holder = new JavaSourceIndex.SourceMethod(type,
                        new JavaSourceIndex.MethodInfo("__fields", 0, Set.of(), "static Object __fields() { return null; }"));
                JavaSourceIndex.ParsedMethod parsed = index.parsedMethod(holder);
                if (parsed == null) return Value.unknown(name);
                for (VariableTree field : parsed.fields()) if (field.getName().contentEquals(name)
                        && field.getModifiers().getFlags().containsAll(Set.of(javax.lang.model.element.Modifier.STATIC, javax.lang.model.element.Modifier.FINAL))
                        && field.getInitializer() != null && Set.of("String", "java.lang.String", "boolean", "byte", "short", "int", "long", "float", "double", "char").contains(field.getType().toString())) {
                    Scanner child = new Scanner(file, source, unit, positions, new ArrayList<>(), index);
                    child.summaryDepth = summaryDepth + 1; child.summarizing = true;
                    child.activeSummaries = activeSummaries;
                    child.budget = budget;
                    child.owner = type.name(); child.packageName = type.packageName(); child.imports = type.imports();
                    return coerce(child.evaluate(field.getInitializer()), field.getType().toString());
                }
                return Value.unknown(name);
            } finally { activeSummaries.remove(key); }
        }

        private Value evaluateReceiver(ExpressionTree receiver) {
            // Resolve chained factory calls too, but keep recursive resolution bounded.
            if (summaryDepth >= 8) return Value.unknown("receiver");
            return evaluate(receiver);
        }

        private Value summarize(JavaSourceIndex.SourceMethod target, List<Value> arguments) {
            String key = summaryKey(target);
            if (summaryDepth >= 8 || !activeSummaries.add(key)) return Value.unknown("recursiveCall");
            try {
                JavaSourceIndex.ParsedMethod parsed = index.parsedMethod(target);
                if (parsed == null) return Value.unknown("unparsedSummary");
                // TreePathScanner.scan(TreePath) resets its internal path; use a separate walker
                // so a nested summary cannot destroy the caller's traversal context.
                Scanner child = new Scanner(file, source, unit, positions, new ArrayList<>(), index);
                child.summaryDepth = summaryDepth + 1; child.summarizing = true;
                child.activeSummaries = activeSummaries;
                child.budget = budget;
                child.summaryEffects = summaryEffects;
                child.owner = target.owner().name(); child.packageName = target.owner().packageName(); child.imports = target.owner().imports();
                for (VariableTree variable : parsed.fields()) {
                    String fieldName = variable.getName().toString();
                    child.types.put(fieldName, variable.getType().toString());
                    Value initial = variable.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.FINAL)
                            && variable.getInitializer() != null ? child.evaluate(variable.getInitializer()) : Value.unknown(fieldName);
                    child.values.put(fieldName, initial.heap() == null && initial.builderId() == 0 ? initial : Value.unknown(fieldName));
                    if (!variable.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.FINAL) || initial.heap() != null || initial.builderId() != 0) child.mutableFields.add(fieldName);
                }
                for (int i = 0; i < arguments.size(); i++) {
                    VariableTree parameter = parsed.tree().getParameters().get(i);
                    String name = parameter.getName().toString();
                    child.types.put(name, parameter.getType().toString());
                    child.mutableFields.remove(name);
                    // Heap arguments may have aliases outside this summary. Do not establish purity.
                    child.values.put(name, arguments.get(i).heap() == null && arguments.get(i).builderId() == 0 ? coerce(arguments.get(i), parameter.getType().toString()) : Value.unknown(name));
                }
                child.scan(new TreePath(new TreePath(unit), parsed.tree().getBody()), null);
                summaryEffects.merge(key, child.externalEffects, Boolean::logicalOr);
                Value result = child.returned == null || child.flow == Flow.NORMAL || child.returned.heap() != null || child.returned.builderId() != 0 ? Value.unknown("incompleteReturn") : child.returned;
                return new Value(result.parts(), List.of("소스 메서드 " + key + " 반환값 추적"), result.constant(), null, result.exactType());
            } finally {
                activeSummaries.remove(key);
            }
        }

        private static String summaryKey(JavaSourceIndex.SourceMethod target) { return target.owner().name() + "#" + target.method().name(); }

        private Value format(Value format, List<? extends ExpressionTree> args, int depth) {
            if (format.dynamic()) return format;
            if (!(format.constant() instanceof String)) {
                Value result = format;
                for (ExpressionTree argument : args) result = result.plus(evaluate(argument, depth + 1));
                return new Value(result.parts(), result.trace(), JavaConstant.UNKNOWN);
            }
            Matcher matcher = Pattern.compile("%(?:(\\d+)\\$)?[-#+ 0,(<]*\\d*(?:\\.\\d+)?[a-zA-Z%]").matcher(format.text());
            Value result = Value.literal(""); int offset = 0, index = 0;
            while (matcher.find()) {
                result = result.plus(Value.literal(format.text().substring(offset, matcher.start())));
                if (matcher.group().equals("%%")) result = result.plus(Value.literal("%"));
                else if (matcher.group().equals("%n")) result = result.plus(Value.literal("\n"));
                else {
                    int arg = matcher.group(1) == null ? index++ : Integer.parseInt(matcher.group(1)) - 1;
                    result = result.plus(arg >= 0 && arg < args.size() ? evaluate(args.get(arg), depth + 1) : Value.unknown("formatArgument"));
                }
                offset = matcher.end();
            }
            return result.plus(Value.literal(format.text().substring(offset)));
        }

        private void addSql(MethodInvocationTree call, Value sql) {
            boolean resolvedReceiver = !inferredType(receiver(call)).isEmpty();
            boolean order = dynamicOrdering(sql);
            boolean identifier = dynamicIdentifier(sql.text());
            String rule = order ? "JAVA-DYNAMIC-ORDER" : identifier ? "JAVA-DYNAMIC-IDENTIFIER" : "JAVA-DYNAMIC-SQL";
            if (!emitted.add(rule + ":" + start(call))) return;
            Tree snippet = enclosingStatement(call);
            SourceSnippet context = sourceContext(snippet, sql);
            List<String> trace = new ArrayList<>(sql.trace());
            trace.add(line(call) + "행: " + methodName(call) + "의 SQL 인자로 전달");
            String reason = order
                    ? "ORDER BY / GROUP BY 뒤에 동적으로 구성한 SQL 조각이 전달됩니다. 정렬 열·방향은 ? 값 바인딩으로 대체할 수 없어, 외부 입력을 그대로 사용하면 SQL 구조가 변경될 수 있습니다."
                    : identifier ? "테이블·열 이름 또는 SQL 조건 구문 자리에 동적 문자열이 들어갑니다. SQL 식별자와 구문은 ? 값 바인딩으로 대체할 수 없습니다. 외부 입력으로 SQL 구조를 구성하는지 확인하세요."
                    : "동적 값이 SQL 문자열에 포함된 채 " + methodName(call) + "에 전달됩니다. 이 값이 외부 입력에서 오면 SQL 명령의 의미가 바뀔 수 있습니다. PreparedStatement를 생성하더라도 생성 전에 문자열을 연결하면 보호되지 않습니다.";
            String recommendation = order
                    ? "열 이름과 ASC/DESC를 각각 고정된 허용 값으로 매핑하세요. 검색 조건 값은 별도로 바인딩하세요. 아래 예시는 실제 스키마·입력 변수에 맞춰 검토 후 적용해야 합니다."
                    : identifier ? "허용한 테이블·열 또는 고정 SQL 템플릿만 선택하도록 매핑하세요. SQL 구조를 허용 목록으로 제한하고 조건 값만 별도로 바인딩하세요. 아래 예시는 실제 스키마에 맞춰 검토 후 적용해야 합니다."
                    : "SQL 텍스트와 입력 값을 분리하고 PreparedStatement, JdbcTemplate, JPA의 매개변수 바인딩을 사용하세요. 아래 예시는 타입·리소스 수명·실제 API에 맞춰 검토 후 적용해야 합니다.";
            if (!resolvedReceiver) reason += " 호출 객체의 타입을 확인하지 못했으므로 실제 DB 호출인지 추가로 확인하세요.";
            findings.add(new Finding(rule, Severity.HIGH, resolvedReceiver && !sql.trace().isEmpty() ? Confidence.HIGH : Confidence.MEDIUM,
                    file, line(call), column(call), endLine(snippet), order ? "동적 정렬 / 식별자 삽입" : identifier ? "동적 SQL 식별자 / 구문 삽입" : "SQL 문자열에 동적 값 삽입",
                    reason, recommendation, context.code(), suggestion(sql, call, order, identifier), trace, context.startLine()));
        }

        private void addMyBatis(AnnotationTree annotation, Value sql) {
            boolean order = Pattern.compile("(?is)\\b(?:ORDER|GROUP)\\s+BY\\b[^;]*\\$\\{").matcher(sql.text()).find();
            boolean identifier = dynamicIdentifier(sql.text());
            String rule = order ? "MYBATIS-DYNAMIC-ORDER" : identifier ? "MYBATIS-DYNAMIC-IDENTIFIER" : "MYBATIS-RAW-SUBSTITUTION";
            if (!emitted.add(rule + ":" + start(annotation))) return;
            String suggested = order
                    ? "// 수정 예시: 정렬은 서버에서 허용한 고정 SQL로 선택하세요.\n"
                    + "// 예: sort=price → ORDER BY price, sort=recent → ORDER BY created_at\n"
                    + "// 사용자 입력 ${sort}를 그대로 전달하지 마세요.\n"
                    + "// 검색 조건은 #{keyword}처럼 바인딩합니다."
                    : identifier ? "// 수정 예시: 허용한 고정 SQL을 가진 Mapper 메서드를 선택하세요.\n"
                    + "// 테이블·열·조건 구문에는 #{}를 사용할 수 없습니다.\n"
                    + "@Select(\"SELECT * FROM products WHERE title LIKE #{pattern}\")\n"
                    + "// 호출부에서 pattern = \"%\" + keyword + \"%\"로 구성해 전달하세요."
                    : "// 수정 예시: 값 바인딩으로 변경 (SQL 식별자에는 적용 불가)\n"
                    + "// LIKE의 % 패턴은 호출부에서 값에 더해 전달하세요.\n"
                    + MYBATIS.matcher(extract(annotation).replaceAll("'[^']*\\$\\{([^}]+)}[^']*'", "#{$1}"))
                            .replaceAll("#{$1}");
            findings.add(new Finding(rule, Severity.HIGH, Confidence.HIGH, file, line(annotation), column(annotation),
                    endLine(annotation), order ? "MyBatis 동적 정렬 삽입" : identifier ? "MyBatis 동적 SQL 식별자 삽입" : "MyBatis ${} 원문 치환",
                    "MyBatis ${...}는 값을 SQL 원문에 그대로 삽입합니다. 외부 입력이 전달되는지 확인해야 합니다.",
                    order ? "정렬 열과 방향은 허용 목록으로 고정 SQL을 선택하세요. 식별자에는 #{}를 사용할 수 없습니다."
                            : identifier ? "테이블·열과 SQL 구문은 허용 목록으로 고정 SQL을 선택하세요. 식별자에는 #{}를 사용할 수 없습니다. 조건 값은 별도로 바인딩하세요."
                            : "값에는 #{...} 매개변수 바인딩을 사용하세요. 문자열 따옴표를 제거하고 LIKE 패턴은 바인딩 값에서 구성하세요.",
                    extract(annotation), suggested, List.of(line(annotation) + "행: MyBatis SQL 애너테이션 ${} 확인"), line(annotation)));
        }

        private boolean dynamicOrdering(Value sql) {
            StringBuilder prefix = new StringBuilder();
            for (Part part : sql.parts()) {
                if (part.dynamic && Pattern.compile("(?is).*\\b(?:ORDER|GROUP)\\s+BY\\b(?:(?!\\b(?:LIMIT|OFFSET|WHERE|HAVING|FETCH)\\b).)*$").matcher(prefix).matches()) return true;
                prefix.append(part.dynamic ? " dynamic " : part.text);
            }
            return false;
        }

        private boolean dynamicIdentifier(String sql) {
            return Pattern.compile("(?is)\\b(?:FROM|JOIN|UPDATE|INTO|TABLE|SELECT|WHERE|AND|OR|HAVING|SET)\\s+(?:DISTINCT\\s+)?(?:[a-z_][\\w$]*\\.)?\\$\\{")
                    .matcher(sql).find()
                    || Pattern.compile("(?is)\\bSELECT\\s+(?:(?!\\bFROM\\b).)*,\\s*\\$\\{").matcher(sql).find()
                    || sql.stripLeading().startsWith("${");
        }

        private String suggestion(Value sql, MethodInvocationTree call, boolean order, boolean identifier) {
            if (order) return "// 수정 예시: 실제 열 이름·입력 변수에 맞춰 적용하세요.\n"
                    + "String sortColumn = switch (sortKey) {\n"
                    + "    case \"price\" -> \"price\";\n"
                    + "    case \"title\" -> \"title\";\n"
                    + "    default -> \"created_at\";\n"
                    + "};\n"
                    + "String direction = \"asc\".equalsIgnoreCase(sortDirection) ? \"ASC\" : \"DESC\";\n"
                    + "String sql = \"SELECT * FROM products WHERE title LIKE ? ORDER BY \"\n"
                    + "        + sortColumn + \" \" + direction;\n"
                    + "try (PreparedStatement ps = connection.prepareStatement(sql)) {\n"
                    + "    ps.setString(1, \"%\" + keyword + \"%\");\n"
                    + "    try (ResultSet rs = ps.executeQuery()) {\n"
                    + "        // 결과 처리\n"
                    + "    }\n"
                    + "}";
            if (identifier) return "// 수정 예시: 실제 허용 대상에 맞는 고정 SQL만 선택하세요.\n"
                    + "// 테이블·열·SQL 구문 자체를 ?로 바인딩하지 않습니다.\n"
                    + "String sql = switch (queryKey) {\n"
                    + "    case \"products\" -> \"SELECT * FROM products WHERE title LIKE ?\";\n"
                    + "    case \"posts\" -> \"SELECT * FROM posts WHERE title LIKE ?\";\n"
                    + "    default -> throw new IllegalArgumentException(\"허용되지 않은 조회 대상\");\n"
                    + "};\n"
                    + "try (PreparedStatement ps = connection.prepareStatement(sql)) {\n"
                    + "    ps.setString(1, \"%\" + keyword + \"%\");\n"
                    + "    try (ResultSet rs = ps.executeQuery()) {\n"
                    + "        // 결과 처리\n"
                    + "    }\n"
                    + "}";
            Parameterized query = parameterize(sql);
            if (sql.parts().stream().noneMatch(p -> !p.dynamic() && SQL_START.matcher(p.text()).matches())) return "// 수정 예시: 호출 경계에서 SQL과 값의 전달 경로를 확인하세요.\n"
                    + "String sql = \"SELECT * FROM products WHERE title = ?\";\n"
                    + "try (PreparedStatement ps = connection.prepareStatement(sql)) {\n"
                    + "    ps.setString(1, keyword);\n"
                    + "    try (ResultSet rs = ps.executeQuery()) {\n"
                    + "        // 결과 처리\n"
                    + "    }\n"
                    + "}";
            String receiver = receiver(call) == null ? "jdbcTemplate" : receiver(call).toString();
            String type = inferredType(receiver(call));
            if (type.contains("Jdbc") && !type.contains("NamedParameter")) {
                return "// 수정 예시: 선택한 API 오버로드·결과 매핑에 맞춰 적용하세요.\n"
                        + "String sql = \"" + javaEscape(query.sql) + "\";\n"
                        + receiver + "." + (methodName(call).equals("update") ? "update" : "query") + "(sql, "
                        + (methodName(call).equals("update") ? "" : "rowMapper, ") + String.join(", ", query.bindings) + ");";
            }
            if (type.endsWith("EntityManager") || type.endsWith("Session")) {
                String jpql = query.sql;
                for (int i = 0; i < query.bindings.size(); i++) jpql = jpql.replaceFirst("\\?", ":value" + (i + 1));
                StringBuilder result = new StringBuilder("// 수정 예시: 쿼리 종류와 결과 타입에 맞춰 적용하세요.\nvar query = ")
                        .append(receiver).append('.').append(methodName(call)).append("(\"").append(javaEscape(jpql)).append("\");\n");
                for (int i = 0; i < query.bindings.size(); i++) result.append("query.setParameter(\"value").append(i + 1)
                        .append("\", ").append(query.bindings.get(i)).append(");\n");
                return result.append("// query.getResultList() 또는 query.executeUpdate() 호출").toString();
            }
            StringBuilder result = new StringBuilder("// 수정 예시: 실제 Connection·값 타입·결과 처리에 맞춰 적용하세요.\n")
                    .append("String sql = \"").append(javaEscape(query.sql)).append("\";\n")
                    .append("try (PreparedStatement ps = connection.prepareStatement(sql)) {\n");
            for (int i = 0; i < query.bindings.size(); i++) result.append("    ps.setObject(").append(i + 1).append(", ")
                    .append(query.bindings.get(i)).append(");\n");
            boolean update = Set.of("executeUpdate", "executeLargeUpdate", "addBatch").contains(methodName(call))
                    || Pattern.compile("(?is)^\\s*(INSERT|UPDATE|DELETE|MERGE)\\b").matcher(query.sql).find();
            if (update) result.append("    ps.executeUpdate();\n");
            else result.append("    try (ResultSet rs = ps.executeQuery()) {\n        // 결과 처리\n    }\n");
            return result.append('}').toString();
        }

        private record Parameterized(String sql, List<String> bindings) {}
        private Parameterized parameterize(Value value) {
            List<String> expressions = new ArrayList<>(); StringBuilder raw = new StringBuilder();
            for (Part p : value.parts) {
                if (p.dynamic) { raw.append("__IJ").append(expressions.size()).append("__"); expressions.add(p.text); }
                else raw.append(p.text);
            }
            Pattern pieces = Pattern.compile("'((?:''|[^'])*)'|__IJ(\\d+)__");
            Pattern marker = Pattern.compile("__IJ(\\d+)__");
            Matcher matcher = pieces.matcher(raw); StringBuilder sql = new StringBuilder(); List<String> bindings = new ArrayList<>(); int offset = 0;
            while (matcher.find()) {
                sql.append(raw, offset, matcher.start());
                if (matcher.group(2) != null) {
                    bindings.add(expressions.get(Integer.parseInt(matcher.group(2)))); sql.append('?');
                } else {
                    Matcher embedded = marker.matcher(matcher.group(1));
                    if (!embedded.find()) sql.append(matcher.group());
                    else {
                        embedded.reset(); String content = matcher.group(1); List<String> terms = new ArrayList<>(); int pos = 0;
                        while (embedded.find()) {
                            if (embedded.start() > pos) terms.add("\"" + javaEscape(content.substring(pos, embedded.start()).replace("''", "'")) + "\"");
                            terms.add("String.valueOf(" + expressions.get(Integer.parseInt(embedded.group(1))) + ")"); pos = embedded.end();
                        }
                        if (pos < content.length()) terms.add("\"" + javaEscape(content.substring(pos).replace("''", "'")) + "\"");
                        bindings.add(String.join(" + ", terms)); sql.append('?');
                    }
                }
                offset = matcher.end();
            }
            sql.append(raw.substring(offset)); return new Parameterized(sql.toString(), bindings);
        }

        private Tree enclosingStatement(Tree fallback) {
            for (TreePath path = getCurrentPath(); path != null; path = path.getParentPath()) {
                Tree tree = path.getLeaf();
                if (tree instanceof ExpressionStatementTree || tree instanceof VariableTree || tree instanceof ReturnTree) return tree;
                if (tree instanceof MethodTree || tree instanceof BlockTree) break;
            }
            return fallback;
        }

        private record SourceSnippet(String code, int startLine) {}

        private SourceSnippet sourceContext(Tree statement, Value sql) {
            int firstLine = line(statement);
            int lastLine = endLine(statement);
            long methodBodyStart = -1;
            for (TreePath path = getCurrentPath(); path != null; path = path.getParentPath()) {
                if (path.getLeaf() instanceof MethodTree method && method.getBody() != null) {
                    methodBodyStart = start(method.getBody());
                    break;
                }
            }
            if (methodBodyStart < 0) return new SourceSnippet(extract(statement), firstLine);
            for (String step : sql.trace()) {
                if (!(step.contains("값 구성") || step.contains("재할당") || step.contains("문자열 누적") || step.contains("값 누적"))) continue;
                int separator = step.indexOf('행');
                if (separator < 1) continue;
                int candidate;
                try { candidate = Integer.parseInt(step.substring(0, separator)); }
                catch (NumberFormatException ignored) { continue; }
                long offset = unit.getLineMap().getStartPosition(candidate);
                if (candidate < firstLine && lastLine - candidate < 40 && offset > methodBodyStart) firstLine = candidate;
            }
            if (firstLine == line(statement)) return new SourceSnippet(extract(statement), firstLine);
            long start = unit.getLineMap().getStartPosition(firstLine);
            long end = positions.getEndPosition(unit, statement);
            if (start < 0 || end < start || end > source.length()) return new SourceSnippet(extract(statement), line(statement));
            return new SourceSnippet(source.substring((int) start, (int) end), firstLine);
        }

        private long start(Tree tree) { return positions.getStartPosition(unit, tree); }
        private int line(Tree tree) { return summarizing ? 0 : (int) unit.getLineMap().getLineNumber(Math.max(0, start(tree))); }
        private int column(Tree tree) { return (int) unit.getLineMap().getColumnNumber(Math.max(0, start(tree))); }
        private int endLine(Tree tree) { return (int) unit.getLineMap().getLineNumber(Math.max(0, positions.getEndPosition(unit, tree) - 1)); }
        private String extract(Tree tree) {
            long start = start(tree), end = positions.getEndPosition(unit, tree);
            return start >= 0 && end >= start && end <= source.length() ? source.substring((int) start, (int) end) : tree.toString();
        }
        private static ExpressionTree receiver(MethodInvocationTree call) {
            return call.getMethodSelect() instanceof MemberSelectTree select ? select.getExpression() : null;
        }
        private static String javaEscape(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
        }
    }
}
