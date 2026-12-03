package io.surisoft.capi.utils;

import io.undertow.util.HeaderMap;
import io.undertow.util.Headers;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** input.client: what CAPI knows about where a request came from, passed on without judging it. */
class ClientAddressTest {

    private static final InetSocketAddress PEER = new InetSocketAddress("10.0.0.5", 41000);

    private static HeaderMap headers(String... forwardedFor) {
        HeaderMap headers = new HeaderMap();
        for (String line : forwardedFor) {
            headers.add(Headers.X_FORWARDED_FOR, line);
        }
        return headers;
    }

    @Test
    void noForwardedFor_theClientIsThePeer() {
        Map<String, Object> client = ClientAddress.describe(headers(), PEER);
        assertEquals("10.0.0.5", client.get("ip"));
        assertEquals("10.0.0.5", client.get("peer"));
        assertEquals(List.of(), client.get("forwarded_for"), "always a list, so a policy can index it");
    }

    @Test
    void chain_isKeptWholeInOrder_andIpIsTheLeftmostEntry() {
        Map<String, Object> client = ClientAddress.describe(headers("203.0.113.7, 198.51.100.2"), PEER);
        assertEquals("203.0.113.7", client.get("ip"));
        assertEquals("10.0.0.5", client.get("peer"));
        assertEquals(List.of("203.0.113.7", "198.51.100.2"), client.get("forwarded_for"));
    }

    @Test
    void severalHeaderLines_areOneList() {
        List<String> chain = ClientAddress.forwardedFor(headers("203.0.113.7", "198.51.100.2 ,  192.0.2.1"));
        assertEquals(List.of("203.0.113.7", "198.51.100.2", "192.0.2.1"), chain);
    }

    @Test
    void blankEntries_areDropped() {
        assertEquals(List.of("203.0.113.7"), ClientAddress.forwardedFor(headers(" , 203.0.113.7 ,")));
        assertEquals("10.0.0.5", ClientAddress.clientIp(headers("  "), PEER), "a blank header falls back to the peer");
    }

    @Test
    void appendedChain_keepsTheProxyEntry_soAPolicyCanReadIt() {
        // A caller-supplied value ends up leftmost behind a proxy that appends; the proxy's own
        // entry is still in the chain, which is why the whole chain is handed to OPA.
        Map<String, Object> client = ClientAddress.describe(headers("1.2.3.4, 203.0.113.7"), PEER);
        assertEquals("1.2.3.4", client.get("ip"));
        assertEquals("203.0.113.7", ((List<?>) client.get("forwarded_for")).get(1));
    }

    @Test
    void ipv6Peer_andNoSource() {
        assertEquals("0:0:0:0:0:0:0:1", ClientAddress.peer(new InetSocketAddress("::1", 1)));
        assertEquals(ClientAddress.UNKNOWN, ClientAddress.peer((InetSocketAddress) null));
        assertEquals(ClientAddress.UNKNOWN, ClientAddress.clientIp(headers(), null));
    }
}
