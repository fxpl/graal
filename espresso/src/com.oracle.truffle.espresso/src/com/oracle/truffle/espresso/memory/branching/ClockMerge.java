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
package com.oracle.truffle.espresso.memory.branching;

import java.lang.reflect.Array;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

import com.oracle.truffle.espresso.memory.ConflictingLocations;
import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.versions.clock.Epoch;
import com.oracle.truffle.espresso.memory.versions.clock.VectorClock;
import com.oracle.truffle.espresso.memory.versions.snapshot.Snapshot;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedArrayChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.StampedFieldChanges;
import com.oracle.truffle.espresso.memory.versions.snapshot.Treap;
import com.oracle.truffle.espresso.memory.versions.workspace.ArrayChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.FieldChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.ObjectChanges;
import com.oracle.truffle.espresso.meta.EspressoError;

/**
 * The branching model's merge of two snapshots, ordering each location both sides wrote by the two
 * threads' vector clocks. Used by {@link BranchingSnapshotView} at a pull.
 */
final class ClockMerge {

    private ClockMerge() {
    }

    // the merged snapshot, the conflicting locations, the values taken from their side for the workspace, and for
    // the stats the objects both sides held that were resolved, and the objects only theirs held
    record Merged(Snapshot snapshot, ConflictingLocations conflicts, Map<ObjectNumber, ObjectChanges> taken, int resolved, int theirsOnly) {
        boolean hasConflicts() {
            return !conflicts.isEmpty();
        }
    }

    static Merged merge(Snapshot mine, Snapshot theirs, VectorClock myClock, VectorClock theirClock) {
        ClockResolver resolver = new ClockResolver(myClock, theirClock);
        Snapshot merged = mine.union(theirs, resolver);

        // on a conflict nothing is merged, so my snapshot stays as it is
        if (resolver.hasConflicts()) {
            return new Merged(mine, new ConflictingLocations(resolver.fieldConflicts, resolver.arrayConflicts), Map.of(),
                            resolver.resolved, resolver.theirsOnly);
        }
        return new Merged(merged, ConflictingLocations.NONE, resolver.taken, resolver.resolved, resolver.theirsOnly);
    }

    // resolves each object both snapshots hold, location by location, by the two clocks
    private static final class ClockResolver implements Treap.Resolver<ObjectNumber, StampedChanges> {
        private final VectorClock myClock;
        private final VectorClock theirClock;
        final Map<ObjectNumber, ConflictingLocations.FieldSlots> fieldConflicts = new HashMap<>();
        final Map<ObjectNumber, BitSet> arrayConflicts = new HashMap<>();
        // the values taken from their side, which the puller's working copies then take too
        final Map<ObjectNumber, ObjectChanges> taken = new HashMap<>();
        // for the stats, the objects resolved and the objects taken whole
        int resolved;
        int theirsOnly;

        ClockResolver(VectorClock myClock, VectorClock theirClock) {
            this.myClock = myClock;
            this.theirClock = theirClock;
        }

        boolean hasConflicts() {
            return !fieldConflicts.isEmpty() || !arrayConflicts.isEmpty();
        }

        @Override
        public StampedChanges resolve(ObjectNumber number, StampedChanges mine, StampedChanges theirs) {
            resolved++;
            if (mine instanceof StampedFieldChanges m && theirs instanceof StampedFieldChanges t) {
                return resolveFields(number, m, t);
            }
            if (mine instanceof StampedArrayChanges m && theirs instanceof StampedArrayChanges t) {
                return resolveElements(number, m, t);
            }
            throw EspressoError.shouldNotReachHere("an object's changes are always of one kind");
        }

        private StampedChanges resolveFields(ObjectNumber number, StampedFieldChanges m, StampedFieldChanges t) {
            Epoch[] mine = m.epochs();
            Epoch[] theirs = t.epochs();
            assert mine.length == theirs.length : "one object's changes laid out by two tables";
            // only made once something is taken
            Object[] takenValues = null;
            // whether every field so far comes out as theirs
            boolean isAllTheirs = true;
            boolean isConflicted = false;
            for (int slot = 0; slot < mine.length; slot++) {
                Epoch myEpoch = mine[slot];
                Epoch theirEpoch = theirs[slot];
                if (theirEpoch == null) {
                    // they never wrote it, so a field only I wrote is not theirs
                    isAllTheirs &= myEpoch == null;
                    continue;
                }
                if (myEpoch != null && myEpoch.equals(theirEpoch)) {
                    // the same write, which is as much theirs as mine
                    continue;
                }
                if (myEpoch != null && myClock.hasSeen(theirEpoch)) {
                    // I have seen theirs, so mine is newer and the result is not all theirs
                    isAllTheirs = false;
                    continue;
                }
                if (myEpoch != null && !theirClock.hasSeen(myEpoch) && !t.table()[slot].isResolvedByTheirs()) {
                    // neither has seen the other's write
                    ConflictingLocations.FieldSlots.add(fieldConflicts, number, t.table(), slot);
                    isConflicted = true;
                    continue;
                }
                // only they wrote it, they have seen mine, or the field takes theirs regardless
                if (takenValues == null) {
                    takenValues = new Object[theirs.length];
                }
                takenValues[slot] = t.values()[slot];
            }

            // a conflict throws the merge away, so there is nothing to build
            if (isConflicted) {
                return m;
            }
            if (takenValues != null) {
                taken.put(number, FieldChanges.of(t.table(), takenValues));
            }
            // every field as theirs is their changes, so the union can keep their node
            if (isAllTheirs) {
                return t;
            }
            // nothing taken is my changes
            if (takenValues == null) {
                return m;
            }
            // a mix, so only now built, my writes with the taken ones over them
            Object[] values = m.values().clone();
            Epoch[] epochs = mine.clone();
            for (int slot = 0; slot < takenValues.length; slot++) {
                if (takenValues[slot] != null) {
                    values[slot] = takenValues[slot];
                    epochs[slot] = theirs[slot];
                }
            }
            return StampedFieldChanges.of(m.table(), values, epochs);
        }

        private StampedChanges resolveElements(ObjectNumber number, StampedArrayChanges m, StampedArrayChanges t) {
            Epoch[] mine = m.epochs();
            Epoch[] theirs = t.epochs();
            // only made once something is taken
            Object takenValues = null;
            BitSet takenElements = null;
            // whether every element so far comes out as theirs
            boolean isAllTheirs = true;
            boolean isConflicted = false;
            for (int i = 0; i < mine.length; i++) {
                Epoch myEpoch = mine[i];
                Epoch theirEpoch = theirs[i];
                if (theirEpoch == null) {
                    // they never wrote it, so an element only I wrote is not theirs
                    isAllTheirs &= myEpoch == null;
                    continue;
                }
                if (myEpoch != null && myEpoch.equals(theirEpoch)) {
                    // the same write, which is as much theirs as mine
                    continue;
                }
                if (myEpoch != null && myClock.hasSeen(theirEpoch)) {
                    // I have seen theirs, so mine is newer and the result is not all theirs
                    isAllTheirs = false;
                    continue;
                }
                if (myEpoch != null && !theirClock.hasSeen(myEpoch)) {
                    // neither has seen the other's write
                    arrayConflicts.computeIfAbsent(number, n -> new BitSet()).set(i);
                    isConflicted = true;
                    continue;
                }
                // only they wrote it, or they have seen mine, so theirs is newer
                if (takenValues == null) {
                    takenValues = Array.newInstance(t.values().getClass().getComponentType(), theirs.length);
                    takenElements = new BitSet();
                }
                System.arraycopy(t.values(), i, takenValues, i, 1);
                takenElements.set(i);
            }

            // a conflict throws the merge away, so there is nothing to build
            if (isConflicted) {
                return m;
            }
            if (takenValues != null) {
                taken.put(number, ArrayChanges.of(takenValues, takenElements));
            }
            // every element as theirs is their changes, so the union can keep their node
            if (isAllTheirs) {
                return t;
            }
            // nothing taken is my changes
            if (takenValues == null) {
                return m;
            }
            // a mix, so only now built, my elements with the taken ones over them
            Object values = copyOf(m.values());
            Epoch[] epochs = mine.clone();
            for (int i = takenElements.nextSetBit(0); i >= 0; i = takenElements.nextSetBit(i + 1)) {
                epochs[i] = theirs[i];
                System.arraycopy(t.values(), i, values, i, 1);
            }
            return StampedArrayChanges.of(values, epochs);
        }

        @Override
        public void taken(ObjectNumber number, StampedChanges theirs) {
            theirsOnly++;
            taken.put(number, theirs.toChanges());
        }

        // a copy of an array of any component type, primitives unboxed
        private static Object copyOf(Object array) {
            int length = Array.getLength(array);
            Object copy = Array.newInstance(array.getClass().getComponentType(), length);
            System.arraycopy(array, 0, copy, 0, length);
            return copy;
        }
    }
}
