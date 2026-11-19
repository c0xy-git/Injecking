package io.injacking;
import java.nio.file.Path;
import io.injacking.analysis.*;
public final class AnalyzerTests {
    private static int passed;
    public static void main(String[] args) throws Exception {
        check(!scan("s.executeQuery(\"SELECT * FROM t WHERE x=\" + input);").findings().isEmpty()); // 직접 연결 탐지
        check(scan("s.executeQuery(\"SELECT * FROM t\");").findings().isEmpty()); // 고정 SQL
        check(!new JavaSqlAnalyzer().analyze(Path.of("Bad.java"), "class {").issues().isEmpty()); // 문법 오류
        check(!scan("String q = \"SELECT * FROM t WHERE x=\" + input; s.executeQuery(q);").findings().isEmpty()); // 변수 추적
        check(scan("String q = \"SELECT * FROM t\"; s.executeQuery(q);").findings().isEmpty()); // 상수 변수
        check(new ProjectScanner().scan(Path.of("samples/vulnerable/ProductSearchRepository.java"),
                () -> false, ignored -> {}).findings().size() == 1); // 배포된 JDBC 검색 예제
        var location = scan("String q = \"SELECT * FROM t WHERE x=\" + input; s.executeQuery(q);").findings().get(0);
        check(location.line() > 0 && location.column() > 0 && location.originalCode().contains("executeQuery(q)"));
        check(!location.trace().isEmpty());
        System.out.println("Stage checks passed: " + passed);
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("Stage check " + (passed+1)); passed++; }
    private static AnalysisResult scan(String body) {
        return new JavaSqlAnalyzer().analyze(Path.of("Example.java"), "import java.sql.*; class Example { void run(Statement s, String input) throws Exception {" + body + "} }");
    }
}
