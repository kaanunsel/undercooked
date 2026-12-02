package undercooked.concurrency;

import java.util.Arrays;

/**
 * Lamport’s Bakery algorithm gives each thread slot a ticket. Volatile fields publish ticket
 * choices to other threads. Tickets can grow without wrapping around.
 */
public class BakeryLock implements Lock {

    private static final class VolatileBool {
        volatile boolean value;
    }

    private static final int[] FIRST_TICKET = {1};

    private static final class TicketSlot {
        // Published digits are never modified. Null means the slot is idle.
        volatile int[] value;
    }

    private final int numThreads;
    private final VolatileBool[] choosing;
    private final TicketSlot[] number;

    public BakeryLock(int numThreads) {
        if (numThreads <= 0) {
            throw new IllegalArgumentException("numThreads must be > 0");
        }
        this.numThreads = numThreads;
        this.choosing = new VolatileBool[numThreads];
        this.number = new TicketSlot[numThreads];
        for (int j = 0; j < numThreads; j++) {
            choosing[j] = new VolatileBool();
            number[j] = new TicketSlot();
        }
    }

    @Override
    public void requestCS(int pid) {
        requestCSAndGetBlocker(pid);
    }

    /** Returns the first slot whose ticket caused this request to wait, or -1. */
    public int requestCSAndGetBlocker(int pid) {
        validatePid(pid);

        // Choose a ticket larger than every visible ticket.
        choosing[pid].value = true;
        int[] max = null;
        for (int j = 0; j < numThreads; j++) {
            int[] ticket = number[j].value;
            if (ticket != null && (max == null || compareTickets(ticket, max) > 0)) {
                max = ticket;
            }
        }
        int[] ownTicket = nextTicket(max);
        number[pid].value = ownTicket;
        choosing[pid].value = false;

        // Wait for smaller tickets. If two tickets match, the smaller thread slot goes first.
        int blocker = -1;
        for (int j = 0; j < numThreads; j++) {
            if (j == pid) {
                continue;
            }
            while (choosing[j].value) {
                Thread.yield();
            }
            while (true) {
                int[] otherTicket = number[j].value;
                if (otherTicket == null) {
                    break;
                }
                int order = compareTickets(otherTicket, ownTicket);
                if (order > 0 || (order == 0 && j > pid)) {
                    break;
                }
                if (blocker == -1) {
                    blocker = j;
                }
                Thread.yield();
            }
        }
        return blocker;
    }

    @Override
    public void releaseCS(int pid) {
        validatePid(pid);
        number[pid].value = null;
    }

    private static int[] nextTicket(int[] previous) {
        if (previous == null) {
            return FIRST_TICKET;
        }
        int[] next = previous.clone();
        for (int i = 0; i < next.length; i++) {
            if (next[i] != Integer.MAX_VALUE) {
                next[i]++;
                return next;
            }
            next[i] = 0;
        }
        next = Arrays.copyOf(next, next.length + 1);
        next[next.length - 1] = 1;
        return next;
    }

    private static int compareTickets(int[] left, int[] right) {
        if (left.length != right.length) {
            return Integer.compare(left.length, right.length);
        }
        for (int i = left.length - 1; i >= 0; i--) {
            if (left[i] != right[i]) {
                return Integer.compare(left[i], right[i]);
            }
        }
        return 0;
    }

    public int getNumThreads() {
        return numThreads;
    }

    private void validatePid(int pid) {
        if (pid < 0 || pid >= numThreads) {
            throw new IllegalArgumentException(
                    "pid " + pid + " out of range [0, " + (numThreads - 1) + "]");
        }
    }
}
