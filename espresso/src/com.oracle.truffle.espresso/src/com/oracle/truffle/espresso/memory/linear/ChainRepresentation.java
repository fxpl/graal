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
import com.oracle.truffle.espresso.memory.versions.clock.ClockFactory;
import com.oracle.truffle.espresso.memory.versions.commit.Commit;
import com.oracle.truffle.espresso.memory.versions.commit.CommitStats;
import com.oracle.truffle.espresso.memory.versions.commit.CommitSyncState;

/**
 * The linear model's history kept as a chain of reference-counted {@link Commit}s, each thread on a
 * {@link ChainView} whose base is a commit on the chain. A dead object's changes are purged from a view's
 * base at its next push, once more objects have died than when that view last purged.
 */
final class ChainRepresentation implements LinearRepresentation {

    // the global history's sync state, whose commit is the head of the chain
    private final CommitSyncState global = new CommitSyncState(SyncState.Kind.GLOBAL);

    // makes each thread's first clock, which linear keeps but never compares
    private final ClockFactory clocks;

    // objects collected so far, which each view compares with the count at its own last purge
    private final AtomicLong deadObjectCount = new AtomicLong();

    // what the commits are, sampled while the model runs and reported as it ends
    private final CommitStats stats = new CommitStats("linear");

    ChainRepresentation(ClockFactory clocks) {
        this.clocks = clocks;
        stats.startSampling();
    }

    @Override
    public LinearView newView(Supplier<SyncState<?>> bindState, int threadId) {
        return new ChainView(bindState, global, deadObjectCount, new Commit.Committer(clocks.start(threadId)), stats);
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
