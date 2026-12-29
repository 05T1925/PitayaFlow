package dev.pitayaflow.backend.visual;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Coverage of decoded candidates before visual deduplication; copied stills never reduce a real gap. */
record FrameCoverage(
        int realFrames,
        int syntheticFillFrames,
        long actualMaxRealGapMs,
        long tailGapMs,
        List<Map<String, Object>> unsampledGaps) {
    static FrameCoverage measure(
            List<VideoVisualPipelineService.CandidateFrame> candidates, long durationMs, long targetGapMs) {
        long duration = Math.max(0L, durationMs);
        var real = candidates.stream().filter(frame -> !frame.dedupReusedVisual())
                .filter(frame -> frame.timestampMs() >= 0L && frame.timestampMs() < duration)
                .sorted(Comparator.comparingLong(VideoVisualPipelineService.CandidateFrame::timestampMs)).toList();
        int synthetic = (int) candidates.stream()
                .filter(VideoVisualPipelineService.CandidateFrame::dedupReusedVisual).count();
        long previous = 0L;
        long largest = 0L;
        List<Map<String, Object>> gaps = new ArrayList<>();
        for (var frame : real) {
            long gap = frame.timestampMs() - previous;
            largest = Math.max(largest, gap);
            if (gap > targetGapMs) {
                gaps.add(Map.of("start_ms", previous, "end_ms", frame.timestampMs(), "gap_ms", gap));
            }
            previous = frame.timestampMs();
        }
        long tail = duration - previous;
        if (tail > targetGapMs) {
            gaps.add(Map.of("start_ms", previous, "end_ms", duration, "gap_ms", tail));
        }
        return new FrameCoverage(real.size(), synthetic, Math.max(largest, tail), tail, List.copyOf(gaps));
    }
}
