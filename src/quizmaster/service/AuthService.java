package quizmaster.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import quizmaster.model.User;
import quizmaster.model.User.Role;
import quizmaster.util.AppLogger;

public final class AuthService {
    private static final int PBKDF2_ITERATIONS = 210000;
    private static final int PBKDF2_KEY_BITS = 256;
    private static final String PBKDF2_PREFIX = "pbkdf2$";
    private static final String DUMMY_SALT = Base64.getEncoder()
            .encodeToString("quizmaster-dummy-salt".getBytes(StandardCharsets.UTF_8));
    private static final String DUMMY_HASH = pbkdf2Hash("dummy-password", DUMMY_SALT);
    private final DatabaseConnection database;
    private final ConcurrentHashMap<String, AttemptState> failedAttempts = new ConcurrentHashMap<>();

    public AuthService(DatabaseConnection database) throws IOException {
        this.database = database;
        SqliteSupport.transaction(database, "initialize authentication", connection -> {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT username, salt, password_hash FROM users WHERE username = 'admin'");
                 ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    String[] admin = createRow("admin", "admin123", Role.ADMIN);
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO users(username, salt, password_hash, role, display_name, "
                                    + "must_change_password) VALUES (?, ?, ?, ?, ?, 1)")) {
                        bindUser(insert, admin);
                        insert.executeUpdate();
                    }
                } else if (verifyPassword("admin123", rows.getString("salt"),
                        rows.getString("password_hash"))) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE users SET must_change_password = 1 WHERE username = 'admin'")) {
                        update.executeUpdate();
                    }
                }
            }
            return null;
        });
    }

    public User login(String username, String password) throws IOException {
        String normalized = normalizeUsername(username);
        String attemptKey = normalized.toLowerCase(Locale.ROOT);
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("Enter your password.");
        }
        checkLockout(attemptKey);
        LoginResult result = SqliteSupport.read(database, "login", connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT username, salt, password_hash, role, display_name "
                                + "FROM users WHERE username = ?")) {
                    query.setString(1, normalized);
                    try (ResultSet row = query.executeQuery()) {
                        if (row.next()) {
                            String salt = row.getString("salt");
                            String storedHash = row.getString("password_hash");
                            if (verifyPassword(password, salt, storedHash)) {
                                return new LoginResult(new User(row.getString("username"), salt,
                                        storedHash, Role.valueOf(row.getString("role")),
                                        row.getString("display_name")),
                                        !storedHash.startsWith(PBKDF2_PREFIX));
                            }
                        }
                    }
                }
                return null;
        });
        if (result != null) {
                if (result.legacy) {
                    upgradeLegacyHash(normalized, password);
                }
                failedAttempts.remove(attemptKey);
                return result.user;
        }
        verifyPassword(password, DUMMY_SALT, DUMMY_HASH);
        recordFailure(attemptKey);
        throw incorrectCredentials();
    }

    public User register(String username, String password) throws IOException {
        return register(username, username, password);
    }

    public User register(String username, String displayName, String password) throws IOException {
        String normalized = normalizeUsername(username);
        if (normalized.length() < 3 || normalized.length() > 24) {
            throw new IllegalArgumentException("Username must be 3 to 24 characters.");
        }
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("Password must be at least 6 characters.");
        }
        if (displayName == null || displayName.trim().isEmpty() || displayName.trim().length() > 60) {
            throw new IllegalArgumentException("Enter a name of at most 60 characters.");
        }
        String[] userRow = createRow(normalized, password, Role.STUDENT, displayName.trim());
            try {
                SqliteSupport.transaction(database, "register user", connection -> {
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO users(username, salt, password_hash, role, display_name) "
                                    + "VALUES (?, ?, ?, ?, ?)")) {
                        bindUser(insert, userRow);
                        insert.executeUpdate();
                    }
                    return null;
                });
            } catch (IOException exception) {
                if (isConstraintViolation(exception)) {
                    throw new IllegalArgumentException("That username is already registered.", exception);
                }
                throw exception;
            }
        return new User(userRow[0], userRow[1], userRow[2], Role.STUDENT, userRow[4]);
    }

    public synchronized void changePassword(String username, String currentPassword, String newPassword)
            throws IOException {
        String normalized = normalizeUsername(username);
        if (newPassword == null || newPassword.length() < 6) {
            throw new IllegalArgumentException("New password must be at least 6 characters.");
        }
        if ("admin123".equals(newPassword)) {
            throw new IllegalArgumentException("Choose a different password.");
        }
        SqliteSupport.transaction(database, "change password", connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT salt, password_hash, role, display_name FROM users WHERE username = ?")) {
                    query.setString(1, normalized);
                    try (ResultSet row = query.executeQuery()) {
                        if (!row.next()) {
                            throw new IllegalArgumentException("The selected account no longer exists.");
                        }
                        if (currentPassword == null || !verifyPassword(currentPassword,
                                row.getString("salt"), row.getString("password_hash"))) {
                            throw new IllegalArgumentException("Current password is incorrect.");
                        }
                        String[] updated = createRow(normalized, newPassword,
                                Role.valueOf(row.getString("role")), row.getString("display_name"));
                        try (PreparedStatement update = connection.prepareStatement(
                                "UPDATE users SET salt = ?, password_hash = ?, "
                                        + "must_change_password = 0 WHERE username = ?")) {
                            update.setString(1, updated[1]);
                            update.setString(2, updated[2]);
                            update.setString(3, normalized);
                            update.executeUpdate();
                        }
                    }
                }
                return null;
        });
    }

    public boolean needsPasswordChange(String username) throws IOException {
        String normalized = normalizeUsername(username);
        return SqliteSupport.read(database, "check password change", connection -> {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT must_change_password FROM users WHERE username = ?")) {
                query.setString(1, normalized);
                try (ResultSet row = query.executeQuery()) {
                    return row.next() && row.getInt("must_change_password") == 1;
                }
            }
        });
    }

    public synchronized List<User> getAllUsers() throws IOException {
        List<User> users = new ArrayList<>();
        return SqliteSupport.read(database, "read users", connection -> {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT username, salt, password_hash, role, display_name "
                                + "FROM users ORDER BY username COLLATE NOCASE");
                     ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        users.add(new User(rows.getString("username"), rows.getString("salt"),
                                rows.getString("password_hash"), Role.valueOf(rows.getString("role")),
                                rows.getString("display_name")));
                    }
                }
                return users;
        });
    }

    public synchronized List<User> getStudents() throws IOException {
        List<User> students = new ArrayList<>();
        for (User user : getAllUsers()) {
            if (user.getRole() == Role.STUDENT) {
                students.add(user);
            }
        }
        return students;
    }

    private void bindUser(PreparedStatement insert, String[] user) throws SQLException {
        for (int i = 0; i < user.length; i++) {
            insert.setString(i + 1, user[i]);
        }
    }

    private boolean isConstraintViolation(IOException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof SQLException sqlException && sqlException.getErrorCode() == 19) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private String normalizeUsername(String username) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("Enter a username.");
        }
        return username.trim();
    }

    private String[] createRow(String username, String password, Role role) {
        return createRow(username, password, role, username);
    }

    private String[] createRow(String username, String password, Role role, String displayName) {
        byte[] saltBytes = new byte[16];
        new SecureRandom().nextBytes(saltBytes);
        String salt = Base64.getEncoder().encodeToString(saltBytes);
        return new String[]{username, salt, pbkdf2Hash(password, salt), role.name(), displayName};
    }

    private static String pbkdf2Hash(String password, String salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(),
                    Base64.getDecoder().decode(salt), PBKDF2_ITERATIONS, PBKDF2_KEY_BITS);
            try {
                byte[] result = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                        .generateSecret(spec).getEncoded();
                return PBKDF2_PREFIX + PBKDF2_ITERATIONS + "$"
                        + Base64.getEncoder().encodeToString(result);
            } finally {
                spec.clearPassword();
            }
        } catch (InvalidKeySpecException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 is not available.", exception);
        }
    }

    private static boolean verifyPassword(String password, String salt, String storedHash) {
        if (storedHash.startsWith(PBKDF2_PREFIX)) {
            String[] parts = storedHash.split("\\$", -1);
            if (parts.length != 3 || !parts[1].equals(Integer.toString(PBKDF2_ITERATIONS))) {
                return false;
            }
            try {
                byte[] expected = Base64.getDecoder().decode(parts[2]);
                PBEKeySpec spec = new PBEKeySpec(password.toCharArray(),
                        Base64.getDecoder().decode(salt), PBKDF2_ITERATIONS, PBKDF2_KEY_BITS);
                try {
                    byte[] actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                            .generateSecret(spec).getEncoded();
                    return MessageDigest.isEqual(expected, actual);
                } finally {
                    spec.clearPassword();
                }
            } catch (IllegalArgumentException | InvalidKeySpecException | NoSuchAlgorithmException exception) {
                AppLogger.getLogger(AuthService.class).log(java.util.logging.Level.WARNING,
                        "A stored password hash could not be verified.", exception);
                return false;
            }
        }
        try {
            byte[] expected = Base64.getDecoder().decode(storedHash);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] actual = digest.digest((salt + password).getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException | NoSuchAlgorithmException exception) {
            AppLogger.getLogger(AuthService.class).log(java.util.logging.Level.WARNING,
                    "A legacy password hash could not be verified.", exception);
            return false;
        }
    }

    private void upgradeLegacyHash(String username, String password) throws IOException {
        SqliteSupport.transaction(database, "upgrade legacy password", connection -> {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT salt, password_hash FROM users WHERE username = ?")) {
                query.setString(1, username);
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next() || row.getString("password_hash").startsWith(PBKDF2_PREFIX)) {
                        return null;
                    }
                    String[] updated = createRow(username, password, Role.STUDENT);
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE users SET salt = ?, password_hash = ? WHERE username = ?")) {
                        update.setString(1, updated[1]);
                        update.setString(2, updated[2]);
                        update.setString(3, username);
                        update.executeUpdate();
                    }
                }
            }
            return null;
        });
    }

    private void checkLockout(String attemptKey) {
        AttemptState state = failedAttempts.get(attemptKey);
        if (state != null && state.lockedUntil > System.currentTimeMillis()) {
            throw lockoutException(state.lockedUntil);
        }
    }

    private void recordFailure(String attemptKey) {
        long now = System.currentTimeMillis();
        failedAttempts.compute(attemptKey, (key, current) -> {
            int failureCount = current == null ? 1 : current.failureCount + 1;
            long lockDuration = current == null ? 0 : current.lockDuration;
            long lockedUntil = current == null ? 0 : current.lockedUntil;
            if (lockedUntil > now) {
                throw lockoutException(lockedUntil);
            }
            if (failureCount >= 5) {
                lockDuration = lockDuration == 0 ? 60 : Math.min(lockDuration * 2, 900);
                lockedUntil = now + lockDuration * 1000;
            }
            return new AttemptState(failureCount, lockedUntil, lockDuration);
        });
    }

    private IllegalArgumentException incorrectCredentials() {
        return new IllegalArgumentException("Username or password is incorrect.");
    }

    private IllegalArgumentException lockoutException(long lockedUntil) {
        long seconds = Math.max(1, (lockedUntil - System.currentTimeMillis() + 999) / 1000);
        return new IllegalArgumentException(
                "Too many failed attempts. Try again in " + seconds + " seconds.");
    }

    private static final class AttemptState {
        private final int failureCount;
        private final long lockedUntil;
        private final long lockDuration;

        private AttemptState(int failureCount, long lockedUntil, long lockDuration) {
            this.failureCount = failureCount;
            this.lockedUntil = lockedUntil;
            this.lockDuration = lockDuration;
        }
    }

    private static final class LoginResult {
        private final User user;
        private final boolean legacy;

        private LoginResult(User user, boolean legacy) {
            this.user = user;
            this.legacy = legacy;
        }
    }
}
