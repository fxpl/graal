/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.truffle.espresso.memory.linear;

import java.lang.reflect.Array;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.oracle.truffle.espresso.impl.Field;
import com.oracle.truffle.espresso.memory.ConflictingLocations;
import com.oracle.truffle.espresso.memory.ModelEvents;
import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.versions.VersionStats;
import com.oracle.truffle.espresso.memory.versions.clock.Epoch;
import com.oracle.truffle.espresso.memory.versions.snapshot.Snapshot;
import com.oracle.truffle.espresso.memory.versions.snapshot.SnapshotSyncState;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedArrayChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedFieldChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.Treap;
import com.oracle.truffle.espresso.memory.versions.workspace.ArrayChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.FieldChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.ObjectChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.ValueVersion;
import com.oracle.truffle.espresso.memory.versions.workspace.Workspace;
import com.oracle.truffle.espresso.meta.EspressoError;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;

/**
 * A guest thread's view in the linear model, on the global history kept as snapshots: the thread's sync
 * state holds its base, the snapshot the global head was when the thread last moved to it, and the view
 * keeps working copies of what the thread has accessed, with its unpushed writes marked. Owned by one
 * guest thread.
 */
final class LinearSnapshotView implements LinearView {

    // the global history's sync state, whose snapshot is the global head
    private final SnapshotSyncState global;

    // this thread's sync state, whose snapshot is the thread's base, bound on first use
    private SnapshotSyncState unboundOrState;
    private final Supplier<SyncState<?>> bindState;

    // Set when the thread starts (or, for the thread that runs main, when versioning is turned on).
    // A read before then would see version 0 regardless of the global history, so accesses assert it.
    private boolean activated;

    // this thread's working copies, with its unpushed writes marked
    private final Workspace workspace = new Workspace();

    // the epoch of this thread's last commit, ticked for each, so no two commits share one
    private Epoch epoch;

    // A count shared between views for the number of objects purged,
    // and the number we saw at the last purge
    private final AtomicLong deadObjectCount;
    private long deadSetSizeAtLastPurge;

    // the share of a snapshot that must have died since the last purge before it is walked
    private static final double PURGE_FRACTION = 0.125;

    // the representation's stats, told as this thread begins and ends
    private final VersionStats<?, ?> stats;

    LinearSnapshotView(Supplier<SyncState<?>> bindState, SnapshotSyncState global, AtomicLong deadObjectCount, Epoch start, VersionStats<?, ?> stats) {
        this.bindState = bindState;
        this.global = global;
        this.deadObjectCount = deadObjectCount;
        this.epoch = start;
        this.stats = stats;
    }

    /** This thread's sync state, bound on first use, which holds the thread's base. */
    private SnapshotSyncState state() {
        SnapshotSyncState s = unboundOrState;
        if (s == null) {
            SyncState<?> bound = bindState.get();
            assert bound != null : "binding a view produced no sync state";
            // every sync state under this view's model was made by LinearSnapshotRepresentation, so it holds snapshots
            s = (SnapshotSyncState) bound;
            unboundOrState = s;
        }
        return s;
    }

    @Override
    public void activate() {
        activated = true;
        stats.threadBegan();
    }

    // the working value, else the base's, else version 0 in the raw slot
    @Override
    public Object readField(StaticObject holder, Field field) {
        assert activated : "a read through a view before its thread started";
        Object value = workspace.workingField(holder, field);
        if (value != null) {
            ModelEvents.workingFieldHit();
            return value;
        }

        Snapshot base = state().get();
        value = base.get(holder.getObjectNumber()) instanceof StampedFieldChanges f ? ValueVersion.unwrap(f.value(field)) : null;
        ModelEvents.snapshotRead(value != null);

        if (value == null) {
            value = field.getRawValue(holder);
        }

        workspace.addWorkingField(holder, field, value);
        return value;
    }

    // into the working copy only, the global head changes when the write is pushed
    @Override
    public void writeField(StaticObject holder, Field field, Object value) {
        assert activated : "a write through a view before its thread started";
        workspace.writeField(holder, field, value);
    }

    @Override
    public Object arrayForRead(StaticObject array, int from, int to) {
        assert activated : "a read through a view before its thread started";
        return workingArray(array);
    }

    @Override
    public Object arrayForWrite(StaticObject array, int from, int to) {
        assert activated : "a write through a view before its thread started";
        Object working = workingArray(array);
        workspace.writeArray(array, from, to);
        return working;
    }

    // the working array, else version 0 with the base's writes copied over it
    private Object workingArray(StaticObject array) {
        Object working = workspace.workingArray(array);
        if (working != null) {
            ModelEvents.workingArrayHit();
            return working;
        }

        ModelEvents.workingArrayBuilt();
        working = array.copyOfRawArray(array.getKlass().getLanguage());
        if (state().get().get(array.getObjectNumber()) instanceof StampedArrayChanges a) {
            a.applyTo(working);
        }

        workspace.addWorkingArray(array, working);
        return working;
    }

    // the global head, read under the global lock so a head another thread set is seen whole
    private Snapshot head() {
        synchronized (global) {
            return global.get();
        }
    }

    // nothing yet, linear commits only at a push, so a pull has nothing of its own to do early
    @Override
    public void beforePull() {
    }

    @Override
    public ConflictingLocations pull() {
        return pull(Map.of());
    }

    // collected is push's copy of staging, so a write dropped for theirs is dropped from it too
    private ConflictingLocations pull(Map<ObjectNumber, ObjectChanges> collected) {
        Snapshot base = state().get();
        Snapshot head = head();
        if (head == base) {
            return ConflictingLocations.NONE;
        }

        if (!workspace.hasStaged()) {
            // nothing staged can conflict, so the head is taken whole, and the working copies, read from the base, go
            state().set(head);
            workspace.clear();
            return ConflictingLocations.NONE;
        }

        // the head grew from the base by later commits alone, so what differs is what they wrote
        Map<ObjectNumber, ObjectChanges> since = changesSince(base, head);

        Map<ObjectNumber, ConflictingLocations.FieldSlots> fieldConflicts = new HashMap<>();
        Map<ObjectNumber, BitSet> arrayConflicts = new HashMap<>();
        Map<ObjectNumber, BitSet> takenFromTheirs = new HashMap<>();
        since.forEach((number, changes) -> {
            if (changes instanceof FieldChanges f) {
                // the slots both a later commit and staging wrote
                BitSet both = workspace.stagedFields(number);
                both.and(f.written());
                for (int slot = both.nextSetBit(0); slot >= 0; slot = both.nextSetBit(slot + 1)) {
                    Field field = f.field(slot);
                    if (field.isResolvedByTheirs()) {
                        takenFromTheirs.computeIfAbsent(number, n -> new BitSet()).set(slot);
                    } else {
                        ConflictingLocations.FieldSlots.add(fieldConflicts, number, f.table(), slot);
                    }
                }
            } else if (changes instanceof ArrayChanges a) {
                BitSet both = workspace.stagedElements(number);
                both.and(a.written());
                if (!both.isEmpty()) {
                    arrayConflicts.computeIfAbsent(number, n -> new BitSet()).or(both);
                }
            }
        });

        if (!fieldConflicts.isEmpty() || !arrayConflicts.isEmpty()) {
            return new ConflictingLocations(fieldConflicts, arrayConflicts);
        }

        // no conflicts, so now drop our writes to fields that take theirs, from staging and from push's copy
        takenFromTheirs.forEach((number, slots) -> {
            workspace.unstage(number, slots);
            if (collected.get(number) instanceof FieldChanges staged) {
                staged.remove(slots);
                if (staged.isEmpty()) {
                    collected.remove(number);
                }
            }
        });

        // the later writes replace what the working copies read from the base, which overlaps staging only
        // where staging was just dropped for theirs
        since.forEach(workspace::applyPulled);
        state().set(head);
        return ConflictingLocations.NONE;
    }

    // nothing yet
    @Override
    public void afterPush() {
    }

    @Override
    public ConflictingLocations push() {
        ConflictingLocations conflicts = pull();
        if (!conflicts.isEmpty()) {
            return conflicts;
        }

        // copied, they stay staged until the commit is on the head, as a conflict must leave staging untouched
        Map<ObjectNumber, ObjectChanges> changes = workspace.stagedChanges();
        if (changes.isEmpty()) {
            return ConflictingLocations.NONE;
        }

        // The new head is built from the base outside the lock, and set under it only if the head is still the
        // base. If another push moved the head meanwhile, pull up to it (usually a commit or two) and build again
        while (true) {
            Snapshot base = state().get();
            long deadCount = deadObjectCount.get();
            // deaths are counted across the program, so this overstates how much of the snapshot is dead
            boolean isPurgeDue = deadCount - deadSetSizeAtLastPurge >= base.size() * PURGE_FRACTION;
            Snapshot from = isPurgeDue ? purged(base) : base;
            epoch = epoch.tick();
            Snapshot next = from.withChangesAt(changes, epoch);

            boolean isSet = false;
            synchronized (global) {
                if (global.get() == base) {
                    global.set(next);
                    isSet = true;
                }
            }
            if (isSet) {
                state().set(next);
                if (isPurgeDue) {
                    deadSetSizeAtLastPurge = deadCount;
                }
                break;
            }

            conflicts = pull(changes);
            if (!conflicts.isEmpty() || changes.isEmpty()) {
                return conflicts;
            }
        }

        workspace.commitStaged();
        return ConflictingLocations.NONE;
    }

    // base without the objects that have died, for the span of the walk in the stats
    private static Snapshot purged(Snapshot base) {
        ModelEvents.Purge span = new ModelEvents.Purge();
        span.begin();
        Snapshot live = base.withoutDead();
        span.commit();
        return live;
    }

    // the thread's last epoch as it ends, for the stats, then its last writes pushed
    @Override
    public ConflictingLocations end() {
        ModelEvents.threadClock(epoch.entries());
        stats.threadEnded();
        return push();
    }

    // the writes head holds that base does not, per object, the head having grown from base by later commits
    private static Map<ObjectNumber, ObjectChanges> changesSince(Snapshot base, Snapshot head) {
        SinceResolver since = new SinceResolver();
        // the union is only a walk here, skipping what both share, and what it builds is the head again
        base.union(head, since);
        return since.changes;
    }

    // collects, for each object a later snapshot changed, the locations written since the earlier one. A
    // location whose epoch is the same on both sides holds the same write, as each commit has its own epoch
    private static final class SinceResolver implements Treap.Resolver<ObjectNumber, StampedChanges> {
        final Map<ObjectNumber, ObjectChanges> changes = new HashMap<>();

        @Override
        public StampedChanges resolve(ObjectNumber number, StampedChanges before, StampedChanges after) {
            if (before instanceof StampedFieldChanges b && after instanceof StampedFieldChanges a) {
                // only made once a field is found written since
                Object[] values = null;
                for (int slot = 0; slot < a.epochs().length; slot++) {
                    Epoch written = a.epochs()[slot];
                    if (written != null && !written.equals(b.epochs()[slot])) {
                        if (values == null) {
                            values = new Object[a.epochs().length];
                        }
                        values[slot] = a.values()[slot];
                    }
                }
                if (values != null) {
                    changes.put(number, FieldChanges.of(a.table(), values));
                }
            } else if (before instanceof StampedArrayChanges b && after instanceof StampedArrayChanges a) {
                // only made once an element is found written since
                Object values = null;
                BitSet elements = null;
                for (int i = 0; i < a.epochs().length; i++) {
                    Epoch written = a.epochs()[i];
                    if (written != null && !written.equals(b.epochs()[i])) {
                        if (values == null) {
                            values = Array.newInstance(a.values().getClass().getComponentType(), a.epochs().length);
                            elements = new BitSet();
                        }
                        System.arraycopy(a.values(), i, values, i, 1);
                        elements.set(i);
                    }
                }
                if (values != null) {
                    changes.put(number, ArrayChanges.of(values, elements));
                }
            } else {
                throw EspressoError.shouldNotReachHere("an object's changes are always of one kind");
            }
            // the later side is the newer, so the union rebuilds the later snapshot
            return after;
        }

        @Override
        public void taken(ObjectNumber number, StampedChanges after) {
            // first written since, so every write it holds is new
            changes.put(number, after.toChanges());
        }
    }
}
