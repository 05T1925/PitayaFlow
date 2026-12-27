package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** PF-TRACE-01 B: read-only attempt trace, owner-scoped. */
@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1")
final class AttemptTraceController {
    private final AttemptTraceService traces;
    AttemptTraceController(AttemptTraceService traces){this.traces=traces;}
    @GetMapping("/attempts/{id}/trace") ResponseEntity<Map<String,Object>> trace(@PathVariable String id,HttpServletRequest request) throws Exception {
        Object uidObj = request.getAttribute("pf_user_id");
        if (!(uidObj instanceof Number num) || num.longValue() <= 0) {
            throw ApiError.unauthorized();
        }
        try {return ResponseEntity.ok(traces.read(id,num.longValue()));}
        catch(ApiError error) {
            if(error.getStatusCode()!=HttpStatus.NOT_FOUND)throw error;
            // The task requires a body that explains the 404; Spring's default error body omits messages.
            Map<String,Object> body=new LinkedHashMap<>();
            body.put("status",404);body.put("error","TRACE_NOT_RECORDED");body.put("message",error.getReason());
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
        }
    }
}
