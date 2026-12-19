package io.ratebraid.core;

import java.util.concurrent.locks.AbstractQueuedSynchronizer;

/**
 * Exclusion of a pool or selected slots without acquiring peer mutexes.
 * Local entry publishes the slot BEFORE checking the gate. A writer
 * selects the slot BEFORE testing for activity.
 * Both use volatile accesses, including AQS state. Thus an admitted reader
 * either releases before its slot is observed idle or the writer waits.
 * A later entrant cannot touch credit until the writer reopens.
 */
final class EscrowGate {
    private final Slot writer = new Slot();
    private final Slot[] slots;
    private final boolean selective;
    private volatile long selected;
    private int borrower;
    private long visits;

    EscrowGate(int workers) {
        this(workers, false);
    }

    EscrowGate(int workers, boolean selective) {
        this.selective = selective;
        slots = new Slot[workers];
    }

    // Allocate alongside each shard to separate frequently written slot states.
    void initialize(int worker) {
        slots[worker] = new Slot();
    }

    void enter(int worker) {
        Slot slot = slots[worker];
        for (;;) {
            slot.acquire(1);
            if (selective ? (selected & (1L << worker)) == 0 : !writer.busy()) {
                return;
            }
            slot.release(1);
            // Drop the slot before waiting. Incremental mixed paths rank scalar locks first.
            if (selective) {
                awaitRelease(worker);
            } else {
                writer.awaitIdle();
            }
        }
    }

    void leave(int worker) {
        slots[worker].release(1);
    }

    // Only the coordinator updates the mask. The worker announces itself
    // before validation, just as in the pool-wide protocol. A worker that
    // races a visit waits only for its own bit to clear.
    void begin(int worker) {
        writer.acquire(1);
        borrower = worker;
        selected = 1L << worker;
        slots[worker].awaitIdle();
        visits++;
    }

    void visit(int peer) {
        selected = (1L << borrower) | (1L << peer);
        slots[peer].awaitIdle();
        visits++;
    }

    void releasePeer(int peer) {
        selected = 1L << borrower;
        signal(peer);
    }

    void finish() {
        selected = 0;
        signal(borrower);
        writer.release(1);
    }

    long visits() {
        return visits;
    }

    private void awaitRelease(int worker) {
        Slot slot = slots[worker];
        boolean interrupted = false;
        synchronized (slot) {
            for (;;) {
                slot.waiting = true;
                if ((selected & (1L << worker)) == 0) {
                    break;
                }
                try {
                    slot.wait();
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void signal(int worker) {
        Slot slot = slots[worker];
        if (slot.waiting) {
            synchronized (slot) {
                slot.waiting = false;
                slot.notifyAll();
            }
        }
    }

    // Called only for grant changes while already owning the writer.
    void fenceGrant() {
        selected = -1L;
        for (Slot slot : slots) {
            slot.awaitIdle();
        }
    }

    void resumePeers() {
        selected = 1L << borrower;
        for (int i = 0; i < slots.length; i++) {
            if (i != borrower) {
                signal(i);
            }
        }
    }

    void close() {
        writer.acquire(1);
        if (selective) {
            selected = -1L;
        }
        for (Slot slot : slots) {
            slot.awaitIdle();
        }
    }

    void open() {
        if (selective) {
            selected = 0;
            for (int i = 0; i < slots.length; i++) {
                signal(i);
            }
        }
        writer.release(1);
    }

    // Sequential test driver only. Count mutexes, never shared observations.
    int exclusiveCount() {
        int count = writer.busy() ? 1 : 0;
        for (Slot slot : slots) {
            if (slot.busy()) {
                count++;
            }
        }
        return count;
    }

    // Exclusive state is the local mutex and the activity announcement.
    // Shared mode is only a condition wait. The writer never claims a slot.
    private static final class Slot extends AbstractQueuedSynchronizer {
        private volatile boolean waiting;
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean tryAcquire(int ignored) {
            return compareAndSetState(0, 1);
        }

        @Override
        protected boolean tryRelease(int ignored) {
            setState(0);
            return true;
        }

        @Override
        protected int tryAcquireShared(int ignored) {
            return getState() == 0 ? 1 : -1;
        }

        @Override
        protected boolean tryReleaseShared(int ignored) {
            return true;
        }

        boolean busy() {
            return getState() != 0;
        }

        void awaitIdle() {
            if (busy()) {
                acquireShared(1);
                // Propagate to an exclusive waiter queued behind the observer.
                releaseShared(1);
            }
        }
    }
}
