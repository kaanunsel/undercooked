package undercooked.net;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import undercooked.game.Room;

/**
 * This class wraps a client socket. It writes each complete message in a single call so a reply
 * and a room update cannot interleave within a line.
 */
public class ClientConnection {

    private final String playerId;
    private final Socket socket;
    private final BufferedReader reader;
    private final BufferedWriter writer;

    private volatile String playerName;
    private volatile Room currentRoom;
    private volatile boolean open = true;
    private volatile int pingMs = -1;
    private volatile boolean roomUpdatesPaused;
    private int roomSyncGeneration;

    public ClientConnection(String playerId, Socket socket) throws IOException {
        this.playerId = playerId;
        this.playerName = "Chef-" + playerId;
        this.socket = socket;
        this.socket.setTcpNoDelay(true);
        this.socket.setKeepAlive(true);
        this.reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.writer = new BufferedWriter(
                new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    public String readLine() throws IOException {
        return reader.readLine();
    }

    public boolean sendLine(String jsonLine) {
        synchronized (writer) {
            return writeLine(jsonLine);
        }
    }

    private boolean writeLine(String jsonLine) {
        if (!open) {
            return false;
        }
        try {
            writer.write(jsonLine + "\n");
            writer.flush();
            return true;
        } catch (IOException e) {
            close();
            return false;
        }
    }

    public void sendError(String code, String message) {
        String payload = new MiniJson.Obj()
                .put("type", "ERROR")
                .put("code", code)
                .put("message", message)
                .toString();
        sendLine(payload);
    }

    public void close() {
        if (!open) {
            return;
        }
        open = false;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    public String getPlayerId() {
        return playerId;
    }

    public String getPlayerName() {
        return playerName;
    }

    public void setPlayerName(String playerName) {
        this.playerName = playerName;
    }

    public Room getCurrentRoom() {
        return currentRoom;
    }

    public void setCurrentRoom(Room currentRoom) {
        this.currentRoom = currentRoom;
    }

    public int getPingMs() {
        return pingMs;
    }

    public void setPingMs(int pingMs) {
        this.pingMs = pingMs;
    }

    public synchronized int pauseRoomUpdates() {
        roomUpdatesPaused = true;
        pingMs = -1;
        return ++roomSyncGeneration;
    }

    public boolean receivesRoomUpdates() {
        return !roomUpdatesPaused;
    }

    public synchronized void enableRoomUpdates() {
        roomSyncGeneration++;
        roomUpdatesPaused = false;
    }

    public void sendRoomSync(String jsonLine, int generation) {
        synchronized (writer) {
            synchronized (this) {
                if (generation != roomSyncGeneration) {
                    return;
                }
                roomUpdatesPaused = false;
            }
            writeLine(jsonLine);
        }
    }

    public boolean isOpen() {
        return open && !socket.isClosed();
    }

    public String getRemoteAddress() {
        return socket.getRemoteSocketAddress() != null
                ? socket.getRemoteSocketAddress().toString()
                : "unknown";
    }
}
