package io.injacking.model;

import java.nio.file.Path;
import java.util.List;

public record Finding(String ruleId, Severity severity, Confidence confidence,
                      Path file, int line, int column, int endLine,
                      String title, String reason, String recommendation,
                      String originalCode, String suggestedCode, List<String> trace,
                      int originalStartLine) {
    public Finding { trace = List.copyOf(trace); }
    public Finding(String ruleId, Severity severity, Confidence confidence,
                   Path file, int line, int column, int endLine,
                   String title, String reason, String recommendation,
                   String originalCode, String suggestedCode, List<String> trace) {
        this(ruleId, severity, confidence, file, line, column, endLine, title,
                reason, recommendation, originalCode, suggestedCode, trace, line);
    }
}
