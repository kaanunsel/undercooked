package undercooked.game;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import undercooked.concurrency.BinarySemaphore;
import undercooked.net.ClientConnection;
import undercooked.net.MiniJson;

/**
 * The registry tracks rooms by code. Its semaphore protects the directory. The server releases
 * it before taking room access.
 */
public class RoomRegistry {

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final BinarySemaphore registryMutex = new BinarySemaphore(true);
    private final Map<String, Room> rooms = new LinkedHashMap<>();
    private final Random random = new Random();

    public Room createRoom(ClientConnection creator, int durationSec) {
        Room room;
        registryMutex.P();
        try {
            String code = generateUniqueCodeUnlocked();
            room = new Room(code, durationSec);
            rooms.put(code, room);
        } finally {
            registryMutex.V();
        }

        // Release the directory lock before adding the player to the room.
        sendSession(creator, room, room.addPlayer(creator));
        return room;
    }

    public Room joinRoom(String roomCode, ClientConnection client) {
        if (roomCode == null) {
            return null;
        }
        String normalized = roomCode.trim().toUpperCase();
        Room room;
        registryMutex.P();
        try {
            room = rooms.get(normalized);
        } finally {
            registryMutex.V();
        }
        if (room == null) {
            return null;
        }
        Player joined = room.addPlayer(client);
        if (joined == null) {
            return null;
        }
        sendSession(client, room, joined);
        return room;
    }

    private void sendSession(ClientConnection conn, Room room, Player player) {
        if (player != null) {
            conn.sendLine(new MiniJson.Obj()
                    .put("type", "ROOM_SESSION")
                    .put("roomCode", room.getRoomCode())
                    .put("playerId", player.getPlayerId())
                    .put("token", player.getResumeToken())
                    .toString());
        }
    }

    public String resumeRoom(String roomCode, String token, ClientConnection client) {
        Room room;
        registryMutex.P();
        try {
            room = rooms.get(roomCode);
        } finally {
            registryMutex.V();
        }
        return room == null ? "RESUME_FAILED" : room.resumePlayer(client, token);
    }

    public void leaveRoom(ClientConnection client, boolean reserveSeat) {
        Room room = client.getCurrentRoom();
        if (room != null) {
            room.detachPlayer(client, reserveSeat);
        }
    }

    public void reapExpiredRooms(long nowMs) {
        for (Room room : snapshotRooms()) {
            if (!room.closeIfExpired(nowMs)) {
                continue;
            }
            boolean removed;
            registryMutex.P();
            try {
                removed = rooms.remove(room.getRoomCode(), room);
            } finally {
                registryMutex.V();
            }
            if (removed) {
                room.shutdown();
            }
        }
    }

    private List<Room> snapshotRooms() {
        registryMutex.P();
        try {
            return new ArrayList<>(rooms.values());
        } finally {
            registryMutex.V();
        }
    }

    public String listRoomsJson() {
        List<Room> snapshot = snapshotRooms();
        MiniJson.Arr arr = new MiniJson.Arr();
        for (Room r : snapshot) {
            String summary = r.toJoinableSummaryJson();
            if (summary != null) {
                arr.addRaw(summary);
            }
        }
        return new MiniJson.Obj()
                .put("type", "ROOM_LIST")
                .putRaw("rooms", arr.toString())
                .toString();
    }

    public void shutdownAll() {
        List<Room> snapshot;
        registryMutex.P();
        try {
            snapshot = new ArrayList<>(rooms.values());
            rooms.clear();
        } finally {
            registryMutex.V();
        }
        for (Room r : snapshot) {
            r.shutdown();
        }
    }

    private String generateUniqueCodeUnlocked() {
        for (int attempt = 0; attempt < 100; attempt++) {
            StringBuilder sb = new StringBuilder(4);
            for (int i = 0; i < 4; i++) {
                sb.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
            }
            String code = sb.toString();
            if (!rooms.containsKey(code)) {
                return code;
            }
        }
        return "R" + (System.nanoTime() % 9999);
    }
}
