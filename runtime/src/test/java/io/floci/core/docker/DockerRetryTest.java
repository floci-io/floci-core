package io.floci.core.docker;

import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.BindException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Docker daemon calls made concurrently over the single shared socket intermittently fail with
 * a transient I/O error ({@code Broken pipe} / {@code Connection reset}) that docker-java wraps
 * in a {@link RuntimeException}. Such failures clear on a retry; anything else must surface
 * immediately. {@link DockerRetry} centralises that policy for every docker call site.
 */
class DockerRetryTest {

    @Test
    void brokenPipeNestedInRuntimeExceptionIsTransient() {
        assertTrue(DockerRetry.isTransientIo(new RuntimeException(new IOException("Broken pipe"))));
    }

    @Test
    void connectionResetIsTransient() {
        assertTrue(DockerRetry.isTransientIo(new RuntimeException("Connection reset by peer")));
    }

    @Test
    void directIoExceptionIsTransient() {
        assertTrue(DockerRetry.isTransientIo(new IOException("Broken pipe")));
    }

    @Test
    void plainRuntimeExceptionIsNotTransient() {
        assertFalse(DockerRetry.isTransientIo(new RuntimeException("400 Bad Request")));
    }

    // ConnectionRequestTimeoutException extends InterruptedIOException extends IOException, so the
    // old "any IOException in the cause chain is transient" rule wrongly retried it. It means the
    // httpclient5 pool has no free connection/lease after waiting the full request timeout, the
    // pool is exhausted, not the socket blipping. Retrying just re-enters another full wait and
    // adds more pressure to an already-starved pool, so this must NOT be classified as transient.
    @Test
    void connectionRequestTimeoutIsNotTransient() {
        assertFalse(DockerRetry.isTransientIo(new ConnectionRequestTimeoutException("Timeout waiting for connection from pool")));
    }

    // A plain InterruptedIOException (e.g. from Thread.interrupt() during a blocking read) signals
    // cancellation/shutdown, not a socket blip. Retrying it masks the interrupt and delays
    // shutdown, so it must not be classified as transient either, same rule as its
    // ConnectionRequestTimeoutException subtype above, just not pool-exhaustion-specific.
    @Test
    void plainInterruptedIoExceptionIsNotTransient() {
        assertFalse(DockerRetry.isTransientIo(new InterruptedIOException("interrupted")));
    }

    // A single forward walk returns true as soon as it hits the outer IOException, never
    // reaching the InterruptedIOException wrapped inside it, the exclusion must be checked
    // over the whole chain before the general "any IOException is transient" rule applies.
    @Test
    void interruptedIoExceptionWrappedInAnotherIOExceptionIsStillNotTransient() {
        assertFalse(DockerRetry.isTransientIo(
                new IOException("wrapper", new InterruptedIOException("interrupted"))));
    }

    // java.net.SocketTimeoutException extends InterruptedIOException, but a slow daemon
    // response is a socket blip like Broken pipe/Connection reset, not a genuine interrupt or
    // pool exhaustion -- it must stay retryable.
    @Test
    void socketTimeoutExceptionIsStillTransientDespiteExtendingInterruptedIOException() {
        assertTrue(DockerRetry.isTransientIo(new SocketTimeoutException("Read timed out")));
    }

    @Test
    void recoversAfterTransientFailures() {
        AtomicInteger calls = new AtomicInteger();
        DockerRetry.run(4, 0L, () -> {
            if (calls.incrementAndGet() < 3) {
                throw new RuntimeException(new IOException("Broken pipe"));
            }
        });
        assertEquals(3, calls.get());
    }

    @Test
    void returnsValueFromSupplierVariant() {
        AtomicInteger calls = new AtomicInteger();
        String result = DockerRetry.call(3, 0L, () -> {
            if (calls.incrementAndGet() < 2) {
                throw new RuntimeException(new IOException("Broken pipe"));
            }
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(2, calls.get());
    }

    @Test
    void exhaustsThenRethrowsLastTransient() {
        AtomicInteger calls = new AtomicInteger();
        RuntimeException boom = assertThrows(RuntimeException.class,
                () -> DockerRetry.run(3, 0L, () -> {
                    calls.incrementAndGet();
                    throw new RuntimeException(new IOException("Broken pipe"));
                }));
        assertEquals(3, calls.get());
        assertTrue(DockerRetry.isTransientIo(boom));
    }

    @Test
    void backoffIsExponentialAndCapped() {
        assertEquals(500L, DockerRetry.backoffDelay(1, 500L, 8000L));
        assertEquals(1000L, DockerRetry.backoffDelay(2, 500L, 8000L));
        assertEquals(2000L, DockerRetry.backoffDelay(3, 500L, 8000L));
        assertEquals(4000L, DockerRetry.backoffDelay(4, 500L, 8000L));
        assertEquals(8000L, DockerRetry.backoffDelay(5, 500L, 8000L)); // 8000 hits cap
        assertEquals(8000L, DockerRetry.backoffDelay(9, 500L, 8000L)); // capped, no overflow
        assertEquals(0L, DockerRetry.backoffDelay(3, 0L, 8000L));      // zero base stays zero
    }

    @Test
    void doesNotRetryNonTransient() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException expected = new IllegalStateException("nope");
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> DockerRetry.run(5, 0L, () -> {
                    calls.incrementAndGet();
                    throw expected;
                }));
        assertEquals(1, calls.get());
        assertSame(expected, thrown);
    }

    @Test
    void interruptedExceptionFromOperationRestoresFlagAndIsNotRetried() {
        // Catches: wrapping an InterruptedException from the operation without restoring the
        // thread's interrupt flag, or retrying past a cancellation.
        AtomicInteger calls = new AtomicInteger();
        try {
            assertThrows(RuntimeException.class, () -> DockerRetry.call(5, 0L, () -> {
                calls.incrementAndGet();
                throw new InterruptedException("stop");
            }));
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, calls.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void rejectsMaxAttemptsBelowOne() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalArgumentException.class,
                () -> DockerRetry.run(0, 0L, calls::incrementAndGet));
        assertThrows(IllegalArgumentException.class,
                () -> DockerRetry.run(-1, 0L, calls::incrementAndGet));
        // The misconfiguration must fail loudly, not silently skip the call entirely.
        assertEquals(0, calls.get());
    }

    @Test
    void brokenPipeMatchesRegardlessOfCase() {
        // The daemon's capitalisation is not a contract, and the default locale must not decide
        // whether a transient drop is recognised.
        assertTrue(DockerRetry.isTransientIo(new RuntimeException("broken pipe")));
        assertTrue(DockerRetry.isTransientIo(new RuntimeException("BROKEN PIPE")));
        assertTrue(DockerRetry.isTransientIo(new RuntimeException("Broken Pipe")));
    }

    @Test
    void isTransientIo_missingDockerSocket_isNotTransient() {
        // Floci started without a mounted docker socket: a retry cannot create the file.
        assertFalse(DockerRetry.isTransientIo(new SocketException("No such file or directory")));
        assertFalse(DockerRetry.isTransientIo(
                new RuntimeException(new SocketException("No such file or directory"))));
        assertFalse(DockerRetry.isTransientIo(
                new IOException("Broken pipe", new SocketException("NO SUCH FILE OR DIRECTORY"))));
    }

    @Test
    void isTransientIo_dockerSocketPermissionDenied_isNotTransient() {
        // The socket file exists but this process may not open it: a retry cannot change that.
        assertFalse(DockerRetry.isTransientIo(new BindException("Permission denied")));
        assertFalse(DockerRetry.isTransientIo(
                new RuntimeException(new BindException("Permission denied"))));
        assertFalse(DockerRetry.isTransientIo(
                new IOException("Broken pipe", new SocketException("PERMISSION DENIED"))));
    }

    @Test
    void isTransientIo_missingOrDeniedNamedPipe_isNotTransient() {
        // Windows without Docker running: the pipe is absent and its exception message is only the
        // pipe's name, so the message match above cannot see it. Each retry cost a 30 s connect.
        assertFalse(DockerRetry.isTransientIo(new NoSuchFileException("\\\\.\\pipe\\docker_engine")));
        assertFalse(DockerRetry.isTransientIo(
                new RuntimeException(new NoSuchFileException("\\\\.\\pipe\\docker_engine"))));
        assertFalse(DockerRetry.isTransientIo(new AccessDeniedException("\\\\.\\pipe\\docker_engine")));
    }

    @Test
    void aNotRetryableIoExceptionIsNeitherTransientNorADaemonFailure() {
        RuntimeException open = new RuntimeException(new BreakerOpen());

        assertFalse(DockerRetry.isTransientIo(open));
        assertFalse(DockerRetry.isDaemonFailure(open));
        assertFalse(DockerRetry.isTransientIo(new IOException("Broken pipe", new BreakerOpen())));
        assertFalse(DockerRetry.isDaemonFailure(new IOException("Broken pipe", new BreakerOpen())));
    }

    @Test
    void daemonFailureCountsTransportFailuresAndUnusableSocketsOnly() {
        assertTrue(DockerRetry.isDaemonFailure(new RuntimeException(new SocketException("Connection reset"))));
        assertTrue(DockerRetry.isDaemonFailure(new RuntimeException(new NoSuchFileException("/var/run/docker.sock"))));
        assertTrue(DockerRetry.isDaemonFailure(new BindException("Permission denied")));
        assertFalse(DockerRetry.isDaemonFailure(new RuntimeException(new ConnectionRequestTimeoutException("lease"))));
        assertFalse(DockerRetry.isDaemonFailure(
                new DockerRetry.LocalFailure("tar", new IOException("source missing"))));
        assertFalse(DockerRetry.isDaemonFailure(new RuntimeException("name conflict")));
    }

    @Test
    void aCertificateThatFailsValidationIsNotRetriedButStillCountsAsADaemonFailure() {
        SSLHandshakeException untrusted = new SSLHandshakeException("PKIX path building failed");
        untrusted.initCause(new CertificateException("unable to find valid certification path"));
        RuntimeException wrongHost = new RuntimeException(new SSLPeerUnverifiedException("no name matching host"));

        assertFalse(DockerRetry.isTransientIo(new RuntimeException(untrusted)));
        assertFalse(DockerRetry.isTransientIo(wrongHost));
        assertTrue(DockerRetry.isDaemonFailure(new RuntimeException(untrusted)));
        assertTrue(DockerRetry.isDaemonFailure(wrongHost));
    }

    @Test
    void aHandshakeCutShortByTheConnectionIsStillTransient() {
        assertTrue(DockerRetry.isTransientIo(
                new RuntimeException(new SSLHandshakeException("Remote host terminated the handshake"))));
    }

    @Test
    void anAttemptThatTimesOutAtTheDeadlineIsNotRetried() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> DockerRetry.call(6, 500L, Duration.ofSeconds(30), clock::get,
                advancing(clock, 1), () -> {
                    calls.incrementAndGet();
                    clock.addAndGet(Duration.ofSeconds(30).toNanos());
                    throw new SocketTimeoutException("Read timed out");
                }));

        assertEquals(1, calls.get());
    }

    @Test
    void failuresWithinTheDeadlineAreRetriedUntilABackoffWouldEndPastIt() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();

        // Backoffs of 500, 1000 and 2000 ms; the third would end past 3 s.
        assertThrows(RuntimeException.class, () -> DockerRetry.call(6, 500L, Duration.ofSeconds(3), clock::get,
                advancing(clock, 1), () -> {
                    calls.incrementAndGet();
                    throw new SocketException("Broken pipe");
                }));

        assertEquals(3, calls.get());
        assertEquals(Duration.ofMillis(1500).toNanos(), clock.get());
    }

    @Test
    void aBackoffThatOversleepsTheDeadlineStartsNoFurtherAttempt() {
        AtomicLong clock = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();

        assertThrows(RuntimeException.class, () -> DockerRetry.call(6, 500L, Duration.ofSeconds(3), clock::get,
                advancing(clock, 10), () -> {
                    calls.incrementAndGet();
                    throw new SocketException("Broken pipe");
                }));

        assertEquals(1, calls.get());
    }

    @Test
    void interruptionDuringABackoffRestoresTheFlagAndStopsRetrying() {
        AtomicInteger calls = new AtomicInteger();
        try {
            assertThrows(RuntimeException.class, () -> DockerRetry.call(6, 500L, null, System::nanoTime, millis -> {
                throw new InterruptedException("shutdown");
            }, () -> {
                calls.incrementAndGet();
                throw new SocketException("Broken pipe");
            }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, calls.get());
    }

    /** A wait that moves {@code clock} instead of sleeping, by {@code factor} times what was asked. */
    private static DockerRetry.BackoffWait advancing(AtomicLong clock, int factor) {
        return millis -> clock.addAndGet(Duration.ofMillis(millis * factor).toNanos());
    }

    /** What an emulator's circuit breaker raises instead of making the call. */
    private static final class BreakerOpen extends IOException implements DockerRetry.NotRetryable {
        BreakerOpen() {
            super("Docker daemon is unreachable");
        }
    }
}
