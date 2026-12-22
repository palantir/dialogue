/*
 * (c) Copyright 2020 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.dialogue.hc5;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import java.lang.ref.Cleaner;
import java.lang.ref.Cleaner.Cleanable;
import java.util.List;
import java.util.function.Supplier;

/** Shares JDK cleaners across HC5 clients and their responses. */
final class CleanerSupport {

    // Each JDK cleaner serializes registrations and removals on its own monitor.
    private static final List<Supplier<Cleaner>> cleaners = createCleaners();

    private static List<Supplier<Cleaner>> createCleaners() {
        int count = Math.min(8, Runtime.getRuntime().availableProcessors());
        ImmutableList.Builder<Supplier<Cleaner>> result = ImmutableList.builder();
        for (int i = 0; i < count; i++) {
            // Start a daemon only when a registering thread first uses this cleaner.
            String name = "dialogue-cleaner-" + i;
            result.add(Suppliers.memoize(() -> createCleaner(name)));
        }
        return result.build();
    }

    @VisibleForTesting
    static Cleaner createCleaner(String name) {
        return Cleaner.create(task -> {
            // Cleaner makes the thread a daemon. Avoid retaining the registering thread's request context.
            Thread thread = new Thread(null, task, name, 0L, false);
            thread.setContextClassLoader(ClassLoader.getSystemClassLoader());
            return thread;
        });
    }

    static Cleanable register(Object object, Runnable action) {
        int index = Math.floorMod(System.identityHashCode(Thread.currentThread()), cleaners.size());
        return cleaners.get(index).get().register(object, action);
    }

    private CleanerSupport() {}
}
