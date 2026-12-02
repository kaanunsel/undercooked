package undercooked.net;

import java.io.IOException;
import java.util.Map;
import undercooked.game.Player;
import undercooked.game.Room;

/**
 * Each connection gets one handler thread. It reads one command at a time and sends room
 * commands to the current room.
 */
public class ClientHandlerThread extends Thread {

    private final ClientConnection conn;
    private final UndercookedServer server;

    public ClientHandlerThread(ClientConnection conn, UndercookedServer server) {
        super("ClientHandler-" + conn.getPlayerId());
        this.conn = conn;
        this.server = server;
    }

    @Override
    public void run() {
        try {
            conn.sendLine(new MiniJson.Obj()
                    .put("type", "WELCOME")
                    .put("playerId", conn.getPlayerId())
                    .put("serverVersion", "1.0-cmpe436")
                    .toString());

            String line;
            while (conn.isOpen() && (line = conn.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                handleMessage(line);
            }
        } catch (IOException ignored) {
            // The connection ended. The cleanup below removes the player.
        } finally {
            conn.close();
            server.getRoomRegistry().leaveRoom(conn, true);
            server.onClientDisconnected(conn);
        }
    }

    private void handleMessage(String rawJson) {
        Map<String, Object> msg;
        try {
            msg = MiniJson.parseObject(rawJson);
        } catch (Exception e) {
            conn.sendError("BAD_JSON", "Malformed JSON line: " + e.getMessage());
            return;
        }

        String type = MiniJson.getString(msg, "type", "");
        switch (type) {
            case "HELLO" -> {
                String name = MiniJson.getString(msg, "name", "").trim();
                if (!name.isEmpty()) {
                    if (name.length() > 16) {
                        name = name.substring(0, 16);
                    }
                    conn.setPlayerName(name);
                }
                conn.sendLine(new MiniJson.Obj()
                        .put("type", "WELCOME")
                        .put("playerId", conn.getPlayerId())
                        .put("name", conn.getPlayerName())
                        .put("serverVersion", "1.0-cmpe436")
                        .toString());
            }
            case "LIST_ROOMS" -> conn.sendLine(server.getRoomRegistry().listRoomsJson());
            case "CREATE_ROOM" -> {
                if (conn.getCurrentRoom() != null) {
                    server.getRoomRegistry().leaveRoom(conn, false);
                }
                int duration = MiniJson.getInt(msg, "durationSec", 180);
                server.getRoomRegistry().createRoom(conn, duration);
            }
            case "JOIN_ROOM" -> {
                if (conn.getCurrentRoom() != null) {
                    server.getRoomRegistry().leaveRoom(conn, false);
                }
                String code = MiniJson.getString(msg, "roomCode", "");
                Room joined = server.getRoomRegistry().joinRoom(code, conn);
                if (joined == null) {
                    conn.sendError("JOIN_FAILED", "Room '" + code + "' not found, full, or already playing");
                }
            }
            case "SET_READY" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    room.setPlayerReady(conn, MiniJson.getBool(msg, "ready", true));
                }
            }
            case "START_GAME" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    String err = room.startGame(conn);
                    if (err != null) {
                        conn.sendError("START_FAILED", err);
                    }
                }
            }
            case "RETURN_LOBBY" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    String err = room.returnToLobby(conn);
                    if (err != null) {
                        conn.sendError("LOBBY_FAILED", err);
                    }
                }
            }
            case "MOVE" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    double dx = MiniJson.getDouble(msg, "dx", 0.0);
                    double dy = MiniJson.getDouble(msg, "dy", 0.0);
                    double facingDeg = MiniJson.getDouble(msg, "facingDeg",
                            Player.cardinalAngle(MiniJson.getString(msg, "facing", "")));
                    room.handleMove(conn, dx, dy, facingDeg);
                }
            }
            case "INTERACT" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    room.handleInteract(conn);
                }
            }
            case "CHOP" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    room.handleChop(conn, MiniJson.getBool(msg, "active", false));
                }
            }
            case "LEAVE_ROOM" -> {
                server.getRoomRegistry().leaveRoom(conn, false);
                conn.sendLine(new MiniJson.Obj().put("type", "LEFT_ROOM").toString());
            }
            case "SUSPEND_ROOM" -> {
                Room room = conn.getCurrentRoom();
                if (room != null) {
                    room.suspendPlayer(conn);
                }
            }
            case "RESUME_ROOM" -> {
                String code = MiniJson.getString(msg, "roomCode", "");
                String token = MiniJson.getString(msg, "token", "");
                String error = server.getRoomRegistry().resumeRoom(code, token, conn);
                if ("RESUME_FAILED".equals(error)) {
                    conn.sendError(error, "Your room session has expired.");
                } else if ("SYNC_BUSY".equals(error)) {
                    conn.sendError(error, "Room sync is busy. Retrying…");
                }
            }
            case "PING" -> {
                int rttMs = MiniJson.getInt(msg, "rttMs", -1);
                if (rttMs >= 0 && rttMs <= 10_000) {
                    conn.setPingMs(rttMs);
                }
                conn.sendLine(new MiniJson.Obj()
                        .put("type", "PONG")
                        .put("t", System.currentTimeMillis())
                        .put("id", MiniJson.getInt(msg, "id", 0))
                        .toString());
            }
            default -> conn.sendError("UNKNOWN_TYPE", "Unsupported message type: " + type);
        }
    }
}
