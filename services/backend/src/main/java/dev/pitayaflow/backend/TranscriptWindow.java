package dev.pitayaflow.backend;

import java.util.List;
import java.util.Map;

/**
 * PF-HARNESS-01 C / PF-HARNESS-02 A: page a transcript into a bounded tool response.
 *
 * <p>The full transcript stays in MySQL and is never truncated. Only the slice handed to the
 * model is capped. The cursor is the {@code segment_id} of the first segment not returned yet: the
 * source query orders by {@code (start_ms, segment_id)} ({@code QuestionReviewService}, {@code
 * ORDER BY start_ms,segment_id}), so resuming at that id never repeats and never skips, even when
 * many segments share one millisecond. A caller passes {@code next_cursor} back verbatim and stops
 * when it is null.
 */
final class TranscriptWindow {
    static final int DEFAULT_CHAR_BUDGET=24_000;
    private TranscriptWindow(){}

    record Page(List<Map<String,Object>> segments,int totalSegments,int returnedSegments,String nextCursor,boolean truncated,int charBudget){}

    static int budget(String raw) {
        if(raw==null||raw.isBlank())return DEFAULT_CHAR_BUDGET;
        try {
            int value=Integer.parseInt(raw.trim());
            if(value<1||value>1_000_000)throw new NumberFormatException("out of range");
            return value;
        } catch(NumberFormatException invalid) {
            throw new IllegalArgumentException("PF_TOOL_CHAR_BUDGET must be an integer between 1 and 1000000");
        }
    }

    /** @param cursor the id of the first unreturned segment, or {@code null} to start from the top */
    static Page page(List<Map<String,Object>> all,String cursor,int charBudget) {
        if(charBudget<1)throw new IllegalArgumentException("char budget must be positive");
        int start=0;
        if(cursor!=null) {
            start=indexOf(all,cursor);
            if(start<0)throw new IllegalArgumentException("unknown cursor: "+cursor);
        }
        int end=start,chars=0;
        while(end<all.size()) {
            int length=String.valueOf(all.get(end).get("text")).length();
            // A single oversized segment cannot be split without corrupting the quote; return it
            // alone and let the caller see truncated=true.
            if(end>start&&chars+length>charBudget)break;
            chars+=length;end++;
        }
        String next=end<all.size()?(String)all.get(end).get("id"):null;
        return new Page(List.copyOf(all.subList(start,end)),all.size(),end-start,next,end<all.size(),charBudget);
    }

    private static int indexOf(List<Map<String,Object>> all,String id) {
        for(int index=0;index<all.size();index++) {
            if(id.equals(all.get(index).get("id")))return index;
        }
        return -1;
    }
}
