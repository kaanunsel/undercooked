package undercooked.concurrency;

/** This logical clock supplies increasing sequence numbers for room messages. */
public class LamportClock {

    private long time = 0;

    public synchronized long tick() {
        time++;
        return time;
    }

    public synchronized long update(long receivedTimestamp) {
        time = Math.max(time, receivedTimestamp) + 1;
        return time;
    }

    public synchronized long getTime() {
        return time;
    }
}
