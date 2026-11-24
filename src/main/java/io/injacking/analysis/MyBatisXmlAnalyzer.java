package io.injacking.analysis;

import io.injacking.model.*;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/** Parses mapper structure without resolving any external DTDs or entities. */
public final class MyBatisXmlAnalyzer {
    private static final Pattern SUBSTITUTION = Pattern.compile("\\$\\{([^}]+)}");
    private static final Set<String> SQL_ELEMENTS = Set.of("select", "insert", "update", "delete", "sql");

    public AnalysisResult analyze(Path file, String source) {
        List<Finding> findings = new ArrayList<>();
        List<ScanIssue> issues = new ArrayList<>();
        String masked = maskComments(source);
        if (Pattern.compile("<!ENTITY\\s", Pattern.CASE_INSENSITIVE).matcher(masked).find()) {
            return new AnalysisResult(List.of(), List.of(new ScanIssue(file, "사용자 정의 XML 엔터티가 있어 분석하지 않았습니다. 외부 자원은 읽지 않습니다.")));
        }
        String textOnly = maskMarkup(masked);
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setValidating(false);
            factory.setXIncludeAware(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            reader.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            DefaultHandler handler = new DefaultHandler() {
                Locator locator;
                int depth;
                boolean mapper;
                int sqlDepth = -1, startLine, startOffset;
                String element, statementId;
                StringBuilder sql;
                @Override public void setDocumentLocator(Locator value) { locator = value; }
                @Override public void startElement(String uri, String local, String name, Attributes attributes) {
                    depth++;
                    if (depth == 1) mapper = name.equals("mapper");
                    if (mapper && depth == 2 && SQL_ELEMENTS.contains(name)) {
                        sqlDepth = depth; startLine = locator.getLineNumber();
                        int tagEnd = offsetAt(source, startLine, locator.getColumnNumber());
                        startOffset = masked.lastIndexOf("<" + name, Math.min(tagEnd, masked.length()));
                        if (startOffset < 0) startOffset = lineOffset(source, startLine);
                        startLine = lineAt(source, startOffset);
                        element = name; statementId = attributes.getValue("id"); sql = new StringBuilder();
                    }
                }
                @Override public void characters(char[] ch, int start, int length) {
                    if (sqlDepth != -1) sql.append(ch, start, length);
                }
                @Override public void endElement(String uri, String local, String name) {
                    if (depth == sqlDepth) {
                        int endLine = locator.getLineNumber();
                        int end = Math.min(source.length(), offsetAt(source, endLine, locator.getColumnNumber()));
                        String original = source.substring(startOffset, Math.max(startOffset, end)).stripTrailing();
                        String searchable = textOnly.substring(startOffset, Math.max(startOffset, end));
                        Matcher matcher = SUBSTITUTION.matcher(searchable);
                        int emitted = 0;
                        while (matcher.find()) {
                            // Only report substitutions present in SQL text, not arbitrary mapper attributes.
                            if (!sql.toString().contains(matcher.group())) continue;
                            int absolute = startOffset + matcher.start();
                            String before = searchable.substring(0, matcher.start());
                            String key = matcher.group(1);
                            String clause = lastClause(before);
                            boolean structural = Set.of("ORDER BY", "GROUP BY", "SELECT", "FROM", "JOIN", "INTO", "UPDATE", "").contains(clause)
                                    || Pattern.compile("(?is)\\b(?:WHERE|ON|HAVING|SET|AND|OR)\\s*\\(*\\s*$").matcher(before).find();
                            String recommendation = structural
                                    ? "테이블·컬럼명이나 SQL 조건·정렬 구문은 #{}로 바인딩할 수 없습니다. <choose>로 고정 SQL 조각만 선택하거나 Java에서 허용 값에 매핑하세요."
                                    : "값은 ${} 문자열 치환 대신 #{} 매개변수 바인딩을 사용하세요. LIKE 검색은 와일드카드를 값에 포함해 바인딩하세요.";
                            findings.add(new Finding(structural ? (Set.of("ORDER BY", "GROUP BY").contains(clause) ? "MYBATIS-ORDER" : "MYBATIS-STRUCTURE") : "MYBATIS-SUBSTITUTION",
                                    Severity.HIGH, Confidence.HIGH, file, lineAt(source, absolute), columnAt(source, absolute), endLine,
                                    structural ? "MyBatis SQL 구조의 동적 삽입" : "MyBatis ${} 직접 문자열 치환",
                                    "mapper " + element + " [" + Objects.toString(statementId, "이름 없음") + "]의 " + matcher.group()
                                            + "는 SQL에 그대로 삽입됩니다. 외부 입력이 전달되는지 검토해야 합니다.",
                                    recommendation, original, suggestion(original, key, structural, clause),
                                    List.of("MyBatis mapper XML", "SQL 구문: " + element + " / " + Objects.toString(statementId, ""),
                                            matcher.group() + " → SQL 직접 치환"), startLine));
                            emitted++;
                        }
                        long parsedTokens = SUBSTITUTION.matcher(sql).results().count();
                        if (parsedTokens > emitted) {
                            issues.add(new ScanIssue(file, "XML " + startLine + "행: 엔터티 등으로 표현되어 원문 위치를 특정하지 못한 ${}가 "
                                    + (parsedTokens - emitted) + "개 있습니다. 직접 검토가 필요합니다."));
                        }
                        sqlDepth = -1; sql = null;
                    }
                    depth--;
                }
                @Override public void error(SAXParseException ex) throws SAXException { throw ex; }
                @Override public void fatalError(SAXParseException ex) throws SAXException { throw ex; }
            };
            reader.setContentHandler(handler); reader.setErrorHandler(handler);
            reader.parse(new InputSource(new StringReader(source)));
        } catch (Exception ex) {
            findings.clear();
            issues.add(new ScanIssue(file, "XML 분석 실패: " + ex.getMessage()));
        }
        return new AnalysisResult(findings, issues);
    }

    private static String suggestion(String original, String key, boolean structural, String clause) {
        if (structural && Set.of("WHERE", "ON", "HAVING", "AND", "OR", "SET").contains(clause)) {
            return "<!-- 수정 예시: SQL 조건·대입 구문은 고정된 템플릿만 선택하세요. -->\n"
                    + "<!-- 실제 스키마와 기존 SQL 의미에 맞게 조정할 조각입니다. 값만 #{}로 바인딩합니다. -->\n"
                    + (clause.equals("SET")
                    ? "<choose>\n  <when test=\"fieldChoice == 'price'\">price = #{price}</when>\n  <otherwise>title = #{title}</otherwise>\n</choose>"
                    : "<choose>\n  <when test=\"filterChoice == 'price'\">price &gt;= #{minPrice}</when>\n  <otherwise>title = #{title}</otherwise>\n</choose>");
        }
        if (structural && Set.of("FROM", "JOIN", "INTO", "UPDATE").contains(clause)) {
            return "<!-- 수정 예시: 테이블명은 바인딩할 수 없습니다. 실제 허용 테이블만 선택하세요. -->\n"
                    + "<!-- 기존 SQL의 동적 테이블명 위치에 넣는 조각입니다. -->\n<choose>\n"
                    + "  <when test=\"tableChoice == 'archive'\">archived_products</when>\n"
                    + "  <otherwise>products</otherwise>\n</choose>";
        }
        if (structural && !clause.equals("ORDER BY")) {
            return "<!-- 수정 예시: SQL 구조는 #{}로 바인딩하지 말고 고정된 조각으로 제한하세요. -->\n"
                    + "<!-- 기존 SQL에 맞춰 파라미터·허용 조각을 정하세요. 전체 쿼리의 대체 코드가 아닙니다. -->\n<choose>\n"
                    + "  <when test=\"fieldChoice == 'price'\">price</when>\n"
                    + "  <otherwise>title</otherwise>\n</choose>";
        }
        if (structural) return "<!-- 수정 예시: 파라미터 이름과 허용 컬럼을 실제 서비스에 맞게 조정하세요. -->\n"
                + "<!-- 값 조건은 #{keyword} 등으로 별도 바인딩합니다. -->\n"
                + "ORDER BY\n<choose>\n  <when test=\"sort == 'price'\">price</when>\n"
                + "  <when test=\"sort == 'title'\">title</when>\n  <otherwise>created_at</otherwise>\n</choose>\n"
                + "<choose>\n  <when test=\"direction == 'asc'\">ASC</when>\n  <otherwise>DESC</otherwise>\n</choose>";
        String token = "${" + key + "}";
        if (original.contains("'%" + token + "%'") && key.matches("[a-zA-Z_][a-zA-Z0-9_.]*")) {
            String bindName = key.replace('.', '_') + "Pattern";
            String replaced = original.replace("'%" + token + "%'", "#{" + bindName + "}");
            int at = replaced.indexOf('>') + 1;
            return "<!-- 수정 예시: 검색 파라미터의 null 처리도 확인하세요. -->\n" + replaced.substring(0, at)
                    + "\n  <bind name=\"" + bindName + "\" value=\"'%' + " + key + " + '%'\" />" + replaced.substring(at);
        }
        return "<!-- 수정 예시: 다른 ${} 항목도 각각 검토하세요. -->\n" + original
                .replace("'" + token + "'", "#{" + key + "}")
                .replace(token, "#{" + key + "}");
    }

    private static String lastClause(String before) {
        String sql = before.replaceAll("\\$\\{[^}]*}", " ");
        Matcher clauses = Pattern.compile("(?i)\\b(ORDER\\s+BY|GROUP\\s+BY|SELECT|FROM|JOIN|INTO|UPDATE|WHERE|ON|HAVING|LIMIT|OFFSET|FETCH|VALUES|SET|AND|OR)\\b").matcher(sql);
        String last = "";
        while (clauses.find()) last = clauses.group(1).toUpperCase(Locale.ROOT).replaceAll("\\s+", " ");
        return last;
    }

    private static String maskComments(String text) {
        StringBuilder result = new StringBuilder(text);
        for (int i = 0; i < text.length();) {
            if (text.startsWith("<![CDATA[", i)) {
                int end = text.indexOf("]]>", i + 9);
                i = end < 0 ? text.length() : end + 3;
            } else if (text.startsWith("<!--", i)) {
                int end = text.indexOf("-->", i + 4);
                end = end < 0 ? text.length() : end + 3;
                maskRange(result, i, end);
                i = end;
            } else i++;
        }
        return result.toString();
    }

    /** Preserve source offsets while excluding attributes/tags; CDATA contents are SQL text. */
    private static String maskMarkup(String text) {
        StringBuilder result = new StringBuilder(text);
        for (int i = 0; i < text.length();) {
            if (text.startsWith("<![CDATA[", i)) {
                maskRange(result, i, i + 9);
                int end = text.indexOf("]]>", i + 9);
                if (end < 0) break;
                maskRange(result, end, end + 3);
                i = end + 3;
            } else if (text.charAt(i) == '<') {
                int end = i + 1;
                char quote = 0;
                for (; end < text.length(); end++) {
                    char c = text.charAt(end);
                    if (quote != 0) { if (c == quote) quote = 0; }
                    else if (c == '\'' || c == '"') quote = c;
                    else if (c == '>') { end++; break; }
                }
                maskRange(result, i, end);
                i = end;
            } else i++;
        }
        return result.toString();
    }

    private static void maskRange(StringBuilder text, int start, int end) {
        for (int i = start; i < end; i++) if (text.charAt(i) != '\n' && text.charAt(i) != '\r') text.setCharAt(i, ' ');
    }
    private static int lineOffset(String source, int line) {
        int at = 0;
        for (int i = 1; i < line; i++) { int next = source.indexOf('\n', at); if (next < 0) return source.length(); at = next + 1; }
        return at;
    }
    private static int offsetAt(String source, int line, int column) { return Math.min(source.length(), lineOffset(source, line) + Math.max(0, column - 1)); }
    private static int lineAt(String source, int offset) { int line = 1; for (int i = 0; i < offset; i++) if (source.charAt(i) == '\n') line++; return line; }
    private static int columnAt(String source, int offset) { return offset - source.lastIndexOf('\n', offset - 1); }
}
