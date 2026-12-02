package undercooked.concurrency;

/** This monitor admits requests in arrival order. Consecutive readers can share access. */
public class ReadersWritersLock {
    private final FairWaitQueue waiters = new FairWaitQueue();
    private int activeReaders;
    private boolean activeWriter;

    public synchronized void startRead() {
        waiters.awaitUninterruptibly(this, () -> !activeWriter);
        activeReaders++;
    }

    public synchronized void startReadInterruptibly() throws InterruptedException {
        waiters.await(this, () -> !activeWriter);
        activeReaders++;
    }

    public synchronized void endRead() {
        if (activeReaders <= 0) {
            throw new IllegalStateException("endRead() called with no active readers");
        }
        activeReaders--;
        if (activeReaders == 0) {
            notifyAll();
        }
    }

    public synchronized void startWrite() {
        waiters.awaitUninterruptibly(this, () -> !activeWriter && activeReaders == 0);
        activeWriter = true;
    }

    public synchronized void endWrite() {
        if (!activeWriter) {
            throw new IllegalStateException("endWrite() called with no active writer");
        }
        activeWriter = false;
        notifyAll();
    }

    public synchronized int getActiveReaders() {
        return activeReaders;
    }

    public synchronized boolean isWriteLocked() {
        return activeWriter;
    }
}
