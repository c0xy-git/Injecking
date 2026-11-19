package io.injacking.analysis;

import io.injacking.model.Finding;
import io.injacking.model.ScanIssue;
import java.util.List;

public record AnalysisResult(List<Finding> findings, List<ScanIssue> issues) {
    public AnalysisResult { findings = List.copyOf(findings); issues = List.copyOf(issues); }
}
