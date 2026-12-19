package quizmaster.service;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import quizmaster.model.AnswerReview;
import quizmaster.model.ScoreRecord;

public final class ScoreService {
    private final DatabaseConnection database;

    public ScoreService(DatabaseConnection database) {
        this.database = database;
    }

    public synchronized void save(ScoreRecord score) throws IOException {
        save(score, false);
    }

    public synchronized void saveAbandoned(String username, String category, boolean practice,
                                           int durationSeconds, List<quizmaster.model.Question> questions)
            throws IOException {
        List<AnswerReview> reviews = new ArrayList<>();
        List<String> questionIds = new ArrayList<>();
        for (quizmaster.model.Question question : questions) {
            reviews.add(new AnswerReview(question.getPrompt(), question.getOptions(),
                    question.getCorrectAnswer(), null, question.getExplanation(),
                    question.getDifficulty()));
            questionIds.add(question.getId());
        }
        ScoreRecord score = new ScoreRecord(java.util.UUID.randomUUID().toString(), username,
                category, 0, questions.size(), practice, java.time.LocalDateTime.now(),
                durationSeconds, reviews, questionIds);
        save(score, true);
    }

    private void save(ScoreRecord score, boolean abandoned) throws IOException {
        SqliteSupport.transaction(database, "save quiz result", connection -> {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO quiz_attempts(id, username, category, score, total, practice, "
                                + "completed_at, duration_seconds, abandoned) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    insert.setString(1, score.getId());
                    insert.setString(2, score.getUsername());
                    insert.setString(3, score.getCategory());
                    insert.setInt(4, score.getScore());
                    insert.setInt(5, score.getTotal());
                    insert.setInt(6, score.isPractice() ? 1 : 0);
                    insert.setString(7, score.getCompletedAt().toString());
                    insert.setInt(8, score.getDurationSeconds());
                    insert.setInt(9, abandoned ? 1 : 0);
                    insert.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO reviews(attempt_id, question_index, prompt, option_a, option_b, "
                                + "option_c, option_d, correct_answer, selected_answer, explanation, "
                                + "difficulty, question_id) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    for (int i = 0; i < score.getAnswerReviews().size(); i++) {
                        AnswerReview review = score.getAnswerReviews().get(i);
                        insert.setString(1, score.getId());
                        insert.setInt(2, i);
                        insert.setString(3, review.getPrompt());
                        for (int option = 0; option < 4; option++) {
                            insert.setString(option + 4, review.getOptions().get(option));
                        }
                        insert.setInt(8, review.getCorrectAnswer());
                        if (review.getSelectedAnswer() == null) {
                            insert.setNull(9, java.sql.Types.INTEGER);
                        } else {
                            insert.setInt(9, review.getSelectedAnswer());
                        }
                        insert.setString(10, review.getExplanation());
                        insert.setString(11, review.getDifficulty());
                        if (i < score.getQuestionIds().size()) {
                            insert.setString(12, score.getQuestionIds().get(i));
                        } else {
                            insert.setNull(12, java.sql.Types.VARCHAR);
                        }
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                return null;
        });
    }

    public synchronized List<ScoreRecord> getForUser(String username) throws IOException {
        return SqliteSupport.read(database, "read user quiz history", connection -> {
                List<ScoreRecord> records = new ArrayList<>();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT id, username, category, score, total, practice, completed_at, "
                                + "duration_seconds FROM quiz_attempts "
                                + "WHERE username = ? COLLATE NOCASE AND abandoned = 0 "
                                + "ORDER BY completed_at DESC, rowid DESC")) {
                    query.setString(1, username);
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            records.add(toScoreRecord(rows));
                        }
                    }
                }
                return records;
        });
    }

    public synchronized List<ScoreRecord> getAll() throws IOException {
        return SqliteSupport.read(database, "read quiz history", connection -> {
                List<ScoreRecord> records = new ArrayList<>();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT id, username, category, score, total, practice, completed_at, "
                                + "duration_seconds FROM quiz_attempts WHERE abandoned = 0 "
                                + "ORDER BY completed_at DESC, rowid DESC");
                     ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        records.add(toScoreRecord(rows));
                    }
                }
                return records;
        });
    }

    public synchronized ScoreRecord getById(String id) throws IOException {
        return SqliteSupport.read(database, "read quiz result", connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT id, username, category, score, total, practice, completed_at, "
                                + "duration_seconds FROM quiz_attempts WHERE id = ?")) {
                    query.setString(1, id);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            throw new IOException("The selected quiz attempt no longer exists.");
                        }

                        ScoreRecord summary = toScoreRecord(row);
                        return new ScoreRecord(summary.getId(), summary.getUsername(),
                                summary.getCategory(), summary.getScore(), summary.getTotal(),
                                summary.isPractice(), summary.getCompletedAt(),
                                summary.getDurationSeconds(), readReviews(connection, id));
                    }
                }
        });
    }

    public synchronized List<String> getSeenQuestions(String category, String username)
            throws IOException {
        return SqliteSupport.read(database, "read seen questions", connection -> {
                List<String> seen = new ArrayList<>();
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT DISTINCT r.question_id FROM reviews r "
                                + "JOIN quiz_attempts a ON a.id = r.attempt_id "
                                + "WHERE a.username = ? COLLATE NOCASE "
                                + "AND a.category = ? COLLATE NOCASE "
                                + "AND r.question_id IS NOT NULL")) {
                    query.setString(1, username);
                    query.setString(2, category);
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            seen.add(rows.getString(1));
                        }
                    }
                }
                return seen;
        });
    }

    public synchronized int countUnseen(String category, String username) throws IOException {
        return SqliteSupport.read(database, "count unseen questions", connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT COUNT(*) FROM questions q "
                                + "WHERE q.category = ? COLLATE NOCASE "
                                + "AND NOT EXISTS (SELECT 1 FROM reviews r "
                                + "JOIN quiz_attempts a ON a.id = r.attempt_id "
                                + "WHERE a.username = ? COLLATE NOCASE "
                                + "AND a.category = ? COLLATE NOCASE "
                                + "AND r.question_id = q.id)")) {
                    query.setString(1, category);
                    query.setString(2, username);
                    query.setString(3, category);
                    try (ResultSet row = query.executeQuery()) {
                        row.next();
                        return row.getInt(1);
                    }
                }
        });
    }

    private String normalizePrompt(String prompt) {
        return prompt.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private ScoreRecord toScoreRecord(ResultSet row) throws SQLException {
        return new ScoreRecord(row.getString("id"), row.getString("username"),
                row.getString("category"), row.getInt("score"), row.getInt("total"),
                row.getInt("practice") != 0,
                LocalDateTime.parse(row.getString("completed_at")),
                row.getInt("duration_seconds"), List.of());
    }

    private List<AnswerReview> readReviews(java.sql.Connection connection, String attemptId)
            throws SQLException {
        List<AnswerReview> reviews = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT prompt, option_a, option_b, option_c, option_d, correct_answer, "
                        + "selected_answer, explanation, difficulty FROM reviews "
                        + "WHERE attempt_id = ? ORDER BY question_index")) {
            query.setString(1, attemptId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    int selected = rows.getInt("selected_answer");
                    Integer selectedAnswer = rows.wasNull() ? null : selected;
                    reviews.add(new AnswerReview(rows.getString("prompt"),
                            List.of(rows.getString("option_a"), rows.getString("option_b"),
                                    rows.getString("option_c"), rows.getString("option_d")),
                            rows.getInt("correct_answer"), selectedAnswer,
                            rows.getString("explanation"), rows.getString("difficulty")));
                }
            }
        }
        return reviews;
    }

    public synchronized void exportCsv(Path target, String username) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("Completed,Username,Category,Mode,Score,Total,Percentage,Correct,Incorrect,Unanswered,Duration seconds");
        for (ScoreRecord record : getForUser(username)) {
            lines.add(csv(record.getCompletedAt().toString()) + "," + csv(record.getUsername()) + ","
                    + csv(record.getCategory()) + "," + csv(record.isPractice() ? "Practice" : "Timed exam")
                    + "," + record.getScore() + "," + record.getTotal() + "," + record.getPercentage()
                    + "," + record.getCorrectCount() + "," + record.getIncorrectCount() + ","
                    + record.getUnansweredCount() + "," + record.getDurationSeconds());
        }
        java.nio.file.Files.write(target, lines, StandardCharsets.UTF_8);
    }

    private String csv(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private String encodeReviews(List<AnswerReview> reviews) throws IOException {
        if (reviews.isEmpty()) {
            return "";
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(reviews.size());
            for (AnswerReview review : reviews) {
                output.writeUTF(review.getPrompt());
                output.writeInt(review.getOptions().size());
                for (String option : review.getOptions()) {
                    output.writeUTF(option);
                }
                output.writeInt(review.getCorrectAnswer());
                output.writeInt(review.getSelectedAnswer() == null ? -1 : review.getSelectedAnswer());
                output.writeUTF(review.getExplanation());
                output.writeUTF(review.getDifficulty());
            }
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
    }

    private List<AnswerReview> decodeReviews(String encoded) throws IOException {
        if (encoded.isEmpty()) {
            return List.of();
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            throw new IOException("A quiz review record is invalid.", exception);
        }
        List<AnswerReview> reviews = new ArrayList<>();
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int size = input.readInt();
            if (size < 0 || size > 100) {
                throw new IOException("A quiz review record is invalid.");
            }
            for (int i = 0; i < size; i++) {
                String prompt = input.readUTF();
                int optionCount = input.readInt();
                if (optionCount != 4) {
                    throw new IOException("A quiz review record is invalid.");
                }
                List<String> options = new ArrayList<>(4);
                for (int j = 0; j < optionCount; j++) {
                    options.add(input.readUTF());
                }
                int correct = input.readInt();
                int selected = input.readInt();
                reviews.add(new AnswerReview(prompt, options, correct, selected < 0 ? null : selected,
                        input.readUTF(), input.readUTF()));
            }
            if (input.available() != 0) {
                throw new IOException("A quiz review record is invalid.");
            }
        } catch (java.io.EOFException exception) {
            throw new IOException("A quiz review record is incomplete.", exception);
        }
        return reviews;
    }
}
