package nanometer;

import org.jspecify.annotations.Nullable;

import java.lang.instrument.Instrumentation;

/**
 * Entry point of {@code -javaagent:nanometer-api-<version>-all.jar=com.example}. Starts what
 * {@link Nanometer#install} and {@link Nanometer#startVisualizer} start, so that an application
 * needs no code of its own.
 *
 * <p>The JAR used to name {@code NanometerAgent} here, which only instruments: spans went into a
 * buffer that nothing drained, and there was no store and no dashboard to see them in.
 *
 * <p>Arguments, comma separated: the package to instrument, alone or as {@code package=}; then
 * optionally {@code port=} (9090) and {@code dashboard=false}.
 */
public final class AgentLauncher {

    private static final int DEFAULT_PORT = 9090;

    private AgentLauncher() {
    }

    public static void premain(@Nullable String agentArgs, Instrumentation inst) {
        launch(agentArgs, inst);
    }

    public static void agentmain(@Nullable String agentArgs, Instrumentation inst) {
        launch(agentArgs, inst);
    }

    /** Reports a failure instead of throwing it: an exception out of premain stops the host's JVM. */
    private static void launch(@Nullable String agentArgs, Instrumentation inst) {
        try {
            Arguments arguments = new Arguments(agentArgs);
            Nanometer.install(arguments.packagePrefix, inst);
            if (arguments.dashboard) {
                Nanometer.startVisualizer(arguments.port);
            }
        } catch (RuntimeException | LinkageError e) {
            System.err.println("[Nanometer] Not started; the application runs without it. " + e.getMessage());
        }
    }

    static final class Arguments {
        final String packagePrefix;
        final int port;
        final boolean dashboard;

        Arguments(@Nullable String text) {
            String prefix = "";
            int parsedPort = DEFAULT_PORT;
            boolean showDashboard = true;
            for (String argument : (text == null ? "" : text).split(",")) {
                int eq = argument.indexOf('=');
                String key = eq < 0 ? "package" : argument.substring(0, eq).trim();
                String value = argument.substring(eq + 1).trim();
                switch (key) {
                    case "package" -> {
                        if (!prefix.isEmpty()) {
                            throw new IllegalArgumentException("Two packages given, \"" + prefix + "\" and \""
                                    + value + "\"; name one that contains both");
                        }
                        prefix = value;
                    }
                    case "port" -> parsedPort = parsePort(value);
                    case "dashboard" -> showDashboard = !"false".equals(value);
                    default -> throw new IllegalArgumentException(
                            "Unknown argument \"" + key + "\"; known: package, port, dashboard");
                }
            }
            if (prefix.isEmpty()) {
                throw new IllegalArgumentException("Name the package to instrument, for example "
                        + "-javaagent:nanometer.jar=com.example.order");
            }
            this.packagePrefix = prefix;
            this.port = parsedPort;
            this.dashboard = showDashboard;
        }

        private static int parsePort(String value) {
            try {
                int port = Integer.parseInt(value);
                if (port >= 0 && port <= 65_535) {
                    return port;
                }
            } catch (NumberFormatException ignored) {
                // Reported below, like a number out of range.
            }
            throw new IllegalArgumentException("port must be a number from 0 to 65535, got \"" + value + "\"");
        }
    }
}
