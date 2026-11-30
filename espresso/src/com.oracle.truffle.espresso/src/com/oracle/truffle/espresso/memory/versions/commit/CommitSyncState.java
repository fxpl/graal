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
package com.oracle.truffle.espresso.memory.versions.commit;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

import com.oracle.truffle.espresso.memory.versions.VersionedSyncState;
import com.oracle.truffle.espresso.memory.versions.clock.Clock;

/**
 * A sync state holding a {@link Commit}. In branching a pull merges this commit into the acting thread
 * and a push replaces it with the thread's head, and a thread's own state holds its head. In linear every
 * pull and push goes through the single global state, whose commit is the head of the chain, and a
 * thread's own state holds the commit it is on. The commit is reference counted on the state's behalf,
 * through {@link #set}.
 */
public final class CommitSyncState extends VersionedSyncState<Commit, Clock> {

    private Commit commit;

    // every live state, so compression can find the commits they hold, held weakly so dead states drop out
    static final Set<CommitSyncState> ALL = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // nothing released to it yet is no commit
    public CommitSyncState(Kind kind) {
        super(kind, null);
        ALL.add(this);
    }

    @Override
    public Commit get() {
        return commit;
    }

    // letting go of the commit releases this state's reference, so commits only it kept alive are released too
    @Override
    public void release() {
        set(null);
    }

    /**
     * Point this state at {@code c} (or at nothing), taking this state's reference to it and releasing
     * the one it held. The new reference is taken before the old one is released, so moving to a
     * commit that the old one keeps alive never drops it to zero; setting the commit it already holds
     * does nothing.
     */
    @Override
    @SuppressWarnings("try")
    public void set(Commit c) {
        Commit old = commit;
        if (c == old) {
            return;
        }
        if (c != null) {
            c.incRef();
        }
        // compression held off, so it never sees a state halfway through moving
        try (Commit.CompressionHold hold = Commit.holdOffCompression()) {
            commit = c;
        }
        if (old != null) {
            old.decRef();
        }
    }
}
