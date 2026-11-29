# Violation: a column added to the entity that no mapper fills.
set -e
E=services/meds/src/main/java/com/elioo/sample/vitalsign/adapter/out/persistence/entity/VitalSignEntity.java
perl -0pi -e 's/(\n    \@Column\("deleted_at"\)\n    private Instant deletedAt;\n)/$1\n    \@Column("note")\n    private String note;\n/' "$E"
grep -q 'private String note;' "$E"
