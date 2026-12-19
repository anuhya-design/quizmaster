package quizmaster.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import quizmaster.model.Question;

public final class QuestionService {
    private static final List<String> DEFAULT_CATEGORIES = List.of(
            "General Knowledge", "Mathematics", "English", "Science", "Computer Basics",
            "History", "Geography", "Reasoning", "Current Affairs", "Basic Programming", "Java");
    private static final String CSV_HEADER = "type,category,prompt,optionA,optionB,"
            + "optionC,optionD,correct,difficulty,explanation";
    private final DatabaseConnection database;

    public QuestionService(DatabaseConnection database) throws IOException {
        this.database = database;
        seedDefaultQuestions();
    }

    private void seedDefaultQuestions() throws IOException {
        try (InputStream resource = QuestionService.class.getResourceAsStream(
                "/questions/default-questions.csv")) {
            if (resource == null) {
                throw new IOException("Default question resource was not found.");
            }
            importCsvLines(new String(resource.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("\r\n", "\n").split("\n", -1));
        }
    }

    public synchronized List<Question> getAll() throws IOException {
        return SqliteSupport.read(database, "read questions", connection -> readQuestions(connection));
    }

    public synchronized List<Question> getByCategory(String category) throws IOException {
        List<Question> result = new ArrayList<>();
        for (Question question : getAll()) {
            if (question.getCategory().equalsIgnoreCase(category)) {
                result.add(question);
            }
        }
        return result;
    }

    public synchronized List<String> getCategories() throws IOException {
        return SqliteSupport.read(database, "read categories", connection -> {
                Set<String> categories = new LinkedHashSet<>();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT name FROM categories ORDER BY name COLLATE NOCASE");
                     ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        categories.add(rows.getString(1));
                    }
                }
                return orderCategories(categories);
        });
    }

    public synchronized void addCategory(String category) throws IOException {
        String normalized = normalizeCategory(category);
        SqliteSupport.transaction(database, "add category", connection -> {
                if (categoryExists(connection, normalized)) {
                    throw new IllegalArgumentException("That category already exists.");
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO categories(name, is_explicit) VALUES (?, 1)")) {
                    insert.setString(1, normalized);
                    insert.executeUpdate();
                }
                return null;
        });
    }

    public synchronized void renameCategory(String oldName, String newName) throws IOException {
        String oldCategory = normalizeCategory(oldName);
        String newCategory = normalizeCategory(newName);
        if (oldCategory.equalsIgnoreCase(newCategory)) {
            return;
        }
        SqliteSupport.transaction(database, "rename category", connection -> {
                if (!categoryExists(connection, oldCategory)) {
                    throw new IllegalArgumentException("The selected category no longer exists.");
                }
                if (categoryExists(connection, newCategory)) {
                    throw new IllegalArgumentException("A category with that name already exists.");
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE categories SET name = ? WHERE name = ?")) {
                    update.setString(1, newCategory);
                    update.setString(2, oldCategory);
                    if (update.executeUpdate() != 1) {
                        throw new IllegalArgumentException("The selected category no longer exists.");
                    }
                }
                return null;
        });
    }

    public synchronized void deleteCategory(String categoryName) throws IOException {
        String category = normalizeCategory(categoryName);
        SqliteSupport.transaction(database, "delete category", connection -> {
                if (!categoryExists(connection, category)) {
                    throw new IllegalArgumentException("The selected category no longer exists.");
                }
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM questions WHERE category = ? COLLATE NOCASE LIMIT 1")) {
                    query.setString(1, category);
                    try (ResultSet rows = query.executeQuery()) {
                        if (rows.next()) {
                            throw new IllegalArgumentException(
                                    "This category still has questions. Move or remove them first.");
                        }
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM categories WHERE name = ?")) {
                    delete.setString(1, category);
                    delete.executeUpdate();
                }
                return null;
        });
    }

    public synchronized void add(Question question) throws IOException {
        validate(question);
        SqliteSupport.transaction(database, "add question", connection -> {
                ensureCategory(connection, question.getCategory());
                insertQuestion(connection, question);
                return null;
        });
    }

    public synchronized void update(Question question) throws IOException {
        validate(question);
        SqliteSupport.transaction(database, "update question", connection -> {
                String previousCategory;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT category FROM questions WHERE id = ?")) {
                    query.setString(1, question.getId());
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            throw new IllegalArgumentException("The selected question no longer exists.");
                        }
                        previousCategory = row.getString(1);
                    }
                }
                ensureCategory(connection, question.getCategory());
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE questions SET category = ?, prompt = ?, option_a = ?, option_b = ?, "
                                + "option_c = ?, option_d = ?, correct_answer = ?, difficulty = ?, "
                                + "explanation = ?, type = ? WHERE id = ?")) {
                    bindQuestion(update, question, false);
                    update.setString(11, question.getId());
                    if (update.executeUpdate() != 1) {
                        throw new IllegalArgumentException("The selected question no longer exists.");
                    }
                }
                if (!previousCategory.equalsIgnoreCase(question.getCategory())) {
                    removeUnusedImplicitCategory(connection, previousCategory);
                }
                return null;
        });
    }

    public synchronized void delete(String id) throws IOException {
        SqliteSupport.transaction(database, "delete question", connection -> {
                String category;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT category FROM questions WHERE id = ?")) {
                    query.setString(1, id);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            throw new IllegalArgumentException("The selected question no longer exists.");
                        }
                        category = row.getString(1);
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM questions WHERE id = ?")) {
                    delete.setString(1, id);
                    if (delete.executeUpdate() != 1) {
                        throw new IllegalArgumentException("The selected question no longer exists.");
                    }
                }
                removeUnusedImplicitCategory(connection, category);
                return null;
        });
    }

    public synchronized ImportResult importCsv(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        return importCsvLines(lines.toArray(new String[0]));
    }

    private ImportResult importCsvLines(String[] lines) throws IOException {
        List<CsvRow> rows = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        if (lines.length == 0) {
            errors.add("line 1: header row is required");
            return new ImportResult(0, 0, errors);
        }
        String header = lines[0];
        if (!header.isEmpty() && header.charAt(0) == '\uFEFF') {
            header = header.substring(1);
        }
        if (!CSV_HEADER.equals(header)) {
            errors.add("line 1: expected header " + CSV_HEADER);
            return new ImportResult(0, 0, errors);
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().isEmpty()) {
                continue;
            }
            try {
                String[] fields = parseCsvLine(line);
                if (fields.length != 10) {
                    errors.add("line " + (i + 1) + ": expected 10 columns");
                    continue;
                }
                rows.add(new CsvRow(fields, i + 1));
            } catch (IllegalArgumentException exception) {
                errors.add("line " + (i + 1) + ": " + exception.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            return new ImportResult(0, 0, errors);
        }
        List<ParsedQuestion> candidates = new ArrayList<>();
        for (CsvRow row : rows) {
            String[] fields = row.fields;
            int line = row.line;
            try {
                candidates.add(new ParsedQuestion(parseQuestion(fields), line));
            } catch (RuntimeException exception) {
                errors.add("line " + line + ": " + exception.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            return new ImportResult(0, 0, errors);
        }
        return SqliteSupport.transaction(database, "import questions", connection -> {
                Set<String> existing = new HashSet<>();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT category, prompt FROM questions");
                     ResultSet rowsResult = query.executeQuery()) {
                    while (rowsResult.next()) {
                        existing.add(questionKey(rowsResult.getString(1), rowsResult.getString(2)));
                    }
                }
                int imported = 0;
                int skipped = 0;
                for (ParsedQuestion parsed : candidates) {
                    Question question = parsed.question;
                    String key = questionKey(question.getCategory(), question.getPrompt());
                    if (existing.contains(key)) {
                        skipped++;
                        continue;
                    }
                    ensureCategory(connection, question.getCategory());
                    insertQuestion(connection, question);
                    existing.add(key);
                    imported++;
                }
                return new ImportResult(imported, skipped, List.of());
        });
    }

    public synchronized void exportCsv(Path file) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add(CSV_HEADER);
        for (Question question : getAll()) {
            List<String> options = question.getOptions();
            lines.add(toCsvLine(List.of(question.getType(), question.getCategory(), question.getPrompt(),
                    options.get(0), options.get(1), options.get(2), options.get(3),
                    Character.toString((char) ('A' + question.getCorrectAnswer())),
                    question.getDifficulty(), question.getExplanation())));
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    public synchronized void exportTemplate(Path file) throws IOException {
        Files.write(file, List.of(CSV_HEADER), StandardCharsets.UTF_8);
    }

    private void validate(Question question) {
        if (question.getCategory().isEmpty() || question.getPrompt().isEmpty()) {
            throw new IllegalArgumentException("Category and question text are required.");
        }
        if (question.getExplanation().isEmpty()) {
            throw new IllegalArgumentException("A short explanation is required.");
        }
        for (int i = 0; i < question.getOptionCount(); i++) {
            if (question.getOptions().get(i).trim().isEmpty()) {
                throw new IllegalArgumentException("All question answer options are required.");
            }
        }
    }

    private Question parseQuestion(String[] fields) {
        String type = fields[0].trim();
        String category = fields[1].trim();
        String prompt = fields[2].trim();
        List<String> options = List.of(fields[3], fields[4], fields[5], fields[6]);
        int correct = parseCorrect(fields[7], type);
        Question question = Question.fromType(type, UUID.randomUUID().toString(), category,
                prompt, options, correct, fields[8].trim(), fields[9].trim());
        validate(question);
        if (Question.MCQ_TYPE.equals(type)) {
            Set<String> unique = new HashSet<>();
            for (String option : options) {
                if (!unique.add(option.trim().toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("MCQ answer options must be unique.");
                }
            }
        }
        return question;
    }

    private int parseCorrect(String value, String type) {
        String correct = value.trim().toUpperCase(Locale.ROOT);
        if (correct.length() != 1 || correct.charAt(0) < 'A'
                || correct.charAt(0) > (Question.TRUE_FALSE_TYPE.equals(type) ? 'B' : 'D')) {
            throw new IllegalArgumentException("Correct answer must be "
                    + (Question.TRUE_FALSE_TYPE.equals(type) ? "A or B." : "A through D."));
        }
        return correct.charAt(0) - 'A';
    }

    private String[] parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char current = line.charAt(i);
            if (quoted) {
                if (current == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(current);
                }
            } else if (current == '"') {
                if (field.length() != 0) {
                    throw new IllegalArgumentException("unexpected quote");
                }
                quoted = true;
            } else if (current == ',') {
                fields.add(field.toString());
                field.setLength(0);
            } else {
                field.append(current);
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("unterminated quoted field");
        }
        fields.add(field.toString());
        return fields.toArray(new String[0]);
    }

    private String toCsvLine(List<String> fields) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                line.append(',');
            }
            String value = fields.get(i);
            if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                    || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                line.append('"').append(value.replace("\"", "\"\"")).append('"');
            } else {
                line.append(value);
            }
        }
        return line.toString();
    }

    private String questionKey(String category, String prompt) {
        return category.trim().toLowerCase(Locale.ROOT) + "\n"
                + prompt.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private String normalizeCategory(String category) {
        if (category == null || category.trim().isEmpty() || category.trim().length() > 40) {
            throw new IllegalArgumentException("Category name must contain 1 to 40 characters.");
        }
        return category.trim();
    }

    private List<Question> readQuestions(java.sql.Connection connection) throws java.sql.SQLException {
        List<Question> questions = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id, category, prompt, option_a, option_b, option_c, option_d, "
                        + "correct_answer, difficulty, explanation, type FROM questions "
                        + "ORDER BY category COLLATE NOCASE, prompt COLLATE NOCASE");
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                questions.add(Question.fromType(rows.getString("type"), rows.getString("id"),
                        rows.getString("category"),
                        rows.getString("prompt"), List.of(rows.getString("option_a"),
                                rows.getString("option_b"), rows.getString("option_c"),
                                rows.getString("option_d")),
                        rows.getInt("correct_answer"), rows.getString("difficulty"),
                        rows.getString("explanation")));
            }
        }
        return questions;
    }

    private List<String> orderCategories(Set<String> categories) {
        List<String> ordered = new ArrayList<>();
        for (String category : DEFAULT_CATEGORIES) {
            if (categories.remove(category)) {
                ordered.add(category);
            }
        }
        List<String> remaining = new ArrayList<>(categories);
        remaining.sort(String.CASE_INSENSITIVE_ORDER);
        ordered.addAll(remaining);
        return ordered;
    }

    private boolean categoryExists(java.sql.Connection connection, String category)
            throws java.sql.SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM categories WHERE name = ? COLLATE NOCASE")) {
            query.setString(1, category);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void ensureCategory(java.sql.Connection connection, String category)
            throws java.sql.SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR IGNORE INTO categories(name) VALUES (?)")) {
            insert.setString(1, category);
            insert.executeUpdate();
        }
    }

    private void removeUnusedImplicitCategory(java.sql.Connection connection, String category)
            throws java.sql.SQLException {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM categories WHERE name = ? COLLATE NOCASE AND is_explicit = 0 "
                        + "AND NOT EXISTS (SELECT 1 FROM questions "
                        + "WHERE questions.category = categories.name COLLATE NOCASE)")) {
            delete.setString(1, category);
            delete.executeUpdate();
        }
    }

    private void insertQuestion(java.sql.Connection connection, Question question)
            throws java.sql.SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO questions(id, category, prompt, option_a, option_b, option_c, option_d, "
                        + "correct_answer, difficulty, explanation, type) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            bindQuestion(insert, question, true);
            insert.executeUpdate();
        }
    }

    private void bindQuestion(PreparedStatement statement, Question question, boolean includeId)
            throws java.sql.SQLException {
        int offset = 0;
        if (includeId) {
            statement.setString(1, question.getId());
            offset = 1;
        }
        statement.setString(1 + offset, question.getCategory());
        statement.setString(2 + offset, question.getPrompt());
        for (int i = 0; i < 4; i++) {
            statement.setString(3 + offset + i, question.getOptions().get(i));
        }
        statement.setInt(7 + offset, question.getCorrectAnswer());
        statement.setString(8 + offset, question.getDifficulty());
        statement.setString(9 + offset, question.getExplanation());
        statement.setString(10 + offset, question.getType());
    }

    public static final class ImportResult {
        private final int imported;
        private final int skippedDuplicates;
        private final List<String> errors;

        private ImportResult(int imported, int skippedDuplicates, List<String> errors) {
            this.imported = imported;
            this.skippedDuplicates = skippedDuplicates;
            this.errors = List.copyOf(errors);
        }

        public int getImported() {
            return imported;
        }

        public int getSkippedDuplicates() {
            return skippedDuplicates;
        }

        public List<String> getErrors() {
            return errors;
        }
    }

    private static final class ParsedQuestion {
        private final Question question;
        private final int line;

        private ParsedQuestion(Question question, int line) {
            this.question = question;
            this.line = line;
        }
    }

    private static final class CsvRow {
        private final String[] fields;
        private final int line;

        private CsvRow(String[] fields, int line) {
            this.fields = fields;
            this.line = line;
        }
    }
}
