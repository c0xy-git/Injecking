package demo.safe;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** 검색어를 JDBC 매개변수로 바인딩하는 수정 예시입니다. */
public class ProductSearchRepository {
    public void search(Connection connection, String keyword) throws SQLException {
        String sql = "SELECT id, title, price FROM products WHERE title LIKE ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, "%" + keyword + "%");
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    System.out.println(rows.getString("title"));
                }
            }
        }
    }
}
