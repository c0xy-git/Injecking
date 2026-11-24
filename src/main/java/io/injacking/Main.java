package io.injacking;

import io.injacking.analysis.ProjectScanner;
import io.injacking.model.*;
import java.nio.file.*;

public final class Main {
    private Main() {}
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("--scan")) { System.exit(cli(args)); return; }
        if (args.length > 0 && (args[0].equals("--help") || args[0].equals("-h"))) { usage(); return; }
        usage();
        if (args.length > 0) System.exit(2);
    }
    private static int cli(String[] args) {
        if (args.length < 2) { usage(); return 2; }
        if (args.length != 2) { usage(); return 2; }
        try {
            Path root = Path.of(args[1]);
            ScanReport r = new ProjectScanner().scan(root, () -> false, text -> System.err.println(text));
            System.out.printf("INJACKING · 검사 파일 %d · 위험 후보 %d · 분석 알림 %d%n", r.scannedFiles().size(), r.findings().size(), r.issues().size());
            for (Finding f : r.findings()) System.out.printf("[%s] %s:%d:%d %s (%s)%n", f.severity(), f.file(), f.line(), f.column(), f.title(), f.ruleId());
            for (ScanIssue issue : r.issues()) System.err.printf("[분석 알림] %s: %s%n", issue.file(), issue.message());
            System.out.println("지원 패턴의 검사 결과이며, 0건이 안전을 보장하지 않습니다. 수정안은 예시입니다.");
            return !r.issues().isEmpty() || r.cancelled() ? 2 : r.findings().isEmpty() ? 0 : 1;
        } catch (Exception ex) { System.err.println("오류: " + ex.getMessage()); return 2; }
    }
    private static void usage() {
        System.out.println("  java -jar build/injacking.jar --scan <파일 또는 폴더>");
    }
}
