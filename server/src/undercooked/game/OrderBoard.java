package undercooked.game;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import undercooked.concurrency.BinarySemaphore;
import undercooked.concurrency.CountingSemaphore;
import undercooked.net.MiniJson;

/**
 * The board limits the number of active orders. A counting semaphore tracks free slots. The
 * same mutex protects serving, expiry, and scoring.
 */
public class OrderBoard {

    public static final int MAX_ACTIVE_ORDERS = 5;
    public static final int WRONG_DISH_PENALTY = 10;
    public static final int EXPIRED_ORDER_PENALTY = 20;

    public static final class ServeResult {
        public final boolean matched;
        public final int orderId;
        public final Recipe recipe;
        public final int pointsDelta;
        public final int newScore;

        public ServeResult(boolean matched, int orderId, Recipe recipe, int pointsDelta,
                           int newScore) {
            this.matched = matched;
            this.orderId = orderId;
            this.recipe = recipe;
            this.pointsDelta = pointsDelta;
            this.newScore = newScore;
        }
    }

    private final BinarySemaphore orderMutex = new BinarySemaphore(true);
    private volatile CountingSemaphore emptySlots = new CountingSemaphore(MAX_ACTIVE_ORDERS);

    private final List<Order> activeOrders = new ArrayList<>();
    private int nextOrderId = 1;
    private int score = 0;
    private int ordersCompleted = 0;
    private int ordersExpired = 0;

    /** The order generator waits for capacity before taking the order mutex. */
    public Order addOrderBlocking(Recipe recipe, long nowMs) throws InterruptedException {
        CountingSemaphore shiftSlots = emptySlots;
        if (shiftSlots.availablePermits() == 0) {
            ConcurrencyLogger.log("ORDER_BOARD",
                    "emptySlots.P() blocking — board full (" + MAX_ACTIVE_ORDERS + "/" + MAX_ACTIVE_ORDERS + ")");
        }
        shiftSlots.PInterruptible();
        Order order;
        try {
            orderMutex.PInterruptible();
        } catch (InterruptedException e) {
            shiftSlots.V();
            throw e;
        }
        try {
            if (shiftSlots != emptySlots) {
                throw new InterruptedException("Order board reset");
            }
            order = new Order(nextOrderId++, recipe, nowMs);
            activeOrders.add(order);
            ConcurrencyLogger.log("ORDER_BOARD",
                    "Produced Order#" + order.getOrderId() + " (" + recipe.name()
                            + "), active=" + activeOrders.size());
        } finally {
            orderMutex.V();
        }
        return order;
    }

    /** This method adds an order if a slot is free and returns immediately if the board is full. */
    public Order tryAddOrder(Recipe recipe, long nowMs) {
        Order order;
        orderMutex.P();
        try {
            if (!emptySlots.tryP()) {
                return null;
            }
            order = new Order(nextOrderId++, recipe, nowMs);
            activeOrders.add(order);
        } finally {
            orderMutex.V();
        }
        return order;
    }

    /**
     * This method finds the oldest matching order before its deadline. It removes the order,
     * adds the recipe points, and frees a slot under one mutex.
     */
    public ServeResult tryCompleteOrder(Item platedDish, long nowMs) {
        Recipe dishRecipe = Recipe.matchPlate(platedDish);
        ServeResult result;

        orderMutex.P();
        try {
            Order matchedOrder = null;
            if (dishRecipe != null) {
                for (Order o : activeOrders) {
                    if (!o.isCompleted() && !o.isExpired()
                            && o.getRecipe() == dishRecipe
                            && nowMs < o.getDeadlineMs()) {
                        matchedOrder = o;
                        break;
                    }
                }
            }

            if (matchedOrder != null) {
                matchedOrder.markCompleted();
                activeOrders.remove(matchedOrder);
                emptySlots.V();

                int points = dishRecipe.getBasePoints();
                score += points;
                ordersCompleted++;

                ConcurrencyLogger.log("ORDER_BOARD",
                        "Atomic complete Order#" + matchedOrder.getOrderId()
                                + " (" + dishRecipe.name() + ") +" + points + " pts");

                result = new ServeResult(true, matchedOrder.getOrderId(), dishRecipe,
                        points, score);
            } else {
                score = Math.max(0, score - WRONG_DISH_PENALTY);
                result = new ServeResult(false, -1, dishRecipe, -WRONG_DISH_PENALTY, score);
            }
        } finally {
            orderMutex.V();
        }

        return result;
    }

    /** The game tick uses the same mutex as serving, so an order can only reach one final state. */
    public List<Order> expireOverdueOrders(long nowMs) {
        List<Order> expiredNow = new ArrayList<>();
        orderMutex.P();
        try {
            Iterator<Order> it = activeOrders.iterator();
            while (it.hasNext()) {
                Order o = it.next();
                if (!o.isCompleted() && !o.isExpired() && nowMs >= o.getDeadlineMs()) {
                    o.markExpired();
                    it.remove();
                    emptySlots.V();
                    expiredNow.add(o);
                    score = Math.max(0, score - EXPIRED_ORDER_PENALTY);
                    ordersExpired++;
                    ConcurrencyLogger.log("ORDER_BOARD",
                            "Atomic expire Order#" + o.getOrderId() + " (" + o.getRecipe().name() + ")");
                }
            }
        } finally {
            orderMutex.V();
        }

        return expiredNow;
    }

    public void reset() {
        orderMutex.P();
        try {
            activeOrders.clear();
            nextOrderId = 1;
            score = 0;
            ordersCompleted = 0;
            ordersExpired = 0;
            emptySlots.retire();
            emptySlots = new CountingSemaphore(MAX_ACTIVE_ORDERS);
        } finally {
            orderMutex.V();
        }
    }

    public int getScore() {
        orderMutex.P();
        try {
            return score;
        } finally {
            orderMutex.V();
        }
    }

    public int getOrdersCompleted() {
        orderMutex.P();
        try {
            return ordersCompleted;
        } finally {
            orderMutex.V();
        }
    }

    public int getOrdersExpired() {
        orderMutex.P();
        try {
            return ordersExpired;
        } finally {
            orderMutex.V();
        }
    }

    public int getActiveCount() {
        orderMutex.P();
        try {
            return activeOrders.size();
        } finally {
            orderMutex.V();
        }
    }

    /** This method copies the orders, then reads the plate counts in lock order. */
    void appendSnapshot(MiniJson.Obj snapshot, long nowMs, Runnable appendPlateCounts) {
        orderMutex.P();
        try {
            MiniJson.Arr arr = new MiniJson.Arr();
            for (Order o : activeOrders) {
                arr.addRaw(o.toJson(nowMs));
            }
            snapshot.put("score", score).putRaw("orders", arr.toString());
            appendPlateCounts.run();
        } finally {
            orderMutex.V();
        }
    }
}
