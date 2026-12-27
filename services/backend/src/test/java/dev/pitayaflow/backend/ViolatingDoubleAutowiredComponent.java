package dev.pitayaflow.backend;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Deliberate violation for ArchitectureTest: two injection points Spring cannot choose between. */
// Excluded from real contexts: it is an ArchUnit sample, not a bean anyone should load.
@Component
@Profile("violating-autowire")
class ViolatingDoubleAutowiredComponent {
    @Autowired ViolatingDoubleAutowiredComponent() {}
    @Autowired ViolatingDoubleAutowiredComponent(String ignored) {}
}
