# CONCURRENCY.md — Concurrency Scenarios & CMPE 436 Solutions

> **Living Document**: Every agent implementing or modifying backend code MUST keep this register synchronized with the actual Java classes under `server/src/undercooked/concurrency/` and `server/src/undercooked/game/`.

This document records every real concurrency problem occurring inside the **Undercooked** multiplayer Java server, the exact **CMPE 436** primitive implemented from scratch to solve it (with **zero** `java.util.concurrent.*` usage), the formal safety/liveness properties satisfied, and how each scenario is stress-tested.

---

## 1. Custom Synchronization Primitives Inventory

All primitives live in `server/src/undercooked/concurrency/` and mirror Vijay Garg's *Concurrent and Distributed Computing in Java* & Prof. Alper Şen's slides:

| Class / Interface | CMPE 436 Slide Reference | Implementation Basis | Where Used in Undercooked |
|---|---|---|---|
| `Util` (`myWait`, `mySleep`) | `lecture2.pdf` p.17, `lecture3` p.9 | Plain `Object.wait()` / `Thread.sleep()` wrappers | FIFO wait queues and course sleep helper |
| `Lock` (`requestCS`, `releaseCS`) | `lecture2.pdf` p.16 | Interface for software/HW mutexes | Implemented by `PetersonLock`, `BakeryLock`, `HWMutex` |
| `PetersonLock` | `lecture2.pdf` p.21 | 2-thread software mutex (`wantCS[]`, `turn`) with `volatile` holders | Two-thread course demonstration and stress test |
| `BakeryLock` | `lecture2.pdf` p.31–33 | N-thread Lamport's Bakery (`choosing[]`, `number[]`, immutable multi-digit tickets) | Per-station mutual exclusion (Chopping Boards, Stoves, Counters) |
| `TestAndSet` / `HWMutex` | `lecture2.pdf` p.41 | Synchronized `testAndSet(int)` with FIFO monitor admission | Course demonstration and tests |
| `BinarySemaphore` | `lecture3` p.9, 11 | Single permit on the counting semaphore monitor | Mutual exclusion for `RoomRegistry`, `OrderBoard`, `BoundedBuffer` |
| `CountingSemaphore` | `lecture3` p.10, 12 | FIFO queue, `synchronized`, predicate loop and `notifyAll()` | `BoundedBuffer` (`emptySlots`/`filledSlots`), Clean/Dirty Plate Pools |
| `BoundedBuffer<T>` | `lecture3` p.15–20 | Circular array + `CountingSemaphore` (`isFull`, `isEmpty`) + `BinarySemaphore` (`mutex`) | `BroadcastQueue` (MPSC event fan-out) & `OrderBoard` capacity gating |
| `ReadersWritersLock` | `lecture3` p.21–24 | FIFO monitor with adjacent reader batching | Shared room access, exclusive lifecycle changes and snapshots |
| `RoomStateMonitor` | `lecture3` p.38–58 | Java Monitor (`synchronized`, `while (!cond) wait()`, `notifyAll()`) | Room lobby readiness, pausing/waking room threads, clean shutdown |
| `LamportClock` | `lecture5-2.pdf`, `lecture10.pdf` | Monotonic logical timestamp per room | Sequence assigned by the broadcaster after dequeue |

> **Java Memory Model (JMM) Note on Software Locks (`PetersonLock`, `BakeryLock`)**:
> On real multi-core CPUs (such as the GCP VM), each software-lock slot publishes its value through a volatile field. Bakery publishes immutable digit arrays through `TicketSlot.value`, and Peterson publishes each intent flag through a volatile boolean. `Thread.yield()` is a scheduling hint.

---

## 2. Concurrency Scenarios in Undercooked

### Scenario C1 — Concurrent Client Connections (Explicit Multithreaded TCP Server)
- **Gameplay Trigger**: 2–4 mobile clients (plus multiple simultaneous rooms) connect to TCP port `6789`, continuously sending movement and interaction commands while receiving 20 Hz state snapshots.
- **Hazard**: A single-threaded `ServerSocket` loop (`lecture4-2.pdf` slide 49) blocks on one client's `readLine()` and freezes all other players.
- **CMPE 436 Solution**:
  - Main accept thread listens on `new ServerSocket(6789)`.
  - The accept thread is the sole owner of the player ID counter. It assigns an ID before starting the handler, which receives the ID through its `ClientConnection`.
  - On each `Socket conn = welcomeSocket.accept()`, explicitly spawns `new ClientHandlerThread(conn, server).start()` (`extends Thread`, no `ExecutorService`).
  - Each active `Room` explicitly spawns 4 dedicated worker threads:
    1. `GameTickThread` (20 Hz simulation: stove cooking/burning timers, order countdowns, movement integration).
    2. `OrderGeneratorThread` (Producer: generates timed customer orders).
    3. `DishwasherThread` (Resource recycler: washes dirty plates and returns clean plates).
    4. `RoomBroadcasterThread` (Consumer: drains `BroadcastQueue` and writes serialized frames to room sockets that are receiving updates).
  - One server-wide `RoomReaper` thread checks the directory once per second for rooms eligible to close.
- **Slide Ref**: `lecture4-2.pdf` p.33–50, `lecture2.pdf` p.4–9.
- **Properties**: Responsive concurrent I/O; clean thread lifecycle termination via `volatile boolean running` + `interrupt()` + `join()`.

---

### Scenario C2 — Contested Kitchen Station Access (Mutual Exclusion + Starvation-Freedom)
- **Gameplay Trigger**: Chef 0 and Chef 1 both stand next to **Stove #1** (which holds 1 cooked burger patty) and tap `GRAB` at the same millisecond — or both try to drop raw ingredients onto **Chopping Board #0** simultaneously.
- **Hazard**: Classic **Read-Modify-Write Race Condition** (`lecture2.pdf` p.11). Both threads read `station.item == COOKED_PATTY`, both assign it to their hands (item duplication!), or one overwrites the other's ingredient (lost update).
- **CMPE 436 Solution**:
  - Each stove, chopping board, and counter has its own **`BakeryLock(MAX_THREAD_SLOTS)`** (Lamport's Bakery Algorithm, `lecture2.pdf` p.31–33).
  - Why `BakeryLock` is ideal here: Every room has a small, strictly bounded thread count (`MAX_THREAD_SLOTS = 6`: player slots `0..3`, `GameTickThread = 4`, `DishwasherThread = 5`). Each thread has a fixed integer `threadSlotId` in `0..5`, directly solving Bakery's slide 38 caveat ("awkward for dynamic threads / large N").
  - `releaseCS(i)` clears the caller's ticket. Ticket assignment starts at `1` after all tickets are cleared. When a ticket reaches the largest digit value, its successor carries to another digit.
- **Chopping ownership and handoff**:
  - Each board stores a single `chopOwner` under its Bakery lock. After moving the chefs, `GameTickThread` processes each board once. The tick tries the current owner first. For a free board, the first eligible chef in seat order claims it.
  - `Room.tryAdvanceChop()` takes the player lock and then the board lock. It checks the held `CHOP` input, the facing target, the board owner, and the ingredient before adding one 50 ms step. A finishing step transforms the ingredient, clears ownership and progress, credits the finishing chef, and emits `CHOP_DONE`.
  - Releasing `CHOP` clears the chef's ownership under the player and board locks. The tick releases ownership if the chef no longer faces that board. Disconnect cleanup uses exclusive room access. The next eligible chef can keep holding `CHOP` and resume the same progress. Removing or replacing the ingredient clears ownership and resets progress.
  - With `--log-concurrency`, `[CHOP]` logs show which slot claims or releases the board, progress in milliseconds, and which slot finishes the ingredient. `[BAKERY]` logs mark station lock requests and successful pickups.
  - `requestCSAndGetBlocker()` records the first slot whose ticket made the caller wait. The room publishes `STATION_LOCK_WAIT` after releasing the station lock. The tick publishes `CHOP_CONTENTION` once per blocked chef and owner while they face the same board and hold `CHOP`, and publishes `CHOP_HANDOFF` when ownership resumes saved progress. The same event stream reports exhausted plate permits and the outcome of atomic serving.
  - The Bakery lock is released after each critical section. The recorded owner persists across ticks while eligible. The tick advances a board at most once, even when ownership changes during that tick.
- **Properties**:
  - With one active caller per slot, valid positive tickets, eventual scheduling, and finite critical sections, Bakery provides mutual exclusion, progress, and starvation freedom. Contenders are ordered by `(ticketNumber, threadSlotId)`.

---

### Scenario C3 — Timed Order Generation & Capacity Limit (Producer–Consumer Bounded Buffer)
- **Gameplay Trigger**: The kitchen's Order Board holds at most **`MAX_ACTIVE_ORDERS = 5`** tickets simultaneously. `OrderGeneratorThread` creates a new timed order every 12–16 seconds, while players deliver dishes (removing orders) or orders expire.
- **Hazard**: Without bounded coordination, the order board overflows indefinitely (unbounded growth) or `OrderGeneratorThread` wastes CPU busy-waiting when the board is full. Incorrect semaphore ordering (`mutex.P()` before `emptySlots.P()`) causes permanent deadlock (`lecture3` p.19).
- **CMPE 436 Solution**:
  - `OrderBoard` uses:
    - `CountingSemaphore emptySlots = new CountingSemaphore(5)` (blocks producer when 5 orders are active).
    - `BinarySemaphore mutex = new BinarySemaphore(true)` (protects the active order list).
  - **Producer (`OrderGeneratorThread`)**:
    1. Calls the current shift’s `emptySlots.PInterruptible()` **FIRST** (blocks without holding `mutex` when board is full!).
    2. Calls `mutex.PInterruptible()` and confirms the reservation still belongs to the current shift.
    3. Appends the new `Order` with a unique `orderId` and deadline.
    4. Calls `mutex.V()`.
  - Reset retires the old permit gate, wakes its waiters and starts a fresh gate for the new shift.
  - **Consumer (`ClientHandlerThread` on delivery / `GameTickThread` on expiry)**:
    - Acquires `mutex.P()`, removes matching or expired orders, returns the freed permits to that shift and calls `mutex.V()`.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.14–20 (Bounded Buffer Attempt 2 vs. Attempt 3 deadlock).
- **Invariant**: `0 <= activeOrders.size() <= 5`, and `activeOrders.size() + available permits + reserved permits == 5` within a live shift.

---

### Scenario C4 — Preventing Duplicate Order Completion & Expiry Races (Atomic Transaction)
- **Gameplay Trigger**:
  1. Chef A and Chef B both carry a finished `CHEESEBURGER` and press `SERVE` at the Serving Window at the exact same instant when only **one** `CHEESEBURGER` order is active.
  2. Chef A delivers `SALAD` at the exact millisecond `GameTickThread` checks whether that `SALAD` order's timer hit `0.0s`.
- **Hazard**: **Check-Then-Act Atomicity Violation** (`lecture3` p.66–67). If matching the order and marking it completed/scoring are split across two lock acquisitions, both chefs receive points for the same order, or an already-expired order gets double-processed.
- **CMPE 436 Solution**:
  - Entire sequence runs as a **single atomic transaction** under `OrderBoard.mutex`:
    ```text
    mutex.P()
      find oldest order matching dish where !order.completed && !order.expired
      if found:
        order.completed = true
        remove order from activeOrders
        teamScore += recipeBasePoints
        emptySlots.V()
      else:
        teamScore = max(0, teamScore - WRONG_DISH_PENALTY)
    mutex.V()
    ```
  - `GameTickThread.expireOrders()` uses the **exact same** `OrderBoard.mutex` to check `now >= order.deadline && !order.completed`, set `order.expired = true`, remove it, deduct the penalty, and then call `emptySlots.V()`.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.62–67 (Issue 1: Same Lock, Issue 2: Atomic Transactions).
- **Properties**: An order transitions into **at most one** terminal state (`COMPLETED` or `EXPIRED`), never both, never twice.

---

### Scenario C5 — Shared Clean Plate Pool & Dishwasher Recycling (Counting Semaphore + Event Ordering)
- **Gameplay Trigger**: Every recipe must be plated before serving. The kitchen has **`TOTAL_PLATES = 4`**. Serving a dish consumes a plate; `4.0` seconds later, a clean plate reappears at the `PLATE_DISPENSER`.
- **Hazard**: Unlimited plate duplication breaks game balance; polling in a loop to check if a dirty plate arrived wastes CPU.
- **CMPE 436 Solution**:
  - A `CountingSemaphore` signals dirty plates. A `BinarySemaphore` protects the plate counts:
    - `dirtyPlates = new CountingSemaphore(0)` — signals `DishwasherThread` (Event Ordering, `lecture3` p.12).
    - `cleanPlates` pool (starts at `4`) — checked non-blockingly by players (`tryTakeCleanPlate()`) so a player's TCP thread never freezes if all 4 plates are currently in use/washing; the player receives a `TOAST` event when no clean plate is available.
  - **`DishwasherThread` lifecycle**:
    1. Waits interruptibly on the current shift’s dirty-plate semaphore.
    2. Sleeps `4000ms` (simulating washing).
    3. Verifies the shift under the plate mutex, then credits the clean plate and emits `PLATE_RETURNED`. Interrupting an in-progress wash returns its dirty permit to the same shift. Reset retires that shift’s semaphore.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.8–12 (Counting Semaphores & Event Ordering).
- **Invariant**: `platesInDispenser + platesOnCountersOrInHands + platesBeingWashed == TOTAL_PLATES (4)`.

---

### Scenario C6 — Multi-Resource Actions & Plating/Swapping (Deadlock Prevention via Lock Ordering)
- **Gameplay Trigger**: A player interacts with a station while holding an item — modifying **both** the `Player` inventory state AND the `Station` state atomically (e.g., combining a `COOKED_PATTY` in hand with a `PLATE(BUN)` on `Counter #3`, or swapping items between hand and station, or transferring from `Stove #1` directly onto a plated counter).
- **Hazard**: **Deadlock via Circular Wait** (`lecture3` p.28–33, `lecture4-1-deadlock.pdf` p.6–15). If Thread 1 holds `Lock(A)` and requests `Lock(B)` while Thread 2 holds `Lock(B)` and requests `Lock(A)`, both threads block forever.
- **CMPE 436 Solution**:
  - **Deadlock Prevention by Breaking Circular Wait (Total Linear Ordering)**:
    - Every lockable game object has a unique, immutable integer `resourceId`:
      - Player inventories: `0 .. 3`
      - Kitchen stations: `10 .. 49`
    - Gameplay guards position, movement input, and direction with the player lock. If both player and station state are needed, it acquires the lower-ID player lock first. The tick releases its initial board-only owner lookup before acquiring both locks for chopping. `ResourceLocker` releases each lock in `finally`.
  - Ingredient crates create fresh items and trash only discards or empties held items. These interactions use `ResourceLocker.withLock()` for the player alone, so two chefs can use the same crate or bin without a shared station lock.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.31, 33; `lecture4-1-deadlock.pdf` p.9, 15.
- **Proof**: Since every edge in the Wait-For / Resource Allocation Graph points strictly from lower `resourceId` to higher `resourceId`, no directed cycle can exist → **Deadlock is structurally impossible**.

---

### Scenario C7 — Event Broadcast Pipeline (Multi-Producer Single-Consumer `BoundedBuffer`)
- **Gameplay Trigger**: Up to 4 `ClientHandlerThread`s + `GameTickThread` + `OrderGeneratorThread` + `DishwasherThread` all generate outbound messages (state snapshots, chop sound triggers, order alerts, score popups) that must be sent over TCP sockets to every player in the room.
- **Hazard**: Writing to slow mobile TCP sockets inside a station or order critical section can stall game simulation. Splitting a JSON message and its newline across writes lets another sender insert text between them.
- **CMPE 436 Solution**:
  - Each room owns a `BoundedBuffer<Room.Broadcast> broadcastQueue` (capacity `64`) built with our custom `CountingSemaphore` (`emptySlots`, `filledSlots`) + `BinarySemaphore` (`mutex`), strictly using Attempt 2 ordering (`lecture3` p.18).
  - Producers enqueue with `tryDeposit()`. A full queue drops the message. Socket I/O stays on the broadcaster or on the direct-reply path outside gameplay locks.
  - After dequeue, the sole broadcaster assigns `seq` and writes the JSON line to each connected client. Accepted broadcasts are numbered in FIFO delivery order. Direct replies use `ClientConnection.sendLine()` too.
  - A targeted `ROOM_SYNC` uses the same queue and sequence as normal frames. The room reserves a position under exclusive access and captures the authoritative state there. A full queue returns `SYNC_BUSY` so the client can retry. The broadcaster skips paused sockets until the matching sync is dequeued. A generation counter prevents an earlier sync from undoing a later suspend.
  - Each connection synchronizes the complete write and flush on its `BufferedWriter`. Direct replies and broadcast frames share that monitor. TCP ping samples use probe IDs and the client's round-trip elapsed time, which the server publishes alongside player state.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.14–20, 61.

---

### Scenario C8 — Coherent Snapshots and Room Access (Readers–Writers Lock)
- **Gameplay Trigger**: `GameTickThread` / `RoomBroadcasterThread` (and late-joining/syncing clients) need a consistent snapshot of the room (all players, stations, items, orders, score) so an item never appears duplicated both in a chef's hand and on a counter in the same frame.
- **Hazard**: Reading mutable room structures concurrently with structural updates causes `ConcurrentModificationException` or torn snapshots. A naive mutex blocks concurrent readers unnecessarily, while a reader-preferred RW lock (`lecture3` p.23) can starve writers.
- **CMPE 436 Solution**:
  - `ReadersWritersLock` queues readers and writers together. A writer waits for active readers to leave. Readers at the head can join an existing read group until a writer reaches the head.
  - Gameplay holds shared room access and acquires individual player and station locks. The tick releases shared access before acquiring exclusive access for the snapshot, so an item transfer cannot fall between copying the player's inventory and the station. The snapshot holds the order lock while reading plate counts, in ascending lock order.
  - The broadcaster requests room read access interruptibly. On shutdown it can leave the queue even if a writer still holds access.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.21–24, 38–58.

---

### Scenario C9 — Room Lobby Lifecycle & Thread Coordination (Java Monitor)
- **Gameplay Trigger**: Players join a room (`WAITING`), toggle `READY`, host starts the round (`PLAYING`), round timer reaches `0` (`FINISHED`), and players optionally click `PLAY_AGAIN`.
- **Hazard**: Worker threads (`GameTickThread`, `OrderGeneratorThread`, `DishwasherThread`) spinning in `while (state != PLAYING);` burn 100% CPU; using `if (state != PLAYING) wait();` suffers from spurious wakeups and Mesa-monitor race conditions (`lecture3` p.55–57).
- **CMPE 436 Solution**:
  - **`RoomStateMonitor`**:
    - `synchronized boolean waitUntilPlaying()`: calls interruptible `wait()` while the state is `WAITING` or `FINISHED` (`lecture3` p.57).
    - `synchronized void transitionTo(State next)` updates state and calls `notifyAll()`. Shift finish interrupts the order generator and dishwasher before releasing the room write lock. Worker events check the playing state and interrupt flag under shared room access. A new shift publishes its start frame before waking workers.
- **Slide Ref**: `lecture3-semaphore-monitor.pdf` p.38–58, 71.

---

### Scenario C10 — Global Room Registry (Server-Wide Mutual Exclusion)
- **Gameplay Trigger**: Multiple `ClientHandlerThread`s simultaneously execute `CREATE_ROOM`, `LIST_ROOMS`, `JOIN_ROOM`, or disconnect cleanup.
- **Hazard**: Two players racing to take seat #4 of a room can both pass `players.size() < 4`, overflowing the room; creating duplicate room codes concurrently.
- **CMPE 436 Solution**:
  - `RoomRegistry` guards its `LinkedHashMap<String, Room>` with a custom **`BinarySemaphore registryMutex = new BinarySemaphore(true)`** (always released in `finally`).
  - A transport failure reserves the chef’s seat and inventory. Suspend and disconnect clear movement and release chopping ownership under room write access. A replacement socket claims the same seat with its resume token under that same lock. Commands and cleanup check socket identity while holding room access so the previous handler cannot reuse the slot after replacement.
  - The reaper snapshots the registry and releases its semaphore before checking rooms. A room transitions to `CLOSED` under its write lock only after the shift ends and no seat has a live socket. An empty waiting lobby uses its selected shift length as a grace period. The registry then removes the same room instance and shuts down the workers outside the registry lock.

---

## 3. Lock Hierarchy and Circular Wait

To prevent circular wait among ordered application locks, nested acquisition follows this hierarchy. Threads acquire locks at a higher level, with strictly ascending `resourceId` for multiple Level 2 locks.

```text
Level 0: RoomRegistry.registryMutex (BinarySemaphore)
           └─ NEVER holds any room/station/order lock inside
Level 1: Room.rwLock (ReadersWritersLock) & Room.stateMonitor (Java Monitor)
           └─ Acquired before touching room entities
Level 2: Entity Locks (Player 0..3, lock-bearing Station 10..49 — BakeryLock)
           └─ Multiple Level-2 locks ALWAYS acquired in strictly ascending resourceId order
Level 3: OrderBoard.mutex (BinarySemaphore)
           └─ Atomic order changes and snapshots. Capacity waits happen before acquiring this lock
Level 4: PlatePool.mutex (BinarySemaphore)
           └─ Non-blocking plate count update; NEVER calls blocking dirtyPlates.P() while held
Level 5: BroadcastQueue.mutex (BinarySemaphore)
           └─ Leaf lock — NEVER acquires any other application lock inside
```

**Critical Non-Blocking Rule for Blocking Semaphores**:
- `OrderBoard.emptySlots.P()` is called **only** by `OrderGeneratorThread` when holding **zero** other locks.
- `PlatePool.dirtyPlates.P()` is called **only** by `DishwasherThread` when holding **zero** other locks.
- `BroadcastQueue.filledSlots.P()` is called **only** by `RoomBroadcasterThread` when holding **zero** other locks.
- Socket writes run outside the gameplay lock hierarchy. `ClientConnection` uses the writer monitor to serialize each complete line and its flush.
- Player handlers use non-waiting capacity checks for game resources. They can still wait for lock acquisition and socket writes.

The hierarchy rules out circular wait among ordered acquisitions. Interruptible waits remove cancelled entries. Uninterruptible waits remember interrupts and restore the flag after admission, so a waiter releases the monitor while its condition is false.

---

## 4. Verification & Stress-Testing Results

All concurrency primitives, gameplay race conditions, and raw TCP networking are implemented in plain Java (verified `0` occurrences of `java.util.concurrent`) and tested via `cd server && make test` (`undercooked.tests.ConcurrencyTestSuite`):

1. **`MutexStressTest`** (`server/src/undercooked/tests/MutexStressTest.java`) — **PASSED ✅**:
   - `PetersonLock` (`N=2`, 100,000 increments) → exact count, zero mutex violations.
   - `BakeryLock` (`N=6`, 120,000 increments) → exact count, zero mutex violations.
   - `HWMutex` / `TestAndSet` (`N=6`, 120,000 increments) → exact count, zero mutex violations.
   - `BinarySemaphore` (`N=6`, 120,000 increments) → exact count, zero mutex violations.
   - `ResourceLocker` ordered transfers (`N=6`, opposing `(a,b)` vs `(b,a)` pairs) → zero deadlock, total items conserved (`400`).
   - `LamportClock` (`N=6`, 60,000 ticks) → strictly monotonic final time `60,000`.
2. **`BoundedBufferStressTest`** (`server/src/undercooked/tests/BoundedBufferStressTest.java`) — **PASSED ✅**:
   - `BoundedBuffer` (`4P/4C`, `cap=8`, `40,000` items) → exact checksum, zero loss, zero duplicates, zero deadlock.
   - `CountingSemaphore` (`permits=4`, `8` threads) → `maxConcurrent == 4 <= 4`.
   - `ListQueue` Monitor (`4P/4C`, `32,000` items) → exact delivery.
3. **`ReadersWritersStressTest`** (`server/src/undercooked/tests/ReadersWritersStressTest.java`) — **PASSED ✅**:
   - FIFO `ReadersWritersLock` (`6R/3W`, `24,000` writes) → concurrent readers, zero torn reads, and all test writers completed.
4. **`DuplicateOrderRaceTest`** (`server/src/undercooked/tests/DuplicateOrderRaceTest.java`) — **PASSED ✅**:
   - Three consecutive on-time burger deliveries, including one just before expiry, each award the fixed recipe points.
   - `4` chefs racing for `1` active `BURGER` order across `300` rounds → strictly `1` winner every round.
   - Simultaneous completion vs. expiry race across `200` rounds → strictly `1` outcome per round (zero double outcomes).
   - `OrderBoard` producer blocking → `OrderGenerator` genuinely blocked at `5/5` and unblocked on `emptySlots.V()`.
5. **`StationContentionTest`** (`server/src/undercooked/tests/StationContentionTest.java`) — **PASSED ✅**:
   - `4` chefs racing for `1` cooked patty on `Stove #0` across `400` rounds → strictly `1` pickup, zero duplication.
   - `PlatePool` + `DishwasherThread` across `160` served dishes → `cleanPlates == 4/4` conserved.
   - A separate two-chef `Room.handleInteract()` check covered all five crates and the trash bin. Both chefs received distinct items from each crate. At the bin one chef emptied and kept a plate while the other discarded an ingredient.
6. **`TcpLoadTest`** (`server/src/undercooked/tests/TcpLoadTest.java`) — **PASSED ✅**:
   - `8` concurrent raw TCP `Socket` clients across `2` rooms → lobby, start, concurrent `MOVE`/`INTERACT`/`CHOP`, monotonically ordered `STATE_SNAPSHOT`s, `0` leaked connections on disconnect.
   - The local launcher advertised the Mac’s eduroam IPv4 address on TCP `6789`. A physical iPhone reached that port, and two raw TCP game clients joined the same room through the advertised address and started a shift.
   - In a separate OpenJDK 21 loopback check, `32` simultaneous TCP clients received distinct IDs from `p1` through `p32`.
   - A separate OpenJDK 21 loopback check had two threads call `sendLine()` on the same connection. All `4,000` JSON lines arrived intact and in per-sender order, including UTF-8 payloads larger than the writer buffer.
   - A two-client TCP loopback check moved chefs by `MOVE`, picked up and dropped a tomato by `INTERACT`, and held `CHOP` on both clients. While both held, each snapshot added 2.5 percentage points of chopping progress. After the first chef released, the second received credit in `CHOP_DONE` and the board snapshot showed `CHOPPED_TOMATO`.
   - An iPhone SE simulator and a second loopback client held CHOP on the same board. The warning identified the owner and waiter, and the detail stayed open after the warning expired. Backgrounding the app with an interrupted socket resumed the same room through a new TCP connection.
   - A loopback run with `--log-concurrency` recorded two requests for the same stove and one successful pickup. On the chopping board, the release and takeover both reported 650 milliseconds of progress.

7. **`ConcurrencyGuaranteesTest`** — targeted regressions on JDK 21:
   - **Mutual exclusion.** Seed the first held Bakery ticket at `Integer.MAX_VALUE`. The next ticket carries to a new digit and its owner enters only after release. A room test changes the interaction target under the player lock and checks that each TCP snapshot shows a transferred item exactly once.
   - **Chopping handoff.** Two chefs hold `CHOP` at the same tomato. Check the 50 ms per-tick limit, progress retention when the owner releases, turns away, or disconnects, and a single completion credited to the finishing chef.
   - **Room lifetime.** Suspend a chef with an item and a non-cardinal facing angle, resume from a second TCP socket, and run late cleanup from the old connection. Confirm the same player ID and inventory, a sequenced sync, and cleanup only after the shift expires and the replacement disconnects.
   - **Progress.** Shut down a real room while its broadcaster waits behind an exclusive writer. Verify termination while the writer still holds access. Interrupt a semaphore waiter, confirm a release can enter the monitor, and confirm an interruptible cancellation advances the queue. Reset with an old order producer blocked and a dishwashing operation in flight. The new shift retains its full order capacity and plate invariant.
   - **Starvation-freedom.** Queue waiters in a known order behind a held lock or empty resource. Verify admission order for both semaphores, `BoundedBuffer`, alternating readers and writers, `ListQueue` consumers, and the test-only `HWMutex`. Verify that `tryP()` and `tryDeposit()` cannot overtake registered waiters.
   - **Broadcast order.** On a real TCP connection, verify `GAME_START` precedes gameplay frames and that observed broadcast sequence numbers increase.

### Four chefs, one counter, four plates

`ConcurrencyGuaranteesTest.testFourChefPlateRelay` starts one room with four player connections. In each of 100 rounds, all four chefs take plates, then all try to deposit theirs on one counter. The one empty-handed chef retrieves the counter plate while the other three return theirs to the dispenser. The last chef returns the fourth plate. Each round starts from the state left by the previous one.

A monitor opens each phase once the four player threads and the test tick have arrived. The player threads call the real room movement and interaction methods. The test schedules one simulation tick alongside them (the scheduler decides who runs first), then another after joining all four. It reads both snapshots from all four loopback TCP sockets. On every snapshot, it checks four distinct chef identities, counts empty plates in hands, on the counter and in the dispenser, requires the sum to equal four and verifies zero plates are washing. At each phase boundary it also checks the expected split. Each socket must receive increasing sequence numbers, and all four copies of a snapshot must match exactly.

Three full suite runs in separate OpenJDK 21 JVMs produced these observations. Run `make -C server test` to reproduce one trial.

| Observed check | Run 1 | Run 2 | Run 3 |
|---|---:|---:|---:|
| Rounds finishing with four clean plates and empty hands | 100/100 | 100/100 | 100/100 |
| Snapshots conserving all four plates | 800/800 | 800/800 | 800/800 |
| Four-client snapshot sets with identical contents | 800/800 | 800/800 | 800/800 |
| Separate stove race rounds with exactly one pickup | 400/400 | 400/400 | 400/400 |
| Separate four-delivery races with exactly one match | 300/300 | 300/300 | 300/300 |
| Separate delivery-versus-expiry races (served / expired) | 99 / 101 | 94 / 106 | 100 / 100 |

The relay checked 2,400 room snapshots, each delivered to four sockets (9,600 client copies). Input calls run in-process and output travels over local TCP. The separate `TcpLoadTest` also sends input over TCP. These runs measure correctness under the tested schedules.

### Assumptions for the three properties

- Mutual exclusion assumes correct acquisition/release pairing and one active caller per Bakery or Peterson slot. Software-lock ticket digits are immutable once published.
- Progress and starvation-freedom assume runnable threads are eventually scheduled, critical sections terminate, and the requested condition eventually permits the operation. FIFO admission prevents overtaking after registration. In a readers-writers queue, each head reader can join the current reader group, and a head writer enters after that group drains.
- A producer may wait while capacity is exhausted and a consumer may wait for data. Socket delivery depends on peer and network progress. These are outside the application-lock fairness guarantee.
