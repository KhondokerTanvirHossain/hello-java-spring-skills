package {{root}}.core.flags;

import java.util.HashMap;
import java.util.Map;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.core.FlippingExecutionContext;
import org.ff4j.core.FlippingStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;
import org.ff4j.strategy.el.ExpressionNode;
import org.ff4j.strategy.el.ExpressionParser;

/**
 * ff4j 3.0.0's {@link ExpressionFlipStrategy}, with the same semantics and no shared state (P41).
 * ff4j's class keeps the expression and its parse cache in static, unsynchronised maps keyed by
 * feature name, written on the request path; this one parses once, at construction, and holds the
 * tree as instance state that never changes, so concurrent checks need no lock and one snapshot
 * never reads another's expression. Parsing and evaluating are ff4j's own
 * ({@link ExpressionParser}, {@link ExpressionNode}).
 *
 * <p>As in ff4j: an {@code expression} key in the execution context overrides the feature's
 * expression; each name in the expression is the referenced feature's state in the same store
 * (its strategy evaluated when it is enabled and has one that is not an expression, else its
 * {@code enable} value); a name the store does not have is false. An expression ff4j cannot parse
 * fails every evaluation, which the engine answers as off.
 */
final class LocalExpressionStrategy implements FlippingStrategy {

    private static final long serialVersionUID = 1L;

    private final String expression;
    private final transient ExpressionNode root;
    private final transient RuntimeException parseFailure;

    LocalExpressionStrategy(String expression) {
        this.expression = expression;
        ExpressionNode parsed = null;
        RuntimeException failure = null;
        try {
            parsed = ExpressionParser.parseExpression(expression);
        } catch (RuntimeException e) {
            failure = e;
        }
        this.root = parsed;
        this.parseFailure = failure;
    }

    @Override
    public void init(String featureName, Map<String, String> initParam) {
        // built whole by its constructor: nothing changes after that
    }

    @Override
    public Map<String, String> getInitParams() {
        return expression == null ? Map.of() : Map.of(ExpressionFlipStrategy.PARAM_EXPRESSION, expression);
    }

    @Override
    public boolean evaluate(String featureName, FeatureStore store, FlippingExecutionContext context) {
        if (context != null && context.containsKey(ExpressionFlipStrategy.PARAM_EXPRESSION)) {
            return ExpressionParser.parseExpression(context.getString(ExpressionFlipStrategy.PARAM_EXPRESSION))
                    .evalue(featureStates(store, context));
        }
        if (root == null) {
            throw new IllegalStateException("Expression cannot be parsed", parseFailure);
        }
        return root.evalue(featureStates(store, context));
    }

    /** ff4j's {@code ExpressionFlipStrategy#getFeaturesStatus}, with this class counted as an expression. */
    private static Map<String, Boolean> featureStates(FeatureStore store, FlippingExecutionContext context) {
        Map<String, Boolean> states = new HashMap<>();
        for (Feature feature : store.readAll().values()) {
            FlippingStrategy strategy = feature.getFlippingStrategy();
            if (feature.isEnable() && strategy != null && !isExpression(strategy)) {
                states.put(feature.getUid(), strategy.evaluate(feature.getUid(), store, context));
            } else {
                states.put(feature.getUid(), feature.isEnable());
            }
        }
        return states;
    }

    private static boolean isExpression(FlippingStrategy strategy) {
        return strategy instanceof LocalExpressionStrategy || strategy instanceof ExpressionFlipStrategy;
    }
}
