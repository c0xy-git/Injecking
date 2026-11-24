package io.injacking.model;

import java.nio.file.Path;
import java.util.List;

public record ScanReport(Path root, List<Path> scannedFiles, List<Finding> findings,
                         List<ScanIssue> issues, int skippedFiles,
                         long durationMillis, boolean cancelled) {
    public ScanReport {
        scannedFiles = List.copyOf(scannedFiles);
        findings = List.copyOf(findings);
        issues = List.copyOf(issues);
    }
    public long highCount() { return findings.stream().filter(f -> f.severity() == Severity.HIGH).count(); }
    public long mediumCount() { return findings.stream().filter(f -> f.severity() == Severity.MEDIUM).count(); }
}
