package dev.pitayaflow.backend;

// Private object-storage bucket operations only.

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.messages.Item;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class ObjectStore {
    private final MinioClient minio;
    private final MinioClient minioStream;
    private final String bucket;
    private final AtomicBoolean bucketEnsured = new AtomicBoolean(false);
    ObjectStore(@Value("${pf.minio.endpoint}") String endpoint, @Value("${pf.minio.access-key}") String access,
                @Value("${pf.minio.secret-key}") String secret, @Value("${pf.minio.bucket}") String bucket) {
        OkHttpClient bounded = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(15)).writeTimeout(Duration.ofSeconds(15))
                .callTimeout(Duration.ofSeconds(30)).build();
        OkHttpClient streaming = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(30)).writeTimeout(Duration.ofSeconds(30))
                .callTimeout(Duration.ZERO).build();
        this.minio = MinioClient.builder().endpoint(endpoint).credentials(access, secret).httpClient(bounded).build();
        this.minioStream = MinioClient.builder().endpoint(endpoint).credentials(access, secret).httpClient(streaming).build();
        this.bucket = bucket;
    }
    public void put(String key, Path path) throws Exception {
        ensureBucket();
        try (InputStream input = Files.newInputStream(path)) {
            minioStream.putObject(PutObjectArgs.builder().bucket(bucket).object(key).stream(input, Files.size(path), -1)
                    .contentType("application/octet-stream").build());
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
        try (InputStream input = minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            byte[] data = input.readNBytes(maxBytes + 1);
            if (data.length > maxBytes) {
                throw new IllegalStateException("object exceeds maxBytes");
            }
            return data;
        }
    }
    long size(String key) throws Exception {
        return minio.statObject(StatObjectArgs.builder().bucket(bucket).object(key).build()).size();
    }
    public InputStream openStream(String key) throws Exception {
        return minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build());
    }
    byte[] get(String key) throws Exception {
        try (InputStream input = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            byte[] data = input.readNBytes(33 * 1024 * 1024 + 1);
            if (data.length > 33 * 1024 * 1024) throw new IllegalStateException("object too large");
            return data;
        }
    }
    public void copyTo(String key,Path destination,long limit) throws Exception {
        try(InputStream input=minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            try(var output=Files.newOutputStream(destination)) {
                byte[] buffer=new byte[256 * 1024];long total=0;
                for(int n;(n=input.read(buffer))!=-1;) {total+=n;if(total>limit)throw new IllegalStateException("object too large");output.write(buffer,0,n);}
            }
        }
    }
    InputStream openRange(String key,long offset,long length) throws Exception {
        return minioStream.getObject(GetObjectArgs.builder().bucket(bucket).object(key).offset(offset).length(length).build());
    }
    public void remove(String key) throws Exception { minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build()); }
    public void delete(String key) throws Exception { remove(key); }
    List<String> keys() throws Exception {
        List<String> result = new ArrayList<>();
        for (var item : minio.listObjects(ListObjectsArgs.builder().bucket(bucket).prefix("media/").build())) {
            Item entry = item.get(); result.add(entry.objectName());
        }
        return result;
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
                minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
            bucketEnsured.set(true);
        }
    }
}
