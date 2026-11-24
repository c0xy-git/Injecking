package demo.vulnerable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** 캡스톤 중고거래 서비스: 검색어를 SQL 문자열에 직접 연결한 예시입니다. */
public class ProductSearchRepository {
    public void search(Connection connection, String keyword) throws SQLException {
        String sql = "SELECT id, title, price FROM products WHERE title LIKE '%" + keyword + "%'";
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                System.out.println(rows.getString("title"));
            }
        }
    }
}
