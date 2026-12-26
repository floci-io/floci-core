package io.floci.core.dns;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramPacket;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * The embedded UDP DNS server the containers an emulator launches are given as their resolver. A {@link DnsResolver}
 * decides what happens to each query; what it does not answer goes to the upstream resolvers.
 *
 * <p>It is not a bean and listens only when told to: each emulator creates it at startup, when it runs where its
 * containers can reach it, and passes {@link #containerAddress()} to the containers it creates.
 */
public final class DnsServer {

    private static final Logger LOG = Logger.getLogger(DnsServer.class);

    private static final String LOOPBACK = "127.0.0.1";
    /** How long startup waits for the listener containers are given, before any of them can be launched. */
    private static final long CONTAINER_LISTENER_WAIT_SECONDS = 5;
    // Forwards block a thread for up to the forwarder's timeout per target, so they get their own
    // bounded pool: a burst of queries to a dead resolver must not take every thread of the
    // shared worker pool that resolvers and the rest of the emulator also run on.
    private static final String FORWARD_POOL_NAME = "floci-dns-forward";
    private static final int FORWARD_POOL_SIZE = 8;

    private final Vertx vertx;
    private final DnsResolver resolver;
    private final List<DnsTarget> upstreams;
    private volatile String containerAddress;
    private volatile WorkerExecutor forwardPool;

    /**
     * @param upstreams the resolvers names the emulator does not hold are forwarded to, in order
     *         ({@link DnsUpstreams#compose})
     */
    public DnsServer(Vertx vertx, DnsResolver resolver, List<String> upstreams) {
        this(vertx, upstreams.stream().map(DnsTarget::new).toList(), resolver);
    }

    DnsServer(Vertx vertx, List<DnsTarget> upstreams, DnsResolver resolver) {
        this.vertx = vertx;
        this.resolver = resolver;
        this.upstreams = List.copyOf(upstreams);
    }

    /**
     * Listens on port 53 of {@code address}, the emulator's address on the network its containers join, for those
     * containers, and logs a warning when it cannot.
     */
    public void listenForContainers(String address) {
        listenForContainers(address, failure ->
                LOG.warnv("Embedded DNS server failed to bind on {0}:53: {1}", address, failure.getMessage()));
    }

    /**
     * {@link #listenForContainers(String)}, with {@code onFailure} told why it cannot listen. Returns when the bind
     * succeeds or fails, or after five seconds: until then {@link #containerAddress()} is empty, and a container
     * launched in that window would be created without the emulator's resolver and never be given it.
     */
    public void listenForContainers(String address, Consumer<Throwable> onFailure) {
        Future<DatagramSocket> bound = listenForContainers(address, DnsTarget.DEFAULT_PORT)
                .onSuccess(socket -> LOG.infov("Embedded DNS server started on {0}:53, resolving {1} → {0}",
                        address, resolver))
                .onFailure(onFailure::accept);
        try {
            bound.toCompletionStage().toCompletableFuture().get(CONTAINER_LISTENER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException ignored) {
            // onFailure has been told why; containers keep resolving without this server.
        } catch (TimeoutException e) {
            LOG.warnv("Embedded DNS server on {0}:53 did not finish binding within {1} seconds; containers "
                    + "launched before it does are not given the emulator''s resolver",
                    address, String.valueOf(CONTAINER_LISTENER_WAIT_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Listens on {@code port} of {@code address} for containers without waiting for the bind or logging it. Port 0
     * takes a free one, which the socket then tells.
     */
    public Future<DatagramSocket> listenForContainers(String address, int port) {
        return listen(address, port, true).map(socket -> {
            containerAddress = address;
            return socket;
        });
    }

    /**
     * Listens on {@code port} of the loopback for the host's own resolver. This listener answers the emulator's names
     * with the loopback address and refuses the others instead of forwarding them: the host's resolver handles those
     * itself, and a forwarded name it routes to the emulator would come straight back.
     */
    public void listenForHost(int port) {
        if (port < 1 || port > 65535) {
            LOG.warnv("Ignoring DNS host port {0}: not a port between 1 and 65535", String.valueOf(port));
            return;
        }
        listen(LOOPBACK, port, false)
                .onSuccess(socket -> LOG.infov("Embedded DNS server listening for the host on {0}:{1}",
                        LOOPBACK, String.valueOf(port)))
                .onFailure(failure -> LOG.warnv("Embedded DNS server failed to bind on {0}:{1}: {2}",
                        LOOPBACK, String.valueOf(port), failure.getMessage()));
    }

    /** The address to give containers as their resolver; empty while no listener for them is bound. */
    public Optional<String> containerAddress() {
        return Optional.ofNullable(containerAddress);
    }

    /**
     * Listens on {@code port} of {@code address}, without making it the address containers are given. Port 0 takes a
     * free one. It binds that address only: a wildcard bind can reply from another interface, which clients reject.
     *
     * @param forwardsUnknownNames whether names the resolver leaves to the upstreams are forwarded; refused if not
     */
    public Future<DatagramSocket> listen(String address, int port, boolean forwardsUnknownNames) {
        DatagramSocket socket = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        return socket.listen(port, address).map(bound -> {
            bound.handler(packet -> handle(bound, packet, address, forwardsUnknownNames));
            return bound;
        });
    }

    private void handle(DatagramSocket socket, DatagramPacket packet, String address, boolean forwardsUnknownNames) {
        DnsQuery query = DnsQuery.parse(packet.data().getBytes()).orElse(null);
        if (query == null) {
            LOG.debugv("Ignoring a DNS packet from {0} that is not a query", packet.sender().host());
            return;
        }
        DnsResolver.Client client = new DnsResolver.Client(packet.sender().host(), address);
        // Not ordered, so one slow lookup does not hold up the queries behind it.
        vertx.executeBlocking(() -> resolver.resolve(query, client), false)
                .compose(outcome -> reply(query, outcome, forwardsUnknownNames))
                .onSuccess(reply -> reply.ifPresent(bytes ->
                        socket.send(Buffer.buffer(bytes), packet.sender().port(), packet.sender().host())))
                .onFailure(failure -> LOG.warnv(failure, "DNS query for {0} failed", query.name()));
    }

    private Future<Optional<byte[]>> reply(DnsQuery query, DnsResolver.Outcome outcome, boolean forwardsUnknownNames) {
        return switch (outcome) {
            case DnsResolver.Answer answer -> Future.succeededFuture(Optional.of(answer.response().encode(query)));
            case DnsResolver.Forward forward -> forward(query, forward.targets()).recover(failure -> {
                LOG.warnv("DNS forwarding for {0} failed on every target {1}: {2}",
                        query.name(), forward.targets(), failure.getMessage());
                return Future.succeededFuture(Optional.of(DnsResponse.serverFailure().encode(query)));
            });
            case DnsResolver.Upstream ignored when !forwardsUnknownNames ->
                    Future.succeededFuture(Optional.of(DnsResponse.refused(query).encode(query)));
            case DnsResolver.Upstream ignored when upstreams.isEmpty() -> Future.succeededFuture(Optional.empty());
            case DnsResolver.Upstream ignored -> forward(query, upstreams).recover(failure -> {
                LOG.warnv("DNS forwarding failed on all upstreams {0}: {1}", upstreams, failure.getMessage());
                return Future.succeededFuture(Optional.empty());
            });
        };
    }

    /** Not ordered either, so one unresponsive resolver does not hold up forwarding for every other query. */
    private Future<Optional<byte[]>> forward(DnsQuery query, List<DnsTarget> targets) {
        return forwardPool().executeBlocking(() -> Optional.of(DnsForwarder.forward(query.packet(), targets)), false);
    }

    private WorkerExecutor forwardPool() {
        WorkerExecutor pool = forwardPool;
        if (pool == null) {
            synchronized (this) {
                pool = forwardPool;
                if (pool == null) {
                    pool = vertx.createSharedWorkerExecutor(FORWARD_POOL_NAME, FORWARD_POOL_SIZE);
                    forwardPool = pool;
                }
            }
        }
        return pool;
    }
}
