package demo.vulnerable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** 목록 API: 정렬 필드와 방향을 요청 값 그대로 삽입한 예시입니다. */
public class ProductListRepository {
    public void list(Connection connection, String sortField, String direction) throws SQLException {
        String sql = "SELECT id, title, price FROM products ORDER BY " + sortField + " " + direction;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                System.out.println(rows.getString("title"));
            }
        }
    }
}
