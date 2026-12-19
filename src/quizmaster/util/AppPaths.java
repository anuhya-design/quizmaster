package quizmaster.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

public final class AppPaths {
    public static final String DATA_DIR_PROPERTY = "quizmaster.dataDir";
    public static final String LEGACY_DATA_DIR_PROPERTY = "quizmaster.legacyDataDir";

    private AppPaths() {
    }

    public static Path getDataDirectory() {
        String override = System.getProperty(DATA_DIR_PROPERTY);
        if (override != null && !override.trim().isEmpty()) {
            return Paths.get(override.trim()).toAbsolutePath().normalize();
        }
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.trim().isEmpty()) {
            return Paths.get(appData, "QuizMaster").toAbsolutePath().normalize();
        }
        return Paths.get(System.getProperty("user.home"), ".quizmaster")
                .toAbsolutePath().normalize();
    }

    public static Path getDatabaseFile() {
        return getDataDirectory().resolve("quizmaster.sqlite");
    }

    public static Path getLogsDirectory() {
        return getDataDirectory().resolve("logs");
    }

    public static Path getBackupsDirectory() {
        return getDataDirectory().resolve("backups");
    }

    public static void prepareDataDirectory() throws IOException {
        Path dataDirectory = getDataDirectory();
        Files.createDirectories(dataDirectory);
        Path target = dataDirectory.resolve("quizmaster.sqlite");
        if (Files.exists(target)) {
            return;
        }
        String legacyDirectory = System.getProperty(LEGACY_DATA_DIR_PROPERTY);
        Path legacy = (legacyDirectory == null || legacyDirectory.trim().isEmpty()
                ? Paths.get("data")
                : Paths.get(legacyDirectory.trim()))
                .resolve("quizmaster.sqlite").toAbsolutePath().normalize();
        if (Files.exists(legacy)) {
            Files.copy(legacy, target, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    public static void setDataDirectory(String directory) {
        if (directory == null || directory.trim().isEmpty()) {
            throw new IllegalArgumentException("Data directory is required.");
        }
        System.setProperty(DATA_DIR_PROPERTY, directory.trim());
    }
}
