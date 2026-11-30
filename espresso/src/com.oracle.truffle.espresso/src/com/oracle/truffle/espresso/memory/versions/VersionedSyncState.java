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
package com.oracle.truffle.espresso.memory.versions;

import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.versions.clock.Clock;

/**
 * A sync state as a representation keeps it, holding a version of type {@code V} and the clock, of type
 * {@code C}, of the thread that last set it ({@link com.oracle.truffle.espresso.memory.versions.commit.CommitSyncState}, {@link com.oracle.truffle.espresso.memory.versions.snapshot.SnapshotSyncState}).
 */
public abstract class VersionedSyncState<V, C extends Clock> extends SyncState<V> {

    // the version every state of this kind holds before anything is released to it
    private final V starting;

    // the clock of the thread that last set the version, null until then, which for a thread's own state is
    // that thread's clock
    private C clock;

    /** The clock of the thread that last set the version, or null if none has. */
    public final C clock() {
        return clock;
    }

    /** Record {@code next} as the clock of the thread setting the version. */
    public final void setClock(C next) {
        clock = next;
    }

    protected VersionedSyncState(Kind kind, V starting) {
        super(kind);
        this.starting = starting;
    }

    /** Whether {@code version}, read from this state, is the one it started with, nothing yet released to it. */
    public final boolean isStarting(V version) {
        return version == starting;
    }
}
