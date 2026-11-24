package io.injacking.model;

public enum Severity {
    HIGH("높음"), MEDIUM("주의");
    private final String label;
    Severity(String label) { this.label = label; }
    public String label() { return label; }
}
