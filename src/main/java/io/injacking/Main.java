package io.injacking;

import io.injacking.analysis.ProjectScanner;
import io.injacking.model.*;
import io.injacking.report.ReportExporter;
import io.injacking.ui.AppFrame;
import java.awt.GraphicsEnvironment;
import java.nio.file.*;
import javax.swing.*;

public final class Main {
    private Main() {}
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("--scan")) { System.exit(cli(args)); return; }
        if (args.length > 0 && (args[0].equals("--help") || args[0].equals("-h"))) { usage(); return; }
        if (args.length > 1) { usage(); System.exit(2); return; }
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("화면을 사용할 수 없습니다. --scan <경로> [--json <파일>] [--html <파일>] 옵션을 사용하세요.");
            System.exit(2); return;
        }
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
                AppFrame.configureTheme();
                AppFrame frame = new AppFrame(); frame.setVisible(true);
                if (args.length == 1) frame.loadPath(args[0].equals("--demo") ? DemoProject.create() : Path.of(args[0]));
            } catch (Exception ex) { JOptionPane.showMessageDialog(null, ex.getMessage(), "INJACKING 시작 실패", JOptionPane.ERROR_MESSAGE); }
        });
    }
    private static int cli(String[] args) {
        if (args.length < 2) { usage(); return 2; }
        Path json = null, html = null;
        try {
            for (int i = 2; i < args.length; i += 2) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("출력 파일 경로가 필요합니다.");
                switch (args[i]) {
                    case "--json" -> json = Path.of(args[i + 1]);
                    case "--html" -> html = Path.of(args[i + 1]);
                    default -> throw new IllegalArgumentException("알 수 없는 옵션: " + args[i]);
                }
            }
            Path root = args[1].equals("--demo") ? DemoProject.create() : Path.of(args[1]);
            ScanReport r = new ProjectScanner().scan(root, () -> false, text -> System.err.println(text));
            System.out.printf("INJACKING · 검사 파일 %d · 위험 후보 %d · 분석 알림 %d%n", r.scannedFiles().size(), r.findings().size(), r.issues().size());
            for (Finding f : r.findings()) System.out.printf("[%s] %s:%d:%d %s (%s)%n", f.severity(), f.file(), f.line(), f.column(), f.title(), f.ruleId());
            for (ScanIssue issue : r.issues()) System.err.printf("[분석 알림] %s: %s%n", issue.file(), issue.message());
            System.out.println("지원 패턴의 검사 결과이며, 0건이 안전을 보장하지 않습니다. 수정안은 예시입니다.");
            if (json != null) { ensureNewOutput(json, r); ReportExporter.writeJson(r, json); }
            if (html != null) { ensureNewOutput(html, r); ReportExporter.writeHtml(r, html); }
            return !r.issues().isEmpty() || r.cancelled() ? 2 : r.findings().isEmpty() ? 0 : 1;
        } catch (Exception ex) { System.err.println("오류: " + ex.getMessage()); return 2; }
    }
    private static void ensureNewOutput(Path output, ScanReport r) throws java.io.IOException {
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) throw new java.io.IOException("기존 파일은 덮어쓰지 않습니다. 새 출력 경로를 사용하세요: " + output);
        Path absolute = output.toAbsolutePath().normalize();
        if (r.scannedFiles().contains(absolute)) throw new java.io.IOException("검사한 소스에 보고서를 저장할 수 없습니다.");
    }
    private static void usage() {
        System.out.println("INJACKING 0.1.0 · Java 17+ JDK 필요\n"
                + "  java -jar build/injacking.jar                     Swing 화면\n"
                + "  java -jar build/injacking.jar --demo              데모 프로젝트\n"
                + "  java -jar build/injacking.jar <경로>              화면에서 경로 검사\n"
                + "  java -jar build/injacking.jar --scan <경로|--demo> [--json <새 파일>] [--html <새 파일>]\n"
                + "CLI 종료 코드: 0=위험 후보 없음, 1=위험 후보 있음, 2=오류/불완전 검사");
    }
}
