package com.guicedee.consul.resolver;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.net.Address;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.spi.endpoint.EndpointBuilder;
import io.vertx.core.spi.endpoint.EndpointResolver;
import io.vertx.ext.consul.ConsulClient;
import io.vertx.ext.consul.ServiceEntry;
import io.vertx.serviceresolver.ServiceAddress;
import lombok.extern.log4j.Log4j2;

/**
 * Vert.x {@link EndpointResolver} that queries Consul health API for healthy service
 * instances and builds endpoint lists for client-side load balancing.
 */
@Log4j2
public class ConsulEndpointResolver<B> implements EndpointResolver<ServiceAddress, SocketAddress, B, B>
{
    private final ConsulClient client;
    private final boolean passingOnly;

    public ConsulEndpointResolver(Vertx vertx, ConsulClient client, boolean passingOnly)
    {
        this.client = client;
        this.passingOnly = passingOnly;
    }

    @Override
    public ServiceAddress tryCast(Address address)
    {
        if (address instanceof ServiceAddress sa)
        {
            return sa;
        }
        return null;
    }

    @Override
    public SocketAddress addressOf(SocketAddress server)
    {
        return server;
    }

    @Override
    public Future<B> resolve(ServiceAddress address, EndpointBuilder<B, SocketAddress> builder)
    {
        String serviceName = address.name();
        log.debug("🔍 Resolving service '{}' from Consul (passingOnly={})", serviceName, passingOnly);

        return client.healthServiceNodes(serviceName, passingOnly)
                .map(entries -> {
                    if (entries.getList() == null || entries.getList().isEmpty())
                    {
                        throw new IllegalStateException("No Consul instances available for " + serviceName);
                    }
                    var endpointBuilder = builder;
                    for (ServiceEntry entry : entries.getList())
                    {
                        String addr = entry.getService().getAddress();
                        if (addr == null || addr.isEmpty())
                        {
                            addr = entry.getNode().getAddress();
                        }
                        endpointBuilder = endpointBuilder.addServer(
                                SocketAddress.inetSocketAddress(entry.getService().getPort(), addr));
                    }
                    log.debug("✅ Resolved {} instance(s) for service '{}'", entries.getList().size(), serviceName);
                    return endpointBuilder.build();
                });
    }

    @Override
    public B endpoint(B state)
    {
        return state;
    }

    @Override
    public boolean isValid(B state)
    {
        return state != null;
    }

    @Override
    public void dispose(B state)
    {
        // No cleanup needed for state
    }

    @Override
    public void close()
    {
        // ConsulClient lifecycle managed by the Consul module
    }
}
