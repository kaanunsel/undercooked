package undercooked.concurrency;

import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;

/** This queue admits waiters in arrival order while the caller holds the monitor. */
final class FairWaitQueue {
    private final ArrayDeque<Object> waiters = new ArrayDeque<>();

    boolean isEmpty() {
        return waiters.isEmpty();
    }

    void await(Object monitor, BooleanSupplier ready) throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        if (waiters.isEmpty() && ready.getAsBoolean()) {
            return;
        }
        Object waiter = new Object();
        waiters.addLast(waiter);
        try {
            while (waiters.peekFirst() != waiter || !ready.getAsBoolean()) {
                Util.myWait(monitor);
            }
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        } finally {
            waiters.remove(waiter);
            monitor.notifyAll();
        }
    }

    void awaitUninterruptibly(Object monitor, BooleanSupplier ready) {
        if (waiters.isEmpty() && ready.getAsBoolean()) {
            return;
        }
        Object waiter = new Object();
        waiters.addLast(waiter);
        boolean interrupted = false;
        try {
            while (waiters.peekFirst() != waiter || !ready.getAsBoolean()) {
                try {
                    Util.myWait(monitor);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            waiters.remove(waiter);
            monitor.notifyAll();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
