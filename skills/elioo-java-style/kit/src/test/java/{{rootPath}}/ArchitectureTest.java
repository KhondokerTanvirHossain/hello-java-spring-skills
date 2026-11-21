package {{root}};

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noConstructors;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Set;

import org.springframework.data.repository.Repository;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethodCall;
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
 */
@AnalyzeClasses(packages = "{{root}}", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String ROOT = "{{root}}";

    @ArchTest
    static final ArchRule domain_is_free_of_framework_types =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta..", "io.r2dbc..", "org.mapstruct..")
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
                    .should().resideInAPackage("{{root}}.core.response");

    @ArchTest
    static final ArchRule only_one_error_catalogue =
            classes().that().haveSimpleName("ErrorCode")
                    .should().resideInAPackage("{{root}}.core.validation");

    /**
     * Time comes from the injected {@code Clock} (GUIDE §5): a service that reads the wall clock
     * itself cannot be tested at a time boundary. {@code core.response} is exempt: the envelope's
     * display timestamp is not a rule.
     */
    @ArchTest
    static final ArchRule no_clock_free_now =
            noClasses().that().resideOutsideOfPackage("{{root}}.core.response..")
                    .should().callMethod(Instant.class, "now")
                    .orShould().callMethod(LocalDateTime.class, "now")
                    .orShould().callMethod(LocalDate.class, "now")
                    .orShould().callMethod(LocalTime.class, "now")
                    .orShould().callMethod(OffsetDateTime.class, "now")
                    .orShould().callMethod(ZonedDateTime.class, "now")
                    .orShould().callMethod(System.class, "currentTimeMillis")
                    .because("time comes from the injected Clock (decided: D2, accepted: P16)");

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

    @ArchTest
    static final ArchRule dtos_are_records =
            classes().that().resideInAPackage("..port.in.dto..")
                    .and().areTopLevelClasses()
                    .should().beAssignableTo(Record.class)
                    .because("DTOs are immutable records (decided: D5)");

    @ArchTest
    static final ArchRule application_is_free_of_web_types =
            noClasses().that().resideInAPackage("..application..")
                    .should().dependOnClassesThat().resideInAnyPackage("org.springframework.web..", "org.springframework.http..")
                    .because("use cases take and return DTOs; HTTP stays in the inbound adapter (decided: D7)");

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
            noClasses().that().resideOutsideOfPackage("{{root}}.core.base..")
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
