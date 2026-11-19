package io.injacking.model;

import java.nio.file.Path;
import java.util.List;

public record Finding(Path file, int line, int column, int endLine, String originalCode, List<String> trace) {
    public Finding { trace = List.copyOf(trace); }
}
