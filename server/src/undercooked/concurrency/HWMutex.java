package undercooked.concurrency;

/** Test-and-set mutex with FIFO monitor admission for the course demonstration. */
public class HWMutex implements Lock {
    private final TestAndSet lockFlag = new TestAndSet();
    private final FairWaitQueue waiters = new FairWaitQueue();

    @Override
    public synchronized void requestCS(int pid) {
        waiters.awaitUninterruptibly(this, () -> lockFlag.testAndSet(1) == 0);
    }

    @Override
    public synchronized void releaseCS(int pid) {
        lockFlag.testAndSet(0);
        notifyAll();
    }
}
