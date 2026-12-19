package io.ratebraid.core;

import java.util.concurrent.locks.AbstractQueuedSynchronizer;

/**
 * Pool-wide exclusion without taking ownership of peer slots. Local entry
 * publishes the slot BEFORE reading closed. A writer closes BEFORE scanning.
 * Both use volatile accesses, including AQS state. Thus an admitted reader
 * either releases before its slot is observed idle or the writer waits.
 * A later entrant cannot touch credit until the writer reopens.
 */
final class EscrowGate {
    private final Slot writer = new Slot();
    private final Slot[] slots;

    EscrowGate(int workers) {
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
            if (!writer.busy()) {
                return;
            }
            slot.release(1);
            // Never wait for a writer with a worker or scalar lock held.
            writer.awaitIdle();
        }
    }

    void leave(int worker) {
        slots[worker].release(1);
    }

    void close() {
        writer.acquire(1);
        for (Slot slot : slots) {
            slot.awaitIdle();
        }
    }

    void open() {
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
