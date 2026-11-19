package demo.safe;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** SQL 식별자는 ?로 바인딩하지 않고 허용된 고정 값에 매핑합니다. */
public class ProductListRepository {
    public void list(Connection connection, String sortField, String direction) throws SQLException {
        String column = switch (sortField) {
            case "price" -> "price";
            case "title" -> "title";
            default -> "id";
        };
        String order = "asc".equalsIgnoreCase(direction) ? "ASC" : "DESC";
        String sql = "SELECT id, title, price FROM products ORDER BY " + column + " " + order;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                System.out.println(rows.getString("title"));
            }
        }
    }
}
