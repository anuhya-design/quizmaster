package quizmaster;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import quizmaster.controller.AppController;
import quizmaster.util.Theme;
import quizmaster.util.AppLogger;
import quizmaster.util.AppPaths;

public final class QuizMasterApp {
    private QuizMasterApp() {
    }

    public static void main(String[] args) {
        applyDataDirectoryArgument(args);
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception exception) {
                AppLogger.getLogger(QuizMasterApp.class).log(java.util.logging.Level.WARNING,
                        "Could not apply system look and feel.", exception);
            }
            Theme.configureDefaults();
            new AppController().start();
        });
    }

    private static void applyDataDirectoryArgument(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--data-dir".equals(args[i]) && i + 1 < args.length) {
                AppPaths.setDataDirectory(args[i + 1]);
                return;
            }
            if (args[i].startsWith("--data-dir=")) {
                AppPaths.setDataDirectory(args[i].substring("--data-dir=".length()));
                return;
            }
        }
    }
}
