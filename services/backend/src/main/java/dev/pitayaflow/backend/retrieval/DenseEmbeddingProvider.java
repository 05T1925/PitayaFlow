package dev.pitayaflow.backend.retrieval;

import java.util.List;

/**
 * Provider contract for dense text embeddings backed by OpenAI-compatible {@code /v1/embeddings}
 * endpoints. Implementations must never log credentials or fabricate vectors when unconfigured.
 */
public interface DenseEmbeddingProvider {
    boolean isConfigured();

    /**
     * Base namespace identifying the configured embedding model (without dimension suffix).
     */
    String modelNamespace();

    /**
     * Full namespace isolating embeddings by both model identifier and vector dimensionality
     * so switching models or dimensions never mixes incompatible vectors.
     */
    default String modelNamespace(int dimensions) {
        return modelNamespace() + ":d" + Math.max(1, dimensions);
    }

    /**
     * Embed a batch of texts in input order, returning L2-normalized dense float vectors.
     */
    List<float[]> embedBatch(List<String> texts);

    default float[] embed(String text) {
        List<float[]> batch = embedBatch(List.of(text));
        if (batch.isEmpty()) {
            throw new EmbeddingException("EMBED_EMPTY_RESPONSE", "embedding provider returned no vectors");
        }
        return batch.getFirst();
    }

    final class EmbeddingException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String errorCode;

        public EmbeddingException(String errorCode, String message) {
            super(message);
            this.errorCode = errorCode;
        }

        public EmbeddingException(String errorCode, String message, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
