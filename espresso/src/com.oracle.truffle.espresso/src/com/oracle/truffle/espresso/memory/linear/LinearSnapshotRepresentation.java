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

import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.versions.clock.Epoch;
import com.oracle.truffle.espresso.memory.versions.snapshot.SnapshotStats;
import com.oracle.truffle.espresso.memory.versions.snapshot.SnapshotSyncState;

/**
 * The linear model's history kept as snapshots: the global head is a snapshot of every versioned object's
 * latest writes, each stamped with the epoch of the commit that made it, and each thread's base is a
 * snapshot the head once was. Snapshots share by structure whatever later commits left alone, so a base
 * no thread holds any longer is collected by the GC. Every snapshot a thread meets is the head grown from
 * its base, so no clock is compared, and a location changed since the base is one whose epoch differs.
 */
final class LinearSnapshotRepresentation implements LinearRepresentation {

    // the global history's sync state, whose snapshot is the global head
    private final SnapshotSyncState global = new SnapshotSyncState(SyncState.Kind.GLOBAL);

    // objects collected so far, which each view compares with the count at its own last purge
    private final AtomicLong deadObjectCount = new AtomicLong();

    // what the snapshots are, sampled while the model runs and reported as it ends
    private final SnapshotStats stats = new SnapshotStats();

    LinearSnapshotRepresentation() {
        stats.startSampling();
    }

    @Override
    public LinearView newView(Supplier<SyncState<?>> bindState, int threadId) {
        return new LinearSnapshotView(bindState, global, deadObjectCount, Epoch.start(threadId), stats);
    }

    @Override
    public SyncState<?> newSyncState(SyncState.Kind kind) {
        return new SnapshotSyncState(kind);
    }

    // a dead object can never be read again, so its entries only cost memory, and a push drops them once enough have died
    @Override
    public void onObjectDied(ObjectNumber number) {
        deadObjectCount.incrementAndGet();
    }

    // how many snapshots are left and how much they share, for the stats
    @Override
    public void dispose(Cleaner cleaner) {
        stats.stopSampling();
        stats.report(cleaner);
    }
}
