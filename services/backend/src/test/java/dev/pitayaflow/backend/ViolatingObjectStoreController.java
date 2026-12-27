package dev.pitayaflow.backend;

import org.springframework.web.bind.annotation.RestController;

/** Deliberate violation: a controller holding the object store directly. */
@RestController
class ViolatingObjectStoreController {
    private final ObjectStore store;
    ViolatingObjectStoreController(ObjectStore store) { this.store = store; }
    ObjectStore store() { return store; }
}
