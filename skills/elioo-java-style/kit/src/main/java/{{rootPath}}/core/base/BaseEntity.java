package {{root}}.core.base;

/**
 * Marker for persistence entities: every one has a String UUID id, minted in
 * {@code Persistable.isNew()}.
 */
public interface BaseEntity {

    String getId();

    void setId(String id);
}
