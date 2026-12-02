package undercooked.game;

import java.util.UUID;
import undercooked.concurrency.BakeryLock;
import undercooked.concurrency.Lock;
import undercooked.concurrency.ResourceLocker;
import undercooked.net.ClientConnection;
import undercooked.net.MiniJson;

/**
 * A player stores a chef’s position and inventory. Each player has a lower resource ID than any
 * station, so code can always lock the player first.
 */
public class Player implements ResourceLocker.LockableResource {

    public static final double MOVE_SPEED_TILES_PER_SEC = 4.6;

    private final String playerId;
    private final int slot; // The slot also identifies the player lock and resource.
    private final String name;
    private final String resumeToken = UUID.randomUUID().toString();
    private ClientConnection connection;
    private long disconnectedAtMs;
    private final BakeryLock lock;

    private volatile boolean ready = false;
    private double x;
    private double y;
    private double facingDeg = 90.0;
    private volatile double inputDx = 0.0;
    private volatile double inputDy = 0.0;
    private volatile boolean chopping = false;
    private Player chopBlocker;

    private Item heldItem;

    private int ordersServed = 0;
    private int itemsChopped = 0;
    private int pattiesCooked = 0;

    public Player(String playerId, int slot, String name, ClientConnection connection, int maxThreadSlots) {
        this.playerId = playerId;
        this.slot = slot;
        this.name = name;
        this.connection = connection;
        this.lock = new BakeryLock(maxThreadSlots);
    }

    @Override
    public int getResourceId() {
        return slot;
    }

    @Override
    public Lock getLock() {
        return lock;
    }

    public String getPlayerId() {
        return playerId;
    }

    public int getSlot() {
        return slot;
    }

    public String getName() {
        return name;
    }

    public ClientConnection getConnection() {
        return connection;
    }

    String getResumeToken() {
        return resumeToken;
    }

    void setConnection(ClientConnection connection, long nowMs) {
        this.connection = connection;
        disconnectedAtMs = connection == null ? nowMs : 0;
    }

    boolean isOnline() {
        return connection != null && connection.isOpen();
    }

    boolean reservationExpired(long nowMs, long reservationMs) {
        return connection == null && nowMs - disconnectedAtMs >= reservationMs;
    }

    public boolean isReady() {
        return ready;
    }

    public void setReady(boolean ready) {
        this.ready = ready;
    }

    public double getX() {
        return x;
    }

    public double getY() {
        return y;
    }

    public void setPosition(double x, double y) {
        this.x = x;
        this.y = y;
    }

    public String getFacing() {
        return switch ((int) Math.floor((facingDeg + 45.0) / 90.0) % 4) {
            case 0 -> "E";
            case 1 -> "S";
            case 2 -> "W";
            default -> "N";
        };
    }

    public static double cardinalAngle(String facing) {
        return switch (facing) {
            case "E" -> 0.0;
            case "S" -> 90.0;
            case "W" -> 180.0;
            case "N" -> 270.0;
            default -> Double.NaN;
        };
    }

    public void setFacing(String facing) {
        setFacingAngle(cardinalAngle(facing));
    }

    private void setFacingAngle(double degrees) {
        if (Double.isFinite(degrees)) {
            facingDeg = degrees % 360.0;
            if (facingDeg < 0) {
                facingDeg += 360.0;
            }
        }
    }

    public double getInputDx() {
        return inputDx;
    }

    public double getInputDy() {
        return inputDy;
    }

    public void setMoveInput(double dx, double dy, double degrees) {
        dx = Double.isFinite(dx) ? dx : 0.0;
        dy = Double.isFinite(dy) ? dy : 0.0;
        double mag = Math.hypot(dx, dy);
        if (mag > 1.0) {
            dx /= mag;
            dy /= mag;
        }
        this.inputDx = dx;
        this.inputDy = dy;
        if (Double.isFinite(degrees)) {
            setFacingAngle(degrees);
        } else if (mag > 0.15) {
            setFacingAngle(Math.toDegrees(Math.atan2(dy, dx)));
        }
    }

    void clearControls() {
        inputDx = 0;
        inputDy = 0;
        setChopping(false);
    }

    boolean reportChopWait(Player blocker) {
        if (chopBlocker == blocker) {
            return false;
        }
        chopBlocker = blocker;
        return true;
    }

    public boolean isChopping() {
        return chopping;
    }

    public void setChopping(boolean chopping) {
        this.chopping = chopping;
        if (!chopping) {
            chopBlocker = null;
        }
    }

    public Item getHeldItem() {
        return heldItem;
    }

    public void setHeldItem(Item heldItem) {
        this.heldItem = heldItem;
    }

    public int getOrdersServed() {
        return ordersServed;
    }

    public void incrementOrdersServed() {
        this.ordersServed++;
    }

    public int getItemsChopped() {
        return itemsChopped;
    }

    public void incrementItemsChopped() {
        this.itemsChopped++;
    }

    public int getPattiesCooked() {
        return pattiesCooked;
    }

    public void incrementPattiesCooked() {
        this.pattiesCooked++;
    }

    public void resetForNewShift(double spawnX, double spawnY) {
        this.x = spawnX;
        this.y = spawnY;
        this.facingDeg = 90.0;
        clearControls();
        this.heldItem = null;
        this.ordersServed = 0;
        this.itemsChopped = 0;
        this.pattiesCooked = 0;
    }

    public String toLobbyJson() {
        return new MiniJson.Obj()
                .put("id", playerId)
                .put("slot", slot)
                .put("name", name)
                .put("ready", ready)
                .put("online", isOnline())
                .toString();
    }

    public String toSnapshotJson() {
        boolean online = isOnline();
        int pingMs = online ? connection.getPingMs() : -1;
        MiniJson.Obj obj = new MiniJson.Obj()
                .put("id", playerId)
                .put("slot", slot)
                .put("name", name)
                .put("x", x)
                .put("y", y)
                .put("facing", getFacing())
                .put("facingDeg", facingDeg)
                .put("online", online)
                .putRaw("pingMs", pingMs < 0 ? null : Integer.toString(pingMs))
                .put("chopping", chopping);
        if (heldItem != null) {
            obj.putRaw("heldItem", heldItem.toJson());
        } else {
            obj.putRaw("heldItem", "null");
        }
        return obj.toString();
    }

    public String toStatsJson() {
        return new MiniJson.Obj()
                .put("id", playerId)
                .put("slot", slot)
                .put("name", name)
                .put("ordersServed", ordersServed)
                .put("itemsChopped", itemsChopped)
                .put("pattiesCooked", pattiesCooked)
                .toString();
    }
}
