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
package com.oracle.truffle.espresso.memory;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import com.oracle.truffle.espresso.impl.Field;
import com.oracle.truffle.espresso.impl.Klass;
import com.oracle.truffle.espresso.meta.Meta;
import com.oracle.truffle.espresso.runtime.staticobject.StaticObject;

/**
 * What each sync state belongs to, by name, for the graph {@code SYNCSHARE_GRAPH} dumps at the end of a
 * run. Kept only when that dump is asked for.
 */
public final class SyncStateNames {

    // the names are only for the graph dump
    public static final boolean IS_NAMING = System.getenv("SYNCSHARE_GRAPH") != null;

    // What each sync state belongs to, null until described (linear's global state never is). Weak, so a
    // sync state whose object died drops out on its own. The names are strings, so they keep no owner alive.
    private static final Map<SyncState<?>, String> names = Collections.synchronizedMap(new WeakHashMap<>());

    private SyncStateNames() {
    }

    /** What {@code state} belongs to, or null if it was never described. */
    public static String nameOf(SyncState<?> state) {
        return names.get(state);
    }

    /** {@code state} is a lock or volatile state of {@code owner}, named by its class and identity. */
    static void describeObject(SyncState<?> state, StaticObject owner) {
        if (IS_NAMING) {
            names.put(state, owner.getKlass().getExternalName() + "@" + Integer.toHexString(System.identityHashCode(owner)));
        }
    }

    /** {@code state} is {@code field}'s volatile state on the object {@code lock} is the lock state of. */
    static void describeField(SyncState<?> state, SyncState<?> lock, Field field) {
        if (IS_NAMING) {
            names.put(state, names.get(lock) + "." + field.getNameAsString());
        }
    }

    /** {@code state} is {@code klass}'s initialisation state. */
    static void describeClass(SyncState<?> state, Klass klass) {
        if (IS_NAMING) {
            names.put(state, klass.getExternalName());
        }
    }

    /**
     * {@code state} is {@code thread}'s own state, named by the thread's name when its view was bound.
     * The name is read from its raw slot. {@code Thread.name} is volatile, and a modelled read would pull,
     * binding this same state again.
     */
    public static void describeThread(SyncState<?> state, StaticObject thread) {
        if (IS_NAMING) {
            Meta meta = thread.getKlass().getMeta();
            names.put(state, meta.toHostString((StaticObject) meta.java_lang_Thread_name.getRawValue(thread)));
        }
    }
}
