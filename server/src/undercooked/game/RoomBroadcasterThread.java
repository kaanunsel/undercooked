package undercooked.game;

import java.util.List;
import undercooked.concurrency.LamportClock;
import undercooked.net.ClientConnection;
import undercooked.net.MiniJson;

/**
 * Explicit Consumer worker thread draining the room's BoundedBuffer<MiniJson.Obj> BroadcastQueue
 * (Scenario C7) so slow TCP writes never stall kitchen simulation or station locks.
 */
public class RoomBroadcasterThread extends Thread {

    private final Room room;
    private final LamportClock clock = new LamportClock();

    public RoomBroadcasterThread(Room room) {
        super("Broadcaster-" + room.getRoomCode());
        this.room = room;
    }

    @Override
    public void run() {
        while (!room.getStateMonitor().isClosed()) {
            try {
                MiniJson.Obj message = room.getBroadcastQueue().fetchInterruptible();
                String jsonLine = message.put("seq", clock.tick()).toString();
                List<ClientConnection> connections = room.snapshotConnections();
                for (ClientConnection conn : connections) {
                    if (conn.isOpen()) {
                        conn.sendLine(jsonLine);
                    }
                }
            } catch (InterruptedException e) {
                if (room.getStateMonitor().isClosed()) {
                    break;
                }
            }
        }
    }
}
