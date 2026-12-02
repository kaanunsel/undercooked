package undercooked.concurrency;

/** This semaphore gives one permit to waiting threads in arrival order. */
public class BinarySemaphore {
    private final CountingSemaphore permit;

    public BinarySemaphore(boolean initValue) {
        permit = new CountingSemaphore(initValue ? 1 : 0, 1);
    }

    public void P() {
        permit.P();
    }

    public void PInterruptible() throws InterruptedException {
        permit.PInterruptible();
    }

    public boolean tryP() {
        return permit.tryP();
    }

    public void V() {
        permit.V();
    }

    public boolean isAvailable() {
        return permit.availablePermits() != 0;
    }
}
