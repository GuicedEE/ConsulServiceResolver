// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul.resolver.test;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.consul.ConsulOptions;
import com.guicedee.vertx.servicediscovery.ServiceResolverOptions;
import com.guicedee.vertx.servicediscovery.ServiceResolverRegistry;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.consul.ConsulClient;
import io.vertx.ext.consul.ConsulClientOptions;
import io.vertx.ext.consul.ServiceOptions;
import io.vertx.serviceresolver.ServiceAddress;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Consul resolver reset (destroy, then start again with another agent and token) against two real Consul agents
 * in disposable containers. Each agent enforces ACLs with a different management token, so a generation that
 * resolved through the wrong agent or presented the previous generation's token would be refused by the server
 * rather than merely observed to differ. Peers are in-JVM HTTP servers registered in the agent's real catalog.
 *
 * <p>As in {@link ConsulResolverResetTest} the lifecycle owns JVM-wide statics, so the fixture runs in its own
 * JVM; the container endpoints and tokens are handed to it as system properties.
 */
@Tag("integration")
public class ConsulResolverRealAgentResetTest {
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "hashicorp/consul:1.21@sha256:6126c30072690cb3173a450ff5bde120c3a01e11c9dccab83b1b2314d4c828bd");

    @SuppressWarnings("resource")
    private static GenericContainer<?> agent(String managementToken) {
        String acl = "{\"acl\":{\"enabled\":true,\"default_policy\":\"deny\",\"tokens\":{\"initial_management\":\""
                + managementToken + "\",\"agent\":\"" + managementToken + "\"}}}";
        return new GenericContainer<>(IMAGE)
                .withExposedPorts(8500)
                .withCommand("agent", "-dev", "-client=0.0.0.0")
                .withEnv("CONSUL_LOCAL_CONFIG", acl)
                .waitingFor(Wait.forHttp("/v1/status/leader")
                        .forResponsePredicate(leader -> leader.length() > 2)
                        .withStartupTimeout(Duration.ofSeconds(60)));
    }

    @Test
    void resolverRotatesAgentAndTokenAgainstRealAclAgents(@TempDir Path work) throws Exception {
        try (var agentA = agent("real-token-a");
                var agentB = agent("real-token-b")) {
            agentA.start();
            agentB.start();
            var external = Vertx.vertx();
            var peerA = peer(external, "peer-a");
            var peerB = peer(external, "peer-b");
            try {
                register(external, agentA, "real-token-a", peerA.actualPort());
                register(external, agentB, "real-token-b", peerB.actualPort());

                Path java = Path.of(System.getProperty("java.home"), "bin", "java");
                String modulePath = System.getProperty("jdk.module.path")
                        + File.pathSeparator
                        + Path.of(getClass()
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI());
                Path output = work.resolve("resolver-real-reset.log");
                Process child = new ProcessBuilder(
                                java.toString(),
                                "-DGUICEDEE_DISCOVERY_MODE=spi",
                                "-Dguicedee.test.consul.resolver.real=true",
                                "-Dreal.a.host=" + agentA.getHost(),
                                "-Dreal.a.port=" + agentA.getMappedPort(8500),
                                "-Dreal.b.host=" + agentB.getHost(),
                                "-Dreal.b.port=" + agentB.getMappedPort(8500),
                                "--module-path",
                                modulePath,
                                "-m",
                                getClass().getModule().getName() + "/" + getClass().getName())
                        .directory(work.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
                try {
                    assertTrue(child.waitFor(90, TimeUnit.SECONDS), "Real agent resolver reset fixture timed out");
                    assertEquals(0, child.exitValue(), Files.readString(output));
                } finally {
                    if (child.isAlive()) child.destroyForcibly();
                }
            } finally {
                await(peerA.close());
                await(peerB.close());
                await(external.close());
            }
        }
    }

    private static void register(Vertx vertx, GenericContainer<?> agent, String token, int peerPort) throws Exception {
        var client = ConsulClient.create(
                vertx,
                new ConsulClientOptions()
                        .setHost(agent.getHost())
                        .setPort(agent.getMappedPort(8500))
                        .setAclToken(token));
        try {
            await(client.registerService(new ServiceOptions()
                    .setName("reset-target")
                    .setId("reset-target-1")
                    .setAddress("127.0.0.1")
                    .setPort(peerPort)));
        } finally {
            client.close();
        }
    }

    private static io.vertx.core.http.HttpServer peer(Vertx vertx, String body) throws Exception {
        var server = vertx.createHttpServer().requestHandler(request -> request.response().end(body));
        await(server.listen(0, "127.0.0.1"));
        return server;
    }

    private static <T> T await(io.vertx.core.Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    /** Runs in the child JVM. */
    public static void main(String[] args) throws Exception {
        var context = IGuiceContext.instance();
        try {
            generation("a", "real-token-a");
            start(context);
            var primaryA = ServiceResolverRegistry.getResolver("rcrs");
            var fallbackA = ServiceResolverRegistry.getResolver("rcrs-fallback");
            assertNotNull(primaryA);
            assertNotNull(fallbackA);
            assertEquals("peer-a", get(primaryA));
            assertEquals("peer-a", get(fallbackA));

            context.destroy();
            assertTrue(
                    ServiceResolverRegistry.getResolvers().isEmpty(),
                    "cached resolvers are evicted: " + ServiceResolverRegistry.getResolvers().keySet());

            // B talks to the other agent with the other token. Reusing A's token or endpoint would be denied.
            generation("b", "real-token-b");
            start(context);
            var primaryB = ServiceResolverRegistry.getResolver("rcrs");
            var fallbackB = ServiceResolverRegistry.getResolver("rcrs-fallback");
            assertNotSame(primaryA, primaryB);
            assertNotSame(fallbackA, fallbackB);
            assertEquals("peer-b", get(primaryB));
            assertEquals("peer-b", get(fallbackB));
            context.destroy();
            assertTrue(ServiceResolverRegistry.getResolvers().isEmpty());

            // A stale credential against a real ACL agent is refused, proving the tokens are genuinely enforced.
            System.setProperty("SERVICE_RESOLVER_RCRS_CONSUL_TOKEN", "real-token-a");
            System.setProperty("CONSUL_RCRS_FALLBACK_TOKEN", "real-token-a");
            start(context);
            var stale = ServiceResolverRegistry.getResolver("rcrs");
            assertThrows(Exception.class, () -> get(stale), "agent B refuses generation A's token");
            context.destroy();
        } catch (Throwable failure) {
            failure.printStackTrace();
            context.destroy();
            System.exit(1);
        }
        context.destroy();
        System.exit(0);
    }

    private static void generation(String generation, String token) {
        System.setProperty("guicedee.test.consul.generation", generation);
        String host = System.getProperty("real." + generation + ".host");
        String port = System.getProperty("real." + generation + ".port");
        System.setProperty("SERVICE_RESOLVER_RCRS_CONSUL_HOST", host);
        System.setProperty("SERVICE_RESOLVER_RCRS_CONSUL_PORT", port);
        System.setProperty("SERVICE_RESOLVER_RCRS_CONSUL_TOKEN", token);
        // The second resolver leaves its own consul host at the default and takes the named ConsulOptions.
        System.setProperty("CONSUL_RCRS_FALLBACK_HOST", host);
        System.setProperty("CONSUL_RCRS_FALLBACK_PORT", port);
        System.setProperty("CONSUL_RCRS_FALLBACK_TOKEN", token);
    }

    private static void start(IGuiceContext context) throws Exception {
        IGuiceContext.registerModule(ConsulResolverRealAgentResetTest.class);
        context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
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

    @ServiceResolverOptions(value = "rcrs", type = "consul")
    public static final class Primary {}

    @ServiceResolverOptions(value = "rcrs-fallback", type = "consul")
    @ConsulOptions(value = "rcrs-fallback")
    public static final class Fallback {}

    public static final class Fixture implements IGuiceDiscovery<Fixture> {
        @Override
        public Collection<Class<?>> classes() {
            return Boolean.getBoolean("guicedee.test.consul.resolver.real")
                            && System.getProperty("guicedee.test.consul.generation") != null
                    ? List.of(Primary.class, Fallback.class)
                    : List.of();
        }
    }
}
