import com.sun.source.tree.*;
import com.sun.source.util.*;
import javax.tools.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Validation helper: inventories SQL call locations without executing inspected sources. */
public final class SourceSinkCatalog {
    private static final Set<String> SINKS = Set.of("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch", "prepareStatement", "prepareCall");
    public static void main(String[] args) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = Files.walk(Path.of(args[0]))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8)) {
                    var inputs = manager.getJavaFileObjects(file);
                    DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
                    JavacTask task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none", "-Xlint:none"), null, inputs);
                    for (CompilationUnitTree unit : task.parse()) {
                        SourcePositions positions = Trees.instance(task).getSourcePositions();
                        new TreePathScanner<Void, Void>() {
                            @Override public Void visitMethodInvocation(MethodInvocationTree node, Void ignored) {
                                String name = node.getMethodSelect() instanceof MemberSelectTree select ? select.getIdentifier().toString() : node.getMethodSelect().toString();
                                if (SINKS.contains(name) && !node.getArguments().isEmpty()) {
                                    MethodTree method = null;
                                    for (TreePath path = getCurrentPath(); path != null; path = path.getParentPath())
                                        if (path.getLeaf() instanceof MethodTree enclosing) { method = enclosing; break; }
                                    long start = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, node));
                                    long end = unit.getLineMap().getLineNumber(positions.getEndPosition(unit, node) - 1);
                                    System.out.printf("%s\t%s\t%s\t%d\t%d%n", file.getFileName(), method == null ? "" : method.getName(), name, start, end);
                                }
                                return super.visitMethodInvocation(node, ignored);
                            }
                        }.scan(unit, null);
                    }
                    if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR))
                        throw new IllegalArgumentException("Invalid Java in catalog: " + file);
                }
            }
        }
    }
}
