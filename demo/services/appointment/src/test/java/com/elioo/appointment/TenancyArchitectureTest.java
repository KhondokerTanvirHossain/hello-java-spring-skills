package com.elioo.appointment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;

import org.springframework.data.relational.core.mapping.Table;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.appointment.core.config.TenancyFile;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.CompositeArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/**
 * The tenancy layer's placement rules (P51, GUIDE §18), beside {@code ArchitectureTest}. A tenant table lives in every
 * tenant's schema and is found through the tenant transaction's {@code search_path}; {@code ref} is the one shared
 * schema an entity names, and only import jobs write it; and every use case runs in a tenant transaction, the one thing
 * that sets the tenant's schema and role (a {@code Republisher} opens its own, one per page). They hold for the tenant
 * data path only: a service with identity-only tenancy ({@code elioo.tenancy.isolation=rls}, R20) keeps its own schema,
 * which its entities name, and its own transactions, so there every rule selects nothing.
 */
@AnalyzeClasses(packages = "com.elioo.appointment", importOptions = ImportOption.DoNotIncludeTests.class)
class TenancyArchitectureTest {

    private static final String ROOT = "com.elioo.appointment";
    // By name, not by import: where com.elioo.appointment sorts among the com.* imports depends on the root.
    private static final String GENERIC_REPOSITORY = ROOT + ".core.base.GenericRepository";
    private static final String BASE_ENTITY = ROOT + ".core.base.BaseEntity";
    private static final String REPUBLISHER = ROOT + ".core.messaging.Republisher";
    /** The shared reference schema (P51): the only schema an entity may name. */
    private static final String REF = "ref";

    /**
     * Whether the service places tenants in schemas: the isolation its {@code tenancy.properties} sets by default is
     * {@code schema} ({@link TenancyFile}, as the integration tests' {@code TestTenancy} asks).
     */
    private static final boolean PLACES_TENANTS = TenancyFile.isolation().filter("schema"::equals).isPresent();

    /** Selects what the rule selects only in a service that places tenants (isolation=schema). */
    private static <T> DescribedPredicate<T> inAServiceThatPlacesTenants() {
        return DescribedPredicate.describe("are in a service that places tenants (isolation=schema)", any -> PLACES_TENANTS);
    }

    /**
     * A {@code Republisher}'s own two methods (GUIDE §16): {@code republishAll()} opens a transaction per page
     * itself, with the tenant the runner binds around it, and {@code topic()} reads nothing. A transaction around
     * either would be wrong: around the run it takes in every page's, and on the reactive stack {@code topic()} has
     * no reactive type to run one on.
     */
    private static final DescribedPredicate<JavaMethod> REPUBLISHER_METHODS = DescribedPredicate.describe(
            "are a Republisher's topic() or republishAll()",
            method -> method.getOwner().isAssignableTo(REPUBLISHER) && method.getRawParameterTypes().isEmpty()
                    && ("topic".equals(method.getName()) || "republishAll".equals(method.getName())));

    /** The schema a class's {@code @Table} names, read from the annotation; empty without one. */
    private static String schemaOf(JavaClass type) {
        return type.tryGetAnnotationOfType(Table.class).map(Table::schema).orElse("");
    }

    private static final DescribedPredicate<JavaClass> NAME_A_SCHEMA =
            DescribedPredicate.describe("are annotated @Table with a schema", type -> !schemaOf(type).isEmpty());

    private static final DescribedPredicate<JavaClass> ARE_REF_ENTITIES =
            DescribedPredicate.describe("are annotated @Table(schema = \"ref\")", type -> REF.equals(schemaOf(type)));

    @ArchTest
    static final ArchRule tenant_entities_name_no_schema =
            classes().that(NAME_A_SCHEMA.and(inAServiceThatPlacesTenants()))
                    .should(new ArchCondition<JavaClass>("name the schema ref") {
                        @Override
                        public void check(JavaClass entity, ConditionEvents events) {
                            if (!REF.equals(schemaOf(entity))) {
                                events.add(SimpleConditionEvent.violated(entity, entity.getName()
                                        + " names the schema " + schemaOf(entity) + "; a tenant entity names its table only"));
                            }
                        }
                    })
                    .because("a tenant entity resolves through search_path (P51)");

    @ArchTest
    static final ArchRule ref_entities_are_read_only = CompositeArchRule
            .of(classes().that(ARE_REF_ENTITIES.and(inAServiceThatPlacesTenants())).should().notBeAssignableTo(BASE_ENTITY))
            .and(classes().that().areInterfaces().and().areAssignableTo(GENERIC_REPOSITORY)
                    .and(inAServiceThatPlacesTenants())
                    .should(new ArchCondition<JavaClass>("not serve a ref entity") {
                        @Override
                        public void check(JavaClass repository, ConditionEvents events) {
                            for (JavaType type : repository.getInterfaces()) {
                                if (type instanceof JavaParameterizedType parameterized
                                        && parameterized.toErasure().isAssignableTo(GENERIC_REPOSITORY)
                                        && !parameterized.getActualTypeArguments().isEmpty()) {
                                    JavaClass entity = parameterized.getActualTypeArguments().get(0).toErasure();
                                    if (ARE_REF_ENTITIES.test(entity)) {
                                        events.add(SimpleConditionEvent.violated(repository, repository.getName()
                                                + " is a GenericRepository of the ref entity " + entity.getName()));
                                    }
                                }
                            }
                        }
                    }))
            .because("ref is written only by import jobs (P51)");

    @ArchTest
    static final ArchRule tenant_use_cases_are_transactional =
            methods().that().arePublic().and().areNotStatic()
                    .and().doNotHaveModifier(JavaModifier.SYNTHETIC).and().doNotHaveModifier(JavaModifier.BRIDGE)
                    .and().areDeclaredInClassesThat().resideInAPackage("..application.service..")
                    .and(DescribedPredicate.not(REPUBLISHER_METHODS))
                    .and(inAServiceThatPlacesTenants())
                    .should(new ArchCondition<JavaMethod>("be @Transactional, or be declared in a @Transactional class") {
                        @Override
                        public void check(JavaMethod method, ConditionEvents events) {
                            if (!method.isMetaAnnotatedWith(Transactional.class) && !method.isAnnotatedWith(Transactional.class)
                                    && !method.getOwner().isAnnotatedWith(Transactional.class)
                                    && !method.getOwner().isMetaAnnotatedWith(Transactional.class)) {
                                events.add(SimpleConditionEvent.violated(method, method.getFullName()
                                        + " runs outside a transaction; add @Transactional (readOnly = true for a read)"));
                            }
                        }
                    })
                    .because("only a tenant transaction sets the tenant's schema and role, so a use case outside one"
                            + " runs in no_tenant (R12)");
}
