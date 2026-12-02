package undercooked.game;

/**
 * The --log-concurrency flag enables logs for lock requests, semaphore waits, and changes to
 * shared state.
 */
public final class ConcurrencyLogger {

    private static volatile boolean enabled = false;

    private ConcurrencyLogger() {
    }

    public static void setEnabled(boolean flag) {
        enabled = flag;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void log(String tag, String message) {
        if (enabled) {
            System.out.println("[" + tag + "] [" + Thread.currentThread().getName() + "] " + message);
        }
    }
}
