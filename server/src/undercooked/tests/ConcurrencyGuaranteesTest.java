package undercooked.tests;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import undercooked.concurrency.BakeryLock;
import undercooked.concurrency.BinarySemaphore;
import undercooked.concurrency.BoundedBuffer;
import undercooked.concurrency.CountingSemaphore;
import undercooked.concurrency.HWMutex;
import undercooked.concurrency.ListQueue;
import undercooked.concurrency.ReadersWritersLock;
import undercooked.game.Item;
import undercooked.game.OrderBoard;
import undercooked.game.PlatePool;
import undercooked.game.Player;
import undercooked.game.Recipe;
import undercooked.game.Room;
import undercooked.game.Station;
import undercooked.net.ClientConnection;
import undercooked.net.MiniJson;

/** These tests control thread order to check races that random scheduling might miss. */
final class ConcurrencyGuaranteesTest {
    private static final long TIMEOUT_MS = 3000;

    static void runAll() throws Exception {
        testBakeryTicketCarry();
        testPlayerTargetAndSnapshot();
        System.out.println("  [PASS] Mutual exclusion: Bakery ticket carry, locked targeting, coherent room snapshots");
        testFourChefPlateRelay();
        testChoppingBoardHandoff();
        System.out.println("  [PASS] Chopping board: one advance per tick, handoff and progress retention");
        testRoomResumeAndExpiry();
        System.out.println("  [PASS] Room lifetime: reconnect preserves seat and inventory, expiry waits for no sockets");

        testRoomShutdownDuringReadWait();
        testInterruptedSemaphoreWaits();
        testShiftReset();
        System.out.println("  [PASS] Progress: room shutdown, interrupted waits, shift reset and plate conservation");

        testFifoAdmission();
        System.out.println("  [PASS] FIFO admission: semaphores, bounded buffer, readers/writers, ListQueue and HWMutex");
    }

    private static void testBakeryTicketCarry() throws Exception {
        BakeryLock bakery = new BakeryLock(2);
        bakery.requestCS(0);
        Object[] slots = (Object[]) field(bakery, "number");
        Field value = slots[0].getClass().getDeclaredField("value");
        value.setAccessible(true);
        value.set(slots[0], new int[]{Integer.MAX_VALUE});
        CheckedThread next = new CheckedThread(() -> {
            bakery.requestCS(1);
            try {
                require(value.get(slots[0]) == null, "Bakery admitted two owners");
            } finally {
                bakery.releaseCS(1);
            }
        });
        try {
            await(() -> next.isDone() || ticket(value, slots[1]) != null, "contender ticket");
            int[] nextTicket = ticket(value, slots[1]);
            require(nextTicket != null && nextTicket.length == 2
                    && nextTicket[0] == 0 && nextTicket[1] == 1, "Bakery ticket did not carry");
        } finally {
            bakery.releaseCS(0);
        }
        next.complete();
    }

    private static int[] ticket(Field value, Object slot) {
        try {
            return (int[]) value.get(slot);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    private static void testPlayerTargetAndSnapshot() throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
             Socket accepted = listener.accept()) {
            peer.setSoTimeout((int) TIMEOUT_MS);
            ManualRoom room = new ManualRoom();
            try {
                ClientConnection conn = new ClientConnection("p1", accepted);
                Player player = room.addPlayer(conn);
                require(room.startGame(conn) == null, "Could not start test shift");
                int testSlot = Room.DISHWASHER_THREAD_SLOT;
                BakeryLock playerLock = (BakeryLock) player.getLock();
                playerLock.requestCS(testSlot);
                CheckedThread pickup;
                try {
                    player.setPosition(4.5, 5.5);
                    player.setFacing("N");
                    pickup = new CheckedThread(() -> room.handleInteract(conn));
                    Object[] slots = (Object[]) field(playerLock, "number");
                    Field value = slots[0].getClass().getDeclaredField("value");
                    value.setAccessible(true);
                    await(() -> pickup.isDone() || ticket(value, slots[0]) != null, "interaction waiting for player");
                    require(!pickup.isDone(), "Interaction resolved its target outside the player lock");
                    player.setPosition(1.5, 1.4);
                } finally {
                    playerLock.releaseCS(testSlot);
                }
                pickup.complete();
                require(player.getHeldItem() != null && player.getHeldItem().getType() == Item.Type.BUN,
                        "Interaction did not use the position published under the player lock");

                try (BufferedReader in = new BufferedReader(new InputStreamReader(
                        peer.getInputStream(), StandardCharsets.UTF_8))) {
                    long[] lastSequence = {0};
                    readGameStart(in, lastSequence);
                    playerLock.requestCS(testSlot);
                    try {
                        player.setPosition(3.5, 1.4);
                        player.setFacing("N");
                    } finally {
                        playerLock.releaseCS(testSlot);
                    }
                    Station counter = room.getMap().getStationAt(3, 0);
                    require(counter.getType() == Station.Type.COUNTER, "Invalid test counter");
                    CheckedThread transfer = new CheckedThread(() -> {
                        for (int i = 0; i < 200; i++) {
                            room.handleInteract(conn);
                            Thread.sleep(1);
                        }
                    });
                    for (int frame = 0; frame < 5; frame++) {
                        room.tick();
                        String snapshot = readBroadcast(in, "STATE_SNAPSHOT", lastSequence);
                        int first = snapshot.indexOf("\"type\":\"BUN\"");
                        require(first >= 0 && snapshot.indexOf("\"type\":\"BUN\"", first + 1) < 0,
                                "Snapshot lost or duplicated the bun during transfer");
                    }
                    transfer.complete();
                }
            } finally {
                room.shutdown();
            }
        }
    }

    /** All four chefs share the counter just north of the plate dispenser's approach tile. */
    private static void testFourChefPlateRelay() throws Exception {
        final int rounds = 100;
        ManualRoom room = new ManualRoom();
        ClientConnection[] connections = new ClientConnection[4];
        Player[] chefs = new Player[4];
        BufferedReader[] readers = new BufferedReader[4];
        List<Socket> sockets = new ArrayList<>();
        long[][] sequences = new long[4][1];
        int checked = 0;
        try (ServerSocket listener = new ServerSocket(0)) {
            for (int i = 0; i < chefs.length; i++) {
                Socket peer = new Socket("127.0.0.1", listener.getLocalPort());
                sockets.add(peer);
                Socket accepted = listener.accept();
                sockets.add(accepted);
                peer.setSoTimeout((int) TIMEOUT_MS);
                readers[i] = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                connections[i] = new ClientConnection("relay" + i, accepted);
                chefs[i] = room.addPlayer(connections[i]);
                room.setPlayerReady(connections[i], true);
            }
            require(room.startGame(connections[0]) == null, "Could not start plate relay");
            for (int i = 0; i < chefs.length; i++) {
                readGameStart(readers[i], sequences[i]);
                chefs[i].setPosition(10.5, 1.5);
            }

            for (int round = 1; round <= rounds; round++) {
                int winner = -1;
                for (RelayStep step : RelayStep.values()) {
                    int depositor = winner;
                    CheckedThread[] workers = new CheckedThread[4];
                    RelayGate gate = new RelayGate();
                    for (int i = 0; i < workers.length; i++) {
                        int slot = i;
                        workers[i] = new CheckedThread(() -> {
                            gate.await();
                            boolean atCounter = step == RelayStep.DEPOSIT
                                    || (step == RelayStep.RECOVER && slot == depositor);
                            room.handleMove(connections[slot], 0, 0, atCounter ? 270 : 0);
                            if (step != RelayStep.FINISH || slot == depositor) {
                                room.handleInteract(connections[slot]);
                            }
                        });
                    }
                    gate.await(); // The tick and all four chefs now compete for room access.
                    room.tick();
                    for (CheckedThread worker : workers) {
                        worker.complete();
                    }
                    room.tick();
                    for (int sample = 0; sample < 2; sample++) {
                        String frame = readBroadcast(readers[0], "STATE_SNAPSHOT", sequences[0]);
                        for (int i = 1; i < readers.length; i++) {
                            require(frame.equals(readBroadcast(readers[i], "STATE_SNAPSHOT", sequences[i])),
                                    "Clients disagree in round " + round + " at " + step);
                        }
                        int emptySlot = checkRelayFrame(frame, sample == 1 ? step : null,
                                "round " + round + ", " + step + ", sample " + sample);
                        if (step == RelayStep.DEPOSIT && sample == 1) {
                            winner = emptySlot;
                        }
                        checked++;
                    }
                }
            }
            System.out.println("  [PASS] Four-chef plate relay: " + rounds + " rounds, " + checked
                    + " snapshots, " + (checked * readers.length) + " client copies; all 4 plates conserved"
                    + ", exactly 1 counter deposit and 4 clean plates at the end of every round");
        } finally {
            for (Socket socket : sockets) {
                socket.close();
            }
            room.shutdown();
        }
    }

    private enum RelayStep {
        TAKE(0, 0), DEPOSIT(0, 1), RECOVER(3, 0), FINISH(4, 0);

        final int clean;
        final int onCounter;

        RelayStep(int clean, int onCounter) {
            this.clean = clean;
            this.onCounter = onCounter;
        }
    }

    private static final class RelayGate {
        private int ready;

        synchronized void await() throws InterruptedException {
            ready++;
            if (ready == 5) {
                notifyAll();
            }
            while (ready < 5) {
                wait();
            }
        }
    }

    /** On the deposit checkpoint the only empty-handed slot identifies the winning chef. */
    private static int checkRelayFrame(String frame, RelayStep expected, String where) {
        Map<String, Object> state = MiniJson.parseObject(frame);
        List<?> players = (List<?>) state.get("players");
        List<?> stations = (List<?>) state.get("stationItems");
        int clean = MiniJson.getInt(state, "cleanPlates", -1);
        int held = 0;
        int emptySlot = -1;
        boolean[] seen = new boolean[4];
        require(players.size() == 4, "Wrong chef count at " + where);
        for (Object entry : players) {
            Map<?, ?> player = (Map<?, ?>) entry;
            int slot = ((Number) player.get("slot")).intValue();
            require(slot >= 0 && slot < 4 && !seen[slot] && ("relay" + slot).equals(player.get("id")),
                    "Wrong player identity at " + where);
            seen[slot] = true;
            if (player.get("heldItem") == null) {
                emptySlot = slot;
            } else {
                require(isEmptyRelayPlate(player.get("heldItem")), "Unexpected held item at " + where);
                held++;
            }
        }
        for (Object entry : stations) {
            Map<?, ?> station = (Map<?, ?>) entry;
            require(((Number) station.get("x")).intValue() == 10 && ((Number) station.get("y")).intValue() == 0
                    && isEmptyRelayPlate(station.get("item")), "Unexpected station item at " + where);
        }
        require(clean >= 0 && stations.size() <= 1 && clean + held + stations.size() == 4
                && MiniJson.getInt(state, "washingPlates", -1) == 0, "Plate count mismatch at " + where);
        if (expected != null) {
            require(clean == expected.clean && stations.size() == expected.onCounter,
                    "Wrong plate distribution at " + where + ": clean=" + clean + ", held=" + held);
        }
        return emptySlot;
    }

    private static boolean isEmptyRelayPlate(Object item) {
        return item instanceof Map<?, ?> value && "PLATE".equals(value.get("type"))
                && List.of().equals(value.get("contents"));
    }

    private static void testChoppingBoardHandoff() throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             Socket peer0 = new Socket("127.0.0.1", listener.getLocalPort());
             Socket accepted0 = listener.accept();
             Socket peer1 = new Socket("127.0.0.1", listener.getLocalPort());
             Socket accepted1 = listener.accept()) {
            peer0.setSoTimeout((int) TIMEOUT_MS);
            BufferedReader in = new BufferedReader(new InputStreamReader(peer0.getInputStream(), StandardCharsets.UTF_8));
            ManualRoom room = new ManualRoom();
            try {
                ClientConnection conn0 = new ClientConnection("p0", accepted0);
                Player chef0 = room.addPlayer(conn0);
                ClientConnection conn1 = new ClientConnection("p1", accepted1);
                Player chef1 = room.addPlayer(conn1);
                room.setPlayerReady(conn0, true);
                room.setPlayerReady(conn1, true);
                require(room.startGame(conn0) == null, "Could not start chopping test shift");
                Station board = room.getMap().getStationAt(0, 2);

                chef1.setPosition(8.5, 1.5);
                room.handleMove(conn1, 0, 0, 270);
                room.handleInteract(conn1);
                chef0.setPosition(1.5, 2.5);
                chef1.setPosition(1.5, 2.5);
                room.handleMove(conn0, 0, 0, 180);
                room.handleMove(conn1, 0, 0, 180);
                room.handleInteract(conn1);
                require(board.getItem() != null && board.getItem().getType() == Item.Type.RAW_TOMATO,
                        "Test chef did not drop a raw tomato");

                room.handleChop(conn1, true);
                room.tick();
                room.handleChop(conn0, true);
                room.tick();
                require(board.getChopProgressMs() == 100, "A second chef accelerated the active board");
                require(field(board, "chopOwner") == chef1, "A lower seat displaced the active chef");
                Map<String, Object> event = MiniJson.parseObject(readBroadcast(in, "CONCURRENCY_EVENT", new long[]{0}));
                require("CHOP_CONTENTION".equals(event.get("event"))
                                && "p0".equals(event.get("actorId")) && "p1".equals(event.get("peerId")),
                        "Contention did not identify the blocked chef and board owner");

                room.handleChop(conn1, false);
                room.tick();
                require(board.getChopProgressMs() == 150, "Holding chef did not take over after release");
                require(field(board, "chopOwner") == chef0, "Release did not transfer ownership");
                room.handleChop(conn1, true);
                room.handleMove(conn0, 0, 0, 0);
                room.tick();
                require(board.getChopProgressMs() == 200, "Holding chef did not take over when owner turned away");

                room.handleMove(conn0, 0, 0, 180);
                room.tick();
                require(board.getChopProgressMs() == 250, "Returning chef accelerated an occupied board");
                room.detachPlayer(conn1, true);
                room.tick();
                require(board.getChopProgressMs() == 300, "Holding chef did not take over after disconnect");

                for (int i = 0; i < 34; i++) {
                    room.tick();
                }
                require(board.getItem().getType() == Item.Type.CHOPPED_TOMATO
                                && chef0.getItemsChopped() == 1 && chef1.getItemsChopped() == 0
                                && field(board, "chopOwner") == null,
                        "Chop completion was not credited once to the finishing chef");
            } finally {
                room.shutdown();
            }
        }
    }

    private static void testRoomResumeAndExpiry() throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             Socket first = new Socket("127.0.0.1", listener.getLocalPort());
             Socket acceptedFirst = listener.accept();
             Socket replacement = new Socket("127.0.0.1", listener.getLocalPort());
             Socket acceptedReplacement = listener.accept()) {
            replacement.setSoTimeout((int) TIMEOUT_MS);
            ClientConnection oldConn = new ClientConnection("original", acceptedFirst);
            ClientConnection newConn = new ClientConnection("replacement", acceptedReplacement);
            ManualRoom room = new ManualRoom();
            try {
                Player chef = room.addPlayer(oldConn);
                require(room.startGame(oldConn) == null, "Could not start resume test");
                room.handleMove(oldConn, 0, 0, 248.5);
                chef.setHeldItem(Item.of(Item.Type.BUN));
                room.suspendPlayer(oldConn);
                String token = (String) field(chef, "resumeToken");

                require(room.resumePlayer(newConn, token) == null, "Replacement socket could not resume");
                room.detachPlayer(oldConn, true);
                BufferedReader in = new BufferedReader(new InputStreamReader(replacement.getInputStream(), StandardCharsets.UTF_8));
                long[] sequence = {0};
                String sync = readBroadcast(in, "ROOM_SYNC", sequence);
                require(sync.contains("\"playerId\":\"original\"") && sync.contains("\"type\":\"BUN\"")
                                && sync.contains("\"facingDeg\":248.5") && "N".equals(chef.getFacing()),
                        "Resume lost the original chef, held item, or continuous facing angle");
                require(chef.getConnection() == newConn && !oldConn.isOpen(),
                        "The previous socket still owns the seat");

                long end = System.currentTimeMillis() + 90_000L;
                room.tickAt(end);
                readBroadcast(in, "GAME_OVER", sequence);
                require(!room.closeIfExpired(end), "An expired room closed with an active socket");
                room.detachPlayer(newConn, true);
                require(room.closeIfExpired(end), "An expired room with no sockets stayed open");
            } finally {
                room.shutdown();
            }
        }
    }

    private static void readGameStart(BufferedReader in, long[] lastSequence) throws Exception {
        for (int i = 0; i < 20; i++) {
            String line = in.readLine();
            require(line != null, "Socket closed before GAME_START");
            String type = broadcastType(line, lastSequence);
            require(!type.equals("STATE_SNAPSHOT") && !type.equals("GAME_EVENT"),
                    "Gameplay frame preceded GAME_START");
            if (type.equals("GAME_START")) {
                return;
            }
        }
        throw new AssertionError("No GAME_START frame");
    }

    private static String readBroadcast(BufferedReader in, String expectedType, long[] lastSequence) throws Exception {
        for (int i = 0; i < 4000; i++) {
            String line = in.readLine();
            require(line != null, "Socket closed before " + expectedType);
            if (expectedType.equals(broadcastType(line, lastSequence))) {
                return line;
            }
        }
        throw new AssertionError("Missing " + expectedType);
    }

    private static String broadcastType(String line, long[] lastSequence) throws Exception {
        Map<String, Object> message = MiniJson.parseObject(line);
        long sequence = ((Number) message.get("seq")).longValue();
        require(sequence > lastSequence[0], "Broadcast sequence went backwards");
        lastSequence[0] = sequence;
        return MiniJson.getString(message, "type", "");
    }

    private static void testRoomShutdownDuringReadWait() throws Exception {
        Room room = new Room("SHUTDOWN", 90);
        ReadersWritersLock lock = (ReadersWritersLock) field(room, "rwLock");
        Thread broadcaster = (Thread) field(room, "broadcasterThread");
        lock.startWrite();
        try {
            require(room.getBroadcastQueue().tryDeposit(new Room.Broadcast(new MiniJson.Obj().put("type", "TEST"), null, 0)),
                    "Could not wake broadcaster");
            await(() -> broadcaster.getState() == Thread.State.WAITING
                    && inMethod(broadcaster, "startReadInterruptibly"), "broadcaster read wait");
            new CheckedThread(room::shutdown).complete();
            require(!broadcaster.isAlive(), "Shutdown left broadcaster waiting for the room lock");
        } finally {
            lock.endWrite();
            room.shutdown();
        }
    }

    private static void testInterruptedSemaphoreWaits() throws Exception {
        CountingSemaphore semaphore = new CountingSemaphore(0);
        CheckedThread waiting = new CheckedThread(() -> {
            semaphore.P();
            require(Thread.currentThread().isInterrupted(), "P() lost the interrupt");
        });
        awaitWaiting(waiting);
        waiting.interrupt();
        await(() -> waiting.getState() == Thread.State.WAITING && !waiting.isInterrupted(),
                "uninterruptible waiter released the monitor again");
        new CheckedThread(semaphore::V).complete();
        waiting.complete();
        require(semaphore.availablePermits() == 0, "Wrong permit count after interruption");

        CheckedThread cancelled = new CheckedThread(() ->
                expectInterrupted(semaphore::PInterruptible, "interruptible head waiter"));
        awaitWaiting(cancelled);
        CheckedThread successor = new CheckedThread(semaphore::P);
        awaitWaiting(successor);
        cancelled.interrupt();
        cancelled.complete();
        synchronized (semaphore) {
            semaphore.V();
            require(!semaphore.tryP(), "tryP() barged ahead of a queued waiter");
        }
        successor.complete();
    }

    private static void testShiftReset() throws Exception {
        OrderBoard board = new OrderBoard();
        for (int i = 0; i < OrderBoard.MAX_ACTIVE_ORDERS; i++) {
            require(board.tryAddOrder(Recipe.BURGER, 0) != null, "Could not fill order board");
        }
        CheckedThread producer = new CheckedThread(() ->
                expectInterrupted(() -> board.addOrderBlocking(Recipe.SALAD, 0), "old producer"));
        awaitWaiting(producer);
        board.reset();
        producer.complete();
        require(board.getActiveCount() == 0, "Old producer added an order to the new shift");
        for (int i = 0; i < OrderBoard.MAX_ACTIVE_ORDERS; i++) {
            require(board.tryAddOrder(Recipe.SALAD, 0) != null, "A new-shift permit went missing");
        }
        require(board.tryAddOrder(Recipe.SALAD, 0) == null, "New shift exceeded order capacity");

        PlatePool pool = new PlatePool();
        require(pool.tryTakeCleanPlate(), "Could not take initial plate");
        pool.submitDirtyPlate();
        CheckedThread dishwasher = new CheckedThread(() ->
                expectInterrupted(() -> pool.washOnePlateBlocking(700), "old wash"));
        await(() -> dishwasher.getState() == Thread.State.TIMED_WAITING, "old wash in progress");
        pool.reset();
        require(pool.tryTakeCleanPlate(), "Could not take a new-shift plate");
        dishwasher.complete();
        require(pool.getCleanPlates() == 3 && pool.getWashingPlates() == 0, "Old wash credited the new pool");

        pool.submitDirtyPlate();
        CheckedThread interrupted = new CheckedThread(() ->
                expectInterrupted(() -> pool.washOnePlateBlocking(TIMEOUT_MS), "interrupted wash"));
        await(() -> interrupted.getState() == Thread.State.TIMED_WAITING, "wash waiting to be interrupted");
        interrupted.interrupt();
        interrupted.complete();
        new CheckedThread(() -> pool.washOnePlateBlocking(0)).complete();
        require(pool.getCleanPlates() == 4 && pool.getWashingPlates() == 0, "Cancelled wash lost a plate");
    }

    private static void testFifoAdmission() throws Exception {
        BinarySemaphore binary = new BinarySemaphore(true);
        checkExclusiveFifo(binary::P, binary::V);
        CountingSemaphore counting = new CountingSemaphore(1);
        checkExclusiveFifo(counting::P, counting::V);
        HWMutex hardware = new HWMutex();
        checkExclusiveFifo(() -> hardware.requestCS(0), () -> hardware.releaseCS(0));

        BoundedBuffer<Integer> buffer = new BoundedBuffer<>(1);
        buffer.deposit(1);
        CheckedThread producer = new CheckedThread(() -> buffer.deposit(2));
        awaitWaiting(producer);
        synchronized (field(buffer, "emptySlots")) {
            require(buffer.fetch() == 1, "Wrong buffer head");
            require(!buffer.tryDeposit(3), "Non-blocking producer overtook the waiting producer");
        }
        producer.complete();
        require(buffer.fetch() == 2, "Queued producer did not deposit");

        ReadersWritersLock rwLock = new ReadersWritersLock();
        List<Integer> admitted = Collections.synchronizedList(new ArrayList<>());
        List<CheckedThread> waiters = new ArrayList<>();
        rwLock.startWrite();
        try {
            for (int i = 0; i < 6; i++) {
                int id = i;
                CheckedThread waiter = new CheckedThread(() -> {
                    boolean read = id % 2 == 0;
                    if (read) {
                        rwLock.startRead();
                    } else {
                        rwLock.startWrite();
                    }
                    try {
                        admitted.add(id);
                    } finally {
                        if (read) {
                            rwLock.endRead();
                        } else {
                            rwLock.endWrite();
                        }
                    }
                });
                awaitWaiting(waiter);
                waiters.add(waiter);
            }
        } finally {
            rwLock.endWrite();
        }
        for (CheckedThread waiter : waiters) {
            waiter.complete();
        }
        require(admitted.equals(List.of(0, 1, 2, 3, 4, 5)), "Reader or writer was overtaken: " + admitted);

        ListQueue<Integer> queue = new ListQueue<>();
        int[] received = new int[3];
        CheckedThread first = new CheckedThread(() -> received[0] = queue.dequeue());
        awaitWaiting(first);
        CheckedThread second = new CheckedThread(() -> received[1] = queue.dequeueInterruptible());
        awaitWaiting(second);
        CheckedThread third = new CheckedThread(() -> received[2] = queue.dequeue());
        awaitWaiting(third);
        for (int i = 1; i <= received.length; i++) {
            queue.enqueue(i);
        }
        first.complete();
        second.complete();
        third.complete();
        require(received[0] == 1 && received[1] == 2 && received[2] == 3, "ListQueue waiter was overtaken");
    }

    private static void checkExclusiveFifo(Runnable acquire, Runnable release) throws Exception {
        List<Integer> admitted = Collections.synchronizedList(new ArrayList<>());
        List<CheckedThread> waiters = new ArrayList<>();
        acquire.run();
        try {
            for (int i = 0; i < 6; i++) {
                int id = i;
                CheckedThread waiter = new CheckedThread(() -> {
                    acquire.run();
                    try {
                        admitted.add(id);
                    } finally {
                        release.run();
                    }
                });
                awaitWaiting(waiter);
                waiters.add(waiter);
            }
        } finally {
            release.run();
        }
        for (CheckedThread waiter : waiters) {
            waiter.complete();
        }
        require(admitted.equals(List.of(0, 1, 2, 3, 4, 5)), "Semaphore or mutex waiter was overtaken: " + admitted);
    }

    private static void expectInterrupted(CheckedAction action, String name) throws Exception {
        try {
            action.run();
            throw new AssertionError("Expected cancellation of " + name);
        } catch (InterruptedException expected) {
            // The test expects this operation to be cancelled.
        }
    }

    private static Object field(Object owner, String name) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static boolean inMethod(Thread thread, String name) {
        for (StackTraceElement frame : thread.getStackTrace()) {
            if (frame.getMethodName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static void awaitWaiting(CheckedThread thread) throws InterruptedException {
        await(() -> thread.getState() == Thread.State.WAITING, "queued waiter");
    }

    private static void await(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("Timeout: " + description);
    }

    private static void require(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }

    /** Runs the real tick on request so earlier snapshots cannot enter the test stream. */
    private static final class ManualRoom extends Room {
        ManualRoom() {
            super("GUARANTEES", 90);
        }

        @Override
        public void stepSimulation(long dtMs, long nowMs) {
        }

        void tick() {
            tickAt(System.currentTimeMillis());
        }

        void tickAt(long nowMs) {
            super.stepSimulation(50, nowMs);
        }
    }

    private static final class CheckedThread extends Thread {
        private final CheckedAction action;
        private Throwable failure;

        CheckedThread(CheckedAction action) {
            this.action = action;
            setDaemon(true);
            start();
        }

        @Override
        public void run() {
            try {
                action.run();
            } catch (Throwable problem) {
                failure = problem;
            }
        }

        boolean isDone() {
            return !isAlive();
        }

        void complete() throws InterruptedException {
            join(TIMEOUT_MS);
            require(isDone(), "Worker did not complete");
            if (failure != null) {
                throw new AssertionError("Worker failed", failure);
            }
        }
    }
}
