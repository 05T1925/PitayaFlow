package dev.pitayaflow.backend;

import org.springframework.web.bind.annotation.RestController;

/** Deliberate violation: a controller spawning its own thread instead of using the worker path. */
@RestController
class ViolatingThreadController {
    void fireAndForget() { new Thread(() -> {}).start(); }
}
