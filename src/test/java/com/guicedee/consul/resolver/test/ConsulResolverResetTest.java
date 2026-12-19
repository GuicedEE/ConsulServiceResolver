// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul.resolver.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.consul.ConsulOptions;
import com.guicedee.vertx.servicediscovery.ServiceResolverOptions;
import com.guicedee.vertx.servicediscovery.ServiceResolverRegistry;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.serviceresolver.ServiceAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Consul resolver cache and credentials across destroy and re-init against loopback stand-ins for the Consul
 * agent health API and for the resolved peers (no container needed). Generation A resolves through its own agent
 * and token; generation B rotates agent, token and peer. The resolver has no watch or timer of its own (each
 * resolution is a single health query), so the test asserts that no request reaches A's agent after destroy, that
 * the cached resolver is not reused, and that B never presents A's token.
 */
public class ConsulResolverResetTest {
    @Test
    void rotatesAgentAndTokenAndDoesNotReuseTheCachedResolver(@TempDir Path work) throws Exception {
        // The lifecycle owns JVM-wide statics, so the fixture runs in its own JVM.
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String modulePath = System.getProperty("jdk.module.path")
                + File.pathSeparator
                + Path.of(getClass()
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI());
        Path output = work.resolve("resolver-reset.log");
        Process child = new ProcessBuilder(
                        java.toString(),
                        "-DGUICEDEE_DISCOVERY_MODE=spi",
                        "-Dguicedee.test.consul.resolver.reset=true",
                        "--module-path",
                        modulePath,
                        "-m",
                        getClass().getModule().getName() + "/" + getClass().getName())
                .directory(work.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Consul resolver reset fixture timed out");
            assertEquals(0, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        var external = Vertx.vertx();
        var peerA = peer(external, "peer-a");
        var peerB = peer(external, "peer-b");
        var agentA = new Agent(external, peerA.actualPort());
        var agentB = new Agent(external, peerB.actualPort());
        var context = IGuiceContext.instance();
        try {
            rotate("a", agentA, "fake-token-a", "dc-a", "fake-fallback-token-a");
            start(context);
            var resolverA = ServiceResolverRegistry.getResolver("crs");
            var fallbackA = ServiceResolverRegistry.getResolver("crs-fallback");
            assertNotNull(resolverA);
            assertNotNull(fallbackA);
            assertEquals("peer-a", get(resolverA));
            assertEquals("peer-a", get(fallbackA));
            assertTrue(agentA.tokens().contains("fake-token-a"), "resolver options token: " + agentA.tokens());
            assertTrue(agentA.tokens().contains("fake-fallback-token-a"), "ConsulOptions fallback token: " + agentA.tokens());
            assertTrue(agentA.datacenters().contains("dc-a"));

            context.destroy();
            assertTrue(ServiceResolverRegistry.getResolvers().isEmpty(), "cached resolvers are evicted: " + ServiceResolverRegistry.getResolvers().keySet());
            int aRequests = agentA.log.size();
            Thread.sleep(1500);
            assertEquals(aRequests, agentA.log.size(), "no background watch or poll reaches A's agent after destroy");

            rotate("b", agentB, "fake-token-b", "dc-b", "fake-fallback-token-b");
            start(context);
            var resolverB = ServiceResolverRegistry.getResolver("crs");
            var fallbackB = ServiceResolverRegistry.getResolver("crs-fallback");
            assertNotSame(resolverA, resolverB);
            assertNotSame(fallbackA, fallbackB);
            assertEquals("peer-b", get(resolverB));
            assertEquals("peer-b", get(fallbackB));
            assertEquals(List.of("fake-fallback-token-b", "fake-token-b"), agentB.tokens().stream().sorted().toList());
            assertTrue(agentB.datacenters().contains("dc-b"));
            assertEquals(aRequests, agentA.log.size(), "B never contacts A's agent");

            context.destroy();
            assertTrue(ServiceResolverRegistry.getResolvers().isEmpty());
        } finally {
            try {
                context.destroy();
            } finally {
                external.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
    }

    private static void rotate(String generation, Agent agent, String token, String datacenter, String fallbackToken) {
        System.setProperty("guicedee.test.consul.generation", generation);
        System.setProperty("SERVICE_RESOLVER_CRS_CONSUL_HOST", "127.0.0.1");
        System.setProperty("SERVICE_RESOLVER_CRS_CONSUL_PORT", Integer.toString(agent.port));
        System.setProperty("SERVICE_RESOLVER_CRS_CONSUL_TOKEN", token);
        System.setProperty("SERVICE_RESOLVER_CRS_CONSUL_DATACENTER", datacenter);
        // The second resolver leaves its own consul host at the default and takes the named ConsulOptions.
        System.setProperty("CONSUL_CRS_FALLBACK_HOST", "127.0.0.1");
        System.setProperty("CONSUL_CRS_FALLBACK_PORT", Integer.toString(agent.port));
        System.setProperty("CONSUL_CRS_FALLBACK_TOKEN", fallbackToken);
    }

    private static void start(IGuiceContext context) throws Exception {
        IGuiceContext.registerModule(ConsulResolverResetTest.class);
        context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    private static String get(io.vertx.core.net.AddressResolver<ServiceAddress> resolver) throws Exception {
        var client = VertXPreStartup.getVertx()
                .httpClientBuilder()
                .withAddressResolver(resolver)
                .build();
        try {
            return client.request(new RequestOptions()
                            .setMethod(HttpMethod.GET)
                            .setURI("/")
                            .setServer(ServiceAddress.of("reset-target"))
                            .setTimeout(5000))
                    .compose(request -> request.send())
                    .compose(response -> response.body())
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS)
                    .toString();
        } finally {
            client.close();
        }
    }

    private static io.vertx.core.http.HttpServer peer(Vertx vertx, String body) throws Exception {
        var server = vertx.createHttpServer().requestHandler(request -> request.response().end(body));
        server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server;
    }

    record Request(String path, String token, String dc) {}

    /** Loopback Consul agent answering the health-service query with one instance pointing at a peer. */
    private static final class Agent {
        final List<Request> log = new CopyOnWriteArrayList<>();
        final io.vertx.core.http.HttpServer server;
        final int port;

        Agent(Vertx vertx, int peerPort) throws Exception {
            server = vertx.createHttpServer().requestHandler(request -> {
                log.add(new Request(request.path(), request.getHeader("X-Consul-Token"), request.getParam("dc")));
                if (!request.path().startsWith("/v1/health/service/")) {
                    request.response().setStatusCode(404).end();
                    return;
                }
                var entry = new JsonObject()
                        .put("Node", new JsonObject()
                                .put("ID", "node-id")
                                .put("Node", "node")
                                .put("Address", "127.0.0.1")
                                .put("Datacenter", "dc"))
                        .put("Service", new JsonObject()
                                .put("ID", "reset-target-1")
                                .put("Service", "reset-target")
                                .put("Tags", new JsonArray())
                                .put("Address", "127.0.0.1")
                                .put("Port", peerPort))
                        .put("Checks", new JsonArray());
                request.response()
                        .putHeader("Content-Type", "application/json")
                        .putHeader("X-Consul-Index", "1")
                        .end(new JsonArray().add(entry).encode());
            });
            server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            port = server.actualPort();
        }

        List<String> tokens() {
            return log.stream().map(Request::token).distinct().toList();
        }

        List<String> datacenters() {
            return log.stream().map(Request::dc).distinct().toList();
        }
    }

    @ServiceResolverOptions(value = "crs", type = "consul")
    public static final class Primary {}

    @ServiceResolverOptions(value = "crs-fallback", type = "consul")
    @ConsulOptions(value = "crs-fallback")
    public static final class Fallback {}

    public static final class Fixture implements IGuiceDiscovery<Fixture> {
        @Override
        public Collection<Class<?>> classes() {
            return Boolean.getBoolean("guicedee.test.consul.resolver.reset") && System.getProperty("guicedee.test.consul.generation") != null
                    ? List.of(Primary.class, Fallback.class)
                    : List.of();
        }
    }
}
