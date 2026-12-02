package undercooked.concurrency;

/** This class uses a synchronized method to simulate the hardware test-and-set instruction. */
public class TestAndSet {

    private int myValue = 0; // 0 = unlocked, 1 = locked

    public synchronized int testAndSet(int newValue) {
        int oldValue = myValue;
        myValue = newValue;
        return oldValue;
    }
}
