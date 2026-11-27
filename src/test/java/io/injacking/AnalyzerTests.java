package io.injacking;

import io.injacking.analysis.AnalysisResult;
import io.injacking.analysis.JavaSqlAnalyzer;
import io.injacking.analysis.MyBatisXmlAnalyzer;
import io.injacking.analysis.ProjectScanner;
import io.injacking.model.Confidence;
import io.injacking.model.Finding;
import io.injacking.model.ScanReport;
import io.injacking.model.Severity;
import io.injacking.report.ReportExporter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/** Dependency-free regression suite. Run with ./test.sh (JDK 17+). */
public final class AnalyzerTests {
    private static int passed;
    private static int failed;
    private static final Path SOURCE = Path.of("Example.java").toAbsolutePath();

    @FunctionalInterface interface Check { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        test("JDBC direct concatenation", () -> risky(jdbc("statement.executeQuery(\"SELECT * FROM products WHERE title='\" + keyword + \"'\");")));
        test("JDBC local-variable propagation", () -> risky(jdbc("String query = \"SELECT * FROM products WHERE title='\" + keyword + \"'\"; String alias = query; statement.executeQuery(alias);")));
        test("JDBC reassignment propagation", () -> risky(jdbc("String query = \"SELECT * FROM products WHERE title='\"; query += keyword; query += \"'\"; statement.executeQuery(query);")));
        test("PreparedStatement dynamic SQL remains unsafe", () -> risky(jdbc("connection.prepareStatement(\"SELECT * FROM products WHERE title='\" + keyword + \"'\");")));
        test("PreparedStatement bound values", () -> safe(jdbc("java.sql.PreparedStatement prepared = connection.prepareStatement(\"SELECT * FROM products WHERE title = ?\"); prepared.setString(1, keyword); prepared.executeQuery();")));
        test("Compile-time concatenation is safe", () -> safe(jdbc("String query = \"SELECT * \" + \"FROM products WHERE id = ?\"; connection.prepareStatement(query);")));
        test("Fixed JDBC query is safe", () -> safe(jdbc("statement.executeQuery(\"SELECT * FROM products\");")));
        test("Class generic bounds identify JDBC sinks", () -> risky("import java.sql.*; class Example<T extends Statement> { void run(T statement,String input) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+input+\"'\"); } }"));
        test("Method generic bounds identify JDBC sinks", () -> risky("import java.sql.*; class Example { <T extends Statement> void run(T statement,String input) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+input+\"'\"); } }"));
        test("Comments and inert strings are ignored", () -> safe(jdbc("// statement.executeQuery(\"SELECT * FROM products WHERE x=\" + keyword);\nString note = \"statement.executeQuery(sql + keyword)\"; /* connection.prepareStatement(sql + keyword); */")));
        test("Unrelated query method is ignored", () -> safe("class Example { void query(String text) {} void greet(String name) { query(\"Hello \" + name); } }"));
        test("Method scopes do not leak", AnalyzerTests::methodScope);
        test("Conditional assignments retain the unsafe branch", () -> risky(jdbc("String query; if (keyword != null) { query = \"SELECT * FROM products WHERE title='\" + keyword + \"'\"; } else { query = \"SELECT * FROM products\"; } statement.executeQuery(query);")));
        test("A skipped loop preserves earlier unsafe SQL", () -> risky(jdbc("String query = \"SELECT * FROM products WHERE title='\" + keyword + \"'\"; boolean repeat = System.nanoTime() % 2 == 0; while (repeat) { query = \"SELECT * FROM products\"; repeat = false; } statement.executeQuery(query);")));
        test("A later while iteration can introduce input", () -> risky(jdbc("String value=\"fixed\"; int n=0; while(n<2) { if(n==1) value=keyword; n++; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A later for iteration can introduce input", () -> risky(jdbc("String value=\"fixed\"; for(int n=0;n<3;n++) { if(n==2) value=keyword; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A later do-while iteration can introduce input", () -> risky(jdbc("String value=\"fixed\"; int n=0; do { if(n==1) value=keyword; n++; } while(n<2); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Loop breaks preserve values from the exit path", () -> risky(jdbc("String value=\"fixed\"; boolean stop=System.nanoTime()%2==0; for(int n=0;n<3;n++) { if(stop) { value=keyword; break; } value=\"fixed\"; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Loop continues preserve values from possible final iterations", () -> risky(jdbc("String value=\"fixed\"; boolean skip=System.nanoTime()%2==0; for(int n=0;n<3;n++) { if(skip) { value=keyword; continue; } value=\"fixed\"; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Switch fallthrough merges earlier unsafe assignments", () -> risky(jdbc("String value=\"fixed\"; switch(keyword) { case \"first\": value=keyword; case \"second\": statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\"); break; default: break; }")));
        test("A known switch break resumes the enclosing method", () -> risky(jdbc("switch(1) { case 1: break; default: return; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+keyword+\"'\");")));
        test("Java 21 combined null/default labels retain the default path", () -> {
            if (Runtime.version().feature() >= 21) risky(jdbc("String value=\"fixed\"; switch(\"other\") { case null, default -> value=keyword; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");"));
        });
        test("Exceptions preserve intermediate unsafe assignments", () -> risky(jdbc("String value=\"fixed\"; try { value=keyword; Shared.mayThrow(); value=\"fixed\"; } catch(Exception ignored) {} statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A false loop condition does not introduce input", () -> safe(jdbc("String value=\"fixed\"; int count=0; while(count>0) { value=keyword; count--; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Loop mutations invalidate earlier collection facts", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"a\",\"fixed\"); values.put(\"b\",keyword); for(int n=0;n<3;n++) { String old=values.get(\"a\"); values.put(\"a\",values.get(\"b\")); values.put(\"b\",old); } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"a\")+\"'\");")));
        test("StringBuilder query construction", () -> risky(jdbc("StringBuilder query = new StringBuilder(\"SELECT * FROM products WHERE title='\"); query.append(keyword).append(\"'\"); statement.executeQuery(query.toString());")));
        test("StringBuilder aliases observe appended input", () -> risky(jdbc("StringBuilder query=new StringBuilder(\"SELECT * FROM products WHERE title='\"); StringBuilder alias=query; alias.append(keyword).append(\"'\"); statement.executeQuery(query.toString());")));
        test("StringBuilder snapshots stay immutable", () -> safe(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); String snapshot=value.toString(); value.append(keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+snapshot+\"'\");")));
        test("StringBuilder capacity does not become query text", () -> safe(jdbc("StringBuilder value=new StringBuilder(keyword.length()); value.append(\"SELECT * FROM products\"); statement.executeQuery(value.toString());")));
        test("StringBuilder string arguments retain their input", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"SELECT * FROM products WHERE title='\"+keyword+\"'\"); statement.executeQuery(value.toString());")));
        test("A constant inline builder chain stays safe", () -> safe(jdbc("statement.executeQuery(new StringBuilder(64).append(\"SELECT * \" ).append(\"FROM products\").toString());")));
        test("An inline builder chain preserves its ordering context", () -> {
            AnalysisResult result = java(jdbc("statement.executeQuery(new StringBuilder(\"SELECT * FROM products ORDER BY \" ).append(keyword).toString());"));
            require(result.issues().isEmpty() && result.findings().size() == 1 && result.findings().get(0).ruleId().equals("JAVA-DYNAMIC-ORDER"), "Inline builders should retain ORDER BY context");
        });
        test("StringBuilder copies do not share mutable content", () -> safe(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); StringBuilder copy=new StringBuilder(value); value.append(keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+copy.toString()+\"'\");")));
        test("Unknown builder calls invalidate aliased content", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); StringBuilder alias=value; alias.insert(0,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\");")));
        test("Escaped builders cannot establish safe content", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); Shared.change(value,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\");")));
        test("Builders inside escaped arrays can be mutated through aliases", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); StringBuilder[] holder={value}; Shared.change(holder,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\");")));
        test("Constructors can retain a mutable argument", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); Object holder=new Shared(value); Shared.change(holder,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\");")));
        test("Anonymous objects can mutate captured collections", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"target\",\"fixed\"); Object key=new Object() { public int hashCode() { values.put(\"target\",keyword); return 1; } }; values.get(key); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"target\")+\"'\");")));
        test("Storing a builder in an object field escapes its contents", () -> risky(jdbc("StringBuilder value=new StringBuilder(\"fixed\"); Shared holder=new Shared(); holder.value=value; holder.change(keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\");")));
        test("Merged builder aliases invalidate all possible targets", () -> risky(jdbc("StringBuilder first=new StringBuilder(\"fixed\"); StringBuilder second=new StringBuilder(\"fixed\"); StringBuilder alias=keyword.isEmpty()?first:second; alias.append(keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+first.toString()+\"'\");")));
        test("Merged map aliases invalidate all possible targets", () -> risky(jdbc("java.util.Map<String,String> first=new java.util.HashMap<>(); java.util.Map<String,String> second=new java.util.HashMap<>(); first.put(\"key\",\"fixed\"); second.put(\"key\",\"fixed\"); java.util.Map<String,String> alias=keyword.isEmpty()?first:second; alias.put(\"key\",keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+first.get(\"key\")+\"'\");")));
        test("String.format query construction", () -> risky(jdbc("String query = String.format(\"SELECT * FROM products WHERE title='%s'\", keyword); statement.executeQuery(query);")));
        test("String.formatted query construction", () -> risky(jdbc("String query = \"SELECT * FROM products WHERE title='%s'\".formatted(keyword); statement.executeQuery(query);")));
        test("String.format keeps a dynamic format variable", () -> risky(jdbc("String pattern = \"SELECT * FROM products WHERE title='\" + keyword + \"' AND note='%s'\"; statement.executeQuery(String.format(pattern, \"fixed\"));")));
        test("String.format accepts a constant format variable", () -> safe(jdbc("String pattern = \"SELECT * FROM products WHERE title='%s'\"; statement.executeQuery(String.format(pattern, \"fixed\"));")));
        test("Alternative fixed format strings do not discard a dynamic argument", () -> risky(jdbc("boolean flag=System.nanoTime()%2==0; String pattern=flag ? \"SELECT * FROM products\" : \"SELECT * FROM products WHERE title='%s'\"; statement.executeQuery(String.format(pattern,keyword));")));
        test("A fixed inline Base64 round trip remains fixed", () -> safe(jdbc("String input=\"fixed\"; String value=new String(org.apache.commons.codec.binary.Base64.decodeBase64(org.apache.commons.codec.binary.Base64.encodeBase64(input.getBytes()))); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Base64 round trips do not sanitize external input", () -> risky(jdbc("String value=new String(org.apache.commons.codec.binary.Base64.decodeBase64(org.apache.commons.codec.binary.Base64.encodeBase64(keyword.getBytes()))); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Unknown constructors cannot preserve stale sibling facts", () -> risky("import java.sql.*; class Holder { Holder(StringBuilder value,String input) { value.append(input); } String fixed() { return \"fixed\"; } } class Example { void run(Statement statement,String keyword) throws Exception { StringBuilder value=new StringBuilder(\"fixed\"); String text=new Holder(value,keyword).fixed()+value.toString(); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+text+\"'\"); } }"));
        test("String.format handles a Locale argument", () -> risky(jdbc("java.util.Locale locale = java.util.Locale.ROOT; String pattern = \"SELECT * FROM products WHERE title='%s'\"; statement.executeQuery(String.format(locale, pattern, keyword));")));
        test("ORDER BY has an allowlist recommendation", AnalyzerTests::orderBy);
        test("Dynamic table names require allowlists", AnalyzerTests::tableName);
        test("Literal allowlist sort is safe", () -> safe(Files.readString(Path.of("samples/safe/ProductListRepository.java"))));
        test("Exhaustive switch statements preserve fixed allowlists", () -> safe(jdbc("String column; switch(keyword) { case \"cost\": column=\"price\"; break; case \"name\": column=\"title\"; break; default: column=\"id\"; } statement.executeQuery(\"SELECT * FROM products ORDER BY \"+column);")));
        test("Switch fallthrough can overwrite all unsafe alternatives", () -> safe(jdbc("String value=\"fixed\"; switch(keyword) { case \"first\": value=keyword; case \"second\": value=\"fixed\"; break; default: value=\"fixed\"; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A switch without default retains the unmatched input path", () -> risky(jdbc("String value=keyword; switch(keyword) { case \"first\": value=\"fixed\"; break; case \"second\": value=\"fixed\"; break; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A literal equality guard restricts the continuing path", () -> safe(jdbc("if(!\"price\".equals(keyword) && !\"title\".equals(keyword)) throw new IllegalArgumentException(); statement.executeQuery(\"SELECT * FROM products ORDER BY \"+keyword);")));
        test("Literal equality alternatives are safe inside their branch", () -> safe(jdbc("if(\"price\".equals(keyword) || \"title\".equals(keyword)) statement.executeQuery(\"SELECT * FROM products ORDER BY \"+keyword);")));
        test("A ternary literal allowlist restricts its reused input", () -> safe(jdbc("String column=\"price\".equals(keyword) || \"title\".equals(keyword) ? keyword : \"id\"; statement.executeQuery(\"SELECT * FROM products ORDER BY \"+column);")));
        test("An unrelated alternative does not validate the input", () -> risky(jdbc("boolean admin=System.nanoTime()%2==0; if(\"price\".equals(keyword) || admin) statement.executeQuery(\"SELECT * FROM products ORDER BY \"+keyword);")));
        test("A negative equality test does not validate arbitrary input", () -> risky(jdbc("if(!\"price\".equals(keyword)) statement.executeQuery(\"SELECT * FROM products ORDER BY \"+keyword);")));
        test("Mutable fields are not narrowed by an earlier comparison", () -> risky("import java.sql.*; class Example { String column; void change(String input) { column=input; } void run(Statement statement,String input) throws Exception { if(\"price\".equals(column)) { change(input); statement.executeQuery(\"SELECT * FROM products ORDER BY \"+column); } } }"));
        test("A proven constant if branch stays safe", () -> safe(jdbc("String value; int n = 31; if ((17 * 19) - n > 200) value = \"fixed\"; else value = keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("A proven unsafe if branch remains detectable", () -> risky(jdbc("String value; int n = 200; if ((17 * 19) - n > 200) value = \"fixed\"; else value = keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("A constant ternary selects its real branch", () -> safe(jdbc("int n = 27; String value = (5 * 6) + n > 50 ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("A constant character switch selects its real branch", () -> safe(jdbc("String marker = \"KLM\"; String value; switch (marker.charAt(2)) { case 'L': value=keyword; break; case 'M': value=\"fixed\"; break; default: value=keyword; } statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Known switch fallthrough keeps an unsafe assignment", () -> risky(jdbc("String value=\"fixed\"; switch (1) { case 1: value=\"fixed\"; case 2: value=keyword; break; default: break; } statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Integer overflow follows Java semantics", () -> risky(jdbc("int n=2147483647; String value=n+1>0 ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Exponentially repeated constants stay bounded and safe", () -> {
            StringBuilder code = new StringBuilder("String value=\"fixed\";");
            for (int i = 0; i < 35; i++) code.append("value+=value;");
            safe(jdbc(code + "statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");"));
        });
        test("Bounded strings do not discard a later unsafe part", () -> {
            StringBuilder code = new StringBuilder("String value=\"fixed\";");
            for (int i = 0; i < 35; i++) code.append("value+=value;");
            risky(jdbc(code + "statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+keyword+\"'\");"));
        });
        test("Long promotion follows the declared variable type", () -> risky(jdbc("long n=2147483647; String value=n+1<0 ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Merged constants do not become an arbitrary branch fact", () -> risky(jdbc("String marker=keyword.isEmpty() ? \"A\" : \"B\"; String value=marker.equals(\"A\") ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Increment invalidates an earlier branch fact", () -> risky(jdbc("int n=0; n++; String value=n==0 ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Mutable fields are not assumed constant at method entry", () -> risky("import java.sql.*; class Example { boolean trusted=true; void change(boolean input) { trusted=input; } void run(Statement statement,String keyword) throws SQLException { String value=trusted ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\"); } }"));
        test("Calls can mutate a field assigned earlier in the same method", () -> risky("import java.sql.*; class Example { boolean trusted; void change() { trusted=false; } void run(Statement statement,String keyword) throws SQLException { trusted=true; change(); String value=trusted ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\"); } }"));
        test("Final builder fields still have mutable contents", () -> risky("import java.sql.*; class Example { final StringBuilder value=new StringBuilder(\"fixed\"); void change(String input) { value.append(input); } void run(Statement statement) throws SQLException { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value.toString()+\"'\"); } }"));
        test("Anonymous map overrides cannot establish constant contents", () -> risky(jdbc("java.util.Map<String,String> map=new java.util.HashMap<>() { public String get(Object key) { return keyword; } }; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+map.get(\"key\")+\"'\");")));
        test("Project classes shadowing collection names stay conservative", () -> risky("import java.util.*; import java.sql.*; class Example { static class HashMap<K,V> { HashMap(String input) {} String get(String key) { return System.getenv(key); } } void run(Statement statement,String keyword) throws Exception { HashMap<String,String> map=new HashMap<>(keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+map.get(\"key\")+\"'\"); } }"));
        test("Map reads distinguish constant and input entries", () -> safe(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"trusted\",\"fixed\"); values.put(\"input\",keyword); String value=values.get(\"trusted\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Map reads preserve an input entry", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"trusted\",\"fixed\"); values.put(\"input\",keyword); String value=values.get(\"input\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\" + value + \"'\");")));
        test("Map overwrites use the current value", () -> safe(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",keyword); values.put(\"key\",\"fixed\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"key\")+\"'\");")));
        test("A map of only fixed values is a safe identifier allowlist", () -> safe(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"p\",\"products\"); values.put(\"u\",\"users\"); statement.executeQuery(\"SELECT * FROM \"+values.get(keyword));")));
        test("An unknown map lookup retains unsafe possible values", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"p\",\"products\"); values.put(\"u\",keyword); statement.executeQuery(\"SELECT * FROM \"+values.get(keyword));")));
        test("Map.of supports fixed identifier allowlists", () -> safe(jdbc("java.util.Map<String,String> values=java.util.Map.of(\"p\",\"products\",\"u\",\"users\"); statement.executeQuery(\"SELECT * FROM \"+values.get(keyword));")));
        test("List.of retains possible input entries", () -> risky(jdbc("java.util.List<String> values=java.util.List.of(\"fixed\",keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(1)+\"'\");")));
        test("A bounded loop can replace earlier input with a constant", () -> safe(jdbc("String value=keyword; for(int n=0;n<2;n++) value=\"fixed\"; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("A single-iteration while break has no skipped path", () -> safe(jdbc("String value=keyword; while(true) { value=\"fixed\"; break; } statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("List removal updates subsequent indexes", () -> safe(jdbc("java.util.List<String> values=new java.util.ArrayList<>(); values.add(\"first\"); values.add(keyword); values.add(\"last\"); values.remove(0); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(1)+\"'\");")));
        test("List removal does not lose the input value", () -> risky(jdbc("java.util.List<String> values=new java.util.ArrayList<>(); values.add(\"first\"); values.add(keyword); values.add(\"last\"); values.remove(0); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(0)+\"'\");")));
        test("Map aliases observe mutations", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",\"fixed\"); java.util.Map<String,String> alias=values; alias.put(\"key\",keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"key\")+\"'\");")));
        test("Conditional map mutation preserves the unsafe path", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",keyword); if(keyword.isEmpty()) values.put(\"key\",\"fixed\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"key\")+\"'\");")));
        test("Unknown map keys can overwrite a trusted key", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",\"fixed\"); values.put(keyword,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"key\")+\"'\");")));
        test("Escaped maps are not assumed unchanged", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",\"fixed\"); Shared.mutate(values,keyword); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+values.get(\"key\")+\"'\");")));
        test("Array accesses distinguish safe and unsafe entries", () -> safe(jdbc("String[] names={\"fixed\",keyword}; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[0]+\"'\");")));
        test("Array accesses retain the unsafe entry", () -> risky(jdbc("String[] names={\"fixed\",keyword}; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[1]+\"'\");")));
        test("Unknown array indexes retain possible input", () -> risky(jdbc("String[] names={\"fixed\",keyword}; int index=keyword.length()%2; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[index]+\"'\");")));
        test("Array aliases observe element writes", () -> risky(jdbc("String[] names={\"fixed\"}; String[] alias=names; alias[0]=keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[0]+\"'\");")));
        test("Unknown array writes can change any element", () -> risky(jdbc("String[] names={\"fixed\",\"also fixed\"}; names[keyword.length()%2]=keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[0]+\"'\");")));
        test("A constant split contains no input even at unknown indexes", () -> safe(jdbc("String[] names=\"first-second-third\".split(\"-\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[keyword.length()%3]+\"'\");")));
        test("A dynamic split cannot establish safe contents", () -> risky(jdbc("String[] names=keyword.split(\"-\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+names[0]+\"'\");")));
        test("MyBatis annotation arrays still detect raw substitution", () -> risky("import org.apache.ibatis.annotations.Select; interface Example { @Select({\"SELECT * FROM products\",\"WHERE title='${keyword}'\"}) Object search(String keyword); }"));
        test("Short circuit AND cannot erase an unsafe value", () -> risky(jdbc("String value=keyword; if(false && (value=\"fixed\")!=null) {} statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Short circuit OR cannot erase an unsafe value", () -> risky(jdbc("String value=keyword; if(true || (value=\"fixed\")!=null) {} statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Unknown short circuit keeps the skipped path", () -> risky(jdbc("String value=keyword; if(keyword.isEmpty() && (value=\"fixed\")!=null) {} statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Ternary side effects merge both possible paths", () -> risky(jdbc("String value=keyword; String ignored=keyword.isEmpty() ? (value=keyword) : (value=\"fixed\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Mutation within a condition cannot establish stale facts", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",\"fixed\"); String value=values.put(\"key\",keyword)!=null && values.get(\"key\").equals(\"fixed\") ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Mutation within concatenation cannot hide later input", () -> risky(jdbc("java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"key\",\"fixed\"); String value=values.put(\"key\",keyword)+values.get(\"key\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\");")));
        test("Summaries invalidate fields after an unknown mutating call", () -> risky("import java.sql.*; class Example { boolean trusted; void change() { trusted=false; } private String choose(String input) { trusted=true; change(); return trusted ? \"fixed\" : input; } void run(Statement statement,String keyword) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+choose(keyword)+\"'\"); } }"));
        test("An impure summary cannot hide mutations in other operands", () -> risky("import java.sql.*; class Example { private static String change(StringBuilder value,String input) { value.append(input); return \"fixed\"; } void run(Statement statement,String keyword) throws Exception { StringBuilder value=new StringBuilder(\"fixed\"); statement.executeQuery(\"SELECT * FROM products WHERE title='\"+change(value,keyword)+value.toString()+\"'\"); } }"));
        test("A helper with only local container mutations can stay safe", () -> safe(helperJdbc("private static String choose(String input) { java.util.Map<String,String> values=new java.util.HashMap<>(); values.put(\"safe\",\"fixed\"); values.put(\"other\",input); return values.get(\"safe\"); }", "choose(keyword)")));
        test("A helper can prove its constant return branch", () -> safe(helperJdbc("private static String choose(String input) { int gate=41; if(gate*3>100) return \"fixed\"; return input; }", "choose(keyword)")));
        test("A helper preserves its input return branch", () -> risky(helperJdbc("private static String choose(String input) { int gate=41; if(gate*3<100) return \"fixed\"; return input; }", "choose(keyword)")));
        test("Helper return paths merge conservatively", () -> risky(helperJdbc("private static String choose(String input) { if(input.isEmpty()) return \"fixed\"; return input; }", "choose(keyword)")));
        test("Nested helpers propagate their argument", () -> risky(helperJdbc("private static String choose(String input) { return again(input); } private static String again(String input) { return input; }", "choose(keyword)")));
        test("Exact new receiver summaries are supported", () -> safe(helperJdbc("private class Formatter { public String choose(String input) { return \"fixed\"; } }", "new Formatter().choose(keyword)")));
        test("Exact receiver aliases preserve the allocated type", () -> safe("import java.sql.*; class Example { class Formatter { String choose(String input) { return \"fixed\"; } } void run(Statement statement,String keyword) throws Exception { Formatter first=new Formatter(); Formatter alias=first; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+alias.choose(keyword)+\"'\"); } }"));
        test("Overridable receiver types cannot establish safe returns", () -> risky("import java.sql.*; class Example { static class Formatter { String choose(String input) { return \"fixed\"; } } void run(Statement statement,String keyword,Formatter formatter) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+formatter.choose(keyword)+\"'\"); } }"));
        test("Ambiguous overloads cannot establish safe returns", () -> risky(helperJdbc("private static String choose(String input) { return \"fixed\"; } private static String choose(Object input) { return input.toString(); }", "choose(keyword)")));
        test("Recursive summaries remain conservative", () -> risky(helperJdbc("private static String choose(String input) { return choose(input); }", "choose(keyword)")));
        test("Lambda returns cannot terminate the enclosing method", () -> risky(jdbc("java.util.function.Supplier<String> supplier=()->{return \"fixed\";}; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+keyword+\"'\");")));
        test("Cross-file source summaries track safe and risky returns", AnalyzerTests::crossFileSummary);
        test("A malformed Java file does not establish or suppress neighboring summaries", AnalyzerTests::batchSummaryDiagnostics);
        test("Qualified static final fields establish constant branches", () -> safe("import java.sql.*; class Settings { static final int LIMIT=29; static final boolean TRUSTED=LIMIT+1==30; } class Example { void run(Statement statement,String keyword) throws Exception { String value=Settings.TRUSTED ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\"); } }"));
        test("Qualified mutable fields cannot establish constant branches", () -> risky("import java.sql.*; class Settings { static boolean TRUSTED=true; } class Example { void run(Statement statement,String keyword) throws Exception { String value=Settings.TRUSTED ? \"fixed\" : keyword; statement.executeQuery(\"SELECT * FROM products WHERE title='\"+value+\"'\"); } }"));
        test("Spring JdbcTemplate query", () -> risky("import org.springframework.jdbc.core.JdbcTemplate; class Example { JdbcTemplate jdbcTemplate; void search(String keyword) { jdbcTemplate.queryForList(\"SELECT * FROM products WHERE title='\" + keyword + \"'\"); } }"));
        test("Spring SQL on a receiver declared in another file", () -> risky("class Example { void search(String keyword) { String sql = \"SELECT * FROM products WHERE title='\" + keyword + \"'\"; Shared.template.queryForObject(sql, String.class); } }"));
        test("Source-declared fields identify sinks without a SQL literal", () -> risky("class Shared { static org.springframework.jdbc.core.JdbcTemplate template; } class Example { void search(String sql) { Shared.template.queryForList(sql); } }"));
        test("Source-declared non-database fields avoid heuristic false positives", () -> safe("class Shared { static SearchClient client; } class Example { void search(String input) { Shared.client.query(\"SELECT something \"+input); } }"));
        test("Getter return types identify chained SQL sinks", () -> risky("class Provider { public org.springframework.jdbc.core.JdbcTemplate template() { return null; } } class Example { void search(Provider provider,String sql) { provider.template().queryForList(sql); } }"));
        test("Unresolved template still accepts bound SQL", () -> safe("class Example { void search(String keyword) { Shared.template.queryForObject(\"SELECT * FROM products WHERE title=?\", String.class, keyword); } }"));
        test("Unresolved SQL receiver has medium pattern confidence", () -> require(java("class Example { void search(String keyword) { Shared.template.queryForObject(\"SELECT * FROM products WHERE title='\" + keyword + \"'\", String.class); } }").findings().get(0).confidence() == Confidence.MEDIUM, "Unresolved receiver types cannot imply high confidence"));
        test("Unresolved non-SQL query calls are ignored", () -> safe("class Example { void greet(String name) { Shared.client.query(\"Hello \" + name); } }"));
        test("Spring bound query is safe", () -> safe("import org.springframework.jdbc.core.JdbcTemplate; class Example { JdbcTemplate jdbcTemplate; void search(String keyword) { jdbcTemplate.queryForList(\"SELECT * FROM products WHERE title=?\", keyword); } }"));
        test("JPA native query", () -> risky("import jakarta.persistence.EntityManager; class Example { EntityManager entityManager; void search(String keyword) { entityManager.createNativeQuery(\"SELECT * FROM products WHERE title='\" + keyword + \"'\"); } }"));
        test("JPA named parameter is safe", () -> safe("import jakarta.persistence.EntityManager; class Example { EntityManager entityManager; void search(String keyword) { entityManager.createQuery(\"SELECT p FROM Product p WHERE p.title=:title\").setParameter(\"title\", keyword); } }"));
        test("MyBatis annotation interpolation", () -> risky("import org.apache.ibatis.annotations.Select; interface Example { @Select(\"SELECT * FROM products WHERE title='${keyword}'\") Object search(String keyword); }"));
        test("MyBatis annotation binding is safe", () -> safe("import org.apache.ibatis.annotations.Select; interface Example { @Select(\"SELECT * FROM products WHERE title=#{keyword}\") Object search(String keyword); }"));
        test("MyBatis table interpolation requires allowlists", AnalyzerTests::annotationTableName);
        test("MyBatis value suggestion removes SQL quotes", AnalyzerTests::annotationValueSuggestion);
        test("Source location and review content", AnalyzerTests::sourceLocation);
        test("Review snippet preserves construction and sink locations", AnalyzerTests::sourceContext);
        test("Malformed Java reports analysis issues", () -> require(!java("class Example { void broken( { }").issues().isEmpty(), "Parse errors must be visible"));
        test("Nested loop expansion has a visible analysis budget", () -> {
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < 6; i++) body.append("for(int n").append(i).append("=0;n").append(i).append("<8;n").append(i).append("++) {");
            body.append("statement.executeQuery(\"SELECT * FROM products WHERE title='\"+keyword+\"'\");");
            body.append("}".repeat(6));
            AnalysisResult result = java(jdbc(body.toString()));
            require(result.issues().stream().anyMatch(i -> i.message().contains("분석 연산 제한")), "Expansion limits must be disclosed");
            require(!result.findings().isEmpty(), "Findings before the limit should be preserved");
        });
        test("MyBatis XML raw interpolation", () -> require(!xml("<mapper namespace=\"Example\"><select id=\"search\">SELECT * FROM products WHERE title='${keyword}'</select></mapper>").findings().isEmpty(), "${keyword} must be detected"));
        test("MyBatis XML binding is safe", () -> require(xml("<mapper namespace=\"Example\"><select id=\"search\">SELECT * FROM products WHERE title=#{keyword}</select></mapper>").findings().isEmpty(), "#{} must not be flagged"));
        test("Standard MyBatis DOCTYPE works offline", AnalyzerTests::mapperDoctype);
        test("Non-mapper XML is ignored", () -> require(xml("<project><properties><version>${release}</version></properties></project>").findings().isEmpty(), "Maven placeholders are not MyBatis SQL"));
        test("XML comments are ignored", () -> require(xml("<mapper namespace=\"Example\"><!-- SELECT * FROM products WHERE title='${keyword}' --><select id=\"all\">SELECT * FROM products</select></mapper>").findings().isEmpty(), "Comments must not generate findings"));
        test("MyBatis CDATA SQL is analyzed", () -> require(!xml("<mapper namespace=\"Example\"><select id=\"search\"><![CDATA[SELECT * FROM products WHERE title='${keyword}']]></select></mapper>").findings().isEmpty(), "CDATA SQL must be analyzed"));
        test("Every dynamic ORDER BY token requires an allowlist", AnalyzerTests::xmlOrderBy);
        test("MyBatis WHERE fragments require an allowlist", AnalyzerTests::xmlWhereFragment);
        test("MyBatis value names do not imply SQL structure", AnalyzerTests::xmlValueNamedSort);
        test("MyBatis mixed encoded substitutions remain visible", AnalyzerTests::xmlMixedEncoding);
        test("XML-looking strings inside CDATA remain SQL text", AnalyzerTests::xmlCdataMarkup);
        test("Mapper attributes are not reported as SQL locations", AnalyzerTests::xmlAttributeLocation);
        test("XML external entities are never resolved", AnalyzerTests::externalXmlEntity);
        test("Malformed mapper XML is reported", () -> require(!xml("<mapper><select id=\"x\">SELECT ${x}</mapper>").issues().isEmpty(), "Malformed XML must produce issue"));
        test("Project traversal excludes generated directories", AnalyzerTests::projectTraversal);
        test("An empty source directory is disclosed", AnalyzerTests::emptyDirectory);
        test("Project traversal does not follow symlinks", AnalyzerTests::symlinkTraversal);
        test("Single-file scan and cancellation", AnalyzerTests::singleFileAndCancellation);
        test("Non-UTF-8 and oversized files are reported", AnalyzerTests::skippedFiles);
        test("Safe samples have no findings", AnalyzerTests::safeSamples);
        test("Vulnerable samples detect both user scenarios", AnalyzerTests::vulnerableSamples);
        test("Reports escape untrusted source", AnalyzerTests::reportEscaping);
        test("Reports disclose incomplete analysis", AnalyzerTests::incompleteReport);
        System.out.printf("%nResult: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static void test(String name, Check check) {
        try { check.run(); passed++; System.out.println("PASS " + name); }
        catch (Throwable e) { failed++; System.err.println("FAIL " + name + ": " + e); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String jdbc(String body) {
        return "import java.sql.*; class Example { void search(Connection connection, Statement statement, String keyword) throws SQLException { " + body + " } }";
    }

    private static String helperJdbc(String methods, String expression) {
        return "import java.sql.*; class Example { " + methods + " void search(Statement statement,String keyword) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+" + expression + "+\"'\"); } }";
    }

    private static void crossFileSummary() throws Exception {
        Path root = Files.createTempDirectory("injacking-summary-test-");
        try {
            Path helper = root.resolve("Helper.java");
            Files.writeString(helper, "package shared; public final class Helper { public static String select(String input) { return \"fixed\"; } }");
            Files.writeString(root.resolve("Repository.java"), "package app; import shared.Helper; import java.sql.*; class Repository { void run(Statement statement,String input) throws Exception { statement.executeQuery(\"SELECT * FROM products WHERE title='\"+Helper.select(input)+\"'\"); } }");
            ScanReport safe = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(safe.issues().isEmpty() && safe.findings().isEmpty(), "Constant cross-file helper should be resolved: " + safe);
            Files.writeString(helper, "package shared; public final class Helper { public static String select(String input) { return input; } }");
            ScanReport risky = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(risky.issues().isEmpty() && risky.findings().size() == 1, "Input must survive a cross-file helper");
        } finally { removeTree(root); }
    }

    private static void batchSummaryDiagnostics() throws Exception {
        Path root = Files.createTempDirectory("injacking-batch-test-");
        try {
            Path broken = root.resolve("Broken.java");
            Files.writeString(broken, "class Broken { static String select(String input) { return \"fixed\"; } void bad( { } }");
            Files.writeString(root.resolve("Valid.java"), "class Valid { static String select(String input) { return \"fixed\"; } }");
            Files.writeString(root.resolve("Repository.java"), """
                    import java.sql.Statement;
                    class Repository {
                        void first(Statement statement, String input) throws Exception {
                            statement.executeQuery("SELECT * FROM products WHERE title='" + Broken.select(input) + "'");
                        }
                        void second(Statement statement, String input) throws Exception {
                            statement.executeQuery("SELECT * FROM products WHERE title='" + Valid.select(input) + "'");
                        }
                    }
                    """);
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(!report.issues().isEmpty() && report.issues().stream().allMatch(issue -> issue.file().equals(broken)),
                    "Only the malformed source should have parse issues: " + report.issues());
            require(report.findings().size() == 1 && report.findings().get(0).line() == 4,
                    "Only the unverified helper should produce a finding: " + report.findings());

            Path manyErrors = root.resolve("AErrors.java");
            StringBuilder malformed = new StringBuilder("class AErrors {\n");
            for (int i = 0; i < 120; i++) malformed.append("int field").append(i).append(" = ;\n");
            Files.writeString(manyErrors, malformed.append("}\n"));
            ScanReport saturated = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(saturated.findings().equals(report.findings()) && saturated.issues().stream().anyMatch(issue -> issue.file().equals(broken))
                            && saturated.issues().stream().anyMatch(issue -> issue.file().equals(manyErrors)),
                    "A full parser diagnostic budget must not conceal errors in later files or change findings");
        } finally { removeTree(root); }
    }

    private static AnalysisResult java(String source) { return new JavaSqlAnalyzer().analyze(SOURCE, source); }
    private static AnalysisResult xml(String source) { return new MyBatisXmlAnalyzer().analyze(Path.of("ExampleMapper.xml"), source); }
    private static void risky(String source) {
        AnalysisResult result = java(source);
        require(result.issues().isEmpty(), "Unexpected parse issue: " + result.issues());
        require(!result.findings().isEmpty(), "Expected an SQL injection finding");
    }
    private static void safe(String source) {
        AnalysisResult result = java(source);
        require(result.issues().isEmpty(), "Unexpected parse issue: " + result.issues());
        require(result.findings().isEmpty(), "Expected no findings, got " + result.findings());
    }

    private static void methodScope() {
        String source = """
            import java.sql.*;
            class Example {
                void first(String keyword) {
                    String query = "SELECT * FROM products WHERE title='" + keyword + "'";
                }
                void second(Statement statement) throws SQLException {
                    String query = "SELECT * FROM products";
                    statement.executeQuery(query);
                }
            }
            """;
        safe(source);
    }

    private static void orderBy() {
        List<Finding> findings = java(jdbc("statement.executeQuery(\"SELECT * FROM products ORDER BY \" + keyword);")).findings();
        require(!findings.isEmpty(), "Dynamic ORDER BY must be flagged");
        String guidance = findings.stream().map(f -> f.recommendation() + f.suggestedCode() + f.reason()).reduce("", String::concat);
        require(guidance.contains("허용") || guidance.toLowerCase().contains("allowlist"), "Ordering requires allowlist guidance, not value binding alone");
    }

    private static void tableName() {
        List<Finding> findings = java(jdbc("statement.executeQuery(\"SELECT * FROM \" + keyword);")).findings();
        require(!findings.isEmpty(), "Dynamic table must be flagged");
        for (Finding finding : findings) {
            require(finding.recommendation().contains("허용"), "Dynamic table requires an allowlist");
            require(!finding.suggestedCode().contains("FROM ?"), "A table name cannot be parameter-bound");
        }
    }

    private static void annotationTableName() {
        List<Finding> findings = java("import org.apache.ibatis.annotations.Select; interface Example { @Select(\"SELECT * FROM ${tableName}\") Object list(String tableName); }").findings();
        require(!findings.isEmpty(), "MyBatis dynamic table must be flagged");
        for (Finding finding : findings) {
            require(finding.recommendation().contains("허용"), "MyBatis table requires an allowlist");
            require(!finding.suggestedCode().contains("FROM #{"), "A MyBatis table name cannot be value-bound");
        }
    }

    private static void annotationValueSuggestion() {
        List<Finding> findings = java("import org.apache.ibatis.annotations.Select; interface Example { @Select(\"SELECT * FROM products WHERE title='${keyword}'\") Object search(String keyword); }").findings();
        require(!findings.isEmpty(), "Quoted interpolation must be flagged");
        String suggestion = findings.get(0).suggestedCode();
        require(suggestion.contains("#{keyword}"), "Suggestion must bind the value");
        require(!suggestion.contains("'#{keyword}'"), "SQL quotes around parameter binding must be removed");
    }

    private static void sourceLocation() {
        String source = """
            import java.sql.*;
            class Example {
                void search(Statement statement, String keyword) throws SQLException {
                    statement.executeQuery("SELECT * FROM products WHERE title='" + keyword + "'");
                }
            }
            """;
        Finding finding = java(source).findings().get(0);
        require(finding.line() == 4, "Expected sink at line 4, got " + finding.line());
        require(finding.originalStartLine() == 4, "Direct SQL snippet must begin at its sink line");
        require(finding.column() > 0 && finding.endLine() >= finding.line(), "Invalid source range");
        require(source.contains(finding.originalCode()), "Original code should be an exact source substring");
        require(!finding.reason().isBlank() && !finding.recommendation().isBlank() && !finding.suggestedCode().isBlank(), "Review information is missing");
    }

    private static void sourceContext() {
        String source = """
            import java.sql.*;
            class Example {
                void search(Statement statement, String keyword) throws SQLException {
                    String query = "SELECT * FROM products WHERE title='" + keyword + "'";
                    String alias = query;
                    statement.executeQuery(alias);
                }
            }
            """;
        Finding finding = java(source).findings().get(0);
        require(finding.line() == 6, "Finding location must remain the SQL sink");
        require(finding.originalStartLine() == 4, "Review must start at the SQL construction line");
        require(finding.endLine() == 6, "Review must end at the sink statement");
        require(finding.originalCode().contains("String query =") && finding.originalCode().contains("executeQuery(alias)"), "Review must show construction through execution");
        int offset = source.indexOf(finding.originalCode());
        require(offset >= 0, "Review context must be an exact source substring");
        long actualStartLine = source.substring(0, offset).chars().filter(c -> c == '\n').count() + 1;
        require(actualStartLine == finding.originalStartLine(), "Review line numbering must match the source substring");
    }

    private static void mapperDoctype() throws Exception {
        AnalysisResult unsafe = xml(Files.readString(Path.of("samples/vulnerable/ProductMapper.xml")));
        require(unsafe.issues().isEmpty(), "Standard MyBatis DOCTYPE must not require fetching DTD: " + unsafe.issues());
        require(!unsafe.findings().isEmpty(), "DTD-bearing mapper must be analyzed");
        AnalysisResult safe = xml(Files.readString(Path.of("samples/safe/ProductMapper.xml")));
        require(safe.issues().isEmpty() && safe.findings().isEmpty(), "Bound/choose mapper must remain clear");
    }

    private static void projectTraversal() throws Exception {
        Path root = Files.createTempDirectory("injacking-traversal-test-");
        try {
            Files.writeString(root.resolve("Repository.java"), jdbc("statement.executeQuery(\"SELECT * FROM products WHERE title='\" + keyword + \"'\");"));
            for (String ignored : List.of("target", "build", ".git")) {
                Files.createDirectories(root.resolve(ignored));
                Files.writeString(root.resolve(ignored).resolve("Ignored.java"), jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            }
            Files.writeString(root.resolve("README.txt"), "SELECT ${keyword}");
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().size() == 1, "Only source file outside excluded directories should be scanned: " + report.scannedFiles());
            require(report.findings().size() == 1, "Excluded files must not generate findings");
            require(!report.cancelled(), "Normal scan must not be cancelled");
        } finally { removeTree(root); }
    }

    private static void emptyDirectory() throws Exception {
        Path root = Files.createTempDirectory("injacking-empty-test-");
        try {
            Files.writeString(root.resolve("README.txt"), "Not a source file");
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty() && !report.issues().isEmpty(), "No source files must not appear as a complete clean scan");
        } finally { removeTree(root); }
    }

    private static void incompleteReport() {
        Path root = Path.of("example").toAbsolutePath();
        ScanReport report = new ScanReport(root, List.of(), List.of(), List.of(new io.injacking.model.ScanIssue(root, "분석 실패")), 1, 0, false);
        String html = ReportExporter.toHtml(report);
        require(html.contains("불완전 검사"), "Analysis issues must be visible in the report status");
        require(!html.contains("<strong>검사 완료</strong>"), "Incomplete analysis cannot be labeled completed");
    }

    private static void externalXmlEntity() throws Exception {
        Path secret = Files.createTempFile("injacking-entity-test-", ".txt");
        try {
            Files.writeString(secret, "SELECT * FROM secrets WHERE value='${externalEntityValue}'");
            String source = "<!DOCTYPE mapper [<!ENTITY injected SYSTEM \"" + secret.toUri()
                + "\">]><mapper namespace=\"Example\"><select id=\"x\">&injected;</select></mapper>";
            AnalysisResult result = xml(source);
            require(result.findings().stream().noneMatch(f -> f.reason().contains("externalEntityValue")), "External entity content must never be read");
            require(!result.issues().isEmpty(), "Unsupported custom entities should be visible to the user");
        } finally { Files.deleteIfExists(secret); }
    }

    private static void xmlOrderBy() {
        List<Finding> findings = xml("<mapper namespace=\"Example\"><select id=\"list\">SELECT * FROM products ORDER BY ${s} ${d}</select></mapper>").findings();
        require(findings.size() == 2, "Both dynamic sort tokens should be reviewed");
        for (Finding finding : findings) {
            String guidance = finding.recommendation().toLowerCase();
            require(guidance.contains("허용") || guidance.contains("allowlist"), "Sort directions cannot be fixed by value binding: " + finding.recommendation());
        }
    }

    private static void xmlWhereFragment() {
        for (String clause : List.of("WHERE ${predicate}", "WHERE id=1 AND ${predicate}", "SET ${assignment}")) {
            AnalysisResult result = xml("<mapper><select id=\"x\">SELECT * FROM products " + clause + "</select></mapper>");
            require(result.findings().size() == 1, "Expected one SQL fragment: " + clause);
            require(result.findings().get(0).recommendation().contains("허용"), "SQL fragments cannot be replaced with value binding: " + clause);
        }
    }

    private static void xmlValueNamedSort() {
        AnalysisResult result = xml("<mapper><select id=\"x\">SELECT * FROM products WHERE sort_order=${sortOrder}</select></mapper>");
        require(result.findings().size() == 1, "The raw value must be reported");
        require(result.findings().get(0).ruleId().equals("MYBATIS-SUBSTITUTION"), "A value named sortOrder is still a data value");
        require(result.findings().get(0).suggestedCode().contains("#{sortOrder}"), "Use binding for the sort_order value");
    }

    private static void xmlMixedEncoding() {
        AnalysisResult result = xml("<mapper><select id=\"x\">SELECT * FROM products WHERE a='${a}' AND b='&#36;{b}'</select></mapper>");
        require(!result.findings().isEmpty(), "The literal substitution must be reported");
        require(!result.issues().isEmpty(), "An encoded substitution needs an analysis issue even when other tokens were found");
    }

    private static void xmlCdataMarkup() {
        AnalysisResult result = xml("<mapper><select id=\"x\"><![CDATA[SELECT * FROM products WHERE note='<!-- ${keyword} -->']]></select></mapper>");
        require(result.issues().isEmpty(), "Valid CDATA must remain analyzable");
        require(result.findings().size() == 1, "XML-looking text inside CDATA is not an XML comment");
    }

    private static void xmlAttributeLocation() {
        AnalysisResult result = xml("<mapper>\n<select id=\"x\" databaseId=\"${keyword}\">\nSELECT * FROM products WHERE title='${keyword}'\n</select>\n</mapper>");
        require(result.findings().size() == 1, "Only SQL text, not an identical attribute value, is a finding");
        require(result.findings().get(0).line() == 3, "The finding must point at the SQL text");
    }

    private static void symlinkTraversal() throws Exception {
        Path root = Files.createTempDirectory("injacking-symlink-test-");
        Path outside = Files.createTempDirectory("injacking-outside-test-");
        try {
            Files.writeString(outside.resolve("Outside.java"), jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            try { Files.createSymbolicLink(root.resolve("linked"), outside); }
            catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
                System.out.println("  Symlink assertion skipped: unavailable on this filesystem");
                return;
            }
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty(), "Directory symlink must not be traversed");
            require(report.findings().isEmpty(), "External symlink target must not be inspected");
        } finally { removeTree(root); removeTree(outside); }
    }

    private static void singleFileAndCancellation() throws Exception {
        Path root = Files.createTempDirectory("injacking-single-test-");
        try {
            Path file = root.resolve("Example.java");
            Files.writeString(file, jdbc("statement.executeQuery(\"SELECT * FROM x WHERE y=\" + keyword);"));
            ScanReport single = new ProjectScanner().scan(file, () -> false, ignored -> {});
            require(single.scannedFiles().size() == 1 && !single.findings().isEmpty(), "Single Java file must be scannable");
            ScanReport cancelled = new ProjectScanner().scan(root, () -> true, ignored -> {});
            require(cancelled.cancelled(), "Cancelled scan must not appear completed");
        } finally { removeTree(root); }
    }

    private static void skippedFiles() throws Exception {
        Path root = Files.createTempDirectory("injacking-skips-test-");
        try {
            Files.write(root.resolve("Legacy.java"), new byte[] { (byte) 0xC3, (byte) 0x28 });
            Files.write(root.resolve("Oversized.java"), new byte[2 * 1024 * 1024 + 1]);
            ScanReport report = new ProjectScanner().scan(root, () -> false, ignored -> {});
            require(report.scannedFiles().isEmpty(), "Unreadable or oversized files must not appear successfully scanned");
            require(report.issues().size() == 2 && report.skippedFiles() == 2, "Both skipped files must be disclosed");
        } finally { removeTree(root); }
    }

    private static void safeSamples() throws Exception {
        ScanReport report = new ProjectScanner().scan(Path.of("samples/safe"), () -> false, ignored -> {});
        require(report.scannedFiles().size() == 3, "Expected three safe sample files");
        require(report.issues().isEmpty(), "Safe samples must parse: " + report.issues());
        require(report.findings().isEmpty(), "Remediated samples should have no findings: " + report.findings());
    }

    private static void vulnerableSamples() throws Exception {
        ScanReport report = new ProjectScanner().scan(Path.of("samples/vulnerable"), () -> false, ignored -> {});
        require(report.scannedFiles().size() == 3, "Expected three vulnerable sample files");
        require(report.issues().isEmpty(), "Vulnerable samples must parse: " + report.issues());
        require(report.findings().stream().anyMatch(f -> f.file().getFileName().toString().equals("ProductSearchRepository.java")), "Search scenario missing");
        require(report.findings().stream().anyMatch(f -> f.file().getFileName().toString().equals("ProductListRepository.java")), "Sort scenario missing");
        require(report.findings().stream().anyMatch(f -> f.file().getFileName().toString().equals("ProductMapper.xml")), "Mapper scenario missing");
    }

    private static void reportEscaping() throws Exception {
        Path root = Files.createTempDirectory("injacking-export-test-");
        try {
            String dangerous = "<script>alert(\"source\")</script>\n한글\\quote";
            Finding finding = new Finding("TEST", Severity.HIGH, Confidence.MEDIUM, root.resolve("Example.java"), 1, 1, 1,
                "위험 <title>", dangerous, "바인딩", dangerous, dangerous, List.of(dangerous));
            ScanReport report = new ScanReport(root, List.of(finding.file()), List.of(finding), List.of(), 0, 12, false);
            Path jsonPath = root.resolve("report.json");
            Path htmlPath = root.resolve("report.html");
            ReportExporter.writeJson(report, jsonPath);
            ReportExporter.writeHtml(report, htmlPath);
            String json = Files.readString(jsonPath, StandardCharsets.UTF_8);
            String html = Files.readString(htmlPath, StandardCharsets.UTF_8);
            require(json.contains("\\\"source\\\"") && json.contains("\\n") && json.contains("\\\\quote"), "JSON must escape quotes, newlines, and backslashes");
            require(!html.contains("<script>alert("), "Source must not become executable HTML");
            require(html.contains("&lt;script&gt;"), "HTML should preserve source as escaped text");
        } finally { removeTree(root); }
    }

    private static void removeTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var files = Files.walk(root)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
