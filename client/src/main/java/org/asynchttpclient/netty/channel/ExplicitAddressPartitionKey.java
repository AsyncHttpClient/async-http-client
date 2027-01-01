/*
 *    Copyright (c) 2026 AsyncHttpClient Project. All rights reserved.
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */
package org.asynchttpclient.netty.channel;

import org.jetbrains.annotations.Nullable;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Objects;

/**
 * Channel-pool partition key for a request that pins its connection to an explicit address
 * ({@link org.asynchttpclient.Request#getAddress()}).
 *
 * <p>The regular partition key describes only the target host, so a connection opened to one
 * explicitly pinned address could be handed to a later request for the same host that pinned a
 * different address, or that pinned none and expected name resolution to choose. The second
 * request then reaches an endpoint its caller did not select, which defeats using the explicit
 * address to pin a validated resolution result. Folding the address into the key keeps those
 * connections apart, while requests pinning the same address still reuse each other's.
 *
 * <p>Unlike {@link RoundRobinPartitionKey} there is no sibling fallback: an explicit address is
 * the caller's choice, not a load-balancing pick, so a connection to any other address of the
 * host must not be substituted for it.
 */
public final class ExplicitAddressPartitionKey {

    private final Object baseKey;
    private final InetAddress address;
    // InetAddress.equals ignores the IPv6 scope id, so two link-local addresses that differ
    // only by interface would otherwise share a key and reuse each other connections.
    private final int scopeId;

    private ExplicitAddressPartitionKey(Object baseKey, InetAddress address) {
        this.baseKey = baseKey;
        this.address = address;
        this.scopeId = address instanceof Inet6Address ? ((Inet6Address) address).getScopeId() : 0;
    }

    /**
     * Wraps {@code baseKey} with the explicit {@code address}, and returns {@code baseKey}
     * unchanged when the request pins no address. Every site that derives a pool key from a
     * request must apply this the same way, or the poll and the offer disagree and reuse is
     * lost; a disagreement can only cost reuse, never send a request to a wrong address,
     * because the wrapped key matches nothing but itself.
     */
    public static Object scope(Object baseKey, @Nullable InetAddress address) {
        return address == null ? baseKey : new ExplicitAddressPartitionKey(baseKey, address);
    }

    /**
     * The per-host base partition key, for the connection semaphore: the permit limits
     * connections per host, not per pinned address.
     */
    public Object getBaseKey() {
        return baseKey;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ExplicitAddressPartitionKey that = (ExplicitAddressPartitionKey) o;
        return scopeId == that.scopeId && Objects.equals(baseKey, that.baseKey) && Objects.equals(address, that.address);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * Objects.hashCode(baseKey) + Objects.hashCode(address)) + scopeId;
    }

    @Override
    public String toString() {
        return "ExplicitAddressPartitionKey(baseKey=" + baseKey + ", address=" + address + ")";
    }
}
