package quizmaster.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import quizmaster.util.AppLogger;
import quizmaster.util.AppPaths;

public final class DatabaseConnection {
    private static final String[] BASE_SCHEMA = {
        "CREATE TABLE IF NOT EXISTS users ("
                + "username TEXT PRIMARY KEY COLLATE NOCASE, "
                + "salt TEXT NOT NULL, password_hash TEXT NOT NULL, "
                + "role TEXT NOT NULL CHECK (role IN ('STUDENT', 'ADMIN')), "
                + "display_name TEXT NOT NULL, "
                + "must_change_password INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS categories ("
                + "name TEXT PRIMARY KEY COLLATE NOCASE, "
                + "is_explicit INTEGER NOT NULL DEFAULT 0 CHECK (is_explicit IN (0, 1)))",
        "CREATE TABLE IF NOT EXISTS questions ("
                + "id TEXT PRIMARY KEY, category TEXT NOT NULL, prompt TEXT NOT NULL, "
                + "option_a TEXT NOT NULL, option_b TEXT NOT NULL, "
                + "option_c TEXT NOT NULL, option_d TEXT NOT NULL, "
                + "correct_answer INTEGER NOT NULL CHECK (correct_answer BETWEEN 0 AND 3), "
                + "difficulty TEXT NOT NULL CHECK (difficulty IN ('Easy', 'Medium', 'Hard')), "
                + "explanation TEXT NOT NULL, "
                + "type TEXT NOT NULL DEFAULT 'MCQ' CHECK (type IN ('MCQ', 'TRUE_FALSE')), "
                + "FOREIGN KEY (category) REFERENCES categories(name) "
                + "ON UPDATE CASCADE ON DELETE RESTRICT)",
        "CREATE TABLE IF NOT EXISTS quiz_attempts ("
                + "id TEXT PRIMARY KEY, "
                + "username TEXT NOT NULL REFERENCES users(username) ON DELETE RESTRICT, "
                + "category TEXT NOT NULL, score INTEGER NOT NULL CHECK (score >= 0), "
                + "total INTEGER NOT NULL CHECK (total > 0 AND score <= total), "
                + "practice INTEGER NOT NULL CHECK (practice IN (0, 1)), "
                + "completed_at TEXT NOT NULL, duration_seconds INTEGER NOT NULL CHECK (duration_seconds >= 0), "
                + "abandoned INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS reviews ("
                + "attempt_id TEXT NOT NULL REFERENCES quiz_attempts(id) ON DELETE CASCADE, "
                + "question_index INTEGER NOT NULL CHECK (question_index >= 0), "
                + "prompt TEXT NOT NULL, option_a TEXT NOT NULL, option_b TEXT NOT NULL, "
                + "option_c TEXT NOT NULL, option_d TEXT NOT NULL, "
                + "correct_answer INTEGER NOT NULL CHECK (correct_answer BETWEEN 0 AND 3), "
                + "selected_answer INTEGER CHECK (selected_answer IS NULL OR selected_answer BETWEEN 0 AND 3), "
                + "explanation TEXT NOT NULL, difficulty TEXT NOT NULL, question_id TEXT, "
                + "PRIMARY KEY (attempt_id, question_index))",
        "CREATE TABLE IF NOT EXISTS settings ("
                + "username TEXT NOT NULL REFERENCES users(username) ON DELETE CASCADE, "
                + "setting_key TEXT NOT NULL, setting_value TEXT NOT NULL, "
                + "PRIMARY KEY (username, setting_key))",
        "CREATE INDEX IF NOT EXISTS quiz_attempts_username_completed "
                + "ON quiz_attempts(username, completed_at DESC)",
        "CREATE INDEX IF NOT EXISTS reviews_question_id ON reviews(question_id)"
    };
    private static final Migration[] MIGRATIONS = {
        new Migration(1, DatabaseConnection::createBaseSchema),
        new Migration(2, DatabaseConnection::ensureCategoryMetadata),
        new Migration(3, DatabaseConnection::ensureQuestionType),
        new Migration(4, DatabaseConnection::repairLegacyColumns),
        new Migration(5, DatabaseConnection::ensureMustChangePassword),
        new Migration(6, DatabaseConnection::ensureReviewQuestionId),
        new Migration(7, DatabaseConnection::ensureAbandoned)
    };

    private final Path databaseFile;
    private final AtomicBoolean schemaInitialized = new AtomicBoolean();
    private final Object schemaInitializationLock = new Object();
    private int schemaInitializationCount;

    public DatabaseConnection() {
        this(AppPaths.getDatabaseFile());
    }
    public DatabaseConnection(Path databaseFile) {
        this.databaseFile = Objects.requireNonNull(databaseFile, "databaseFile")
                .toAbsolutePath().normalize();
    }

    public Path getDatabaseFile() {
        return databaseFile;
    }

    int getSchemaInitializationCount() {
        synchronized (schemaInitializationLock) {
            return schemaInitializationCount;
        }
    }

    public Connection open() throws IOException, SQLException {
        if (databaseFile.equals(AppPaths.getDatabaseFile())) {
            AppPaths.prepareDataDirectory();
        }
        Path parent = databaseFile.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException exception) {
                throw new IOException("SQLite database directory could not be created: "
                        + parent + " (" + exception.getMessage() + ")", exception);
            }
        }

        String path = databaseFile.toString().replace('\\', '/');
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
        try {
            configure(connection);
            initializeSchemaOnce(connection);
            return connection;
        } catch (SQLException exception) {
            try {
                connection.close();
            } catch (SQLException closeException) {
                exception.addSuppressed(closeException);
                AppLogger.getLogger(DatabaseConnection.class).log(java.util.logging.Level.WARNING,
                        "Could not close a failed database connection.", closeException);
            }
            throw exception;
        }
    }

    private void configure(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA busy_timeout = 5000");
        }
    }

    private void initializeSchemaOnce(Connection connection) throws SQLException {
        synchronized (schemaInitializationLock) {
            if (schemaInitialized.get()) {
                return;
            }
            initializeSchema(connection);
            schemaInitializationCount++;
            schemaInitialized.set(true);
        }
    }

    private void initializeSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode = WAL");
        }
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        SQLException schemaFailure = null;
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS schema_migrations ("
                    + "version INTEGER PRIMARY KEY, "
                    + "applied_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
            for (Migration migration : MIGRATIONS) {
                if (!isApplied(statement, migration.version)) {
                    migration.apply(connection);
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO schema_migrations(version) VALUES (?)")) {
                        insert.setInt(1, migration.version);
                        insert.executeUpdate();
                    }
                    connection.commit();
                }
            }
        } catch (SQLException exception) {
            schemaFailure = exception;
            try {
                connection.rollback();
            } catch (SQLException rollbackException) {
                exception.addSuppressed(rollbackException);
                AppLogger.getLogger(DatabaseConnection.class).log(java.util.logging.Level.WARNING,
                        "Could not roll back schema initialization.", rollbackException);
            }
            throw exception;
        } finally {
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException restoreException) {
                AppLogger.getLogger(DatabaseConnection.class).log(java.util.logging.Level.WARNING,
                        "Could not restore auto-commit after schema initialization.",
                        restoreException);
                if (schemaFailure != null) {
                    schemaFailure.addSuppressed(restoreException);
                } else {
                    throw restoreException;
                }
            }
        }
    }

    private static boolean isApplied(Statement statement, int version) throws SQLException {
        try (java.sql.PreparedStatement query = statement.getConnection().prepareStatement(
                "SELECT 1 FROM schema_migrations WHERE version = ?")) {
            query.setInt(1, version);
            try (java.sql.ResultSet row = query.executeQuery()) {
                return row.next();
            }
        }
    }

    private static void createBaseSchema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String sql : BASE_SCHEMA) {
                statement.execute(sql);
            }
        }
    }

    private static void ensureCategoryMetadata(Connection connection) throws SQLException {
        boolean hasExplicitFlag = false;
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet columns = statement.executeQuery("PRAGMA table_info(categories)")) {
            while (columns.next()) {
                if ("is_explicit".equalsIgnoreCase(columns.getString("name"))) {
                    hasExplicitFlag = true;
                    break;
                }
            }
        }
        if (!hasExplicitFlag) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE categories ADD COLUMN "
                        + "is_explicit INTEGER NOT NULL DEFAULT 0 CHECK (is_explicit IN (0, 1))");
            }
        }
    }

    private static void ensureQuestionType(Connection connection) throws SQLException {
        boolean hasType = false;
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet columns = statement.executeQuery("PRAGMA table_info(questions)")) {
            while (columns.next()) {
                if ("type".equalsIgnoreCase(columns.getString("name"))) {
                    hasType = true;
                    break;
                }
            }

        }
        if (!hasType) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE questions ADD COLUMN "
                        + "type TEXT NOT NULL DEFAULT 'MCQ' "
                        + "CHECK (type IN ('MCQ', 'TRUE_FALSE'))");
            }
        }

    }

    private static void repairLegacyColumns(Connection connection) throws SQLException {
        createBaseSchema(connection);
        ensureCategoryMetadata(connection);
        ensureQuestionType(connection);
    }

    private static void ensureMustChangePassword(Connection connection) throws SQLException {
        boolean hasMustChangePassword = false;
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet columns = statement.executeQuery("PRAGMA table_info(users)")) {
            while (columns.next()) {
                if ("must_change_password".equalsIgnoreCase(columns.getString("name"))) {
                    hasMustChangePassword = true;
                    break;
                }
            }

        }
        if (!hasMustChangePassword) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE users ADD COLUMN "
                        + "must_change_password INTEGER NOT NULL DEFAULT 0");
            }
        }

    }

    private static void ensureReviewQuestionId(Connection connection) throws SQLException {
        boolean hasQuestionId = false;
        try (Statement statement = connection.createStatement();
             java.sql.ResultSet columns = statement.executeQuery("PRAGMA table_info(reviews)")) {
            while (columns.next()) {
                if ("question_id".equalsIgnoreCase(columns.getString("name"))) {
                    hasQuestionId = true;
                    break;
                }
            }

        }
        if (!hasQuestionId) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE reviews ADD COLUMN question_id TEXT");
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX IF NOT EXISTS reviews_question_id "
                    + "ON reviews(question_id)");
        }
    }

    private static void ensureAbandoned(Connection connection) throws SQLException {
        boolean hasAbandoned = false;
        try (Statement columnStatement = connection.createStatement();
             java.sql.ResultSet columns = columnStatement.executeQuery(
                     "PRAGMA table_info(quiz_attempts)")) {
            while (columns.next()) {
                if ("abandoned".equalsIgnoreCase(columns.getString("name"))) {
                    hasAbandoned = true;
                    break;
                }
            }

        }
        if (!hasAbandoned) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE quiz_attempts ADD COLUMN "
                        + "abandoned INTEGER NOT NULL DEFAULT 0");
            }
        }
    }

    @FunctionalInterface
    private interface MigrationAction {
        void apply(Connection connection) throws SQLException;
    }

    private static final class Migration {
        private final int version;
        private final MigrationAction action;

        private Migration(int version, MigrationAction action) {
            this.version = version;
            this.action = action;
        }

        private void apply(Connection connection) throws SQLException {
            action.apply(connection);
        }
    }
}
