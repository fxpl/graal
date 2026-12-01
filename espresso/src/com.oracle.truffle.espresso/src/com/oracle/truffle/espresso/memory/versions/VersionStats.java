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

import java.lang.ref.Cleaner;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.oracle.truffle.espresso.memory.ModelEvents;
import com.oracle.truffle.espresso.memory.SyncState;
import com.oracle.truffle.espresso.memory.versions.clock.Clock;

import jdk.jfr.FlightRecorder;

/**
 * What a representation's sync states hold, sampled while the model runs and reported once as the context
 * closes. The sample and the report are the same for every representation up to what its versions are, which
 * the subclass adds ({@link com.oracle.truffle.espresso.memory.versions.commit.CommitStats}, {@link com.oracle.truffle.espresso.memory.versions.snapshot.SnapshotStats}). What happens during the run is reported as
 * it happens, by {@link ModelEvents}. One per representation, which starts the sampling and asks for the report.
 *
 * @param <V> the versions the sync states hold
 * @param <S> the sync states
 */
public abstract class VersionStats<V, S extends VersionedSyncState<V, ?>> {

    // the hook a recording calls at the Sample event's period, registered while the model runs
    private final Runnable sampler = this::sample;

    // the threads begun under the representation, the one that runs main included, and those of them not yet
    // ended, which the sample sets the clocks' width against. A thread blocked or waiting still counts as alive
    private final AtomicLong startedThreads = new AtomicLong();
    private final AtomicLong aliveThreads = new AtomicLong();

    /** A thread has begun, told by its view as it is activated. */
    public final void threadBegan() {
        startedThreads.incrementAndGet();
        aliveThreads.incrementAndGet();
    }

    /** A thread has ended, told by its view as it ends. */
    public final void threadEnded() {
        aliveThreads.decrementAndGet();
    }

    /** The sync states still alive, copied, so the caller reads them while guest threads keep making more. */
    protected abstract List<S> liveStates();

    /** Add what is particular to these versions to {@code e}, from the distinct versions the live states hold. */
    protected void addToSample(Set<V> versions, ModelEvents.Sample e) {
    }

    /** Whether a recording or a dump asks for the end of run report, which is costly enough to skip otherwise. */
    protected abstract boolean isReported();

    /** Emit the end of run report, once every dead owner's sync state has let go of its version. */
    protected abstract void emitReport();

    /** Emit a {@link ModelEvents.Sample} at the period a recording sets, until {@link #stopSampling}. */
    public final void startSampling() {
        FlightRecorder.addPeriodicEvent(ModelEvents.Sample.class, sampler);
    }

    public final void stopSampling() {
        FlightRecorder.removePeriodicEvent(sampler);
    }

    // What the sync states hold now. It runs on the recorder's own thread while guest threads keep setting
    // their states, so each state is read once and the counts are of what each held at its read
    private void sample() {
        ModelEvents.Sample e = new ModelEvents.Sample();
        if (!e.isEnabled()) {
            return;
        }
        List<S> states = liveStates();
        // a clock or version held by several states counts once
        Set<Clock> clocks = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<V> versions = Collections.newSetFromMap(new IdentityHashMap<>());
        for (S s : states) {
            if (s.kind == SyncState.Kind.THREAD) {
                e.threads++;
            }
            Clock clock = s.clock();
            if (clock != null && clocks.add(clock)) {
                e.clockEntries += clock.entries();
                e.longestClock = Math.max(e.longestClock, clock.entries());
            }
            V version = s.get();
            if (!s.isStarting(version)) {
                versions.add(version);
            }
        }
        addToSample(versions, e);
        e.live = states.size();
        e.clocks = clocks.size();
        e.versions = versions.size();
        // the threads running and begun, which the clocks' width is set against
        e.aliveThreads = aliveThreads.get();
        e.startedThreads = startedThreads.get();
        e.commit();
    }

    /**
     * Report what the sync states hold, once, as the context closes and after every guest thread has ended.
     * {@code cleaner} is the model's, which releases dead owners' sync states.
     */
    public final void report(Cleaner cleaner) {
        if (!isReported()) {
            return;
        }
        // release the sync states of objects that have died, so only those still reachable are counted
        quiesce(cleaner);
        emitReport();
    }

    // Collect the dead objects and let the model's Cleaner release their sync states' versions, so every
    // version left belongs to something still alive. The Cleaner's queue has no order, so a sentinel's
    // action running only says that collection's actions are under way. A few rounds settle it.
    private static void quiesce(Cleaner cleaner) {
        for (int round = 0; round < 3; round++) {
            CountDownLatch ran = new CountDownLatch(1);
            if (cleaner != null) {
                cleaner.register(new Object(), ran::countDown);
            }
            System.gc();
            try {
                ran.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
