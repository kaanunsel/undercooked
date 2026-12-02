package undercooked.game;

import undercooked.concurrency.BinarySemaphore;
import undercooked.concurrency.CountingSemaphore;
import undercooked.net.MiniJson;

/**
 * The kitchen has four plates. Serving a dish signals the dishwasher through a counting
 * semaphore.
 */
public class PlatePool {

    public static final int TOTAL_PLATES = 4;

    private final BinarySemaphore plateMutex = new BinarySemaphore(true);
    private volatile CountingSemaphore dirtyPlates = new CountingSemaphore(0);

    private int cleanPlates = TOTAL_PLATES;
    private int washingPlates = 0;

    /** This method returns immediately if no clean plate is available. */
    public boolean tryTakeCleanPlate() {
        plateMutex.P();
        try {
            if (cleanPlates <= 0) {
                return false;
            }
            cleanPlates--;
            ConcurrencyLogger.log("PLATE_POOL",
                    "Took clean plate -> clean=" + cleanPlates + ", washing=" + washingPlates);
            return true;
        } finally {
            plateMutex.V();
        }
    }

    /** This method returns an unused plate to the dispenser. */
    public void returnCleanPlateImmediate() {
        plateMutex.P();
        try {
            if (cleanPlates < TOTAL_PLATES) {
                cleanPlates++;
            }
        } finally {
            plateMutex.V();
        }
    }

    /** Serving a dish puts a plate in the wash queue and signals the dishwasher. */
    public void submitDirtyPlate() {
        plateMutex.P();
        try {
            washingPlates++;
            ConcurrencyLogger.log("PLATE_POOL",
                    "Dirty plate submitted -> dirtyPlates.V() (washing=" + washingPlates + ")");
            dirtyPlates.V();
        } finally {
            plateMutex.V();
        }
    }

    /** The dishwasher calls this method without holding another lock. */
    public void washOnePlateBlocking(long washDurationMs) throws InterruptedException {
        CountingSemaphore shiftPlates = dirtyPlates;
        shiftPlates.PInterruptible();
        try {
            Thread.sleep(washDurationMs);
            plateMutex.PInterruptible();
        } catch (InterruptedException e) {
            shiftPlates.V();
            throw e;
        }
        try {
            if (shiftPlates != dirtyPlates) {
                throw new InterruptedException("Plate pool reset");
            }
            if (washingPlates > 0) {
                washingPlates--;
            }
            if (cleanPlates < TOTAL_PLATES) {
                cleanPlates++;
            }
            ConcurrencyLogger.log("PLATE_POOL",
                    "Dishwasher returned clean plate -> clean=" + cleanPlates + ", washing=" + washingPlates);
        } finally {
            plateMutex.V();
        }
    }

    public void reset() {
        plateMutex.P();
        try {
            cleanPlates = TOTAL_PLATES;
            washingPlates = 0;
            dirtyPlates.retire();
            dirtyPlates = new CountingSemaphore(0);
        } finally {
            plateMutex.V();
        }
    }

    void appendSnapshot(MiniJson.Obj snapshot) {
        plateMutex.P();
        try {
            snapshot.put("cleanPlates", cleanPlates).put("washingPlates", washingPlates);
        } finally {
            plateMutex.V();
        }
    }

    public int getCleanPlates() {
        plateMutex.P();
        try {
            return cleanPlates;
        } finally {
            plateMutex.V();
        }
    }

    public int getWashingPlates() {
        plateMutex.P();
        try {
            return washingPlates;
        } finally {
            plateMutex.V();
        }
    }
}
