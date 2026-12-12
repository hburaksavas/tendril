package dev.tendril.recorder;

/** Settings handed over by the IDE through the agent arguments. */
final class Config {

    /** Bodies longer than this are cut. */
    static final int MAX_BODY = 64 * 1024;

    private Config() {
    }

    static String port() {
        return System.getProperty("tendril.recorder.port", "");
    }

    static String token() {
        return System.getProperty("tendril.recorder.token", "");
    }

    static String project() {
        return System.getProperty("tendril.recorder.project", "");
    }

    /** This run of the application: tells the IDE apart two applications of one project running at once. */
    private static final String INSTANCE = java.util.UUID.randomUUID().toString();

    static String instance() {
        return INSTANCE;
    }

    private static volatile int controlPort;
    private static volatile String name;

    /** Set once the control server listens: every event then says where the IDE reaches this application. */
    static synchronized void control(int port, String applicationName) {
        controlPort = port;
        name = applicationName;
    }

    /** Forgets the control server on [port], unless another one has taken over (a context restarted in place). */
    static synchronized void forgetControl(int port) {
        if (controlPort == port) {
            control(0, null);
        }
    }

    static int controlPort() {
        return controlPort;
    }

    static String name() {
        return name;
    }

    static boolean enabled() {
        return !port().isEmpty();
    }
}
