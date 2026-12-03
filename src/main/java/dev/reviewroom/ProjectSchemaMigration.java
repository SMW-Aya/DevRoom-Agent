package dev.reviewroom;

import java.sql.Connection;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
class ProjectSchemaMigration implements InitializingBean {
    private static final int MISSING_COLUMN = -1;

    private final JdbcTemplate db;

    ProjectSchemaMigration(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public void afterPropertiesSet() {
        db.execute((ConnectionCallback<Void>) connection -> {
            try (var sql = connection.createStatement()) {
                if (column(connection, "rooms", "project_id") == MISSING_COLUMN) {
                    sql.executeUpdate("ALTER TABLE rooms ADD COLUMN project_id VARCHAR(36)");
                }
                sql.executeUpdate("""
                        INSERT INTO projects (id, name)
                        SELECT 'default', '默认项目' WHERE NOT EXISTS (SELECT 1 FROM projects WHERE id='default')
                        """);
                if (column(connection, "rooms", "project_id") == ResultSetMetaData.columnNullable) {
                    sql.executeUpdate("UPDATE rooms SET project_id='default' WHERE project_id IS NULL");
                    boolean mysql = "MySQL".equals(connection.getMetaData().getDatabaseProductName());
                    sql.executeUpdate(mysql
                            ? "ALTER TABLE rooms MODIFY COLUMN project_id VARCHAR(36) NOT NULL"
                            : "ALTER TABLE rooms ALTER COLUMN project_id SET NOT NULL");
                }
                if (column(connection, "messages", "reply_to_seq") == MISSING_COLUMN) {
                    sql.executeUpdate("ALTER TABLE messages ADD COLUMN reply_to_seq BIGINT");
                }
                addColumn(connection, sql, "projects", "constraints_text", "TEXT");
                addColumn(connection, sql, "rooms", "turn_reason", "VARCHAR(32)");
                addColumn(connection, sql, "messages", "selection_reason", "VARCHAR(32)");
                addColumn(connection, sql, "messages", "selection_source_seq", "BIGINT");
                if (!hasForeignKey(connection, "rooms", "fk_rooms_project")) {
                    sql.executeUpdate("ALTER TABLE rooms ADD CONSTRAINT fk_rooms_project FOREIGN KEY (project_id) REFERENCES projects(id)");
                }
            }
            return null;
        });
    }

    private static void addColumn(Connection connection, java.sql.Statement sql, String table,
                                  String name, String type) throws SQLException {
        if (column(connection, table, name) == MISSING_COLUMN) {
            sql.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + name + " " + type);
        }
    }

    private static int column(Connection connection, String table, String column) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var metadata = rows.getMetaData();
            for (int i = 1; i <= metadata.getColumnCount(); i++) {
                if (column.equalsIgnoreCase(metadata.getColumnName(i))) return metadata.isNullable(i);
            }
            return MISSING_COLUMN;
        }
    }

    private static boolean hasForeignKey(Connection connection, String table, String name) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery("SELECT id FROM " + table + " WHERE 1=0");
             var keys = connection.getMetaData().getImportedKeys(connection.getCatalog(), connection.getSchema(),
                     rows.getMetaData().getTableName(1))) {
            while (keys.next()) {
                if (name.equalsIgnoreCase(keys.getString("FK_NAME"))) return true;
            }
            return false;
        }
    }
}
