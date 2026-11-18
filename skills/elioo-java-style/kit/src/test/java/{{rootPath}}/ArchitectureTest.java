package {{root}};

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Layer and placement rules (GUIDE §4, §5). The rules are the ones the source repos enforce
 * today; a new rule is proposed in decisions.md first.
 */
@AnalyzeClasses(packages = "{{root}}", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule domain_is_free_of_framework_types =
            noClasses().that().resideInAPackage("..domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta..", "io.r2dbc..", "org.modelmapper..")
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
}
