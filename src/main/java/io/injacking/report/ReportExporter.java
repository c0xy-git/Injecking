package io.injacking.report;

import io.injacking.model.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;

/** Standalone offline reports; all user-controlled text is escaped. */
public final class ReportExporter {
    private ReportExporter() {}
    public static void writeJson(ScanReport report, Path output) throws IOException {
        Files.writeString(output, toJson(report), StandardCharsets.UTF_8);
    }
    public static void writeHtml(ScanReport report, Path output) throws IOException {
        Files.writeString(output, toHtml(report), StandardCharsets.UTF_8);
    }
    public static String toJson(ScanReport r) {
        StringBuilder b = new StringBuilder("{\n  \"tool\": \"INJACKING\",\n  \"version\": \"0.1.0\",\n  \"exportedAt\": ")
                .append(q(Instant.now().toString())).append(",\n  \"root\": ").append(q(r.root().toString()))
                .append(",\n  \"cancelled\": ").append(r.cancelled()).append(",\n  \"durationMillis\": ").append(r.durationMillis())
                .append(",\n  \"skippedFilesOrDirectories\": ").append(r.skippedFiles())
                .append(",\n  \"limitation\": ").append(q("지원하는 패턴의 정적 검사 결과이며, 미탐지와 오탐이 가능합니다. 수정안은 검토가 필요한 예시입니다."))
                .append(",\n  \"scannedFiles\": [");
        for (int i = 0; i < r.scannedFiles().size(); i++) { if (i > 0) b.append(','); b.append(q(r.scannedFiles().get(i).toString())); }
        b.append("],\n  \"findings\": [");
        for (int i = 0; i < r.findings().size(); i++) {
            if (i > 0) b.append(',');
            Finding f = r.findings().get(i);
            b.append("\n    {\"ruleId\": ").append(q(f.ruleId())).append(", \"severity\": ").append(q(f.severity().name()))
                    .append(", \"confidence\": ").append(q(f.confidence().name())).append(", \"file\": ").append(q(f.file().toString()))
                    .append(", \"line\": ").append(f.line()).append(", \"column\": ").append(f.column()).append(", \"endLine\": ").append(f.endLine())
                    .append(", \"originalStartLine\": ").append(f.originalStartLine())
                    .append(", \"title\": ").append(q(f.title())).append(", \"reason\": ").append(q(f.reason()))
                    .append(", \"recommendation\": ").append(q(f.recommendation())).append(", \"originalCode\": ").append(q(f.originalCode()))
                    .append(", \"suggestedCode\": ").append(q(f.suggestedCode())).append(", \"trace\": [");
            for (int j = 0; j < f.trace().size(); j++) { if (j > 0) b.append(','); b.append(q(f.trace().get(j))); }
            b.append("]}");
        }
        b.append("\n  ],\n  \"issues\": [");
        for (int i = 0; i < r.issues().size(); i++) {
            if (i > 0) b.append(','); ScanIssue issue = r.issues().get(i);
            b.append("{\"file\": ").append(q(issue.file().toString())).append(", \"message\": ").append(q(issue.message())).append('}');
        }
        return b.append("]\n}\n").toString();
    }
    public static String toHtml(ScanReport r) {
        StringBuilder b = new StringBuilder("<!doctype html><html lang=\"ko\"><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>INJACKING 검사 보고서</title><style>body{margin:0;background:#f5f7fb;color:#172536;font:15px/1.7 system-ui,sans-serif}"
                + "main{max-width:1200px;margin:40px auto;padding:24px}header{border-top:5px solid #0e9186}h1{letter-spacing:-1px}"
                + "article,.summary{padding:24px;margin:20px 0;background:white;border:1px solid #dce3eb;border-radius:12px}"
                + ".label{font-size:12px;color:#607188}small{color:#63748a}.diff{display:grid;grid-template-columns:1fr 1fr;gap:16px}"
                + "pre{white-space:pre-wrap;overflow-wrap:anywhere;padding:16px;border-radius:8px;font:13px/1.7 ui-monospace,monospace}"
                + ".before{background:#fff1f1}.after{background:#ecfaf3}.high{color:#b83242}.medium{color:#916210}"
                + "@media(max-width:700px){.diff{grid-template-columns:1fr}main{margin:0;padding:12px}}</style><main><header>"
                + "<p class=\"label\">SOURCE SECURITY REVIEW / 0.1.0</p><h1>INJACKING 검사 보고서</h1><p>")
                .append(h(r.root().toString())).append("</p></header><section class=\"summary\"><strong>")
                .append(r.cancelled() ? "중단됨 · 부분 결과" : r.issues().isEmpty() ? "검사 완료" : "분석 알림 있음 · 불완전 검사")
                .append("</strong><p>검사 파일 ").append(r.scannedFiles().size()).append(" · 높음 ").append(r.highCount())
                .append(" · 주의 ").append(r.mediumCount()).append(" · 분석 알림 ").append(r.issues().size())
                .append(" · 제외 파일/폴더 ").append(r.skippedFiles()).append(" · ").append(r.durationMillis()).append(" ms</p>")
                .append("<small>지원하는 패턴의 정적 검사 결과이며 안전성 인증이 아닙니다. 수정 코드는 예시이며 변수·반환형·SQL 의미를 확인한 후 적용하세요.</small></section>");
        if (r.findings().isEmpty()) b.append("<p>검사한 범위에서 지원하는 위험 패턴이 탐지되지 않았습니다.</p>");
        for (Finding f : r.findings()) {
            b.append("<article><small class=\"").append(f.severity() == Severity.HIGH ? "high" : "medium").append("\">")
                    .append(h(f.severity().label())).append(" · ").append(h(f.ruleId())).append(" · 패턴 신뢰도 ").append(h(f.confidence().label()))
                    .append("</small><h2>").append(h(f.title())).append("</h2><small>").append(h(f.file().toString())).append(':').append(f.line())
                    .append("</small><p>").append(h(f.reason())).append("</p><p>").append(h(f.recommendation())).append("</p><ol>");
            for (String trace : f.trace()) b.append("<li>").append(h(trace)).append("</li>");
            b.append("</ol><div class=\"diff\"><div><strong>현재 코드</strong><pre class=\"before\">").append(h(f.originalCode()))
                    .append("</pre></div><div><strong>수정 예시 · 검토 후 적용</strong><pre class=\"after\">").append(h(f.suggestedCode()))
                    .append("</pre></div></div></article>");
        }
        if (!r.issues().isEmpty()) {
            b.append("<section class=\"summary\"><h2>분석 알림</h2><ul>");
            for (ScanIssue issue : r.issues()) b.append("<li>").append(h(issue.file().toString())).append(" — ").append(h(issue.message())).append("</li>");
            b.append("</ul></section>");
        }
        return b.append("<footer><small>INJACKING · Java SQL injection review · 로컬 정적 분석</small></footer></main></html>").toString();
    }
    private static String h(String value) { return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;"); }
    private static String q(String value) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\""); case '\\' -> b.append("\\\\"); case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r"); case '\t' -> b.append("\\t");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int)c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }
}
