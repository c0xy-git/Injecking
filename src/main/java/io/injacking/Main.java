package io.injacking;
import io.injacking.analysis.ProjectScanner;
import io.injacking.model.*;
import java.nio.file.Path;
public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { System.out.println("사용법: --scan <경로>"); return; }
        if (args[0].equals("--scan") && args.length != 2) {
            System.err.println("사용법: --scan <경로>");
            return;
        }
        Path path = Path.of(args[0].equals("--scan") ? args[1] : args[0]);
        ScanReport r = new ProjectScanner().scan(path, () -> false, System.err::println);
        System.out.println("검사 파일 " + r.scannedFiles().size() + " · 후보 " + r.findings().size() + " · 알림 " + r.issues().size());
        for (Finding f : r.findings()) {
            System.out.println(f.file() + ":" + f.line() + " " + f.originalCode());
            f.trace().forEach(System.out::println);
        }
        for (ScanIssue i : r.issues()) System.err.println(i.message());
    }
}
