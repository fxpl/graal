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

import com.oracle.truffle.espresso.impl.Field;
import com.oracle.truffle.espresso.memory.ConflictingLocations;
import com.oracle.truffle.espresso.memory.MemoryView;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;

/**
 * A guest thread's view in the linear model: what it reads and writes between synchronisation actions,
 * and the pulls and pushes against the one global history the model makes at them. A
 * {@link LinearRepresentation} makes one per thread, and alone knows how the history is kept. Owned by
 * one guest thread.
 */
interface LinearView extends MemoryView {

    /** The thread has started, so its accesses may go through the view. */
    void activate();

    /** The value this view sees for {@code field} of {@code holder}. */
    Object readField(StaticObject holder, Field field);

    /** Write {@code value} to {@code field} of {@code holder}, seen by other threads only after a push. */
    void writeField(StaticObject holder, Field field, Object value);

    /** The storage to read elements {@code [from, to)} of {@code array} from. */
    Object arrayForRead(StaticObject array, int from, int to);

    /** The storage to write elements {@code [from, to)} of {@code array} to. */
    Object arrayForWrite(StaticObject array, int from, int to);

    /**
     * Do now the part of the next pull that needs no lock, so it is not done while one is held. Optional, a
     * pull does all of its work itself whether or not this ran first, and this only moves part of that work
     * earlier. It must publish nothing, as a push before the lock is taken would release this thread's writes
     * where the program has no synchronisation.
     */
    void beforePull();

    /** Move this view to the global head, reporting the locations written there that this view has staged. */
    ConflictingLocations pull();

    /** Pull, then put this view's staged writes on the global head, reporting what the pull reported. */
    ConflictingLocations push();

    /**
     * A point after a push where no lock is held, at which this view may do work its pushes owe. A push is
     * complete without it, and nothing promises one follows each push, so a view that puts work off keeps it
     * until its next such point.
     */
    void afterPush();

    /** The thread has finished, so its last writes go to the global history, as a push. */
    ConflictingLocations end();
}
