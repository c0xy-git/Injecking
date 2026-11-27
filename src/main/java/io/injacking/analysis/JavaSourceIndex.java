package io.injacking.analysis;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import javax.tools.*;
import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded source metadata for return-value summaries; no attribution, compilation or execution. */
final class JavaSourceIndex {
    record SourceClass(String name, String packageName, List<String> imports, boolean finalType, boolean trivialConstruction,
                       List<String> fields, Map<String, String> fieldTypes, List<MethodInfo> methods) {}
    record MethodInfo(String name, int arity, Set<javax.lang.model.element.Modifier> flags, String source, String returnType) {
        MethodInfo(String name, int arity, Set<javax.lang.model.element.Modifier> flags, String source) { this(name, arity, flags, source, "Object"); }
    }
    record SourceMethod(SourceClass owner, MethodInfo method) {}
    record ParsedMethod(MethodTree tree, List<VariableTree> fields) {}
    private record SummarySource(List<String> fields, String method) {}
    private static final int MAX_BATCH_ERRORS = 100;
    private static final int MAX_PARSED_SUMMARIES = 32;
    private static final int MAX_CACHEABLE_SUMMARY_CHARACTERS = 16_000;
    private static final Pattern TYPE_ARGUMENTS = Pattern.compile("<.*>");
    private final Map<String, SourceClass> classes = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Map<SummarySource, ParsedMethod> parsedSummaries = new LinkedHashMap<>(MAX_PARSED_SUMMARIES, 0.75f, true);
    private int retainedCharacters;
    private boolean limited;

    void addSources(List<String> sources) {
        if (sources.isEmpty()) return;
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return;
        if (!indexBatch(compiler, sources) && sources.size() > 1) {
            // A parser failure in one file must not prevent its neighbors from being indexed.
            for (String source : sources) indexBatch(compiler, List.of(source));
        }
    }

    private boolean indexBatch(JavaCompiler compiler, List<String> sources) {
        List<JavaFileObject> inputs = new ArrayList<>(sources.size());
        for (String source : sources) {
            URI name = URI.create("string:///Summary" + inputs.size() + ".java");
            inputs.add(new SimpleJavaFileObject(name, JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
            });
        }
        Set<URI> malformed = new HashSet<>();
        int[] errors = {0};
        DiagnosticListener<JavaFileObject> diagnostics = diagnostic -> {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                errors[0]++;
                JavaFileObject source = diagnostic.getSource();
                malformed.add(source == null ? null : source.toUri());
            }
        };
        List<CompilationUnitTree> units = new ArrayList<>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none", "-Xlint:none", "-Xmaxerrs", String.valueOf(MAX_BATCH_ERRORS)), null, inputs);
            task.parse().forEach(units::add);
        } catch (Exception | StackOverflowError ignored) {
            return false;
        }
        // A full diagnostic budget can hide errors in later files. Retry each file independently.
        if (malformed.contains(null) || sources.size() > 1 && errors[0] >= MAX_BATCH_ERRORS) return false;
        for (CompilationUnitTree unit : units) {
            if (malformed.contains(unit.getSourceFile().toUri())) continue;
            try { add(unit); }
            catch (RuntimeException | StackOverflowError ignored) {
                // Keep valid neighboring files eligible for indexing.
            }
        }
        return true;
    }

    void add(CompilationUnitTree unit) {
        String packageName = unit.getPackageName() == null ? "" : unit.getPackageName().toString();
        List<String> imports = unit.getImports().stream().filter(i -> !i.isStatic()).map(i -> i.getQualifiedIdentifier().toString()).toList();
        if (imports.stream().mapToInt(String::length).sum() > 16_000 || packageName.length() > 512) { limited = true; return; }
        new TreeScanner<Void, String>() {
            @Override public Void visitClass(ClassTree node, String parent) {
                String simple = node.getSimpleName().toString();
                if (simple.isEmpty()) return null; // Anonymous/local dispatch needs allocation tracking.
                String name = parent == null ? (packageName.isEmpty() ? simple : packageName + "." + simple) : parent + "." + simple;
                if (classes.size() >= 20_000 || retainedCharacters >= 8_000_000) { limited = true; return null; }
                List<String> fields = new ArrayList<>();
                Map<String, String> fieldTypes = new HashMap<>();
                List<MethodInfo> methods = new ArrayList<>();
                boolean trivial = node.getExtendsClause() == null || node.getExtendsClause().toString().equals("java.lang.Object");
                Map<String, String> bounds = new HashMap<>();
                node.getTypeParameters().forEach(p -> bounds.put(p.getName().toString(), boundType(p)));
                for (Tree member : node.getMembers()) {
                    if (member instanceof VariableTree field) {
                        trivial &= pureInitializer(field.getInitializer());
                        fieldTypes.put(field.getName().toString(), bounds.getOrDefault(field.getType().toString(), field.getType().toString()));
                        int size = field.toString().length();
                        if (size <= 16_000 && retainedCharacters + size <= 8_000_000) {
                            fields.add(field.toString() + ";"); retainedCharacters += size;
                        } else limited = true;
                    }
                    if (member instanceof BlockTree || member instanceof MethodTree method && method.getReturnType() == null) trivial = false;
                    if (member instanceof MethodTree method && method.getReturnType() != null
                            && !method.getReturnType().toString().equals("void") && method.getBody() != null) {
                        String text = method.toString();
                        int size = text.length();
                        if (size <= 16_000 && retainedCharacters + size <= 8_000_000) {
                            methods.add(new MethodInfo(method.getName().toString(), method.getParameters().size(),
                                    Set.copyOf(method.getModifiers().getFlags()), text, method.getReturnType().toString())); retainedCharacters += size;
                        } else limited = true;
                    }
                }
                SourceClass entry = new SourceClass(name, packageName, imports,
                        node.getModifiers().getFlags().contains(javax.lang.model.element.Modifier.FINAL), trivial, List.copyOf(fields), Map.copyOf(fieldTypes), List.copyOf(methods));
                if (classes.putIfAbsent(name, entry) != null) ambiguous.add(name);
                // Only member classes are indexed. Local classes can shadow member names.
                for (Tree member : node.getMembers()) if (member instanceof ClassTree nested) scan(nested, name);
                return null;
            }
        }.scan(unit, null);
    }

    private static boolean pureInitializer(ExpressionTree expression) {
        if (expression == null || expression instanceof LiteralTree) return true;
        if (expression instanceof ParenthesizedTree p) return pureInitializer(p.getExpression());
        if (expression instanceof TypeCastTree c) return pureInitializer(c.getExpression());
        if (expression instanceof BinaryTree b) return pureInitializer(b.getLeftOperand()) && pureInitializer(b.getRightOperand());
        if (expression instanceof ConditionalExpressionTree c) return pureInitializer(c.getCondition()) && pureInitializer(c.getTrueExpression()) && pureInitializer(c.getFalseExpression());
        if (expression instanceof UnaryTree u && !Set.of(Tree.Kind.PREFIX_INCREMENT, Tree.Kind.POSTFIX_INCREMENT, Tree.Kind.PREFIX_DECREMENT, Tree.Kind.POSTFIX_DECREMENT).contains(u.getKind())) return pureInitializer(u.getExpression());
        return false;
    }

    static String boundType(TypeParameterTree parameter) {
        List<String> bounds = parameter.getBounds().stream().map(Object::toString).toList();
        return bounds.stream().filter(t -> t.endsWith("Statement") || t.endsWith("Connection") || t.contains("Jdbc") || t.endsWith("EntityManager") || t.endsWith("Session"))
                .findFirst().orElse(bounds.isEmpty() ? "Object" : bounds.get(0));
    }

    boolean limited() { return limited; }
    SourceClass get(String name) { return ambiguous.contains(name) ? null : classes.get(name); }

    String resolveType(String type, String owner, String packageName, List<String> imports) {
        if (type == null || type.isEmpty()) return "";
        String raw = (type.indexOf('<') < 0 ? type : TYPE_ARGUMENTS.matcher(type).replaceAll("")).replace('$', '.');
        if (get(raw) != null) return raw;
        for (String scope = owner; scope != null && !scope.isEmpty();) {
            if (get(scope + "." + raw) != null) return scope + "." + raw;
            int dot = scope.lastIndexOf('.'); scope = dot < 0 ? "" : scope.substring(0, dot);
        }
        String local = packageName.isEmpty() ? raw : packageName + "." + raw;
        if (get(local) != null) return local;
        String found = "";
        for (String imported : imports) {
            String candidate = imported.endsWith(".*") ? imported.substring(0, imported.length() - 1) + raw
                    : imported.endsWith("." + raw) ? imported : "";
            if (get(candidate) != null) {
                if (!found.isEmpty() && !found.equals(candidate)) return "";
                found = candidate;
            }
        }
        return found;
    }

    SourceMethod method(String owner, String name, int arity) {
        SourceClass type = get(owner);
        if (type == null) return null;
        MethodInfo match = null;
        for (MethodInfo method : type.methods()) {
            if (method.arity() != arity || !method.name().equals(name)) continue;
            // Without type attribution, equally sized overloads must remain unresolved.
            if (match != null) return null;
            match = method;
        }
        return match == null ? null : new SourceMethod(type, match);
    }

    ParsedMethod parsedMethod(SourceMethod target) {
        // An AST depends on the generated source. Resolution and return evaluation still use the caller's context.
        SummarySource key = new SummarySource(target.owner().fields(), target.method().source());
        ParsedMethod cached = parsedSummaries.get(key);
        if (cached != null) return cached;
        ParsedMethod parsed = parse(key);
        if (parsed != null && key.method().length() + key.fields().stream().mapToInt(String::length).sum()
                <= MAX_CACHEABLE_SUMMARY_CHARACTERS) {
            // ASTs retain javac data. Bound the number and size of cached summaries per scan.
            if (parsedSummaries.size() >= MAX_PARSED_SUMMARIES) parsedSummaries.remove(parsedSummaries.keySet().iterator().next());
            parsedSummaries.put(key, parsed);
        }
        return parsed;
    }

    private static ParsedMethod parse(SummarySource summary) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return null;
        String source = "class Summary {\n" + String.join("\n", summary.fields()) + "\n" + summary.method() + "\n}";
        JavaFileObject input = new SimpleJavaFileObject(URI.create("string:///Summary.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
        };
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT, null)) {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none", "-Xlint:none"), null, List.of(input));
            CompilationUnitTree unit = task.parse().iterator().next();
            if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR)) return null;
            ClassTree type = (ClassTree) unit.getTypeDecls().get(0);
            MethodTree method = type.getMembers().stream().filter(m -> m instanceof MethodTree).map(m -> (MethodTree) m).findFirst().orElse(null);
            List<VariableTree> fields = type.getMembers().stream().filter(m -> m instanceof VariableTree).map(m -> (VariableTree) m).toList();
            return method == null ? null : new ParsedMethod(method, fields);
        } catch (Exception | StackOverflowError ignored) { return null; }
    }
}
