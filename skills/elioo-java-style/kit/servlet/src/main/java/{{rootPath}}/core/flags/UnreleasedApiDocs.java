package {{root}}.core.flags;

import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.customizers.GlobalOperationCustomizer;
import org.springframework.web.method.HandlerMethod;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;

/**
 * Keeps unreleased APIs out of the open API docs ({@code /v3/api-docs}), always, whatever their
 * flag (P41): an unreleased route must not show that it exists, and the docs are open to anyone.
 * Each operation of an {@code @Unreleased} controller method is marked while springdoc builds it,
 * then removed from the finished document, with its path when nothing else is left on it. A
 * released operation on the same path stays.
 */
public class UnreleasedApiDocs implements GlobalOperationCustomizer, GlobalOpenApiCustomizer {

    /** The mark on an operation to remove; never left in the document. */
    static final String UNRELEASED = "x-elioo-unreleased";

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
        openApi.getPaths().entrySet().removeIf(path -> {
            PathItem item = path.getValue();
            item.readOperationsMap().forEach((method, operation) -> {
                if (operation.getExtensions() != null && operation.getExtensions().containsKey(UNRELEASED)) {
                    item.operation(method, null);
                }
            });
            return item.readOperations().isEmpty();
        });
    }
}
