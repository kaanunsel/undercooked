package undercooked.game;

import java.util.List;
import undercooked.concurrency.LamportClock;
import undercooked.net.ClientConnection;

/**
 * This worker reads updates from a bounded queue and sends them to the players. It releases
 * room access before writing to sockets.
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
                Room.Broadcast broadcast = room.getBroadcastQueue().fetchInterruptible();
                String jsonLine = broadcast.message().put("seq", clock.tick()).toString();
                List<ClientConnection> connections = room.snapshotConnections();
                ClientConnection recipient = broadcast.recipient();
                if (recipient != null) {
                    if (connections.contains(recipient)) {
                        recipient.sendRoomSync(jsonLine, broadcast.generation());
                    }
                    continue;
                }
                for (ClientConnection conn : connections) {
                    if (conn.getCurrentRoom() == room && conn.receivesRoomUpdates()) {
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
