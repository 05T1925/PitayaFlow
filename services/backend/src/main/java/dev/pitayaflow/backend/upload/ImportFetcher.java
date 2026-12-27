package dev.pitayaflow.backend.upload;

import org.springframework.lang.Nullable;

/**
 * Pluggable private-study media fetcher invoked by {@link LinkImportWorker} to download a validated
 * external URL into private storage and return the created {@code pf_media.id}.
 */
@FunctionalInterface
public interface ImportFetcher {
    String fetch(long ownerId, String importId, String normalizedUrl, @Nullable String title) throws Exception;
}
