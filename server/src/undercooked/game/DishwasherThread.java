package undercooked.game;

/**
 * The dishwasher waits for a dirty plate, washes it for four seconds, and returns it to the
 * dispenser.
 */
public class DishwasherThread extends Thread {

    public static final long WASH_DURATION_MS = 4000L;

    private final Room room;

    public DishwasherThread(Room room) {
        super("Dishwasher-" + room.getRoomCode());
        this.room = room;
    }

    @Override
    public void run() {
        while (!room.getStateMonitor().isClosed()) {
            try {
                if (!room.getStateMonitor().waitUntilPlaying()) {
                    break;
                }
                while (room.getStateMonitor().isPlaying()) {
                    room.getPlatePool().washOnePlateBlocking(WASH_DURATION_MS);
                    if (room.getStateMonitor().isPlaying()) {
                        room.emitEvent("PLATE_RETURNED", null, "Clean plate ready", 0);
                    }
                }
            } catch (InterruptedException e) {
                if (room.getStateMonitor().isClosed()) {
                    break;
                }
                // Wait for the next shift to start.
            }
        }
    }
}
