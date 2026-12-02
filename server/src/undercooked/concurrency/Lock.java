package undercooked.concurrency;

/** A lock gives one thread at a time access to a critical section. */
public interface Lock {
    /** This method waits until the given thread slot can enter the critical section. */
    void requestCS(int pid);

    /** This method releases the lock held by the given thread slot. */
    void releaseCS(int pid);
}
