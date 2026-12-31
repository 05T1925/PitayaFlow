package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.minio.MinioClient;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;

class PlaybackStartupTest {
    @Test
    void localApiProbesOnceWithBoundedClientEvenOnFailure() throws Exception {
        var bounded = mock(MinioClient.class);
        var stream = mock(MinioClient.class);
        when(bounded.bucketExists(any())).thenThrow(new IOException("offline"));
        var probe = new PlaybackWarmup(new ObjectStore(bounded, stream, "test-bucket"),
                URI.create("http://127.0.0.1:19001"), true);
        probe.start();
        probe.start();
        verify(bounded, timeout(3000)).bucketExists(argThat(args -> args.bucket().equals("test-bucket")));
        probe.stop();
        verifyNoMoreInteractions(bounded, stream);
    }

    @Test
    void borrowedStorageClientsAreNotClosedByTheApplication() {
        var bounded = mock(MinioClient.class);
        var stream = mock(MinioClient.class);
        new ObjectStore(bounded, stream, "test-bucket").closeClients();
        verifyNoInteractions(bounded, stream);
    }

    @Test
    void remoteEndpointsAndOptOutProduceNoProbe() {
        var store = mock(ObjectStore.class);
        new PlaybackWarmup(store, URI.create("https://127.0.0.1.example.net"), true).start();
        new PlaybackWarmup(store, URI.create("http://localhost:19001"), false).start();
        verifyNoInteractions(store);
    }

    @Test
    void stopMarkerClosesOnceOffTheSpringScheduler(@TempDir Path dir) throws Exception {
        var context = mock(ConfigurableApplicationContext.class);
        var marker = dir.resolve("stop");
        var shutdown = new RuntimeShutdown(marker.toString(), context);
        shutdown.check();
        verifyNoInteractions(context);
        var closed = new CountDownLatch(1);
        Thread scheduler = Thread.currentThread();
        doAnswer(call -> {
            assertNotSame(scheduler, Thread.currentThread());
            closed.countDown();
            return null;
        }).when(context).close();
        Files.createFile(marker);
        shutdown.check();
        shutdown.check();
        assertTrue(closed.await(3, TimeUnit.SECONDS));
        verify(context).close();
    }
}
