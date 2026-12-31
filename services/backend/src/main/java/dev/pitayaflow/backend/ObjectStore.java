package dev.pitayaflow.backend;

// Private object-storage bucket operations only.

import io.minio.BucketExistsArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.messages.Item;
import jakarta.annotation.PreDestroy;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public final class ObjectStore {
    private final List<OkHttpClient> ownedClients;
    private final MinioClient minio;
    private final MinioClient minioStream;
    private final String bucket;
    private final AtomicBoolean bucketEnsured = new AtomicBoolean(false);
    @Autowired
    ObjectStore(@Value("${pf.minio.endpoint}") String endpoint, @Value("${pf.minio.access-key}") String access,
                @Value("${pf.minio.secret-key}") String secret, @Value("${pf.minio.bucket}") String bucket) {
        OkHttpClient bounded = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(15)).writeTimeout(Duration.ofSeconds(15))
                .callTimeout(Duration.ofSeconds(30)).build();
        OkHttpClient streaming = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(30)).writeTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ZERO).build();
        this.ownedClients = List.of(bounded, streaming);
        this.minio = MinioClient.builder().endpoint(endpoint).credentials(access, secret).httpClient(bounded).build();
        this.minioStream = MinioClient.builder().endpoint(endpoint).credentials(access, secret).httpClient(streaming).build();
        this.bucket = bucket;
    }

    ObjectStore(MinioClient minio, MinioClient minioStream, String bucket) {
        this.ownedClients = List.of();
        this.minio = minio;
        this.minioStream = minioStream;
        this.bucket = bucket;
    }
    public void put(String key, Path path) throws Exception {
        putFile(key, path, "application/octet-stream");
    }
    public void putFile(String key, Path path, String contentType) throws Exception {
        ensureBucket();
        try (InputStream input = Files.newInputStream(path)) {
            minioStream.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(input, Files.size(path), -1)
                    .contentType(contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType).build());
        }
    }
    public void putBytes(String key, byte[] payload) throws Exception {
        ensureBucket();
        try (InputStream input = new java.io.ByteArrayInputStream(payload)) {
            minioStream.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(input, payload.length, -1)
                    .contentType("application/octet-stream").build());
        }
    }
    public byte[] getBytes(String key, int maxBytes) throws Exception {
        try {
            try (InputStream input = minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                byte[] data = input.readNBytes(maxBytes + 1);
                if (data.length > maxBytes) {
                    throw new IllegalStateException("object exceeds maxBytes");
                }
                return data;
            }
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
    }
    long size(String key) throws Exception {
        try {
            return minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size();
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
    }
    public InputStream openStream(String key) throws Exception {
        try {
            return minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
    }
    byte[] get(String key) throws Exception {
        try {
            try (InputStream input = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                byte[] data = input.readNBytes(33 * 1024 * 1024 + 1);
                if (data.length > 33 * 1024 * 1024) throw new IllegalStateException("object too large");
                return data;
            }
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
    }
    /** Stream into a caller-owned file. The caller is responsible for deleting partial output on failure. */
    public void copyTo(String key, Path destination, long limit) throws Exception {
        copyTo(key, destination, limit, null, () -> {});
    }

    /** Compute SHA-256 during the bounded download. The caller owns the destination, including on cancellation. */
    String copyToAndHash(String key, Path destination, long limit, Runnable checkClaim) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        copyTo(key, destination, limit, digest, checkClaim);
        return HexFormat.of().formatHex(digest.digest());
    }

    private void copyTo(String key, Path destination, long limit, @Nullable MessageDigest digest,
            Runnable checkClaim) throws Exception {
        checkClaim.run();
        byte[] buffer = new byte[256 * 1024];
        try (InputStream input = minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
                var output = new BufferedOutputStream(Files.newOutputStream(destination), buffer.length)) {
            // The SDK can return partial reads much smaller than the requested size. Coalesce disk writes only.
            long total = 0;
            for (int n; (n = input.read(buffer)) != -1;) {
                checkClaim.run();
                total += n;
                if (total > limit) throw new IllegalStateException("object too large");
                output.write(buffer, 0, n);
                if (digest != null) digest.update(buffer, 0, n);
            }
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
        checkClaim.run();
    }
    InputStream openRange(String key,long offset,long length) throws Exception {
        try {
            return minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).offset(offset).length(length).build());
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
    }
    public void remove(String key) throws Exception { minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build()); }
    public void delete(String key) throws Exception { remove(key); }

    public record ObjectEntry(String key, Instant lastModified, long sizeBytes) {}

    public List<ObjectEntry> listPrefix(String prefix, int maxKeys) throws Exception {
        return listPrefix(prefix, maxKeys, null);
    }

    public List<ObjectEntry> listPrefix(String prefix, int maxKeys, String startAfter) throws Exception {
        if (maxKeys <= 0) return List.of();
        var args = ListObjectsArgs.builder().bucket(bucket).prefix(prefix).recursive(true)
                .maxKeys(Math.min(maxKeys, 1000));
        if (startAfter != null) args.startAfter(startAfter);
        List<ObjectEntry> entries = new ArrayList<>();
        try {
            for (var item : minio.listObjects(args.build())) {
                Item entry = item.get();
                entries.add(new ObjectEntry(entry.objectName(), entry.lastModified().toInstant(), entry.size()));
                if (entries.size() == maxKeys) break;
            }
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
        return entries;
    }

    List<String> keys() throws Exception {
        List<String> result = new ArrayList<>();
        try {
            for (var item : minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix("media/").build())) {
                Item entry = item.get(); result.add(entry.objectName());
            }
        } catch (ErrorResponseException error) {
            throw bucketReadFailure(error);
        }
        return result;
    }
    /** MinIO borrows our custom clients. Release only the dispatchers and pools we created. */
    @PreDestroy
    void closeClients() {
        for (OkHttpClient client : ownedClients) {
            client.dispatcher().cancelAll();
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    /** Read-only startup probe. Never infer write readiness or create a bucket from this call. */
    void probePlaybackStore() throws Exception {
        minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
    }

    private void ensureBucket() throws Exception {
        if (bucketEnsured.get()) {
            return;
        }
        synchronized (this) {
            if (bucketEnsured.get()) {
                return;
            }
            if (!minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                try {
                    minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                } catch (ErrorResponseException error) {
                    String code = error.errorResponse() == null ? "" : error.errorResponse().code();
                    if (!"BucketAlreadyOwnedByYou".equals(code) && !"BucketAlreadyExists".equals(code)) {
                        throw error;
                    }
                }
            }
            bucketEnsured.set(true);
        }
    }

    private static Exception bucketReadFailure(ErrorResponseException error) {
        String code = error.errorResponse() == null ? "" : error.errorResponse().code();
        if ("NoSuchBucket".equals(code)) {
            return new BucketUnavailableException(error);
        }
        return error;
    }

    static final class BucketUnavailableException extends java.io.IOException {
        BucketUnavailableException(ErrorResponseException cause) {
            super("object storage bucket is unavailable", cause);
        }
    }
}
