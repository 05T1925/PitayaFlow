package dev.pitayaflow.backend.credentials;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class OutboundHttpGatewayTest {
    @Test void validatesDestinationImmediatelyBeforeDispatch() throws Exception {
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        URI endpoint = URI.create("https://api.example.com/v1");
        org.mockito.Mockito.when(guard.validate(endpoint)).thenReturn(endpoint);
        HttpClient client = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        org.mockito.Mockito.when(client.send(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
        OutboundHttpGateway gateway = new OutboundHttpGateway(guard, client);
        HttpRequest request = HttpRequest.newBuilder(endpoint).GET().build();
        assertEquals(response, gateway.send(request, HttpResponse.BodyHandlers.ofString(), Duration.ofSeconds(1)));
        verify(guard).validate(endpoint);
    }
}
