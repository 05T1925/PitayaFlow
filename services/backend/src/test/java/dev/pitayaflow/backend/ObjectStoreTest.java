package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.minio.MinioClient;
import io.minio.ObjectWriteResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ObjectStoreTest {
    @Test
    void bucketCreationRacesAreIdempotentlyAccepted() throws Exception {
        for (String code : new String[] {"BucketAlreadyOwnedByYou", "BucketAlreadyExists"}) {
            MinioClient bounded = mock(MinioClient.class);
            MinioClient streaming = mock(MinioClient.class);
            when(bounded.bucketExists(any())).thenReturn(false);
            doThrow(error(code)).when(bounded).makeBucket(any());
            when(streaming.putObject(any())).thenReturn(mock(ObjectWriteResponse.class));
            ObjectStore store = new ObjectStore(bounded, streaming, "test-bucket");

            store.putBytes("one", "payload".getBytes(StandardCharsets.UTF_8));
            store.putBytes("two", "payload".getBytes(StandardCharsets.UTF_8));

            verify(bounded).bucketExists(any());
            verify(bounded).makeBucket(any());
            verifyNoMoreInteractions(bounded);
            verify(streaming, org.mockito.Mockito.times(2)).putObject(any());
        }
    }

    @Test
    void readPathDistinguishesUnavailableBucketFromMissingObject() throws Exception {
        MinioClient bounded = mock(MinioClient.class);
        MinioClient streaming = mock(MinioClient.class);
        ObjectStore store = new ObjectStore(bounded, streaming, "test-bucket");

        doThrow(error("NoSuchBucket")).when(streaming).getObject(any());
        ObjectStore.BucketUnavailableException unavailable = assertThrows(
                ObjectStore.BucketUnavailableException.class, () -> store.getBytes("missing", 32));
        assertTrue(unavailable.getMessage().contains("bucket"));

        doThrow(error("NoSuchKey")).when(streaming).getObject(any());
        assertThrows(ErrorResponseException.class, () -> store.getBytes("missing", 32));
    }

    private static ErrorResponseException error(String code) {
        ErrorResponse response = new ErrorResponse(code, code, "test-bucket", "object", "/object", "request", "host");
        return mockError(response);
    }

    private static ErrorResponseException mockError(ErrorResponse response) {
        ErrorResponseException error = mock(ErrorResponseException.class);
        when(error.errorResponse()).thenReturn(response);
        return error;
    }
}
