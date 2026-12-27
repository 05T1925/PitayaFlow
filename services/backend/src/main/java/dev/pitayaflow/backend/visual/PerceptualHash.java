package dev.pitayaflow.backend.visual;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

/**
 * Pure-JVM 64-bit Difference Hash (dHash) for near-duplicate slide/keyframe deduplication.
 * Downscales any frame to 9x8 grayscale and compares adjacent horizontal pixel luminance gradients,
 * requiring zero native OpenCV bindings.
 */
public final class PerceptualHash {
    public static final int DEFAULT_DEDUP_HAMMING_THRESHOLD = 6;

    private PerceptualHash() {}

    public static long dhash64(BufferedImage image) {
        if (image == null) {
            throw new IllegalArgumentException("image is required");
        }
        BufferedImage scaled = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, 0, 0, 9, 8, null);
        } finally {
            g.dispose();
        }
        long hash = 0L;
        int bit = 0;
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                int left = scaled.getRGB(x, y) & 0xFF;
                int right = scaled.getRGB(x + 1, y) & 0xFF;
                if (left > right) {
                    hash |= (1L << bit);
                }
                bit++;
            }
        }
        return hash;
    }

    public static int hammingDistance(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    public static boolean isNearDuplicate(long a, long b, int maxHammingDistance) {
        return hammingDistance(a, b) <= Math.max(0, maxHammingDistance);
    }
}
