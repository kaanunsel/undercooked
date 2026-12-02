package undercooked.game;

import java.util.ArrayList;
import java.util.List;
import undercooked.concurrency.BoundedBuffer;
import undercooked.concurrency.ReadersWritersLock;
import undercooked.concurrency.ResourceLocker;
import undercooked.net.ClientConnection;
import undercooked.net.MiniJson;

/**
 * The room owns the kitchen state and its worker threads. A room lock protects membership and
 * snapshots. Player and station locks protect individual changes during gameplay.
 */
public class Room {

    public static final int MAX_PLAYERS = 4;
    public static final int TICK_THREAD_SLOT = 4;
    public static final int DISHWASHER_THREAD_SLOT = 5;
    public static final int MAX_THREAD_SLOTS = 6; // Players use slots zero to three. The tick and dishwasher use slots four and five.

    private final String roomCode;
    private final RoomStateMonitor stateMonitor = new RoomStateMonitor();
    private final ReadersWritersLock rwLock = new ReadersWritersLock();

    private final KitchenMap map = new KitchenMap(MAX_THREAD_SLOTS);
    private final OrderBoard orderBoard = new OrderBoard();
    private final PlatePool platePool = new PlatePool();
    public record Broadcast(MiniJson.Obj message, ClientConnection recipient, int generation) {}

    private final BoundedBuffer<Broadcast> broadcastQueue = new BoundedBuffer<>(64);

    private final Player[] seats = new Player[MAX_PLAYERS];
    private String hostPlayerId;
    private int durationSec;
    private long shiftEndMs;
    private long emptyLobbyDeadlineMs;
    private String finishedResult;

    private final GameTickThread tickThread;
    private final OrderGeneratorThread orderGeneratorThread;
    private final DishwasherThread dishwasherThread;
    private final RoomBroadcasterThread broadcasterThread;

    public Room(String roomCode, int durationSec) {
        this.roomCode = roomCode;
        this.durationSec = (durationSec == 90 || durationSec == 180) ? durationSec : 180;
        this.emptyLobbyDeadlineMs = System.currentTimeMillis() + lobbyReservationMs();

        this.tickThread = new GameTickThread(this);
        this.orderGeneratorThread = new OrderGeneratorThread(this);
        this.dishwasherThread = new DishwasherThread(this);
        this.broadcasterThread = new RoomBroadcasterThread(this);

        this.tickThread.start();
        this.orderGeneratorThread.start();
        this.dishwasherThread.start();
        this.broadcasterThread.start();
    }

    public Player addPlayer(ClientConnection conn) {
        Player joined = null;
        rwLock.startWrite();
        try {
            if (stateMonitor.getState() != RoomStateMonitor.State.WAITING) {
                return null;
            }
            int freeSlot = -1;
            for (int i = 0; i < MAX_PLAYERS; i++) {
                if (seats[i] == null) {
                    freeSlot = i;
                    break;
                }
            }
            if (freeSlot == -1) {
                return null;
            }
            boolean hasOnlinePlayer = findOnlinePlayerUnlocked() != null;
            Player p = new Player(conn.getPlayerId(), freeSlot, conn.getPlayerName(), conn, MAX_THREAD_SLOTS);
            double[] spawn = map.getSpawn(freeSlot);
            p.setPosition(spawn[0], spawn[1]);
            seats[freeSlot] = p;
            if (hostPlayerId == null || !hasOnlinePlayer) {
                hostPlayerId = p.getPlayerId();
            }
            conn.setCurrentRoom(this);
            conn.enableRoomUpdates();
            joined = p;
        } finally {
            rwLock.endWrite();
        }

        if (joined != null) {
            broadcastLobbyState();
        }
        return joined;
    }

    public void detachPlayer(ClientConnection conn, boolean reserveSeat) {
        boolean updateLobby;
        rwLock.startWrite();
        try {
            Player player = findPlayerUnlocked(conn);
            if (player == null) {
                return;
            }
            long nowMs = System.currentTimeMillis();
            clearControlsUnlocked(player);
            conn.setCurrentRoom(null);
            player.setConnection(null, nowMs);
            if (!reserveSeat) {
                releaseSeatUnlocked(player);
            }
            Player onlinePlayer = findOnlinePlayerUnlocked();
            if (onlinePlayer == null) {
                emptyLobbyDeadlineMs = nowMs + lobbyReservationMs();
            } else if (player.getPlayerId().equals(hostPlayerId)) {
                hostPlayerId = onlinePlayer.getPlayerId();
            }
            updateLobby = stateMonitor.getState() == RoomStateMonitor.State.WAITING;
        } finally {
            rwLock.endWrite();
        }
        if (updateLobby) {
            broadcastLobbyState();
        }
    }

    public void suspendPlayer(ClientConnection conn) {
        rwLock.startWrite();
        try {
            Player player = findPlayerUnlocked(conn);
            if (player != null) {
                conn.pauseRoomUpdates();
                clearControlsUnlocked(player);
            }
        } finally {
            rwLock.endWrite();
        }
    }

    public String resumePlayer(ClientConnection conn, String token) {
        ClientConnection oldConnection;
        boolean updateLobby;
        rwLock.startWrite();
        try {
            long nowMs = System.currentTimeMillis();
            RoomStateMonitor.State state = stateMonitor.getState();
            if (state == RoomStateMonitor.State.CLOSED
                    || (conn.getCurrentRoom() != null && conn.getCurrentRoom() != this)) {
                return "RESUME_FAILED";
            }

            Player player = null;
            for (Player seat : seats) {
                if (seat != null && seat.getResumeToken().equals(token)) {
                    player = seat;
                    break;
                }
            }
            oldConnection = player == null ? null : player.getConnection();
            if (player == null || (conn.getCurrentRoom() == this && oldConnection != conn)
                    || (state == RoomStateMonitor.State.WAITING && player.reservationExpired(nowMs, lobbyReservationMs()))
                    || (state != RoomStateMonitor.State.WAITING && nowMs >= shiftEndMs
                        && findOnlinePlayerUnlocked() == null)) {
                return "RESUME_FAILED";
            }

            // Room write access excludes other producers while we reserve a queue position.
            if (broadcastQueue.size() == broadcastQueue.getCapacity()) {
                return "SYNC_BUSY";
            }

            clearControlsUnlocked(player);
            if (oldConnection != null && oldConnection != conn) {
                oldConnection.pauseRoomUpdates();
                oldConnection.setCurrentRoom(null);
            }
            player.setConnection(conn, nowMs);
            conn.setCurrentRoom(this);
            if (hostPlayerId == null) {
                hostPlayerId = player.getPlayerId();
            }
            int generation = conn.pauseRoomUpdates();
            MiniJson.Obj sync = buildLobbyStateUnlocked("ROOM_SYNC")
                    .put("playerId", player.getPlayerId());
            if (state == RoomStateMonitor.State.PLAYING) {
                sync.put("gridW", KitchenMap.WIDTH)
                        .put("gridH", KitchenMap.HEIGHT)
                        .putRaw("stations", map.stationsStaticJson())
                        .putRaw("snapshot", buildSnapshotUnlocked(nowMs, Math.max(0L, shiftEndMs - nowMs)).toString());
            } else if (state == RoomStateMonitor.State.FINISHED) {
                sync.putRaw("result", finishedResult);
            }
            broadcastQueue.tryDeposit(new Broadcast(sync, conn, generation));
            updateLobby = state == RoomStateMonitor.State.WAITING;
        } finally {
            rwLock.endWrite();
        }
        if (oldConnection != null && oldConnection != conn) {
            oldConnection.close();
        }
        if (updateLobby) {
            broadcastLobbyState();
        }
        return null;
    }

    public boolean closeIfExpired(long nowMs) {
        boolean lobbyChanged = false;
        rwLock.startWrite();
        try {
            RoomStateMonitor.State state = stateMonitor.getState();
            if (state == RoomStateMonitor.State.WAITING) {
                for (Player player : seats) {
                    if (player != null && player.reservationExpired(nowMs, lobbyReservationMs())) {
                        releaseSeatUnlocked(player);
                        lobbyChanged = true;
                    }
                }
            }
            long expiresAt = state == RoomStateMonitor.State.WAITING ? emptyLobbyDeadlineMs : shiftEndMs;
            if ((state == RoomStateMonitor.State.WAITING || state == RoomStateMonitor.State.FINISHED)
                    && nowMs >= expiresAt && findOnlinePlayerUnlocked() == null) {
                stateMonitor.transitionTo(RoomStateMonitor.State.CLOSED);
                return true;
            }
        } finally {
            rwLock.endWrite();
        }
        if (lobbyChanged) {
            broadcastLobbyState();
        }
        return false;
    }

    private long lobbyReservationMs() {
        return durationSec * 1000L;
    }

    // Callers hold exclusive room access, so all player and station actions have drained.
    private void clearControlsUnlocked(Player player) {
        player.clearControls();
        for (Station board : map.getChoppingBoards()) {
            board.releaseChop(player);
        }
    }

    private void releaseSeatUnlocked(Player player) {
        Item held = player.getHeldItem();
        if (held != null && held.isPlate()) {
            platePool.returnCleanPlateImmediate();
        }
        seats[player.getSlot()] = null;
        if (player.getPlayerId().equals(hostPlayerId)) {
            Player host = findOnlinePlayerUnlocked();
            hostPlayerId = host == null ? null : host.getPlayerId();
        }
    }

    private Player findOnlinePlayerUnlocked() {
        for (Player player : seats) {
            if (player != null && player.isOnline()) {
                return player;
            }
        }
        return null;
    }

    public void setPlayerReady(ClientConnection conn, boolean ready) {
        boolean updated = false;
        rwLock.startWrite();
        try {
            Player p = findPlayerUnlocked(conn);
            if (p != null && stateMonitor.getState() == RoomStateMonitor.State.WAITING) {
                p.setReady(ready);
                updated = true;
            }
        } finally {
            rwLock.endWrite();
        }
        if (updated) {
            broadcastLobbyState();
        }
    }

    public String startGame(ClientConnection conn) {
        String error = null;

        rwLock.startWrite();
        try {
            RoomStateMonitor.State st = stateMonitor.getState();
            if (st != RoomStateMonitor.State.WAITING && st != RoomStateMonitor.State.FINISHED) {
                error = "Room is already in progress";
            } else if (!isHostUnlocked(conn)) {
                error = "Only the room host can start the shift";
            } else {
                int count = 0;
                for (Player p : seats) {
                    if (p != null && p.isOnline()) {
                        count++;
                    }
                }
                if (count > 1 && st == RoomStateMonitor.State.WAITING) {
                    for (Player p : seats) {
                        if (p != null && p.isOnline() && !p.isReady()) {
                            error = "All chefs must be Ready before starting";
                            break;
                        }
                    }
                }
                if (error == null) {
                    resetKitchenUnlocked();
                    shiftEndMs = System.currentTimeMillis() + (durationSec * 1000L);
                    enqueueBroadcast(new MiniJson.Obj()
                            .put("type", "GAME_START")
                            .put("roomCode", roomCode)
                            .put("gridW", KitchenMap.WIDTH)
                            .put("gridH", KitchenMap.HEIGHT)
                            .put("durationSec", durationSec)
                            .putRaw("stations", map.stationsStaticJson()));
                    stateMonitor.transitionTo(RoomStateMonitor.State.PLAYING);
                }
            }
        } finally {
            rwLock.endWrite();
        }

        return error;
    }

    public String returnToLobby(ClientConnection conn) {
        String error = null;
        rwLock.startWrite();
        try {
            if (!isHostUnlocked(conn)) {
                error = "Only the host can return to lobby";
            } else if (stateMonitor.getState() == RoomStateMonitor.State.FINISHED) {
                for (Player p : seats) {
                    if (p != null) {
                        p.setReady(false);
                    }
                }
                stateMonitor.transitionTo(RoomStateMonitor.State.WAITING);
            }
        } finally {
            rwLock.endWrite();
        }
        if (error == null) {
            broadcastLobbyState();
        }
        return error;
    }

    private void resetKitchenUnlocked() {
        finishedResult = null;
        map.resetAllStations();
        orderBoard.reset();
        platePool.reset();
        for (int i = 0; i < MAX_PLAYERS; i++) {
            if (seats[i] != null) {
                double[] spawn = map.getSpawn(i);
                seats[i].resetForNewShift(spawn[0], spawn[1]);
            }
        }
    }

    public void handleMove(ClientConnection conn, double dx, double dy, double facingDeg) {
        rwLock.startRead();
        try {
            Player player = findPlayerUnlocked(conn);
            if (player != null && conn.receivesRoomUpdates() && stateMonitor.isPlaying()) {
                ResourceLocker.withLock(player.getSlot(), player, () -> {
                    String previousFacing = player.getFacing();
                    player.setMoveInput(dx, dy, facingDeg);
                    if (!previousFacing.equals(player.getFacing())) {
                        player.reportChopWait(null);
                    }
                });
            }
        } finally {
            rwLock.endRead();
        }
    }

    public void handleChop(ClientConnection conn, boolean active) {
        rwLock.startRead();
        try {
            Player player = findPlayerUnlocked(conn);
            if (player != null && conn.receivesRoomUpdates() && stateMonitor.isPlaying()) {
                int pid = player.getSlot();
                ResourceLocker.withLock(pid, player, () -> {
                    player.setChopping(active);
                    if (!active) {
                        for (Station board : map.getChoppingBoards()) {
                            ResourceLocker.withLock(pid, board, () -> board.releaseChop(player));
                        }
                    }
                });
            }
        } finally {
            rwLock.endRead();
        }
    }

    /** Resolves the target under the player lock before taking any station lock. */
    public void handleInteract(ClientConnection conn) {
        List<MiniJson.Obj> pendingEvents = new ArrayList<>();
        rwLock.startRead();
        try {
            Player player = findPlayerUnlocked(conn);
            if (player == null || !conn.receivesRoomUpdates() || !stateMonitor.isPlaying()) {
                return;
            }
            int pid = player.getSlot();
            ResourceLocker.withLock(pid, player, () -> {
                Station station = map.getFacingStation(player.getX(), player.getY(), player.getFacing());
                if (station == null) {
                    return;
                }
                if (station.hasInteractionLock()) {
                    if (ConcurrencyLogger.isEnabled()) {
                        ConcurrencyLogger.log("BAKERY",
                                "Slot " + pid + " holds Player#" + player.getResourceId()
                                        + " and requests Station#" + station.getResourceId() + " (" + station.getType() + ")");
                    }
                    int blocker = station.getLock().requestCSAndGetBlocker(pid);
                    try {
                        performInteractionLocked(player, station, pendingEvents);
                    } finally {
                        station.getLock().releaseCS(pid);
                    }
                    if (blocker >= 0) {
                        Player peer = blocker < MAX_PLAYERS ? seats[blocker] : null;
                        String holder = peer == null ? "the kitchen tick" : peer.getName();
                        pendingEvents.add(buildConcurrencyEvent("STATION_LOCK_WAIT", player, peer, station,
                                "Bakery lock: " + player.getName() + "'s GRAB waited for " + holder
                                        + ". The station processed each interaction in ticket order."));
                    }
                } else {
                    performInteractionLocked(player, station, pendingEvents);
                }
            });
            for (MiniJson.Obj event : pendingEvents) {
                enqueueBroadcast(event);
            }
        } finally {
            rwLock.endRead();
        }
    }

    private void performInteractionLocked(Player player, Station station, List<MiniJson.Obj> pendingEvents) {
        Item held = player.getHeldItem();
        Station.Type st = station.getType();

        if (station.isCrate()) {
            if (held == null) {
                player.setHeldItem(station.spawnCrateItem());
                pendingEvents.add(buildEventJson("PICKUP", player.getPlayerId(), station.getType().name(), 0));
            } else if (held.isPlate()) {
                Item crateItem = station.spawnCrateItem();
                if (crateItem != null && held.canAddToPlate(crateItem.getType())) {
                    held.addToPlate(crateItem.getType());
                    pendingEvents.add(buildEventJson("PLATED", player.getPlayerId(), crateItem.getType().name(), 0));
                }
            }
            return;
        }

        if (st == Station.Type.PLATE_DISPENSER) {
            if (held == null) {
                if (platePool.tryTakeCleanPlate()) {
                    player.setHeldItem(Item.plate());
                    pendingEvents.add(buildEventJson("PICKUP", player.getPlayerId(), "PLATE", 0));
                } else {
                    pendingEvents.add(buildEventJson("TOAST", player.getPlayerId(),
                            "No clean plates — dishwasher running!", 0));
                    pendingEvents.add(buildConcurrencyEvent("PLATE_POOL_EMPTY", player, null, station,
                            "Counting semaphore: all clean plates were checked out. The dishwasher releases a permit when a plate is clean."));
                }
            } else if (held.isEmptyPlate()) {
                player.setHeldItem(null);
                platePool.returnCleanPlateImmediate();
            } else if (Item.isPlateableIngredient(held.getType())) {
                if (platePool.tryTakeCleanPlate()) {
                    Item plate = Item.plate();
                    plate.addToPlate(held.getType());
                    player.setHeldItem(plate);
                    pendingEvents.add(buildEventJson("PLATED", player.getPlayerId(), held.getType().name(), 0));
                } else {
                    pendingEvents.add(buildEventJson("TOAST", player.getPlayerId(),
                            "No clean plates — dishwasher running!", 0));
                    pendingEvents.add(buildConcurrencyEvent("PLATE_POOL_EMPTY", player, null, station,
                            "Counting semaphore: all clean plates were checked out. The dishwasher releases a permit when a plate is clean."));
                }
            }
            return;
        }

        if (st == Station.Type.TRASH_BIN) {
            if (held != null) {
                if (held.isPlate()) {
                    held.clearPlate();
                } else {
                    player.setHeldItem(null);
                }
                pendingEvents.add(buildEventJson("TRASHED", player.getPlayerId(), "Item discarded", 0));
            }
            return;
        }

        if (st == Station.Type.SERVING_WINDOW) {
            if (held != null && held.isPlate() && !held.isEmptyPlate()) {
                Item dish = held;
                player.setHeldItem(null);
                OrderBoard.ServeResult res = orderBoard.tryCompleteOrder(dish, System.currentTimeMillis());
                platePool.submitDirtyPlate();
                String result = res.matched ? "Matched order #" + res.orderId + "." : "No matching active order.";
                pendingEvents.add(buildConcurrencyEvent("ORDER_TRANSACTION", player, null, station,
                        "Order board binary semaphore: match and removal run as one transaction. " + result
                                + " The plate was queued for washing."));

                if (res.matched) {
                    player.incrementOrdersServed();
                    pendingEvents.add(buildEventJson("ORDER_COMPLETE", player.getPlayerId(),
                            res.recipe.getDisplayName() + " (#" + res.orderId + ")", res.pointsDelta));
                } else {
                    pendingEvents.add(buildEventJson("WRONG_DISH", player.getPlayerId(),
                            "No matching active order!", res.pointsDelta));
                }
            } else if (held != null) {
                pendingEvents.add(buildEventJson("TOAST", player.getPlayerId(),
                        "Serve finished dishes on a plate!", 0));
            }
            return;
        }

        if (station.canHoldItems()) {
            Item stationItem = station.getItem();

            if (held == null && stationItem != null) {
                player.setHeldItem(stationItem);
                station.setItem(null);
                if (ConcurrencyLogger.isEnabled()) {
                    ConcurrencyLogger.log("BAKERY", "Slot " + player.getSlot() + " picked up "
                            + stationItem.getType() + " from Station#" + station.getResourceId());
                }
                pendingEvents.add(buildEventJson("PICKUP", player.getPlayerId(), stationItem.getType().name(), 0));
                return;
            }

            if (held != null && stationItem == null) {
                if (st == Station.Type.STOVE && !held.isCookable()) {
                    pendingEvents.add(buildEventJson("TOAST", player.getPlayerId(),
                            "Only raw patties go on the stove!", 0));
                    return;
                }
                station.setItem(held);
                player.setHeldItem(null);
                if (st == Station.Type.STOVE) {
                    pendingEvents.add(buildEventJson("COOK_START", player.getPlayerId(), "Sizzling!", 0));
                } else {
                    pendingEvents.add(buildEventJson("DROP", player.getPlayerId(), held.getType().name(), 0));
                }
                return;
            }

            if (held != null && stationItem != null) {
                if (held.isPlate() && Item.isPlateableIngredient(stationItem.getType())
                        && held.canAddToPlate(stationItem.getType())) {
                    held.addToPlate(stationItem.getType());
                    station.setItem(null);
                    pendingEvents.add(buildEventJson("PLATED", player.getPlayerId(),
                            stationItem.getType().name(), 0));
                    return;
                }
                if (stationItem.isPlate() && Item.isPlateableIngredient(held.getType())
                        && stationItem.canAddToPlate(held.getType())) {
                    stationItem.addToPlate(held.getType());
                    player.setHeldItem(null);
                    pendingEvents.add(buildEventJson("PLATED", player.getPlayerId(), held.getType().name(), 0));
                    return;
                }
                pendingEvents.add(buildEventJson("TOAST", player.getPlayerId(),
                        "Cannot combine those items", 0));
            }
        }
    }

    public void stepSimulation(long dtMs, long nowMs) {
        double dtSec = dtMs / 1000.0;
        List<MiniJson.Obj> pendingEvents = new ArrayList<>();
        rwLock.startRead();
        try {
            if (!stateMonitor.isPlaying()) {
                return;
            }

            // Move each chef before checking which board they face.
            for (Player player : seats) {
                if (player != null) {
                    ResourceLocker.withLock(TICK_THREAD_SLOT, player, () -> movePlayer(player, dtSec));
                }
            }
            for (Station board : map.getChoppingBoards()) {
                stepChoppingBoard(board, dtMs, pendingEvents);
            }

            for (Station stove : map.getStoves()) {
                stove.getLock().requestCS(TICK_THREAD_SLOT);
                try {
                    Item item = stove.getItem();
                    if (item != null && (item.getType() == Item.Type.RAW_PATTY
                            || item.getType() == Item.Type.COOKED_PATTY)) {
                        double prev = stove.getCookProgressMs();
                        double next = prev + dtMs;
                        stove.setCookProgressMs(next);

                        if (item.getType() == Item.Type.RAW_PATTY && next >= Station.COOK_TIME_MS) {
                            item.setType(Item.Type.COOKED_PATTY);
                            pendingEvents.add(buildEventJson("PATTY_COOKED", null,
                                    "Stove@" + stove.getTileX() + "," + stove.getTileY(), 0));
                        } else if (item.getType() == Item.Type.COOKED_PATTY && next >= Station.BURN_TIME_MS) {
                            item.setType(Item.Type.BURNT_PATTY);
                            pendingEvents.add(buildEventJson("PATTY_BURNT", null,
                                    "Stove@" + stove.getTileX() + "," + stove.getTileY(), 0));
                        }
                    }
                } finally {
                    stove.getLock().releaseCS(TICK_THREAD_SLOT);
                }
            }

            List<Order> expired = orderBoard.expireOverdueOrders(nowMs);
            for (Order o : expired) {
                pendingEvents.add(buildEventJson("ORDER_EXPIRED", null,
                        o.getRecipe().getDisplayName() + " expired!", -OrderBoard.EXPIRED_ORDER_PENALTY));
            }

        } finally {
            rwLock.endRead();
        }

        long timeLeftMs;
        rwLock.startWrite();
        try {
            if (!stateMonitor.isPlaying()) {
                return;
            }
            timeLeftMs = Math.max(0L, shiftEndMs - nowMs);
            MiniJson.Obj snapshot = buildSnapshotUnlocked(nowMs, timeLeftMs);
            for (MiniJson.Obj event : pendingEvents) {
                enqueueBroadcast(event);
            }
            enqueueBroadcast(snapshot);
        } finally {
            rwLock.endWrite();
        }
        if (timeLeftMs == 0L) {
            finishShift();
        }
    }

    private void movePlayer(Player player, double dtSec) {
        double dx = player.getInputDx();
        double dy = player.getInputDy();
        Station before = player.isChopping() ? map.getFacingStation(player.getX(), player.getY(), player.getFacing()) : null;
        if (Math.abs(dx) > 0.02 || Math.abs(dy) > 0.02) {
            double nextX = player.getX() + dx * Player.MOVE_SPEED_TILES_PER_SEC * dtSec;
            double nextY = player.getY() + dy * Player.MOVE_SPEED_TILES_PER_SEC * dtSec;
            if (map.isWalkable(nextX, player.getY())) {
                player.setPosition(nextX, player.getY());
            }
            if (map.isWalkable(player.getX(), nextY)) {
                player.setPosition(player.getX(), nextY);
            }
        }
        if (before != null && before != map.getFacingStation(player.getX(), player.getY(), player.getFacing())) {
            player.reportChopWait(null);
        }
    }

    private void stepChoppingBoard(Station board, long dtMs, List<MiniJson.Obj> pendingEvents) {
        Player owner;
        board.getLock().requestCS(TICK_THREAD_SLOT);
        try {
            Item item = board.getItem();
            if (item == null || !item.isChoppable()) {
                return;
            }
            owner = board.getChopOwner();
        } finally {
            board.getLock().releaseCS(TICK_THREAD_SLOT);
        }

        if (owner != null) {
            if (tryAdvanceChop(board, owner, true, dtMs, pendingEvents)) {
                reportChopContention(board, owner, pendingEvents);
                return;
            }
            ResourceLocker.withLock(TICK_THREAD_SLOT, board, () -> board.releaseChop(owner));
        }
        for (Player player : seats) {
            if (player != null && tryAdvanceChop(board, player, false, dtMs, pendingEvents)) {
                reportChopContention(board, player, pendingEvents);
                return;
            }
        }
    }

    private void reportChopContention(Station board, Player owner, List<MiniJson.Obj> pendingEvents) {
        for (Player player : seats) {
            if (player == null || player == owner) {
                continue;
            }
            ResourceLocker.withOrderedLocks(TICK_THREAD_SLOT, player, board, () -> {
                if (board.getChopOwner() == owner && player.isChopping()
                        && map.getFacingStation(player.getX(), player.getY(), player.getFacing()) == board
                        && player.reportChopWait(owner)) {
                    pendingEvents.add(buildConcurrencyEvent("CHOP_CONTENTION", player, owner, board,
                            owner.getName() + " owns the board. " + player.getName()
                                    + " is holding CHOP and can take over the saved progress when "
                                    + owner.getName() + " releases or moves away."));
                }
            });
        }
    }

    private boolean tryAdvanceChop(Station board, Player player, boolean retainingOwnership,
                                   long dtMs, List<MiniJson.Obj> pendingEvents) {
        return ResourceLocker.callWithOrderedLocks(TICK_THREAD_SLOT, player, board, () -> {
            if (!player.isChopping() || map.getFacingStation(player.getX(), player.getY(), player.getFacing()) != board) {
                return false;
            }
            // A release or item transfer can clear the owner after we first read it.
            Player expectedOwner = retainingOwnership ? player : null;
            Item item = board.getItem();
            if (board.getChopOwner() != expectedOwner || item == null || !item.isChoppable()) {
                return false;
            }
            double nextProgress = board.getChopProgressMs() + dtMs;
            if (nextProgress < Station.CHOP_TIME_MS) {
                if (!retainingOwnership) {
                    board.setChopOwner(player);
                    player.reportChopWait(null);
                    if (board.getChopProgressMs() > 0) {
                        pendingEvents.add(buildConcurrencyEvent("CHOP_HANDOFF", player, null, board,
                                player.getName() + " took ownership and resumed at "
                                        + (long) board.getChopProgressMs() + " ms of chopping progress."));
                    }
                    if (ConcurrencyLogger.isEnabled()) {
                        ConcurrencyLogger.log("CHOP", "Slot " + player.getSlot() + " claimed Board#"
                                + board.getResourceId() + " at " + (long) board.getChopProgressMs() + " ms");
                    }
                }
                board.setChopProgressMs(nextProgress);
                return true;
            }
            item.setType(item.choppedResult());
            board.setChopOwner(null);
            board.setChopProgressMs(0.0);
            player.incrementItemsChopped();
            if (ConcurrencyLogger.isEnabled()) {
                ConcurrencyLogger.log("CHOP", "Slot " + player.getSlot() + " finished "
                        + item.getType() + " on Board#" + board.getResourceId());
            }
            pendingEvents.add(buildEventJson("CHOP_DONE", player.getPlayerId(), item.getType().name(), 0));
            return true;
        });
    }

    private void finishShift() {
        rwLock.startWrite();
        try {
            if (!stateMonitor.isPlaying()) {
                return;
            }
            stateMonitor.transitionTo(RoomStateMonitor.State.FINISHED);
            // Cancel the old workers before a new shift can acquire room write access.
            orderGeneratorThread.interrupt();
            dishwasherThread.interrupt();
            int score = orderBoard.getScore();
            int stars = computeStars(score, durationSec);

            MiniJson.Arr statsArr = new MiniJson.Arr();
            for (Player p : seats) {
                if (p != null) {
                    statsArr.addRaw(p.toStatsJson());
                }
            }
            MiniJson.Obj result = new MiniJson.Obj()
                    .put("type", "GAME_OVER")
                    .put("score", score)
                    .put("stars", stars)
                    .put("ordersCompleted", orderBoard.getOrdersCompleted())
                    .put("ordersExpired", orderBoard.getOrdersExpired())
                    .putRaw("playerStats", statsArr.toString());
            finishedResult = result.toString();
            enqueueBroadcast(result);
        } finally {
            rwLock.endWrite();
        }
    }

    private static int computeStars(int score, int durationSec) {
        double scale = (durationSec <= 90) ? 0.5 : 1.0;
        if (score >= (int) (500 * scale)) {
            return 3;
        }
        if (score >= (int) (320 * scale)) {
            return 2;
        }
        if (score >= (int) (150 * scale)) {
            return 1;
        }
        return 0;
    }

    // The caller holds room write access, excluding transfers between entities.
    private MiniJson.Obj buildSnapshotUnlocked(long nowMs, long timeLeftMs) {
        MiniJson.Arr playersArr = new MiniJson.Arr();
        for (Player player : seats) {
            if (player != null) {
                playersArr.addRaw(player.toSnapshotJson());
            }
        }

        MiniJson.Arr stationItemsArr = new MiniJson.Arr();
        for (Station station : map.getUniqueStations()) {
            if (station.canHoldItems()) {
                String item = station.toDynamicJson();
                if (item != null) {
                    stationItemsArr.addRaw(item);
                }
            }
        }

        MiniJson.Obj snapshot = new MiniJson.Obj()
                .put("type", "STATE_SNAPSHOT")
                .put("hostId", hostPlayerId == null ? "" : hostPlayerId)
                .put("timeLeftMs", timeLeftMs)
                .putRaw("players", playersArr.toString())
                .putRaw("stationItems", stationItemsArr.toString());
        orderBoard.appendSnapshot(snapshot, nowMs, () -> platePool.appendSnapshot(snapshot));
        return snapshot;
    }

    public void broadcastLobbyState() {
        rwLock.startRead();
        try {
            if (stateMonitor.getState() == RoomStateMonitor.State.WAITING) {
                enqueueBroadcast(buildLobbyStateUnlocked("LOBBY_STATE"));
            }
        } finally {
            rwLock.endRead();
        }
    }

    private MiniJson.Obj buildLobbyStateUnlocked(String type) {
        MiniJson.Arr playersArr = new MiniJson.Arr();
        for (Player player : seats) {
            if (player != null) {
                playersArr.addRaw(player.toLobbyJson());
            }
        }
        return new MiniJson.Obj()
                .put("type", type)
                .put("roomCode", roomCode)
                .put("hostId", hostPlayerId == null ? "" : hostPlayerId)
                .put("state", stateMonitor.getState().name())
                .put("durationSec", durationSec)
                .putRaw("players", playersArr.toString());
    }

    public void emitEvent(String eventName, String actorId, String detail, int pointsDelta) {
        rwLock.startRead();
        try {
            if (stateMonitor.isPlaying() && !Thread.currentThread().isInterrupted()) {
                enqueueBroadcast(buildEventJson(eventName, actorId, detail, pointsDelta));
            }
        } finally {
            rwLock.endRead();
        }
    }

    private MiniJson.Obj buildEventJson(String eventName, String actorId, String detail, int pointsDelta) {
        MiniJson.Obj obj = new MiniJson.Obj()
                .put("type", "GAME_EVENT")
                .put("event", eventName)
                .put("detail", detail == null ? "" : detail)
                .put("pointsDelta", pointsDelta);
        if (actorId != null) {
            obj.put("actorId", actorId);
        }
        return obj;
    }

    private MiniJson.Obj buildConcurrencyEvent(String event, Player actor, Player peer, Station station, String detail) {
        MiniJson.Obj message = new MiniJson.Obj()
                .put("type", "CONCURRENCY_EVENT")
                .put("event", event)
                .put("actorId", actor.getPlayerId())
                .put("actorName", actor.getName())
                .put("station", station.getType().name())
                .put("stationId", station.getResourceId())
                .put("tileX", station.getTileX())
                .put("tileY", station.getTileY())
                .put("atMs", System.currentTimeMillis())
                .put("detail", detail);
        if (peer != null) {
            message.put("peerId", peer.getPlayerId());
        }
        return message;
    }

    private void enqueueBroadcast(MiniJson.Obj message) {
        // Drop this message if the queue is full so a slow socket cannot hold up the tick.
        broadcastQueue.tryDeposit(new Broadcast(message, null, 0));
    }

    public List<ClientConnection> snapshotConnections() throws InterruptedException {
        List<ClientConnection> list = new ArrayList<>(MAX_PLAYERS);
        rwLock.startReadInterruptibly();
        try {
            for (Player p : seats) {
                if (p != null && p.isOnline()) {
                    list.add(p.getConnection());
                }
            }
        } finally {
            rwLock.endRead();
        }
        return list;
    }

    public String toJoinableSummaryJson() {
        rwLock.startRead();
        try {
            if (stateMonitor.getState() != RoomStateMonitor.State.WAITING || findOnlinePlayerUnlocked() == null) {
                return null;
            }
            int count = 0;
            for (Player p : seats) {
                if (p != null) {
                    count++;
                }
            }
            return new MiniJson.Obj()
                    .put("code", roomCode)
                    .put("players", count)
                    .put("maxPlayers", MAX_PLAYERS)
                    .put("durationSec", durationSec)
                    .put("state", stateMonitor.getState().name())
                    .toString();
        } finally {
            rwLock.endRead();
        }
    }

    private boolean isHostUnlocked(ClientConnection conn) {
        Player player = findPlayerUnlocked(conn);
        return player != null && player.getPlayerId().equals(hostPlayerId);
    }

    private Player findPlayerUnlocked(ClientConnection conn) {
        for (Player p : seats) {
            if (p != null && p.getConnection() == conn) {
                return p;
            }
        }
        return null;
    }

    public void shutdown() {
        stateMonitor.transitionTo(RoomStateMonitor.State.CLOSED);
        tickThread.interrupt();
        orderGeneratorThread.interrupt();
        dishwasherThread.interrupt();
        broadcasterThread.interrupt();
        try {
            tickThread.join(1500);
            orderGeneratorThread.join(1500);
            dishwasherThread.join(1500);
            broadcasterThread.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public String getRoomCode() {
        return roomCode;
    }

    public RoomStateMonitor getStateMonitor() {
        return stateMonitor;
    }

    public OrderBoard getOrderBoard() {
        return orderBoard;
    }

    public PlatePool getPlatePool() {
        return platePool;
    }

    public BoundedBuffer<Broadcast> getBroadcastQueue() {
        return broadcastQueue;
    }

    public KitchenMap getMap() {
        return map;
    }
}
