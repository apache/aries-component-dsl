/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.aries.component.dsl.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.aries.component.dsl.OSGiRunnable.ExecutionContext;
import org.apache.aries.component.dsl.OSGi;
import org.apache.aries.component.dsl.OSGiResult;
import org.apache.aries.component.dsl.Publisher;
import org.junit.Test;

public class CoalesceOSGiImplTest {

    /**
     * ARIES-2255: a publication made during an update (as a configuration
     * event does) is deferred until the update ends. Terminating it while the
     * deferred publication is still running must neither fail nor leak the
     * downstream result. The same applies to updating it.
     */
    @Test
    public void testTerminateWhileDeferredPublicationIsRunning() throws Exception {
        whileDeferredPublicationIsRunning(false);
    }

    @Test
    public void testUpdateWhileDeferredPublicationIsRunning() throws Exception {
        whileDeferredPublicationIsRunning(true);
    }

    private void whileDeferredPublicationIsRunning(boolean checkUpdate)
        throws Exception {

        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger added = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();
        AtomicReference<Publisher<? super String>> publisher = new AtomicReference<>();
        AtomicReference<OSGiResult> publication = new AtomicReference<>();

        OSGi<String> source = OSGiImpl.create((executionContext, op) -> {
            publisher.set(op);

            return new OSGiResultImpl(() -> {}, () -> false);
        });

        OSGi<String> program = OSGi.coalesce(source, OSGi.just("fallback")).effects(
            x -> {
                added.incrementAndGet();

                // Only the publication from the source is held up
                if ("update".equals(x)) {
                    publishing.countDown();
                    await(release);
                }
            },
            x -> removed.incrementAndGet());

        ExecutorService updates = Executors.newSingleThreadExecutor();
        ExecutorService closer = Executors.newSingleThreadExecutor();

        try {
            // The program is running on the fallback when the update arrives
            OSGiResult result = program.run(new ExecutionContext(null));

            Future<?> update = updates.submit(() -> UpdateSupport.runUpdate(
                () -> publication.set(publisher.get().publish("update"))));

            assertTrue(publishing.await(10, TimeUnit.SECONDS));

            if (checkUpdate) {
                // Nothing can be updated before the publication has ended
                assertFalse(publication.get().update());
            }

            // Terminate while the downstream publication has not returned
            Future<?> terminating = closer.submit(() -> publication.get().close());

            // Fails with a NullPointerException without the fix
            terminating.get(10, TimeUnit.SECONDS);

            release.countDown();

            update.get(10, TimeUnit.SECONDS);

            result.close();
        }
        finally {
            release.countDown();
            updates.shutdownNow();
            closer.shutdownNow();
        }

        // Every result that was published has been closed, none leaked
        assertEquals(added.get(), removed.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
