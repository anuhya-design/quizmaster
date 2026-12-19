package quizmaster.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

public final class AppLogger {
    private static final Logger LOGGER = Logger.getLogger("quizmaster");

    static {
        configure();
    }

    private AppLogger() {
    }

    public static Logger getLogger(Class<?> type) {
        Logger logger = Logger.getLogger("quizmaster." + type.getName());
        logger.setUseParentHandlers(true);
        return logger;
    }

    private static void configure() {
        try {
            Path logsDirectory = AppPaths.getLogsDirectory();
            Files.createDirectories(logsDirectory);
            FileHandler handler = new FileHandler(
                    logsDirectory.resolve("quizmaster.log").toString(), 1024 * 1024, 3, true);
            handler.setFormatter(new SimpleFormatter());
            LOGGER.setUseParentHandlers(false);
            LOGGER.setLevel(Level.INFO);
            LOGGER.addHandler(handler);
        } catch (IOException exception) {
            LOGGER.log(Level.WARNING, "Could not configure the quizmaster log file.", exception);
        }
    }
}
