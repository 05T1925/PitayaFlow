package dev.pitayaflow.backend;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;

/**
 * PF-LV-M1 D1: the (created_at, id) list cursor of the private media list, same wire shape as the public
 * video lists (PF-S3-02): the body stays a JSON array, {@code X-Has-More} and the next cursor travel in
 * response headers, so a client that only reads the array keeps working.
 */
final class ListCursor {
    /** One page; the next cursor is the last returned row and is only set when more rows exist. */
    record Page(List<Map<String,Object>> items,boolean hasMore,Instant nextBeforeCreatedAt,String nextBeforeId) {}

    private ListCursor() {}

    static Instant instant(String value) {
        if(value==null||value.isBlank())return null;
        try {return Instant.parse(value);}
        catch(DateTimeParseException error) {throw ApiError.bad("beforeCreatedAt must be an ISO-8601 instant");}
    }

    /** Both halves of the cursor or neither. */
    static void requirePair(Instant beforeCreatedAt,String beforeId) {
        boolean hasId=beforeId!=null&&!beforeId.isBlank();
        if((beforeCreatedAt==null)==hasId)throw ApiError.bad("beforeCreatedAt and beforeId must be given together");
    }

    static ResponseEntity<List<Map<String,Object>>> response(Page page) {
        var response=ResponseEntity.ok().header("X-Has-More",String.valueOf(page.hasMore()));
        if(page.hasMore()) {
            response.header("X-Next-Before-Created-At",page.nextBeforeCreatedAt().toString()).header("X-Next-Before-Id",page.nextBeforeId());
        }
        return response.body(page.items());
    }
}
