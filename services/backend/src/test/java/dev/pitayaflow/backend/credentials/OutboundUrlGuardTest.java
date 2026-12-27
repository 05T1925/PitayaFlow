package dev.pitayaflow.backend.credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.watch.CommentWatchDraftGateway;
import dev.pitayaflow.backend.watch.CommentWatchGuard;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OutboundUrlGuardTest {
    @Test
    void onlyExplicitLoopbackCanUseHttp() {
        var strict = new OutboundUrlGuard(false);
        var local = new OutboundUrlGuard(true);
        for (String host : List.of("[::1]", "127.0.0.1", "localhost")) {
            URI endpoint = URI.create("http://" + host + ":8080");
            assertThrows(IllegalArgumentException.class, () -> strict.validate(endpoint));
            assertEquals(endpoint, local.validate(endpoint));
        }
        for (String host : List.of("service.internal.", "foo.localhost", "localhost.", "[::]", "[fe80::1]",
                "[ff02::1]", "[::ffff:127.0.0.1]", "[fc00::1]", "[fd00::1]", "100.127.255.255", "192.168.1.1",
                "172.16.1.2", "0.1.2.3", "224.0.0.1", "240.0.0.1", "198.18.0.1")) {
            assertThrows(IllegalArgumentException.class, () -> local.validate(URI.create("https://" + host)), host);
        }
    }

    @Test
    void rechecksEveryAnswerAndFailsClosedOnRequest() throws Exception {
        URI endpoint = URI.create("HTTPS://Models.Example./v1");
        var mapped = new byte[16];
        mapped[10] = mapped[11] = -1;
        mapped[12] = 10;
        var mappedPrivate = Inet6Address.getByAddress(null, mapped, -1);
        var publicAddress = InetAddress.getByName("8.8.8.8");
        var lookups = new AtomicInteger();
        var guard = new OutboundUrlGuard(true, host -> {
            assertEquals("models.example", host);
            return switch (lookups.incrementAndGet()) {
                case 1 -> new InetAddress[]{publicAddress};
                case 2 -> new InetAddress[]{publicAddress, mappedPrivate};
                case 3 -> new InetAddress[]{publicAddress, InetAddress.getByName("127.0.0.1")};
                default -> throw new UnknownHostException();
            };
        });
        String saved = guard.validate(endpoint).toString();
        assertEquals("https://models.example/v1", saved);
        HttpClient client = mock(HttpClient.class);
        var gateway = new CommentWatchDraftGateway(new ObjectMapper(), new CommentWatchGuard(), client,
                "", "", "flash", 4000, null, guard);
        var override = new CommentWatchDraftGateway.EndpointOverride(saved, "synthetic-key", "model");
        for (int i = 0; i < 3; i++) {
            var result = gateway.draftForNeedsReply("课程", "怎么推导？", "QUESTION", null, override);
            assertEquals("TEMPLATE_FALLBACK", result.draftSource());
            assertEquals("MODEL_CONFIG_INVALID", result.fallbackReason());
        }
        assertEquals(4, lookups.get());
        verifyNoInteractions(client);
    }
}
