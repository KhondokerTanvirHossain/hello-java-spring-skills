package com.elioo.appointment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noConstructors;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Set;

import org.springframework.data.repository.Repository;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/**
 * Layer and placement rules (GUIDE §4, §5). The rules are the ones the source repos enforce
 * today; a new rule is proposed in decisions.md first.
 *
 * <p>{@code outbox_event} has no entity class: the kit writes it with SQL. The {@code *_view}
 * tables are copies of another service's rows, not owned entities (GUIDE §16).
 */
@AnalyzeClasses(packages = "com.elioo.appointment", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String ROOT = "com.elioo.appointment";
    // By name, not by import: where com.elioo.appointment sorts among the com.* imports depends on the root.
    private static final String GENERIC_REPOSITORY = ROOT + ".core.base.GenericRepository";
    private static final String OWNED_ENTITY = ROOT + ".core.base.OwnedEntity";
    private static final String IDEMPOTENCY_STORE = ROOT + ".core.idempotency.IdempotencyStore";
    private static final String BASE_ENTITY = ROOT + ".core.base.BaseEntity";

    @ArchTest
    static final ArchRule domain_is_free_of_framework_types =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta..", "java.sql..", "javax.sql..", "org.mapstruct..")
                    .because("the domain is plain Java; frameworks stay in adapters and config");

    @ArchTest
    static final ArchRule domain_does_not_depend_on_adapters =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAPackage("..adapter..");

    @ArchTest
    static final ArchRule application_does_not_depend_on_adapters =
            noClasses().that().resideInAPackage("..application..")
                    .should().dependOnClassesThat().resideInAPackage("..adapter..");

    @ArchTest
    static final ArchRule entities_live_in_the_persistence_adapter =
            classes().that().haveSimpleNameEndingWith("Entity")
                    .and().areNotInterfaces()
                    .should().resideInAPackage("..adapter.out.persistence.entity..");

    @ArchTest
    static final ArchRule controllers_live_in_the_inbound_adapter =
            classes().that().haveSimpleNameEndingWith("Controller")
                    .should().resideInAPackage("..adapter.in.controller..");

    @ArchTest
    static final ArchRule use_cases_are_inbound_ports =
            classes().that().haveSimpleNameEndingWith("UseCase")
                    .should().resideInAPackage("..application.port.in..");

    @ArchTest
    static final ArchRule persistence_ports_are_outbound_ports =
            classes().that().haveSimpleNameEndingWith("PersistencePort")
                    .should().resideInAPackage("..application.port.out..");

    @ArchTest
    static final ArchRule persistence_adapters_implement_the_outbound_side =
            classes().that().haveSimpleNameEndingWith("PersistenceAdapter")
                    .should().resideInAPackage("..adapter.out.persistence..");

    @ArchTest
    static final ArchRule request_and_response_dtos_are_split =
            classes().that().haveSimpleNameEndingWith("RequestDto")
                    .or().haveSimpleNameEndingWith("ResponseDto")
                    .should().resideInAnyPackage("..port.in.dto.request..", "..port.in.dto.response..");

    @ArchTest
    static final ArchRule only_one_response_envelope =
            classes().that().haveSimpleName("ApiResponse")
                    .should().resideInAPackage("com.elioo.appointment.core.response");

    @ArchTest
    static final ArchRule only_one_error_catalogue =
            classes().that().haveSimpleName("ErrorCode")
                    .should().resideInAPackage("com.elioo.appointment.core.validation");

    /**
     * Time comes from the injected {@code Clock} (GUIDE §5): a service that reads the wall clock
     * itself cannot be tested at a time boundary. {@code core.response} is exempt: the envelope's
     * display timestamp is not a rule. {@code core.config} builds the one Clock bean. A system Clock
     * built in place and {@code new Date()} are the same thing by other means (accepted: P29);
     * {@code Ids.newId()} reads the wall clock for UUIDv7 on purpose (P29: ids stay as they are).
     */
    @ArchTest
    static final ArchRule no_clock_free_now =
            noClasses().that().resideOutsideOfPackages("com.elioo.appointment.core.response..", "com.elioo.appointment.core.config..")
                    .should().callMethod(Instant.class, "now")
                    .orShould().callMethod(LocalDateTime.class, "now")
                    .orShould().callMethod(LocalDate.class, "now")
                    .orShould().callMethod(LocalTime.class, "now")
                    .orShould().callMethod(OffsetDateTime.class, "now")
                    .orShould().callMethod(ZonedDateTime.class, "now")
                    .orShould().callMethod(System.class, "currentTimeMillis")
                    .orShould().callMethod(Clock.class, "systemUTC")
                    .orShould().callMethod(Clock.class, "systemDefaultZone")
                    .orShould().callConstructor(Date.class)
                    .because("time comes from the injected Clock (decided: D2, accepted: P16, P29)");

    /** Always valid (decided: D5, D6): nothing can change a domain object after its rules ran. */
    @ArchTest
    static final ArchRule domain_has_no_public_setters =
            noMethods().that().areDeclaredInClassesThat().resideInAPackage("..domain..")
                    .and().arePublic()
                    .should().haveNameMatching("set[A-Z].*")
                    .because("a domain object is valid when built and stays valid (decided: D5)");

    /** Always valid (decided: D5, D6): no half-built domain object. */
    @ArchTest
    static final ArchRule domain_has_no_public_no_arg_constructor =
            noConstructors().that().areDeclaredInClassesThat().resideInAPackage("..domain..")
                    .and().arePublic()
                    .should().haveRawParameterTypes(new Class<?>[0])
                    .because("a domain object is built through a validating factory (decided: D5)");

    /**
     * restore(…) rebuilds a stored row without running the rule (GUIDE §5). Only the persistence
     * adapter, which reads rows, may call it; anywhere else it is a way around create(…) (accepted: P22).
     */
    @ArchTest
    static final ArchRule domain_restore_only_from_persistence =
            noClasses().that().resideOutsideOfPackage("..adapter.out.persistence..")
                    .should().callMethodWhere(new DescribedPredicate<JavaMethodCall>("a domain restore(..)") {
                        @Override
                        public boolean test(JavaMethodCall call) {
                            return "restore".equals(call.getTarget().getName())
                                    && call.getTargetOwner().getPackageName().contains(".domain");
                        }
                    })
                    .because("restore(..) skips the rule; only the persistence adapter rebuilds stored rows (accepted: P22)");

    /** Always valid (decided: D5, accepted: P22): a domain field cannot change after the rule ran. */
    @ArchTest
    static final ArchRule domain_fields_are_final =
            fields().that().areDeclaredInClassesThat().resideInAPackage("..domain..")
                    .and().areNotStatic()
                    .should().beFinal()
                    .because("a change returns a new object through the rule, never edits this one (accepted: P22)");

    @ArchTest
    static final ArchRule dtos_are_records =
            classes().that().resideInAPackage("..port.in.dto..")
                    .and().areTopLevelClasses()
                    .should().beAssignableTo(Record.class)
                    .because("DTOs are immutable records (decided: D5)");

    @ArchTest
    static final ArchRule application_is_free_of_web_types =
            noClasses().that().resideInAPackage("..application..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.web..", "org.springframework.http..", "jakarta.servlet..")
                    .because("use cases take and return DTOs; HTTP stays in the inbound adapter (decided: D7)");

    /**
     * Blocking is the servlet model (GUIDE §5): each request has its own virtual thread, so a
     * {@code Mono} or {@code Flux} in the service only hides a blocking call or drops a result
     * nobody subscribed to. The HTTP client's configuration in {@code core.config} is the one
     * place Reactor Netty's types are wired.
     */
    @ArchTest
    static final ArchRule no_reactor_types_in_application =
            noClasses().that().resideOutsideOfPackage("com.elioo.appointment.core.config..")
                    .should().dependOnClassesThat().resideInAPackage("reactor.core.publisher..")
                    .because("a servlet service returns plain values; Mono and Flux stay out of it (GUIDE §5)");

    /**
     * Feature flags are an adapter concern (P41): the route gate and the switch beans live in
     * {@code core} and the slice's config, so no use case or domain object knows a flag exists.
     */
    @ArchTest
    static final ArchRule domain_and_application_are_free_of_flags =
            noClasses().that().resideInAnyPackage("..domain..", "..application..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "dev.openfeature..", "org.ff4j..", "com.elioo.appointment.core.flags..")
                    .because("flags are decided at the edge; domain and application stay free of them (P41)");

    /**
     * A slice reaches another slice through its use case and DTOs, never its domain (decided:
     * D16): a change inside one slice's domain cannot ripple into another.
     */
    @ArchTest
    static final ArchRule slices_share_dtos_not_domain =
            classes().that().resideInAPackage(ROOT + "..")
                    .should(new ArchCondition<JavaClass>("depend on no other slice's domain") {
                        @Override
                        public void check(JavaClass item, ConditionEvents events) {
                            String ownSlice = sliceOf(item.getPackageName());
                            for (Dependency dependency : item.getDirectDependenciesFromSelf()) {
                                String target = dependency.getTargetClass().getPackageName();
                                String targetSlice = sliceOf(target);
                                boolean otherDomain = targetSlice != null && !targetSlice.equals(ownSlice)
                                        && (target.equals(ROOT + "." + targetSlice + ".domain")
                                            || target.startsWith(ROOT + "." + targetSlice + ".domain."));
                                if (otherDomain) {
                                    events.add(SimpleConditionEvent.violated(dependency, dependency.getDescription()));
                                }
                            }
                        }
                    })
                    .because("slices share use cases and DTOs, not domain types (decided: D16)");

    /**
     * Spring Data's findById, findAll and deleteById ignore the soft-delete filter (GUIDE §9,
     * accepted: P14). Reads go through GenericRepository's findLiveById and selectByCriteria.
     */
    @ArchTest
    static final ArchRule no_unfiltered_repository_reads =
            noClasses().that().resideOutsideOfPackage("com.elioo.appointment.core.base..")
                    .should().callMethodWhere(new DescribedPredicate<JavaMethodCall>(
                            "findById, findAll or deleteById on a Spring Data repository") {
                        private final Set<String> unfiltered = Set.of("findById", "findAll", "deleteById");

                        @Override
                        public boolean test(JavaMethodCall call) {
                            return unfiltered.contains(call.getTarget().getName())
                                    && call.getTarget().getOwner().isAssignableTo(Repository.class);
                        }
                    })
                    .because("they skip the live-rows filter; use findLiveById or selectByCriteria (accepted: P14)");

    /**
     * An owned entity's rows are read and written only with their owner (GUIDE §9, accepted: P21):
     * its repository extends OwnedRepository, never GenericRepository, whose findLiveById(id) and
     * update(id, fields) would reach any owner's row by id.
     */
    @ArchTest
    static final ArchRule owned_entities_use_owned_repositories =
            classes().that().areInterfaces().and().areAssignableTo(GENERIC_REPOSITORY)
                    .should(new ArchCondition<JavaClass>("not serve an OwnedEntity") {
                        @Override
                        public void check(JavaClass repository, ConditionEvents events) {
                            for (JavaType type : repository.getInterfaces()) {
                                if (type instanceof JavaParameterizedType parameterized
                                        && parameterized.toErasure().getName().equals(GENERIC_REPOSITORY)
                                        && parameterized.getActualTypeArguments().get(0).toErasure().isAssignableTo(OWNED_ENTITY)) {
                                    events.add(SimpleConditionEvent.violated(repository, repository.getName()
                                            + " extends GenericRepository for an OwnedEntity; extend OwnedRepository"));
                                }
                            }
                        }
                    })
                    .because("an owned row is read and written only with its owner (accepted: P21)");

    /**
     * A use case claims and completes an Idempotency-Key through {@code IdempotencyPort} (P44); the
     * store, its table and its SQL are the kit's, and no slice reads or writes them past the port.
     * {@code idempotency_key} is the stated exception to the table rules (GUIDE §10): no UUIDv7 id,
     * no audit columns, no {@code deleted_at}. {@code outbox_event} is the other (P50).
     */
    @ArchTest
    static final ArchRule idempotency_store_is_the_kits =
            noClasses().that().resideOutsideOfPackage(ROOT + ".core.idempotency..")
                    .should().dependOnClassesThat().haveFullyQualifiedName(IDEMPOTENCY_STORE)
                    .because("a use case holds IdempotencyPort; the key table is the kit's (P44)");

    /** A data change reaches Kafka through the outbox only (P50); the kit's messaging package is the one sender. */
    @ArchTest
    static final ArchRule kafka_producers_only_in_core_messaging =
            noClasses().that().resideOutsideOfPackages(ROOT + ".core.messaging..", ROOT + ".core.tenancy..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.kafka.core..", "org.apache.kafka.clients.producer..")
                    .because("a data change reaches Kafka only through the outbox (P50), and the tenancy layer's"
                            + " directory and migration reports (P51)");

    /** Kafka types stay in the kit's messaging package and the inbound messaging adapters (P50). */
    @ArchTest
    static final ArchRule kafka_types_only_in_core_and_inbound_messaging =
            noClasses().that().resideOutsideOfPackages(ROOT + ".core.messaging..", ROOT + ".core.tenancy..",
                            "..adapter.in.messaging..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.kafka..", "org.apache.kafka..")
                    .because("Kafka stays in the kit and the inbound messaging adapters (P50), and the tenancy layer's"
                            + " directory and migration reports (P51)");

    /**
     * The audit trail is written by the outbound messaging adapters only (P46): a use case holds its
     * port and never an {@code AuditOutbox}. The class is named, not imported, so the rule compiles in
     * a service without messaging; with no such class the rule passes.
     */
    @ArchTest
    static final ArchRule audit_outbox_only_in_messaging_adapters =
            noClasses().that().resideOutsideOfPackages("..adapter.out.messaging..", ROOT + ".core.audit..")
                    .should().dependOnClassesThat().haveFullyQualifiedName(ROOT + ".core.audit.AuditOutbox")
                    .because("an audit event is recorded by the outbound messaging adapters, in the write's transaction (P46)");

    /**
     * The annotation is named, not imported, so the rule compiles in a service without Kafka on its
     * classpath; with no such method the rule passes.
     */
    @ArchTest
    static final ArchRule kafka_listeners_return_void =
            methods().that().areAnnotatedWith("org.springframework.kafka.annotation.KafkaListener")
                    .should().haveRawReturnType(void.class)
                    .because("a Mono-returning listener processes a partition's records concurrently (P50)");

    /** A {@code *_view} row is a copy of the owner's row (GUIDE §16). */
    @ArchTest
    static final ArchRule view_entities_are_copies =
            classes().that().haveSimpleNameEndingWith("ViewEntity")
                    .should().resideInAPackage("..adapter.out.persistence.entity..")
                    .andShould().notBeAssignableTo(BASE_ENTITY)
                    .because("a copy has the owner's id and no audit columns (P50)");

    /** The slice a package belongs to: the first segment under the root, or null outside it. */
    private static String sliceOf(String packageName) {
        if (!packageName.startsWith(ROOT + ".")) {
            return null;
        }
        String rest = packageName.substring(ROOT.length() + 1);
        int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }
}
