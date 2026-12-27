package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

/** Applies ArchRules to production code and proves each rule rejects a deliberately bad class. */
class ArchitectureTest {
    private static final JavaClasses PRODUCTION = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.pitayaflow.backend");

    @Test void productionCodeSatisfiesAllRules() {
        for (ArchRule rule : ArchRules.all()) rule.check(PRODUCTION);
    }

    @Test void injectionConstructorRuleRejectsDoubleAutowired() {
        assertRejected(ArchRules.injectionConstructorIsUnique(), ViolatingDoubleAutowiredComponent.class);
    }

    @Test void controllerRuleRejectsJdbcTemplate() {
        assertRejected(ArchRules.controllersDoNotUseJdbc(), ViolatingJdbcController.class);
    }

    @Test void controllerRuleRejectsObjectStore() {
        assertRejected(ArchRules.controllersDoNotUseObjectStore(), ViolatingObjectStoreController.class);
    }

    @Test void controllerRuleRejectsNewThread() {
        assertRejected(ArchRules.controllersDoNotSpawnThreads(), ViolatingThreadController.class);
    }

    @Test void moduleBoundaryRulesArePartOfTheArchitectureContract() {
        ArchRules.credentialsDoNotDependOnBusinessPackages().check(PRODUCTION);
        ArchRules.servicesDoNotDependOnControllers().check(PRODUCTION);
    }

    private static void assertRejected(ArchRule rule, Class<?> violatingClass) {
        JavaClasses classes = new ClassFileImporter().importClasses(violatingClass);
        AssertionError failure = assertThrows(AssertionError.class, () -> rule.check(classes),
                "rule must reject " + violatingClass.getSimpleName());
        assertTrue(failure.getMessage().contains(violatingClass.getSimpleName()),
                "failure message must name the offending class: " + failure.getMessage());
    }
}
