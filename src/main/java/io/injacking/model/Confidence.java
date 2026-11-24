package io.injacking.model;

public enum Confidence {
    HIGH("높음"), MEDIUM("중간");
    private final String label;
    Confidence(String label) { this.label = label; }
    public String label() { return label; }
}
