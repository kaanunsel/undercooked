package undercooked.game;

/**
 * This monitor tracks the room state. Workers wait in a loop and check the state again after
 * each wake-up.
 */
public class RoomStateMonitor {

    public enum State {
        WAITING,
        PLAYING,
        FINISHED,
        CLOSED
    }

    private State state = State.WAITING;

    public synchronized State getState() {
        return state;
    }

    /**
     * A worker waits here until the shift starts or the room closes. The method returns true
     * when the shift starts.
     */
    public synchronized boolean waitUntilPlaying() throws InterruptedException {
        while (state == State.WAITING || state == State.FINISHED) {
            wait();
        }
        return state == State.PLAYING;
    }

    public synchronized boolean isPlaying() {
        return state == State.PLAYING;
    }

    public synchronized boolean isClosed() {
        return state == State.CLOSED;
    }

    public synchronized void transitionTo(State next) {
        if (state == State.CLOSED) {
            return;
        }
        ConcurrencyLogger.log("ROOM_MONITOR", "State transition " + state + " -> " + next + " (notifyAll)");
        this.state = next;
        notifyAll();
    }
}
