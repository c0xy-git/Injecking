package io.injacking.analysis;

import io.injacking.model.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.*;

/** Reads source files only. Never runs builds, annotation processors, or application code. */
public final class ProjectScanner {
    public static final long MAX_FILE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_FILES = 10_000;
    private static final int INDEX_BATCH_FILES = 32;
    private static final int INDEX_BATCH_CHARACTERS = 512 * 1024;
    private static final Set<String> EXCLUDED = Set.of(".git", ".svn", ".hg", ".idea", ".gradle",
            "target", "build", "out", "bin", "node_modules", ".settings");

    public ScanReport scan(Path input, BooleanSupplier cancelled, Consumer<String> progress) throws IOException {
        long started = System.nanoTime();
        Path root = input.toAbsolutePath().normalize();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("경로가 존재하지 않습니다: " + root);
        if (Files.isSymbolicLink(root)) throw new IOException("심볼릭 링크 대신 실제 파일이나 폴더를 선택하세요.");
        if (!Files.isDirectory(root) && !supported(root)) throw new IOException("Java 소스(.java), MyBatis XML(.xml), 프로젝트 폴더를 선택하세요.");
        List<Path> candidates = new ArrayList<>();
        List<ScanIssue> issues = new ArrayList<>();
        int[] skipped = {0};
        boolean[] limited = {false};
        BooleanSupplier stop = () -> cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
        progress.accept("검사할 Java · XML 파일을 찾고 있습니다…");
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (stop.getAsBoolean()) return FileVisitResult.TERMINATE;
                if (!dir.equals(root) && EXCLUDED.contains(dir.getFileName().toString())) { skipped[0]++; return FileVisitResult.SKIP_SUBTREE; }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (stop.getAsBoolean()) return FileVisitResult.TERMINATE;
                if (attrs.isSymbolicLink()) { skipped[0]++; return FileVisitResult.CONTINUE; }
                if (!attrs.isRegularFile() || !supported(file)) return FileVisitResult.CONTINUE;
                if (candidates.size() >= MAX_FILES) { limited[0] = true; return FileVisitResult.TERMINATE; }
                if (attrs.size() > MAX_FILE_BYTES) {
                    skipped[0]++; issues.add(new ScanIssue(file, "2 MiB 크기 제한을 초과하여 제외했습니다."));
                } else candidates.add(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException ex) {
                skipped[0]++; issues.add(new ScanIssue(file, "읽기 실패: " + ex.getMessage()));
                return stop.getAsBoolean() ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }
        });
        if (limited[0]) issues.add(new ScanIssue(root, "최대 10,000개 파일까지만 검사합니다. 더 작은 하위 폴더를 선택하세요."));
        candidates.sort(Comparator.comparing(Path::toString));
        List<Path> scanned = new ArrayList<>();
        List<Finding> findings = new ArrayList<>();
        JavaSqlAnalyzer java = new JavaSqlAnalyzer();
        MyBatisXmlAnalyzer xml = new MyBatisXmlAnalyzer();
        JavaSourceIndex index = new JavaSourceIndex();
        List<String> batch = new ArrayList<>(INDEX_BATCH_FILES);
        int batchCharacters = 0;
        for (Path file : candidates) {
            if (stop.getAsBoolean()) break;
            if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java")) continue;
            progress.accept("호출 관계 수집 중 · " + file.getFileName());
            try {
                String source = readSource(file);
                if (batch.size() == INDEX_BATCH_FILES || batchCharacters + source.length() > INDEX_BATCH_CHARACTERS) {
                    index.addSources(batch);
                    batch.clear();
                    batchCharacters = 0;
                }
                batch.add(source);
                batchCharacters += source.length();
            }
            catch (IOException ignored) { /* Reported by the normal analysis pass below. */ }
        }
        if (!stop.getAsBoolean()) index.addSources(batch);
        if (index.limited()) issues.add(new ScanIssue(root, "메서드 반환값 요약의 크기 제한에 도달했습니다. 요약하지 못한 호출은 안전하다고 가정하지 않고 미확인 값으로 처리합니다."));
        for (Path file : candidates) {
            if (stop.getAsBoolean()) break;
            progress.accept("검사 중 " + (scanned.size() + 1) + "/" + candidates.size() + " · " + file.getFileName());
            try {
                String source = readSource(file);
                AnalysisResult result = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java")
                        ? java.analyze(file, source, index) : xml.analyze(file, source);
                scanned.add(file); findings.addAll(result.findings()); issues.addAll(result.issues());
            } catch (CharacterCodingException ex) {
                skipped[0]++; issues.add(new ScanIssue(file, "UTF-8 파일이 아닙니다. UTF-8로 변환 후 재검사하세요."));
            } catch (IOException | RuntimeException ex) {
                skipped[0]++; issues.add(new ScanIssue(file, "분석 실패: " + ex.getClass().getSimpleName() + " · " + ex.getMessage()));
            }
        }
        if (scanned.isEmpty() && issues.isEmpty() && !stop.getAsBoolean()) {
            issues.add(new ScanIssue(root, "검사할 Java 또는 MyBatis XML 파일이 없습니다. 소스가 있는 폴더를 선택하세요."));
        }
        findings.sort(Comparator.comparing(Finding::severity).thenComparing(f -> f.file().toString()).thenComparingInt(Finding::line));
        return new ScanReport(root, scanned, findings, issues, skipped[0],
                (System.nanoTime() - started) / 1_000_000, stop.getAsBoolean());
    }

    private static boolean supported(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".java") || name.endsWith(".xml");
    }

    private static String readSource(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("검사 도중 파일이 심볼릭 링크로 바뀌었습니다.");
        byte[] data;
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            data = stream.readNBytes((int) MAX_FILE_BYTES + 1);
        }
        if (data.length > MAX_FILE_BYTES) throw new IOException("2 MiB 크기 제한을 초과했습니다.");
        String source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        return source.startsWith("\uFEFF") ? source.substring(1) : source;
    }
}
