package {{root}}.core.base;

/**
 * Marker for domain objects: every one has a String UUID id.
 */
public interface BaseDomain {

    String getId();

    void setId(String id);
}
