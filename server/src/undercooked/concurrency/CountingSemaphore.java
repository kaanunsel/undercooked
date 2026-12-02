package undercooked.concurrency;

/** This semaphore hands out permits in arrival order under a Java monitor. */
public class CountingSemaphore {
    private final FairWaitQueue waiters = new FairWaitQueue();
    private final int capacity;
    private int value;
    private boolean retired;

    public CountingSemaphore(int initValue) {
        this(initValue, Integer.MAX_VALUE);
    }

    CountingSemaphore(int initValue, int capacity) {
        if (initValue < 0 || initValue > capacity) {
            throw new IllegalArgumentException("Initial permits out of range: " + initValue);
        }
        this.value = initValue;
        this.capacity = capacity;
    }

    public synchronized void P() {
        waiters.awaitUninterruptibly(this, () -> retired || value > 0);
        if (retired) {
            throw new IllegalStateException("Semaphore retired");
        }
        value--;
    }

    public synchronized void PInterruptible() throws InterruptedException {
        waiters.await(this, () -> retired || value > 0);
        if (retired) {
            throw new InterruptedException("Semaphore retired");
        }
        value--;
    }

    public synchronized boolean tryP() {
        if (retired || value == 0 || !waiters.isEmpty()) {
            return false;
        }
        value--;
        return true;
    }

    public synchronized void V() {
        if (retired) {
            return;
        }
        if (value < capacity) {
            value++;
        } else if (capacity != 1) {
            throw new IllegalStateException("Semaphore permits overflow");
        }
        notifyAll();
    }

    /** Cancels waits on an old shift's semaphore. Permits cannot cross shifts. */
    public synchronized void retire() {
        retired = true;
        value = 0;
        notifyAll();
    }

    public synchronized int availablePermits() {
        return value;
    }
}
