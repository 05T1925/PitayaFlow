package dev.pitayaflow.backend;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Atomic import refusal with safe counts only; never contains the submitted caption text. */
final class CaptionImportRejected extends ResponseStatusException {
    private final int rejected;

    CaptionImportRejected(int rejected) {
        super(HttpStatus.BAD_REQUEST, "CAPTION_IMPORT_REJECTED");
        this.rejected = rejected;
    }

    int rejected() { return rejected; }
}
