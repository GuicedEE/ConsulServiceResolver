// SPDX-License-Identifier: Apache-2.0
open module com.guicedee.consul.resolver.test {
    requires transitive com.guicedee.consul.resolver;
    requires com.guicedee.consul;
    requires com.guicedee.guicedinjection;
    requires com.google.guice;
    requires io.vertx.core;
    requires io.vertx.consul.client;
    requires io.vertx.serviceresolver;
    requires org.testcontainers;
    requires org.junit.jupiter;

    provides com.guicedee.client.services.IGuiceDiscovery with
            com.guicedee.consul.resolver.test.ConsulResolverResetTest.Fixture,
            com.guicedee.consul.resolver.test.ConsulResolverRealAgentResetTest.Fixture;
}
