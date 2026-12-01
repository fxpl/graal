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
import java.lang.reflect.Array;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.oracle.truffle.espresso.EspressoOptions;
import com.oracle.truffle.espresso.impl.Field;
import com.oracle.truffle.espresso.impl.ObjectKlass;
import com.oracle.truffle.espresso.memory.ConflictReport;
import com.oracle.truffle.espresso.memory.ConflictingLocations;
import com.oracle.truffle.espresso.memory.MemoryModel;
import com.oracle.truffle.espresso.memory.MemoryView;
import com.oracle.truffle.espresso.memory.ModelEvents;
import com.oracle.truffle.espresso.memory.ObjectNumber;
import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.SyncStateNames;
import com.oracle.truffle.espresso.memory.UserCodeLocation;
import com.oracle.truffle.espresso.memory.Versioning;
import com.oracle.truffle.espresso.memory.versions.clock.ClockFactory;
import com.oracle.truffle.espresso.runtime.EspressoContext;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;

public final class LinearMemoryModel implements MemoryModel {

    private final EspressoContext context;
    private volatile boolean active = false;

    // how the global history is kept, told of the deaths and the end of the run
    private final LinearRepresentation representation;

    private final Cleaner cleaner = Cleaner.create();

    // the id of the next thread's view
    private final AtomicInteger nextThreadId = new AtomicInteger();

    @Override
    public Cleaner getCleaner() {
        return cleaner;
    }

    private LinearMemoryModel(EspressoContext context, LinearRepresentation representation) {
        this.context = context;
        this.representation = representation;
    }

    /** The linear model with its history kept as a chain of commits. */
    public static LinearMemoryModel withChain(EspressoContext context, EspressoOptions.SyncShareClockMode clock) {
        return new LinearMemoryModel(context, new ChainRepresentation(ClockFactory.of(clock)));
    }

    /** The linear model with its history kept as snapshots of every object's latest writes. */
    public static LinearMemoryModel withSnapshots(EspressoContext context) {
        return new LinearMemoryModel(context, new LinearSnapshotRepresentation());
    }

    @Override
    public void dispose() {
        representation.dispose(cleaner);
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public MemoryView newThreadView() {
        return representation.newView(this::bindThreadSyncState, nextThreadId.getAndIncrement());
    }

    @Override
    public SyncState<?> newSyncState(SyncState.Kind kind) {
        return representation.newSyncState(kind);
    }

    private SyncState<?> newThreadSyncState(StaticObject thread) {
        SyncState<?> state = newSyncState(SyncState.Kind.THREAD);
        SyncStateNames.describeThread(state, thread);
        context.getMeta().java_lang_Thread_0syncState.setHiddenObject(thread, state);
        cleaner.register(thread, state::release);
        return state;
    }

    private SyncState<?> bindThreadSyncState() {
        StaticObject thread = context.getCurrentPlatformThread();
        assert thread != null : "binding a view before its thread is registered";

        Object existing = context.getMeta().java_lang_Thread_0syncState.getHiddenObject(thread);
        if (existing instanceof SyncState<?> s) {
            return s;
        }
        return newThreadSyncState(thread);
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public void activate() {
        active = true;
        // this thread goes on to run main, which never passes through onThreadBegin
        currentView().activate();
    }

    // This is a record so that we don't accidentally capture the StaticObject
    // if we did that, we could end up keeping a reference to the StaticObject in the cleaner
    // register set and then the object could never be GC'd
    record MarkDead(ObjectNumber objectNumber, LinearRepresentation representation) implements Runnable {
        @Override
        public void run() {
            objectNumber.setDead();
            representation.onObjectDied(objectNumber);
            ModelEvents.markedForPurging();
        }
    }

    private void registerForCleaning(StaticObject object) {
        if (!object.isCleanerRegistered()) {
            object.markCleanerRegistered();
            cleaner.register(object, new MarkDead(object.getObjectNumber(), representation));
            ModelEvents.cleanerRegistered();
        }
    }

    private LinearView currentView() {
        return (LinearView) context.getLanguage().getThreadLocalState().getMemoryView();
    }

    private void handleConflicts(ConflictingLocations conflicts, LinearView view, String at) {
        if (conflicts.isEmpty()) {
            return;
        }
        // Thrown as a guest error from the action itself, the last thing each hook does, so the model's
        // bookkeeping is done. A caller that must undo something catches it, as monitorenter does to
        // decline the lock
        ConflictReport report = new ConflictReport(conflicts, at, UserCodeLocation.current(context));
        throw context.getMeta().throwExceptionWithMessage(context.getMeta().java_lang_Error, report.message());
    }
    @Override
    public Object readField(StaticObject holder, Field field) {
        if (holder.hasVersionedWrite()) {
            return currentView().readField(holder, field);
        }
        // no thread has written the object, so every field is at version 0, its raw slot
        return field.getRawValue(holder);
    }

    @Override
    public void writeField(StaticObject holder, Field field, Object value) {
        currentView().writeField(holder, field, value);
        holder.markHasVersionedWrite();
        registerForCleaning(holder);
    }

    // a volatile's value, through the view when the model owns the field, else from the raw slot
    private Object readVolatileField(StaticObject holder, Field field) {
        if (Versioning.versionsField(holder, field)) {
            return readField(holder, field);
        } else {
            return field.getRawValue(holder);
        }
    }

    // as readVolatileField, for a write
    private void writeVolatileField(StaticObject holder, Field field, Object value) {
        if (Versioning.versionsField(holder, field)) {
            writeField(holder, field, value);
        } else {
            field.setRawValue(holder, value);
        }
    }

    @Override
    public Object arrayForRead(StaticObject array, int from, int to) {
        return currentView().arrayForRead(array, from, to);
    }

    @Override
    public Object arrayForWrite(StaticObject array, int from, int to) {
        Object storage = currentView().arrayForWrite(array, from, to);
        array.markHasVersionedWrite();
        registerForCleaning(array);
        return storage;
    }

    @Override
    public void onThreadBegin() {
        LinearView view = currentView();
        view.activate();
        ConflictingLocations conflicts = view.pull();
        assert conflicts.isEmpty() : "starting thread cannot conflict";
    }

    @Override
    public void onThreadEnd() {
        ConflictingLocations conflicts = currentView().end();
        if (!conflicts.isEmpty()) {
            // A dying thread cannot act on a conflict, so it is left on the thread for every joiner to
            // raise; the conflicting writes never reach the global history. Set before the thread
            // terminates, so before any joiner is woken.
            ConflictReport report = new ConflictReport(conflicts, "thread end", UserCodeLocation.current(context));
            context.getMeta().java_lang_Thread_0threadEndConflict.setHiddenObject(context.getCurrentPlatformThread(), report, true);
        }
    }

    @Override
    public void onJoin(StaticObject joined) {
        // The joined thread pushed everything to the global history at its end, so a join is a pull
        LinearView view = currentView();
        handleConflicts(view.pull(), view, "join");

        // unless its push conflicted, then the joiner takes responsibility for the conflict
        Object threadEndConflict = context.getMeta().java_lang_Thread_0threadEndConflict.getHiddenObject(joined, true);
        if (threadEndConflict instanceof ConflictReport report) {
            throw context.getMeta().throwExceptionWithMessage(context.getMeta().java_lang_Error, report.message());
        }
    }

    @Override
    public void onSpawn(StaticObject childThread) {
        // first mark what the child can now reach, so the push carries it
        Versioning.onSpawn(childThread);
        LinearView view = currentView();
        // a conflict is thrown before the child's host thread exists, so the child stays unstarted
        ConflictingLocations conflicts = view.push();
        // no lock to let go of, so what the push left is done straight away
        view.afterPush();
        handleConflicts(conflicts, view, "spawn");
    }

    @Override
    public void beforeMonitorEnter(StaticObject lock) {
        // the acquire's pull is coming, so the view does what it can of it before the lock is taken
        currentView().beforePull();
    }

    @Override
    public void onMonitorEnter(StaticObject lock) {
        // a conflict is thrown, so the acquire declines the lock
        LinearView view = currentView();
        handleConflicts(view.pull(), view, MemoryModel.monitorSyncLabel(context, lock, true));
    }

    @Override
    public void onMonitorExit(StaticObject lock) {
        // a conflict is thrown once the push is done, and the caller releases the lock and raises it where it is safe
        LinearView view = currentView();
        handleConflicts(view.push(), view, MemoryModel.monitorSyncLabel(context, lock, false));
    }

    @Override
    public void afterMonitorExit(StaticObject lock) {
        // the release's push is done and the lock let go, so the view does what the push left for afterwards
        currentView().afterPush();
    }

    @Override
    public Object onVolatileRead(StaticObject holder, Field field) {
        LinearView view = currentView();
        SyncState<?> state = holder.volatileSyncState(field);
        ConflictingLocations conflict;
        Object value = null;
        // pull, then read the value (readVolatileField)
        synchronized (state) {
            conflict = view.pull();
            value = readVolatileField(holder, field);
        }
        handleConflicts(conflict, view, "volatile read");
        return value;
    }

    @Override
    public void onVolatileWrite(StaticObject holder, Field field, Object value) {
        LinearView view = currentView();
        SyncState<?> state = holder.volatileSyncState(field);
        ConflictingLocations conflict;
        // stage the value like any write, then push it; the push pulls first, so a volatile write
        // unordered with ours conflicts (the JLS counts it as a data race)
        synchronized (state) {
            writeVolatileField(holder, field, value);
            conflict = view.push();
        }
        // the state's lock let go, so what the push left is done now
        view.afterPush();
        handleConflicts(conflict, view, "volatile write");
    }

    @Override
    public boolean onCompareAndSet(StaticObject holder, Field field, Object expected, Object value) {
        return compareAndSet(holder.volatileSyncState(field), () -> field.isSameValue(readVolatileField(holder, field), expected), () -> writeVolatileField(holder, field, value));
    }

    @Override
    public Object onCompareAndExchange(StaticObject holder, Field field, Object expected, Object value) {
        return compareAndExchange(holder.volatileSyncState(field), () -> readVolatileField(holder, field), witness -> field.isSameValue(witness, expected),
                        () -> writeVolatileField(holder, field, value));
    }

    @Override
    public Object onGetAndSet(StaticObject holder, Field field, Object value) {
        return compareAndExchange(holder.volatileSyncState(field), () -> readVolatileField(holder, field), witness -> true, () -> writeVolatileField(holder, field, value));
    }

    // pull, test, then write and push, all atomic on the location's sync state; the read comes first, so
    // the write is informed by the last one. matches reads the location after the pull, typed by the caller.
    private boolean compareAndSet(SyncState<?> state, BooleanSupplier matches, Runnable write) {
        LinearView view = currentView();
        ConflictingLocations conflict;
        boolean swapped;
        synchronized (state) {
            conflict = view.pull();
            swapped = matches.getAsBoolean();
            if (swapped && conflict.isEmpty()) {
                write.run();
                conflict = view.push();
            }
        }
        // the state's lock let go, so what the push left is done now
        view.afterPush();
        handleConflicts(conflict, view, "compare-and-set");
        return swapped;
    }

    // as compareAndSet, returning the value read rather than whether it matched
    private <T> T compareAndExchange(SyncState<?> state, Supplier<T> read, Predicate<T> matches, Runnable write) {
        LinearView view = currentView();
        ConflictingLocations conflict;
        T witness;
        synchronized (state) {
            conflict = view.pull();
            witness = read.get();
            if (matches.test(witness) && conflict.isEmpty()) {
                write.run();
                conflict = view.push();
            }
        }
        // the state's lock let go, so what the push left is done now
        view.afterPush();
        handleConflicts(conflict, view, "compare-and-exchange");
        return witness;
    }

    @Override
    public Object onVolatileArrayRead(StaticObject array, int index) {
        // As onVolatileRead, on the one sync state all the array's elements share. Unlike arrayForRead and
        // arrayForWrite, which are barriers: they only declare an access and hand the storage to the
        // caller, who does the access itself (host code reading or writing the array). A volatile access
        // is a hook the caller hands over whole, so the model does the element access here, inside the
        // sync state's lock, through the view's storage.
        LinearView view = currentView();
        SyncState<?> state = array.volatileArraySyncState();
        ConflictingLocations conflict;
        Object value;
        synchronized (state) {
            conflict = view.pull();
            value = Array.get(volatileArrayForRead(array, index), index);
        }
        handleConflicts(conflict, view, "volatile read");
        return value;
    }

    @Override
    public void onVolatileArrayWrite(StaticObject array, int index, Object value) {
        // as onVolatileWrite, on the one sync state all the array's elements share
        LinearView view = currentView();
        SyncState<?> state = array.volatileArraySyncState();
        ConflictingLocations conflict;
        synchronized (state) {
            // the model does the element write itself, through the barrier (see onVolatileArrayRead)
            Array.set(volatileArrayForWrite(array, index), index, value);
            conflict = view.push();
        }
        // the state's lock let go, so what the push left is done now
        view.afterPush();
        handleConflicts(conflict, view, "volatile write");
    }

    @Override
    public boolean onArrayCompareAndSet(StaticObject array, int index, StaticObject expected, StaticObject value) {
        // the model does the element access itself (see onVolatileArrayRead)
        return compareAndSet(array.volatileArraySyncState(), () -> Array.get(volatileArrayForRead(array, index), index) == expected,
                        () -> Array.set(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public boolean onArrayCompareAndSet(StaticObject array, int index, int expected, int value) {
        return compareAndSet(array.volatileArraySyncState(), () -> Array.getInt(volatileArrayForRead(array, index), index) == expected,
                        () -> Array.setInt(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public boolean onArrayCompareAndSet(StaticObject array, int index, long expected, long value) {
        return compareAndSet(array.volatileArraySyncState(), () -> Array.getLong(volatileArrayForRead(array, index), index) == expected,
                        () -> Array.setLong(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public StaticObject onArrayCompareAndExchange(StaticObject array, int index, StaticObject expected, StaticObject value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> (StaticObject) Array.get(volatileArrayForRead(array, index), index),
                        witness -> witness == expected, () -> Array.set(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public int onArrayCompareAndExchange(StaticObject array, int index, int expected, int value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> Array.getInt(volatileArrayForRead(array, index), index),
                        witness -> witness == expected, () -> Array.setInt(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public long onArrayCompareAndExchange(StaticObject array, int index, long expected, long value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> Array.getLong(volatileArrayForRead(array, index), index),
                        witness -> witness == expected, () -> Array.setLong(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public byte onArrayCompareAndExchange(StaticObject array, int index, byte expected, byte value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> Array.getByte(volatileArrayForRead(array, index), index),
                        witness -> witness == expected, () -> Array.setByte(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public short onArrayCompareAndExchange(StaticObject array, int index, short expected, short value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> Array.getShort(volatileArrayForRead(array, index), index),
                        witness -> witness == expected, () -> Array.setShort(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public StaticObject onArrayGetAndSet(StaticObject array, int index, StaticObject value) {
        return compareAndExchange(array.volatileArraySyncState(), () -> (StaticObject) Array.get(volatileArrayForRead(array, index), index),
                        witness -> true, () -> Array.set(volatileArrayForWrite(array, index), index, value));
    }

    @Override
    public void onClassInitialized(ObjectKlass klass) {
        // Class-init release: a push to the global history, which pulls first and is atomic under the
        // global lock, so it needs no lock of the class's own
        LinearView view = currentView();
        ConflictingLocations conflicts = view.push();
        // no lock of the class's own to let go of, so what the push left is done straight away
        view.afterPush();
        handleConflicts(conflicts, view, "class init");
    }

    @Override
    public void onClassInitUse(ObjectKlass klass) {
        // Class-init acquire: a pull from the global history, which carries every class's init
        LinearView view = currentView();
        handleConflicts(view.pull(), view, "class init");
    }
}
