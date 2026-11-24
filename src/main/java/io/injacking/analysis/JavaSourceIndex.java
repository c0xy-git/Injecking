package io.injacking.analysis;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

import javax.tools.*;
import java.net.URI;
import java.util.*;

/** Bounded source metadata for return-value summaries; no attribution, compilation or execution. */
final class JavaSourceIndex {
    record SourceClass(String name, String packageName, List<String> imports, boolean finalType, boolean trivialConstruction,
                       List<String> fields, Map<String, String> fieldTypes, List<MethodInfo> methods) {}
    record MethodInfo(String name, int arity, Set<javax.lang.model.element.Modifier> flags, String source, String returnType) {
        MethodInfo(String name, int arity, Set<javax.lang.model.element.Modifier> flags, String source) { this(name, arity, flags, source, "Object"); }
    }
    record SourceMethod(SourceClass owner, MethodInfo method) {}
    record ParsedMethod(MethodTree tree, List<VariableTree> fields) {}
    private final Map<String, SourceClass> classes = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private int retainedCharacters;
    private boolean limited;

    void add(String source) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return;
        JavaFileObject input = new SimpleJavaFileObject(URI.create("string:///Summary.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return source; }
        };
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT, null)) {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics,
                    List.of("-proc:none", "-Xlint:none"), null, List.of(input));
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            // Broken files cannot establish proof that a call returns a safe value.
            if (diagnostics.getDiagnostics().stream().noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR))
                units.forEach(this::add);
        } catch (Exception | StackOverflowError ignored) {
            // The normal file analyzer reports parse/read errors; unresolved summaries stay unknown.
        }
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
        String raw = type.replaceAll("<.*>", "").replace("$", ".");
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
        List<MethodInfo> matches = type.methods().stream().filter(m -> m.name().equals(name) && m.arity() == arity).toList();
        // Without type attribution, equally sized overloads must remain unresolved.
        return matches.size() == 1 ? new SourceMethod(type, matches.get(0)) : null;
    }

    static ParsedMethod parse(SourceMethod target) {
        // Retaining javac AST nodes across files also retains each compiler's name table/context.
        // Keep detached text in the index and parse only summaries that are actually requested.
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) return null;
        String source = "class Summary {\n" + String.join("\n", target.owner().fields()) + "\n" + target.method().source() + "\n}";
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
