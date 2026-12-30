package dev.pitayaflow.backend.upload;

import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.springframework.lang.Nullable;

/**
 * Pluggable private-study media fetcher invoked by {@link LinkImportWorker} to download a validated
 * external URL into private storage and return the created {@code pf_media.id}.
 */
@FunctionalInterface
public interface ImportFetcher {
    String fetch(long ownerId, String importId, String normalizedUrl, @Nullable String title) throws Exception;

    default String fetch(long ownerId, String importId, String approvedUrl, @Nullable String title,
            FetchContext context) throws Exception {
        return fetch(ownerId, importId, approvedUrl, title);
    }

    record FetchContext(BooleanSupplier shouldCancel, Runnable renewLease, BiConsumer<String, Runnable> commitMedia) {
        public FetchContext(BooleanSupplier shouldCancel, Runnable renewLease) {
            this(shouldCancel, renewLease, (id, insert) -> insert.run());
        }

        void checkpoint() {
            if (Thread.currentThread().isInterrupted() || shouldCancel.getAsBoolean()) {
                throw new CancellationException("import cancelled or lease lost");
            }
            renewLease.run();
        }
    }
}
