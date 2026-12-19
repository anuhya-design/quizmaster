package quizmaster.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Comparator;
import java.util.Base64;
import java.util.List;
import quizmaster.model.MCQQuestion;
import quizmaster.model.Question;
import quizmaster.model.ScoreRecord;
import quizmaster.model.TrueFalseQuestion;
import quizmaster.model.User;
import quizmaster.util.AppLogger;
import quizmaster.util.AppPaths;

public final class SqliteIntegrationTest {
    private SqliteIntegrationTest() {
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("quizmaster-sqlite-test-");
        try {
            runChecks(directory);
            verifyLegacyQuestionSchemaMigration(directory.resolve("legacy"));
            verifyQuestionFileMigration(directory.resolve("file-migration"));
            verifyDatabaseFailureDoesNotFallBack(directory);
            verifyAppDataMigration(directory.resolve("app-data"));
            AppLogger.getLogger(SqliteIntegrationTest.class)
                    .info("QuizMaster SQLite integration tests passed.");
        } finally {
            try (var paths = Files.walk(directory)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException exception) {
                        throw new RuntimeException("Could not clean up SQLite integration data.", exception);
                    }
                });
            }
        }
    }

    private static void runChecks(Path directory) throws Exception {
        DatabaseConnection database = new DatabaseConnection(directory.resolve("quizmaster.sqlite"));
        AuthService auth = new AuthService(database);
        assert database.getSchemaInitializationCount() == 1;
        try (Connection first = database.open();
             Connection second = database.open()) {
            assert first != null && second != null;
            assert database.getSchemaInitializationCount() == 1;
        }
        QuestionService questions = new QuestionService(database);
        ScoreService scores = new ScoreService(database);
        SettingsService settings = new SettingsService(database);
        for (String category : List.of("General Knowledge", "Mathematics", "English",
                "Science", "Computer Basics", "History", "Geography", "Reasoning",
                "Current Affairs", "Basic Programming", "Java")) {
            assert questions.getByCategory(category).size() == 20
                    : category + " should have 20 default questions.";
        }

        assert auth.login("ADMIN", "admin123").getRole() == User.Role.ADMIN;
        assert auth.needsPasswordChange("admin");
        auth.changePassword("admin", "admin123", "admin-new1");
        assert !auth.needsPasswordChange("admin");
        expectIllegalArgument(() -> auth.changePassword("admin", "admin-new1", "admin123"));
        assert auth.login("ADMIN", "admin-new1").getRole() == User.Role.ADMIN;
        User student = auth.register("sqliteStudent", "SQLite Student", "secret123");
        assert storedHash(database, student.getUsername()).startsWith("pbkdf2$");
        assert auth.login("SQLITESTUDENT", "secret123").getDisplayName().equals("SQLite Student");
        expectIllegalArgument(() -> auth.register("sqlitestudent", "another1"));
        auth.changePassword(student.getUsername(), "secret123", "newsecret1");
        expectIllegalArgument(() -> auth.login(student.getUsername(), "secret123"));
        assert auth.login(student.getUsername(), "newsecret1") != null;
        assert auth.getStudents().stream().anyMatch(user -> user.getUsername().equals(student.getUsername()));

        String legacySalt = "legacy-sqlite-salt";
        String legacyHash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest((legacySalt + "legacy-pass").getBytes(StandardCharsets.UTF_8)));
        try (Connection connection = database.open();
             PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO users(username, salt, password_hash, role, display_name) "
                             + "VALUES (?, ?, ?, 'STUDENT', 'Legacy SQLite')")) {
            insert.setString(1, "legacySqlite");
            insert.setString(2, legacySalt);
            insert.setString(3, legacyHash);
            insert.executeUpdate();
        }
        assert auth.login("legacySqlite", "legacy-pass").getDisplayName().equals("Legacy SQLite");
        assert storedHash(database, "legacySqlite").startsWith("pbkdf2$");
        assert auth.login("legacySqlite", "legacy-pass").getDisplayName().equals("Legacy SQLite");

        User lockoutUser = auth.register("lockoutUser", "Lockout User", "lock-pass");
        for (int i = 0; i < 5; i++) {
            expectIllegalArgument(() -> auth.login(lockoutUser.getUsername(), "wrong-pass"));
        }
        expectIllegalArgumentMessage(() -> auth.login(lockoutUser.getUsername(), "wrong-pass"),
                "Too many failed attempts. Try again in ");

        User resetUser = auth.register("resetCounter", "Reset Counter", "reset-pass");
        for (int i = 0; i < 4; i++) {
            expectIllegalArgument(() -> auth.login(resetUser.getUsername(), "wrong-pass"));
        }
        assert auth.login(resetUser.getUsername(), "reset-pass") != null;
        for (int i = 0; i < 4; i++) {
            expectIllegalArgument(() -> auth.login(resetUser.getUsername(), "wrong-pass"));
        }
        expectIllegalArgument(() -> auth.login(resetUser.getUsername(), "wrong-pass"));
        expectIllegalArgumentMessage(() -> auth.login(resetUser.getUsername(), "wrong-pass"),
                "Too many failed attempts. Try again in ");

        questions.addCategory("Empty category");
        assert questions.getCategories().contains("Empty category");

        verifyCsvImport(directory.resolve("csv"), questions);
        Question question = new MCQQuestion("SQLite Test", "Original prompt?",
                List.of("A", "B", "C", "D"), 2, "Easy", "The third option is correct.");
        questions.add(question);
        assert questions.getByCategory("SQLite Test").size() == 1;
        question = new MCQQuestion(question.getId(), "SQLite Test", "Updated prompt?",
                List.of("One", "Two", "Three", "Four"), 2, "Medium", "The third option is correct.");
        questions.update(question);
        assert questions.getAll().stream().anyMatch(item -> item.getPrompt().equals("Updated prompt?"));
        questions.renameCategory("SQLite Test", "Renamed SQLite Test");
        assert questions.getByCategory("Renamed SQLite Test").size() == 1;

        TrueFalseQuestion trueFalse = new TrueFalseQuestion("SQLite TrueFalse", "SQLite stores rows.",
                0, "Easy", "SQLite stores data in rows.");
        questions.add(trueFalse);
        Question loadedTrueFalse = questions.getByCategory("SQLite TrueFalse").get(0);
        assert loadedTrueFalse instanceof TrueFalseQuestion;
        assert loadedTrueFalse.getType().equals(Question.TRUE_FALSE_TYPE);
        assert loadedTrueFalse.getOptions().equals(List.of("True", "False", "", ""));
        try (Connection connection = database.open();
             PreparedStatement query = connection.prepareStatement("SELECT type FROM questions WHERE id = ?")) {
            query.setString(1, trueFalse.getId());
            try (ResultSet row = query.executeQuery()) {
                assert row.next();
                assert row.getString(1).equals(Question.TRUE_FALSE_TYPE);
            }
        }

        QuizService quiz = new QuizService(questions, scores);
        var session = quiz.start("Renamed SQLite Test", true);
        session.selectAnswer(session.getCurrentQuestion().getCorrectAnswer());
        ScoreRecord result = quiz.submit(session, student);
        assert result.getScore() == 1;
        assert result.getAnswerReviews().size() == 1;
        assert scores.getForUser(student.getUsername()).size() == 1;
        ScoreRecord persisted = scores.getForUser(student.getUsername()).get(0);
        assert persisted.getId().equals(result.getId());
        assert persisted.getAnswerReviews().isEmpty();
        assert scores.getForUser(student.getUsername()).size() == 1;
        assert scores.getForUser(student.getUsername()).stream()
                .allMatch(record -> record.getUsername().equalsIgnoreCase(student.getUsername()));
        assert scores.getForUser(student.getUsername()).stream()
                .allMatch(record -> record.getAnswerReviews().isEmpty());
        assert scores.getAll().stream().allMatch(record -> record.getAnswerReviews().isEmpty());
        ScoreRecord full = scores.getById(result.getId());
        assert full.getAnswerReviews().size() == 1;
        assert full.getAnswerReviews().get(0).getPrompt().equals("Updated prompt?");

        assert scores.countUnseen("Renamed SQLite Test", student.getUsername()) == 0;
        assert scores.getSeenQuestions("Renamed SQLite Test", student.getUsername())
                .contains(question.getId());

        Question abandonedOne = new MCQQuestion("Abandon Test", "Viewed question?",
                List.of("A", "B", "C", "D"), 0, "Easy", "A is correct.");
        Question abandonedTwo = new MCQQuestion("Abandon Test", "Not viewed question?",
                List.of("A", "B", "C", "D"), 1, "Easy", "B is correct.");
        questions.add(abandonedOne);
        questions.add(abandonedTwo);
        var abandonedSession = quiz.start("Abandon Test", true);
        abandonedSession.markViewedCurrent();
        quiz.abandon(abandonedSession, student);
        assert scores.countUnseen("Abandon Test", student.getUsername()) == 1;
        assert scores.getSeenQuestions("Abandon Test", student.getUsername()).size() == 1;
        assert scores.getForUser(student.getUsername()).stream()
                .noneMatch(record -> record.getCategory().equals("Abandon Test"));
        assert scores.getAll().stream()
                .noneMatch(record -> record.getCategory().equals("Abandon Test"));
        Path abandonedCsv = directory.resolve("abandoned.csv");
        scores.exportCsv(abandonedCsv, student.getUsername());
        assert !Files.readString(abandonedCsv).contains("Abandon Test");
        var trueFalseSession = quiz.start("SQLite TrueFalse", true);
        trueFalseSession.selectAnswer(0);
        assert quiz.submit(trueFalseSession, student).getScore() == 1;
        assert scores.getForUser(student.getUsername()).size() == 2;
        Path csv = directory.resolve("history.csv");
        scores.exportCsv(csv, student.getUsername());
        String csvText = Files.readString(csv);
        assert csvText.contains("Username,Category");
        assert csvText.contains(student.getUsername());
        assert csvText.contains("Renamed SQLite Test");

        settings.set(student.getUsername(), "questionCount", "20");
        settings.set(student.getUsername(), "notifications", "false");
        assert settings.getDefaultQuestionCount(student.getUsername()) == 20;
        assert !settings.areNotificationsEnabled(student.getUsername());

        questions.delete(question.getId());
        assert questions.getByCategory("Renamed SQLite Test").isEmpty();
        questions.delete(trueFalse.getId());
        assert questions.getByCategory("SQLite TrueFalse").isEmpty();
        assert !questions.getCategories().contains("Renamed SQLite Test");
        assert questions.getCategories().contains("Empty category");
        questions.deleteCategory("Empty category");
        assert !questions.getCategories().contains("Empty category");
    }

    private static void verifyLegacyQuestionSchemaMigration(Path directory) throws Exception {
        Files.createDirectories(directory);
        Path databaseFile = directory.resolve("legacy.sqlite");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE schema_migrations (version INTEGER PRIMARY KEY, "
                    + "applied_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
            statement.execute("INSERT INTO schema_migrations(version) VALUES (1), (2)");
            statement.execute("CREATE TABLE categories (name TEXT PRIMARY KEY COLLATE NOCASE)");
            statement.execute("INSERT INTO categories(name) VALUES ('Legacy category')");
            statement.execute("CREATE TABLE questions (id TEXT PRIMARY KEY, category TEXT NOT NULL, "
                    + "prompt TEXT NOT NULL, option_a TEXT NOT NULL, option_b TEXT NOT NULL, "
                    + "option_c TEXT NOT NULL, option_d TEXT NOT NULL, correct_answer INTEGER NOT NULL, "
                    + "difficulty TEXT NOT NULL, explanation TEXT NOT NULL, "
                    + "FOREIGN KEY (category) REFERENCES categories(name))");
            statement.execute("INSERT INTO questions VALUES ('legacy-question', 'Legacy category', "
                    + "'Existing question?', 'A', 'B', 'C', 'D', 1, 'Easy', 'Existing explanation.')");
        }

        DatabaseConnection database = new DatabaseConnection(databaseFile);
        QuestionService questions = new QuestionService(database);
        Question migrated = questions.getAll().stream()
                .filter(question -> question.getId().equals("legacy-question"))
                .findFirst().orElseThrow();
        assert migrated instanceof MCQQuestion;
        assert migrated.getPrompt().equals("Existing question?");
        try (Connection connection = database.open();
             var statement = connection.createStatement();
             ResultSet row = statement.executeQuery(
                     "SELECT type FROM questions WHERE id = 'legacy-question'")) {
            assert row.next();
            assert row.getString(1).equals(Question.MCQ_TYPE);
            try (ResultSet versions = statement.executeQuery(
                    "SELECT COUNT(*) FROM schema_migrations WHERE version = 3")) {
                assert versions.next();
                assert versions.getInt(1) == 1;
            }
        }
        assert hasColumn(database, "categories", "is_explicit");
        assert hasColumn(database, "users", "must_change_password");
        assert hasColumn(database, "reviews", "question_id");
        assert hasColumn(database, "quiz_attempts", "abandoned");
        try (Connection connection = database.open();
             var statement = connection.createStatement();
             ResultSet versions = statement.executeQuery(
                     "SELECT COUNT(*) FROM schema_migrations")) {
            assert versions.next();
            assert versions.getInt(1) == 7;
        }
    }

    private static void verifyCsvImport(Path directory, QuestionService questions)
            throws Exception {
        Files.createDirectories(directory);
        String header = "type,category,prompt,optionA,optionB,optionC,optionD,"
                + "correct,difficulty,explanation";
        Path valid = directory.resolve("valid.csv");
        Files.writeString(valid, "\uFEFF" + header + "\n"
                + "MCQ,CSV Category,\"Prompt, with \"\"quotes\"\"\","
                + "\"A, one\",\"B, two\",\"C \"\"quoted\"\"\",D,D,Easy,"
                + "\"Explain, \"\"quoted\"\"\"\n");
        QuestionService.ImportResult imported = questions.importCsv(valid);
        assert imported.getImported() == 1 : imported.getErrors().toString();
        assert imported.getSkippedDuplicates() == 0;
        assert imported.getErrors().isEmpty();
        assert questions.getByCategory("CSV Category").stream()
                .anyMatch(question -> question.getPrompt().equals("Prompt, with \"quotes\""));

        Path duplicate = directory.resolve("duplicate.csv");
        Files.writeString(duplicate, header + "\n"
                + "MCQ,CSV Category,\" prompt,   with   \"\"quotes\"\" \","
                + "\"A, one\",\"B, two\",\"C \"\"quoted\"\"\",D,D,Easy,"
                + "\"Explain, \"\"quoted\"\"\"\n");
        QuestionService.ImportResult duplicates = questions.importCsv(duplicate);
        assert duplicates.getImported() == 0;
        assert duplicates.getSkippedDuplicates() == 1;
        assert duplicates.getErrors().isEmpty();

        Path invalid = directory.resolve("invalid.csv");
        Files.writeString(invalid, header + "\n"
                + "MCQ,Atomic CSV,Valid row,A,B,C,D,A,Easy,Explanation\n"
                + "MCQ,Atomic CSV,Bad row,A,A,C,D,A,Easy,Explanation\n");
        QuestionService.ImportResult rejected = questions.importCsv(invalid);
        assert rejected.getImported() == 0;
        assert rejected.getErrors().size() == 1;
        assert rejected.getErrors().get(0).startsWith("line 3:");
        assert questions.getByCategory("Atomic CSV").isEmpty();

        DatabaseConnection roundtripDatabase = new DatabaseConnection(
                directory.resolve("roundtrip.sqlite"));
        QuestionService roundtrip = new QuestionService(roundtripDatabase);
        roundtrip.add(new MCQQuestion("Roundtrip", "Roundtrip, with \"quotes\"",
                List.of("A", "B", "C", "D"), 3, "Medium", "D is correct."));
        int originalCount = roundtrip.getAll().size();
        Path exported = directory.resolve("roundtrip.csv");
        roundtrip.exportCsv(exported);
        for (Question question : List.copyOf(roundtrip.getAll())) {
            roundtrip.delete(question.getId());
        }
        assert roundtrip.getAll().isEmpty();
        QuestionService.ImportResult roundtripImport = roundtrip.importCsv(exported);
        assert roundtripImport.getImported() == originalCount;
        assert roundtripImport.getErrors().isEmpty();
        assert roundtrip.getAll().size() == originalCount;
        assert roundtrip.getByCategory("Roundtrip").get(0).getPrompt()
                .equals("Roundtrip, with \"quotes\"");
    }

    private static void verifyQuestionFileMigration(Path directory) throws Exception {
        FileStorage storage = new FileStorage(directory.resolve("files"));
        storage.write("questions.dat", List.of(
                new String[]{"legacy-file-question", "File migration", "Old format question?",
                        "A", "B", "C", "D", "1"},
                new String[]{"true-false-file-question", "File migration", "Typed question?",
                        "True", "False", "", "", "0", "Easy", "Typed explanation.",
                        Question.TRUE_FALSE_TYPE}));
        DatabaseConnection database = new DatabaseConnection(directory.resolve("migrated.sqlite"));
        MigrationService migration = new MigrationService(database, storage);
        MigrationService.MigrationResult firstRun = migration.migrate();
        assert firstRun.sourceRecords().questions() == 2;
        assert firstRun.newlyInsertedRecords().questions() == 2;
        MigrationService.MigrationResult secondRun = migration.migrate();
        assert secondRun.newlyInsertedRecords().questions() == 0;

        QuestionService questions = new QuestionService(database);
        Question legacyQuestion = questions.getAll().stream()
                .filter(question -> question.getId().equals("legacy-file-question"))
                .findFirst().orElseThrow();
        Question typedQuestion = questions.getAll().stream()
                .filter(question -> question.getId().equals("true-false-file-question"))
                .findFirst().orElseThrow();
        assert legacyQuestion instanceof MCQQuestion;
        assert typedQuestion instanceof TrueFalseQuestion;
        assert typedQuestion.getType().equals(Question.TRUE_FALSE_TYPE);
    }

    private static void verifyDatabaseFailureDoesNotFallBack(Path directory) throws Exception {
        Path blocker = directory.resolve("not-a-directory");
        Files.writeString(blocker, "blocker");
        DatabaseConnection unavailable = new DatabaseConnection(blocker.resolve("database.sqlite"));
        try {
            new AuthService(unavailable);
            throw new AssertionError("Expected SQLite startup failure.");
        } catch (IOException expected) {
            assert expected.getMessage().contains("SQLite");
        }
        assert !Files.exists(directory.resolve("users.dat"));
    }

    private static void verifyAppDataMigration(Path directory) throws Exception {
        Files.createDirectories(directory.resolve("legacy").resolve("data"));
        Path override = directory.resolve("override");
        Path legacy = directory.resolve("legacy").resolve("data").resolve("quizmaster.sqlite");
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + legacy)) {
            connection.createStatement().execute("CREATE TABLE marker(value TEXT)");
            connection.createStatement().execute("INSERT INTO marker VALUES ('legacy')");
        }
        String originalDirectory = System.getProperty(AppPaths.DATA_DIR_PROPERTY);
        String originalLegacyDirectory = System.getProperty(AppPaths.LEGACY_DATA_DIR_PROPERTY);
        try {
            AppPaths.setDataDirectory(override.toString());
            System.setProperty(AppPaths.LEGACY_DATA_DIR_PROPERTY,
                    directory.resolve("legacy").resolve("data").toString());
            DatabaseConnection database = new DatabaseConnection();
            try (Connection connection = database.open();
                 PreparedStatement query = connection.prepareStatement(
                         "SELECT value FROM marker")) {
                assert query.executeQuery().next();
            }
            assert Files.exists(override.resolve("quizmaster.sqlite"));
            Files.writeString(override.resolve("quizmaster.sqlite").resolveSibling("restart"), "ok");
            DatabaseConnection restarted = new DatabaseConnection();
            try (Connection connection = restarted.open()) {
                assert connection != null;
            }
            assert Files.readString(override.resolve("quizmaster.sqlite")
                    .resolveSibling("restart")).equals("ok");
        } finally {
            if (originalDirectory == null) {
                System.clearProperty(AppPaths.DATA_DIR_PROPERTY);
            } else {
                System.setProperty(AppPaths.DATA_DIR_PROPERTY, originalDirectory);
            }
            if (originalLegacyDirectory == null) {
                System.clearProperty(AppPaths.LEGACY_DATA_DIR_PROPERTY);
            } else {
                System.setProperty(AppPaths.LEGACY_DATA_DIR_PROPERTY, originalLegacyDirectory);
            }
        }
    }

    private static void expectIllegalArgument(ThrowingAction action) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected IllegalArgumentException.");
        } catch (IllegalArgumentException expected) {
            // Expected validation failure.
        }
    }

    private static void expectIllegalArgumentMessage(ThrowingAction action, String expected)
            throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected IllegalArgumentException.");
        } catch (IllegalArgumentException exception) {
            assert exception.getMessage().startsWith(expected);
        }
    }

    private static String storedHash(DatabaseConnection database, String username) throws Exception {
        try (Connection connection = database.open();
             PreparedStatement query = connection.prepareStatement(
                     "SELECT password_hash FROM users WHERE username = ?")) {
            query.setString(1, username);
            try (ResultSet row = query.executeQuery()) {
                assert row.next();
                return row.getString(1);
            }
        }
    }

    private static boolean hasColumn(DatabaseConnection database, String table, String column)
            throws Exception {
        try (Connection connection = database.open();
             var statement = connection.createStatement();
             ResultSet columns = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (columns.next()) {
                if (column.equalsIgnoreCase(columns.getString("name"))) {
                    return true;
                }
            }
            return false;
        }
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }
}
