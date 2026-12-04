package com.elioo.appointment.core.flags;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.customizers.GlobalOperationCustomizer;
import org.springframework.web.method.HandlerMethod;

import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Schema;

/**
 * Keeps unreleased APIs out of the open API docs ({@code /v3/api-docs}), always, whatever their
 * flag (P41): an unreleased route must not show that it exists, and the docs are open to anyone.
 *
 * <p>An operation is removed from the finished document when it belongs to an {@code @Unreleased}
 * controller method (marked while springdoc builds it) or when the stack's other test says so (the
 * reactive stack's unreleased functional routes, by method and documented path, read when the
 * document is built). With it go:
 * <ul>
 *   <li>a path left with no operation;</li>
 *   <li>a tag that only removed operations carried;</li>
 *   <li>a component schema that only removed operations reached, directly or through other
 *       schemas.</li>
 * </ul>
 * A released operation on the same path, and everything it uses, stays.
 */
public class UnreleasedApiDocs implements GlobalOperationCustomizer, GlobalOpenApiCustomizer {

    /** The mark on an operation to remove; never left in the document. */
    static final String UNRELEASED = "x-elioo-unreleased";

    private static final String SCHEMA_REF = "#/components/schemas/";

    private final Supplier<BiPredicate<String, String>> unreleasedRoutes;

    /** Only {@code @Unreleased} controller methods. */
    public UnreleasedApiDocs() {
        this(() -> (method, path) -> false);
    }

    /**
     * Also every operation {@code unreleasedRoutes} names, by HTTP method and documented path; the
     * supplier is asked once per document build.
     */
    public UnreleasedApiDocs(Supplier<BiPredicate<String, String>> unreleasedRoutes) {
        this.unreleasedRoutes = unreleasedRoutes;
    }

    @Override
    public Operation customize(Operation operation, HandlerMethod handlerMethod) {
        if (operation != null && handlerMethod != null && handlerMethod.hasMethodAnnotation(Unreleased.class)) {
            operation.addExtension(UNRELEASED, Boolean.TRUE);
        }
        return operation;
    }

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getPaths() == null) {
            return;
        }
        BiPredicate<String, String> unreleased = unreleasedRoutes.get();
        List<Operation> removed = new ArrayList<>();
        openApi.getPaths().entrySet().removeIf(path -> {
            PathItem item = path.getValue();
            item.readOperationsMap().forEach((method, operation) -> {
                if (isMarked(operation) || unreleased.test(method.name(), path.getKey())) {
                    removed.add(operation);
                    item.operation(method, null);
                }
            });
            return item.readOperations().isEmpty();
        });
        if (!removed.isEmpty()) {
            removeOrphanTags(openApi, removed);
            removeOrphanSchemas(openApi, removed);
        }
    }

    private static boolean isMarked(Operation operation) {
        return operation.getExtensions() != null && operation.getExtensions().containsKey(UNRELEASED);
    }

    private static void removeOrphanTags(OpenAPI openApi, List<Operation> removed) {
        if (openApi.getTags() == null) {
            return;
        }
        Set<String> removedTags = tagsOf(removed.stream());
        Set<String> keptTags = tagsOf(openApi.getPaths().values().stream().flatMap(item -> item.readOperations().stream()));
        openApi.getTags().removeIf(tag -> removedTags.contains(tag.getName()) && !keptTags.contains(tag.getName()));
    }

    private static Set<String> tagsOf(Stream<Operation> operations) {
        return operations.filter(operation -> operation.getTags() != null)
                .flatMap(operation -> operation.getTags().stream())
                .collect(Collectors.toSet());
    }

    @SuppressWarnings("rawtypes")
    private static void removeOrphanSchemas(OpenAPI openApi, List<Operation> removed) {
        Components components = openApi.getComponents();
        if (components == null || components.getSchemas() == null) {
            return;
        }
        Map<String, Schema> schemas = components.getSchemas();
        Set<String> orphans = reachable(schemaRefs(removed), schemas);
        Set<String> roots = new HashSet<>(schemaRefs(openApi.getPaths()));
        // Header components are OpenAPI definitions, not request or response header values.
        Object headerComponents = components.getHeaders();
        Stream.of(openApi.getWebhooks(), components.getResponses(), components.getParameters(),
                        components.getRequestBodies(), headerComponents, components.getCallbacks(),
                        components.getLinks(), components.getPathItems())
                .filter(Objects::nonNull)
                .forEach(part -> roots.addAll(schemaRefs(part)));
        orphans.removeAll(reachable(roots, schemas));
        orphans.forEach(schemas::remove);
    }

    /** The schemas {@code start} names, and every schema they lead to. */
    @SuppressWarnings("rawtypes")
    private static Set<String> reachable(Set<String> start, Map<String, Schema> schemas) {
        Set<String> seen = new HashSet<>();
        Deque<String> next = new ArrayDeque<>(start);
        while (!next.isEmpty()) {
            String name = next.pop();
            if (seen.add(name) && schemas.get(name) != null) {
                next.addAll(schemaRefs(schemas.get(name)));
            }
        }
        return seen;
    }

    /** The component schemas a part of the document refers to, by name. */
    private static Set<String> schemaRefs(Object part) {
        return Json.mapper().valueToTree(part).findValuesAsText("$ref").stream()
                .filter(ref -> ref.startsWith(SCHEMA_REF))
                .map(ref -> ref.substring(SCHEMA_REF.length()))
                .collect(Collectors.toSet());
    }
}
