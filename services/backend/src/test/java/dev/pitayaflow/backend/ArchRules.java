package dev.pitayaflow.backend;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.scheduling.annotation.Scheduled;
import java.net.http.HttpClient;

/**
 * Reusable architecture invariants (PF-ARCH-01 W3). A new module only needs to be covered by the
 * package scan in ArchitectureTest or to import one of these rules; the rule bodies live here.
 *
 * <p>The first rule exists because PublicVideoService once shipped with three constructors and no
 * injection point: every unit test was green, yet Spring refused to start. The other three keep
 * persistence, object storage and ad-hoc threads out of controllers.
 */
public final class ArchRules {
    private ArchRules() {}

    public static List<ArchRule> all() {
        return List.of(injectionConstructorIsUnique(), controllersDoNotUseJdbc(),
                controllersDoNotUseObjectStore(), controllersDoNotSpawnThreads(),
                credentialsDoNotDependOnBusinessPackages(), servicesDoNotDependOnControllers(),
                outboundHttpUsesGateway(), featurePackagesHaveNoCycles(), controllersDoNotSchedule());
    }

    /** Every Spring component either has one constructor, or exactly one @Autowired constructor. */
    public static ArchRule injectionConstructorIsUnique() {
        return classes().that().areAnnotatedWith(Component.class)
                .or().areAnnotatedWith(Service.class)
                .or().areAnnotatedWith(RestController.class)
                .or().areAnnotatedWith(Configuration.class)
                .should(haveOneInjectableConstructor())
                .because("Spring must be able to pick exactly one constructor without guessing");
    }

    public static ArchRule controllersDoNotUseJdbc() {
        return noClasses().that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().haveFullyQualifiedName(JdbcTemplate.class.getName())
                .because("persistence belongs to the service layer");
    }

    public static ArchRule controllersDoNotUseObjectStore() {
        return noClasses().that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().haveFullyQualifiedName(ObjectStore.class.getName())
                .because("object storage access belongs to the service layer");
    }

    public static ArchRule controllersDoNotSpawnThreads() {
        // Depend-on covers `new Thread(...)` including lambdas, which callConstructor misses.
        return noClasses().that().haveSimpleNameEndingWith("Controller")
                .should().dependOnClassesThat().haveFullyQualifiedName(Thread.class.getName())
                .because("asynchronous work must go through the worker/lease path, not a controller-owned thread");
    }

    public static ArchRule credentialsDoNotDependOnBusinessPackages() {
        return noClasses().that().resideInAnyPackage("..credentials..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..notes..", "..evidence..", "..interview..", "..watch..", "..trace..", "..retrieval..")
                .because("credentials is an infrastructure boundary and cannot reach business feature packages");
    }

    public static ArchRule servicesDoNotDependOnControllers() {
        return noClasses().that().haveSimpleNameEndingWith("Service")
                .should().dependOnClassesThat().areAnnotatedWith(RestController.class)
                .because("business services must expose behavior through controllers, never depend on them");
    }

    public static ArchRule outboundHttpUsesGateway() {
        return noClasses().that().resideOutsideOfPackage("..credentials..")
                .should().callMethod(HttpClient.class, "newBuilder")
                .because("outbound requests must pass through OutboundHttpGateway");
    }

    public static ArchRule featurePackagesHaveNoCycles() {
        return slices().matching("dev.pitayaflow.backend.(*)..").should().beFreeOfCycles();
    }

    public static ArchRule controllersDoNotSchedule() {
        return classes().that().areAnnotatedWith(RestController.class).should(new ArchCondition<>("not contain @Scheduled methods") {
            @Override public void check(JavaClass item, ConditionEvents events) {
                item.getMethods().stream().filter(method -> method.isAnnotatedWith(Scheduled.class)).forEach(method ->
                        events.add(SimpleConditionEvent.violated(item, item.getName() + " declares @Scheduled method " + method.getName())));
            }
        });
    }

    private static ArchCondition<JavaClass> haveOneInjectableConstructor() {
        return new ArchCondition<>("have exactly one @Autowired constructor when several exist") {
            @Override
            public void check(JavaClass item, ConditionEvents events) {
                long total = item.getConstructors().size();
                long annotated = item.getConstructors().stream().filter(constructor -> constructor.isAnnotatedWith(Autowired.class)).count();
                boolean valid = (total <= 1 || annotated == 1) && annotated <= 1;
                if (!valid) {
                    events.add(SimpleConditionEvent.violated(item,
                            item.getName() + " declares " + total + " constructors and " + annotated
                                    + " @Autowired constructor(s); Spring cannot choose one unambiguously"));
                }
            }
        };
    }
}
