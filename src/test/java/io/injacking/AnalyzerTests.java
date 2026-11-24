package io.injacking;

import io.injacking.analysis.AnalysisResult;
import io.injacking.analysis.JavaSqlAnalyzer;
import io.injacking.analysis.ProjectScanner;
import io.injacking.model.ScanReport;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/** Dependency-free regression suite. Run with ./test.sh (JDK 17+). */
public final class AnalyzerTests {
    private static int passed;
    private static int failed;
    private static final Path SOURCE = Path.of("Example.java").toAbsolutePath();

    @FunctionalInterface interface Check { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        test("Malformed Java reports analysis issues", () -> require(!java("class Example { void broken( { }").issues().isEmpty(), "Parse errors must be visible"));
        test("Project traversal excludes generated directories", AnalyzerTests::projectTraversal);
        test("An empty source directory is disclosed", AnalyzerTests::emptyDirectory);
        test("Project traversal does not follow symlinks", AnalyzerTests::symlinkTraversal);
        test("Single-file scan and cancellation", AnalyzerTests::singleFileAndCancellation);
        test("Non-UTF-8 and oversized files are reported", AnalyzerTests::skippedFiles);
        System.out.printf("%nResult: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static void test(String name, Check check) {
        try { check.run(); passed++; System.out.println("PASS " + name); }
        catch (Throwable e) { failed++; System.err.println("FAIL " + name + ": " + e); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String jdbc(String body) {
        return "import java.sql.*; class Example { void search(Connection connection, Statement statement, String keyword) throws SQLException { " + body + " } }";
    }

    private static AnalysisResult java(String source) { return new JavaSqlAnalyzer().analyze(SOURCE, source); }
    private static void projectTraversal() throws Exception {
        Path root = Files.createTempDirectory("injacking-traversal-test-");
        try {
            Files.writeString(root.resolve("Repository.java"), jdbc("statement.executeQuery(\"SELECT * FROM products WHERE title='\" + keyword + \"'\");"));
            for (String ignored : List.of("target", "build", ".git")) {
                Files.createDirectories(root.resolve(ignored));
                Files.writeString(root.resolve(ignored).resolve("Ignored.java"), jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            }
            Files.writeString(root.resolve("README.txt"), "SELECT ${keyword}");
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().size() == 1, "Only source file outside excluded directories should be scanned: " + report.scannedFiles());
            require(!report.cancelled(), "Normal scan must not be cancelled");
        } finally { removeTree(root); }
    }

    private static void emptyDirectory() throws Exception {
        Path root = Files.createTempDirectory("injacking-empty-test-");
        try {
            Files.writeString(root.resolve("README.txt"), "Not a source file");
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty() && !report.issues().isEmpty(), "No source files must not appear as a complete clean scan");
        } finally { removeTree(root); }
    }

    private static void symlinkTraversal() throws Exception {
        Path root = Files.createTempDirectory("injacking-symlink-test-");
        Path outside = Files.createTempDirectory("injacking-outside-test-");
        try {
            Files.writeString(outside.resolve("Outside.java"), jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            try { Files.createSymbolicLink(root.resolve("linked"), outside); }
            catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
                System.out.println("  Symlink assertion skipped: unavailable on this filesystem");
                return;
            }
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty(), "Directory symlink must not be traversed");
        } finally { removeTree(root); removeTree(outside); }
    }

    private static void singleFileAndCancellation() throws Exception {
        Path root = Files.createTempDirectory("injacking-single-test-");
        try {
            Path file = root.resolve("Example.java");
            Files.writeString(file, jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            ScanReport single = new ProjectScanner().scan(file, () -> false, ignored -> {});
            require(single.scannedFiles().size() == 1, "Single Java file must be scannable");
            ScanReport cancelled = new ProjectScanner().scan(root, () -> true, ignored -> {});
            require(cancelled.cancelled(), "Cancelled scan must not appear completed");
        } finally { removeTree(root); }
    }

    private static void skippedFiles() throws Exception {
        Path root = Files.createTempDirectory("injacking-skips-test-");
        try {
            Files.write(root.resolve("Legacy.java"), new byte[] { (byte) 0xC3, (byte) 0x28 });
            Files.write(root.resolve("Oversized.java"), new byte[2 * 1024 * 1024 + 1]);
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty(), "Unreadable or oversized files must not appear successfully scanned");
            require(report.issues().size() == 2 && report.skippedFiles() == 2, "Both skipped files must be disclosed");
        } finally { removeTree(root); }
    }

    private static void removeTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var files = Files.walk(root)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
