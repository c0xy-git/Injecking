package io.injacking.model;

import java.nio.file.Path;

public record ScanIssue(Path file, String message) {}
