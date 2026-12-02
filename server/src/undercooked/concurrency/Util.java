package undercooked.concurrency;

/** Utility sleep and wait wrappers for the course primitives. */
public final class Util {
    private Util() {
    }

    public static void mySleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void myWait(Object obj) throws InterruptedException {
        obj.wait();
    }
}
