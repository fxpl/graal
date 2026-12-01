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

import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.versions.clock.ClockFactory;
import com.oracle.truffle.espresso.memory.versions.commit.Commit;
import com.oracle.truffle.espresso.memory.versions.commit.CommitStats;
import com.oracle.truffle.espresso.memory.versions.commit.CommitSyncState;

/**
 * The branching model's versions kept as a DAG of reference-counted {@link Commit}s, each thread on a
 * {@link DagView}. A dead object's changes are purged from a view's head at its next commit, once more
 * objects have died than when that view last purged.
 */
final class DagRepresentation implements BranchingRepresentation {

    // makes each thread's first clock
    private final ClockFactory clocks;

    // objects collected so far, which each view compares with the count at its own last purge
    private final AtomicLong deadObjectCount = new AtomicLong();

    // what the commits are, sampled while the model runs and reported as it ends
    private final CommitStats stats = new CommitStats("branching");

    DagRepresentation(ClockFactory clocks) {
        this.clocks = clocks;
        stats.startSampling();
    }

    @Override
    public BranchingView newView(Supplier<SyncState<?>> bindState, int threadId) {
        return new DagView(bindState, deadObjectCount, new Commit.Committer(clocks.start(threadId)), stats);
    }

    @Override
    public SyncState<?> newSyncState(SyncState.Kind kind) {
        return new CommitSyncState(kind);
    }

    @Override
    public void onObjectDied(ObjectNumber number) {
        deadObjectCount.incrementAndGet();
    }

    @Override
    public void dispose(Cleaner cleaner) {
        stats.stopSampling();
        stats.report(cleaner);
    }
}
