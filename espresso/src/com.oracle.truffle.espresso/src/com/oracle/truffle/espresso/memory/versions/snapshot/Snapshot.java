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
package com.oracle.truffle.espresso.memory.versions.snapshot;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import com.oracle.truffle.espresso.memory.ModelEvents;
import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.versions.clock.Epoch;
import com.oracle.truffle.espresso.memory.versions.workspace.ArrayChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.FieldChanges;
import com.oracle.truffle.espresso.memory.versions.workspace.ObjectChanges;
import com.oracle.truffle.espresso.meta.EspressoError;

public final class Snapshot {

    // the snapshot of nothing written, which every snapshot grows from
    public static final Snapshot EMPTY = new Snapshot(Treap.empty());

    private final Treap<ObjectNumber, StampedChanges> objects;

    private Snapshot(Treap<ObjectNumber, StampedChanges> objects) {
        this.objects = objects;
    }

    /** The changes this snapshot holds for object {@code number}, or null if it holds none. */
    public StampedChanges get(ObjectNumber number) {
        return objects.get(number);
    }

    // the number of objects this snapshot holds changes for, dead ones included until a purge
    public int size() {
        return objects.size();
    }

    // this snapshot's treap nodes into seen, for the report of how much snapshots share
    void addNodesTo(Set<Object> seen) {
        objects.addNodesTo(seen);
    }

    // this snapshot without the changes of objects that have died, or this snapshot itself when none have
    public Snapshot withoutDead() {
        // counted as Commit.purgeObjects counts them, field writes and whole arrays
        int[] fieldWrites = {0};
        int[] arrays = {0};
        Treap<ObjectNumber, StampedChanges> live = objects.removeIf(ObjectNumber::isDead, (number, changes) -> {
            if (changes instanceof StampedFieldChanges f) {
                fieldWrites[0] += f.writeCount();
            } else {
                arrays[0]++;
            }
        });
        ModelEvents.purged(fieldWrites[0], arrays[0]);
        return live == objects ? this : new Snapshot(live);
    }

    // this snapshot with one commit's changes, stamped with that commit's epoch, as a new snapshot sharing
    // everything they leave alone
    public Snapshot withChangesAt(Map<ObjectNumber, ObjectChanges> changes, Epoch epoch) {
        Map<ObjectNumber, StampedChanges> updated = HashMap.newHashMap(changes.size());
        for (Map.Entry<ObjectNumber, ObjectChanges> e : changes.entrySet()) {
            StampedChanges stamped = stamp(e.getValue(), epoch);
            StampedChanges older = objects.get(e.getKey());
            // the fields written in earlier commits are kept, and the older changes, which other snapshots may
            // share, are left as they are
            updated.put(e.getKey(), older == null ? stamped : older.updateWith(stamped));
        }
        return new Snapshot(objects.putAll(updated));
    }

    // a commit's changes to one object, each write stamped with the commit's epoch
    private static StampedChanges stamp(ObjectChanges changes, Epoch epoch) {
        if (changes instanceof FieldChanges f) {
            return StampedFieldChanges.of(f, epoch);
        }
        if (changes instanceof ArrayChanges a) {
            return StampedArrayChanges.of(a, epoch);
        }
        throw EspressoError.shouldNotReachHere("changes are of fields or of elements");
    }

    /**
     * This snapshot and {@code theirs} together, skipping every subtree both share. Each object both hold
     * with different changes goes to {@code resolver}, which alone knows what the epochs mean under its
     * model, and each object only theirs holds is taken. A result the same as either side is that side's
     * snapshot, so a later comparison finds them the same.
     */
    public Snapshot union(Snapshot theirs, Treap.Resolver<ObjectNumber, StampedChanges> resolver) {
        Treap<ObjectNumber, StampedChanges> merged = objects.union(theirs.objects, resolver);
        return merged == objects ? this : merged == theirs.objects ? theirs : new Snapshot(merged);
    }
}
