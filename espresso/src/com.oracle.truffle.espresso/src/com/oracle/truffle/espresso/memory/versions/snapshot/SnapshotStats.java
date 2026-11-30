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

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import com.oracle.truffle.espresso.memory.ModelEvents;
import com.oracle.truffle.espresso.memory.versions.VersionStats;

/**
 * The stats of a representation that keeps its versions as {@link Snapshot}s: how many snapshots the sync
 * states hold, and how much of them they share, during the run and once as it ends.
 */
public final class SnapshotStats extends VersionStats<Snapshot, SnapshotSyncState> {

    @Override
    protected List<SnapshotSyncState> liveStates() {
        synchronized (SnapshotSyncState.ALL) {
            return new ArrayList<>(SnapshotSyncState.ALL);
        }
    }

    // the snapshots' entries, and their nodes with a node shared by several snapshots counted once
    @Override
    protected void addToSample(Set<Snapshot> versions, ModelEvents.Sample e) {
        Set<Object> nodes = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Snapshot snapshot : versions) {
            e.snapshotEntries += snapshot.size();
            snapshot.addNodesTo(nodes);
        }
        e.snapshotNodes = nodes.size();
    }

    @Override
    protected boolean isReported() {
        return new ModelEvents.Snapshots().isEnabled();
    }

    @Override
    protected void emitReport() {
        ModelEvents.Snapshots e = new ModelEvents.Snapshots();
        List<SnapshotSyncState> states = liveStates();
        // a snapshot held by several states counts once, and a node shared by several snapshots counts once
        Set<Snapshot> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        long holding = 0;
        for (SnapshotSyncState s : states) {
            Snapshot snapshot = s.get();
            if (!s.isStarting(snapshot)) {
                holding++;
                distinct.add(snapshot);
            }
        }
        Set<Object> nodes = Collections.newSetFromMap(new IdentityHashMap<>());
        long entries = 0;
        for (Snapshot snapshot : distinct) {
            entries += snapshot.size();
            snapshot.addNodesTo(nodes);
        }
        e.live = states.size();
        e.holding = holding;
        e.distinct = distinct.size();
        e.entries = entries;
        e.nodes = nodes.size();
        e.commit();
    }
}
