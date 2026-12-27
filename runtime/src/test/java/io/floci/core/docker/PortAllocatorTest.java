package io.floci.core.docker;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PortAllocatorTest {

    @Test
    void allocatesPortInRange() {
        PortAllocator allocator = new PortAllocator();
        // Use a high ephemeral range unlikely to conflict with real services
        int port = allocator.allocate(19900, 19999);
        assertTrue(port >= 19900 && port <= 19999, "Port should be within range");
        allocator.release(port);
    }

    @Test
    void reservedPortIsSkippedByNextCaller() {
        PortAllocator allocator = new PortAllocator();
        int first = allocator.allocate(19900, 19999);
        int second = allocator.allocate(19900, 19999);
        assertNotEquals(first, second, "Two sequential allocations must return different ports");
        allocator.release(first);
        allocator.release(second);
    }

    @Test
    void releasedPortBecomesAvailableAgain() {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        allocator.release(port);
        // After release the same port can be re-allocated
        int reused = allocator.allocate(19900, 19999);
        assertEquals(port, reused, "Released port should be the first candidate again");
        allocator.release(reused);
    }

    @Test
    void concurrentAllocationsAreUnique() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int threads = 20;
        CyclicBarrier ready = new CyclicBarrier(threads);
        List<Callable<Integer>> tasks = Collections.nCopies(threads, () -> {
            ready.await(10, TimeUnit.SECONDS);
            return allocator.allocate(19900, 19999);
        });
        Set<Integer> ports = new HashSet<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (Future<Integer> port : pool.invokeAll(tasks, 30, TimeUnit.SECONDS)) {
                ports.add(port.get());
            }
        }
        assertEquals(threads, ports.size(), "two callers got the same port: " + ports);
    }

    @Test
    void aNumberThatIsNoPortIsNeverHandedOut() {
        PortAllocator allocator = new PortAllocator();

        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(0));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(-1));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(65_536));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFreeForInProcessListener(0));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFreeForInProcessListener(65_536));
    }

    @Test
    void markReservedHoldsAPortWithoutCheckingItAndTellsWhetherItWasHeld() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        allocator.release(port);

        try (ServerSocket bound = new ServerSocket(port)) {
            assertTrue(allocator.markReserved(port), "a bound port is reserved all the same");
        }
        assertFalse(allocator.markReserved(port));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        allocator.release(port);
        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
    }

    @Test
    void allocateIfFreeHandsOutThatPortOnlyWhileNothingHoldsIt() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);
        allocator.release(port);

        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        // Reserved now, as allocate leaves a port it hands out.
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        allocator.release(port);
        try (ServerSocket bound = new ServerSocket(port)) {
            assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        }
        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        allocator.release(port);
    }

    /**
     * A port the caller holds is kept while nothing else holds it, and stays reserved meanwhile; one something binds
     * is released, so it is free to allocate again once that goes.
     */
    @Test
    void keepIfFreeKeepsAHeldPortReservedOnlyWhileNothingElseHoldsIt() throws Exception {
        PortAllocator allocator = new PortAllocator();
        int port = allocator.allocate(19900, 19999);

        assertEquals(OptionalInt.of(port), allocator.keepIfFree(port));
        assertEquals(OptionalInt.empty(), allocator.allocateIfFree(port));
        try (ServerSocket bound = new ServerSocket(port)) {
            assertEquals(OptionalInt.empty(), allocator.keepIfFree(port));
        }
        assertEquals(OptionalInt.of(port), allocator.allocateIfFree(port));
        allocator.release(port);
    }

    @Test
    void throwsWhenRangeExhausted() {
        PortAllocator allocator = new PortAllocator();
        // Allocate the only port in a single-port range
        int port = allocator.allocate(19900, 19900);
        // Now the range is full — next call must throw
        assertThrows(RuntimeException.class, () -> allocator.allocate(19900, 19900));
        allocator.release(port);
    }

    @Test
    void allocateAndStartMovesPastPortsDockerReportsInUseAndReleasesThem() {
        PortAllocator allocator = new HostBlindPortAllocator();
        List<Integer> tried = new ArrayList<>();

        int started = allocator.allocateAndStart(19900, 19902, port -> {
            tried.add(port);
            if (port < 19902) {
                throw new RuntimeException("Bind for 127.0.0.1:" + port + " failed: port is already allocated");
            }
            return port;
        });

        assertEquals(19902, started);
        assertEquals(List.of(19900, 19901, 19902), tried);
        assertEquals(19900, allocator.allocate(19900, 19902), "refused ports must be released");
        assertEquals(19901, allocator.allocate(19900, 19902), "refused ports must be released");
        assertThrows(RuntimeException.class, () -> allocator.allocate(19902, 19902),
                "the port the start succeeded on must stay reserved");
    }

    @Test
    void allocateAndStartNamesTheRefusedPortsWhenTheRangeRunsOut() {
        PortAllocator allocator = new HostBlindPortAllocator();

        RuntimeException e = assertThrows(RuntimeException.class, () -> allocator.allocateAndStart(19900, 19901,
                port -> {
                    throw new RuntimeException(new IOException("listen tcp4 0.0.0.0:" + port
                            + ": bind: address already in use"));
                }));

        assertEquals("Docker reports host ports [19900, 19901] already in use and no other port in 19900-19901"
                + " is free", e.getMessage());
        assertEquals(19900, allocator.allocate(19900, 19901), "refused ports must be released");
        assertEquals(19901, allocator.allocate(19900, 19901), "refused ports must be released");
    }

    @Test
    void allocateAndStartReleasesThePortAndRethrowsAnyOtherFailure() {
        PortAllocator allocator = new HostBlindPortAllocator();
        RuntimeException failure = new RuntimeException("Cannot connect to the Docker daemon");
        List<Integer> tried = new ArrayList<>();

        RuntimeException e = assertThrows(RuntimeException.class, () -> allocator.allocateAndStart(19900, 19901,
                port -> {
                    tried.add(port);
                    throw failure;
                }));

        assertSame(failure, e);
        assertEquals(List.of(19900), tried);
        assertEquals(19900, allocator.allocate(19900, 19901), "the chosen port must be released");
    }

    @Test
    void allocateAndStartReleasesThePortWhenTheStartThrowsAnError() {
        PortAllocator allocator = new HostBlindPortAllocator();
        Error failure = new NoClassDefFoundError("missing");

        assertSame(failure, assertThrows(Error.class, () -> allocator.allocateAndStart(19900, 19901, port -> {
            throw failure;
        })));

        assertEquals(19900, allocator.allocate(19900, 19901), "the chosen port must be released");
    }

    /** Skips the host probe, so the same ports are free on any machine. */
    private static final class HostBlindPortAllocator extends PortAllocator {

        @Override
        public boolean isPortFree(int port) {
            return true;
        }
    }
}
