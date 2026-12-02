package undercooked.concurrency;

/** These wrappers preserve the interrupt flag when a wait or sleep is interrupted. */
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
