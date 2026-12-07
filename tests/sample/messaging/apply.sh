# Turns the rendered plain slice into a published one (templates/README.md "Messaging", GUIDE §16,
# accepted: P50): the edits a slice makes to its own files when it starts publishing its changes.
# Run by scripts/build-sample.sh --messaging in build/sample, after the placeholders are filled.
#
#   VitalSign            a version field: create sets 1L, restore takes it
#   VitalSignEntity      implements PublishedEntity, with @Column("version") Long version
#   VitalSignEntityMapper passes entity.getVersion() to restore
#   the slice's table    version bigint NOT NULL DEFAULT 1
#   VitalSignService     create calls VitalSignChangePort after the persistence write, before
#                        complete(…): claim -> write -> changed(…) -> complete (P44)
#   the slice's tests    restore with a version; the service test mocks the port and verifies the call
#
# Every edit is anchored on the text it changes: a missing anchor exits 1 and names it.
set -u

SLICE=services/meds/src/main/java/com/elioo/sample/vitalsign
TESTS=services/meds/src/test/java/com/elioo/sample/vitalsign
TABLE_SQL=services/meds/src/main/resources/db/changelog/create-vital-sign-table.sql

missing() { echo "apply.sh: anchor missing: $1 in $2" >&2; exit 1; }

# edit FILE ANCHOR SUBSTITUTION: applies the perl substitution to the whole file, once it is known
# to match; ANCHOR names it when it does not.
edit() {
  local file=$1 anchor=$2 code=$3
  [ -f "$file" ] || missing "$anchor" "$file (no such file)"
  perl -0777 -ne "exit((($code) ? 0 : 1))" "$file" || missing "$anchor" "$file"
  perl -0777 -pi -e "$code" "$file" || missing "$anchor" "$file"
}

SERVICE=$SLICE/application/service/VitalSignService.java
SERVICE_TEST=$TESTS/application/service/VitalSignServiceTest.java
[ -f "$SERVICE" ] || missing "VitalSignService" "$SERVICE (no such file)"
if grep -q '^import reactor\.core\.publisher\.Mono;' "$SERVICE"; then STACK=reactive; else STACK=servlet; fi

# --- the domain: a version, 1 at create ------------------------------------------------------
F=$SLICE/domain/VitalSign.java
edit "$F" "the id field" 's/^(    private final UUID id;\n)/$1    private final long version;              \/\/ the publish counter (P50): 1 at create, +1 per update\n/m'
edit "$F" "the constructor" 's/private VitalSign\(UUID id, UUID patientId,/private VitalSign(UUID id, long version, UUID patientId,/'
edit "$F" "the constructor body" 's/^(        this\.id = id;\n)/$1        this.version = version;\n/m'
edit "$F" "create's new VitalSign(Ids.newId(), …)" 's/return new VitalSign\(Ids\.newId\(\), patientId,/return new VitalSign(Ids.newId(), 1L, patientId,/'
edit "$F" "restore's signature" 's/public static VitalSign restore\(UUID id, UUID patientId,/public static VitalSign restore(UUID id, long version, UUID patientId,/'
edit "$F" "restore's new VitalSign(id, …)" 's/return new VitalSign\(id, patientId,/return new VitalSign(id, version, patientId,/'

# --- the entity: a PublishedEntity with its version column -----------------------------------
F=$SLICE/adapter/out/persistence/entity/VitalSignEntity.java
edit "$F" "the OwnedEntity import" 's/^(import com\.elioo\.sample\.core\.base\.OwnedEntity;\n)/$1import com.elioo.sample.core.base.PublishedEntity;\n/m'
edit "$F" "implements OwnedEntity" 's/public class VitalSignEntity implements OwnedEntity \{/public class VitalSignEntity implements OwnedEntity, PublishedEntity {/'
edit "$F" "the value field" 's/^(    private BigDecimal value;[^\n]*\n)/$1\n    \/** The publish counter (P50): 1 on insert, +1 in the statement of every update. *\/\n    \@Column("version")\n    private Long version;\n/m'

# --- the mapper: restore gets the stored version ---------------------------------------------
F=$SLICE/adapter/out/persistence/mapper/VitalSignEntityMapper.java
edit "$F" "restore's entity.getId() argument" 's/^(                entity\.getId\(\),\n)/$1                entity.getVersion(),\n/m'

# --- the table: version bigint NOT NULL DEFAULT 1 --------------------------------------------
edit "$TABLE_SQL" "the value column" 's/^(    value\s+numeric\(10, 2\)[^\n]*\n)/$1    version             bigint                 NOT NULL DEFAULT 1,\n/m'
edit "$TABLE_SQL" "the value column comment" 's/^(COMMENT ON COLUMN meds\.vital_sign\.value\s[^\n]*\n)/$1COMMENT ON COLUMN meds.vital_sign.version             IS '"'"'Publish counter (P50): 1 at insert, +1 with every change; the version of the last event.'"'"';\n/m'

# --- the service: publish after the write, before complete -----------------------------------
edit "$SERVICE" "the IdempotencyPort import" 's/^(import com\.elioo\.sample\.core\.idempotency\.IdempotencyPort;\n)/$1import com.elioo.sample.core.messaging.ChangeType;\n/m'
edit "$SERVICE" "the VitalSignPersistencePort import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.port\.out\.)(VitalSignPersistencePort;\n)/$1VitalSignChangePort;\n$1$2/m'
edit "$SERVICE" "the persistence port field" 's/^(    private final VitalSignPersistencePort vitalSignPersistencePort;\n)/$1    private final VitalSignChangePort vitalSignChangePort;\n/m'
edit "$SERVICE" "the logging paragraph of the class Javadoc" 's/^( \* <p>Logs follow GUIDE §7)/ * <p>A created record is published (GUIDE §16, accepted: P50): its {\@code CREATED} event goes to the\n * outbox through {\@link VitalSignChangePort} after the write and before {\@code complete}, in the\n * same transaction, so the record, its event and the key commit together.\n *\n$1/m'
if [ "$STACK" = reactive ]; then
  edit "$SERVICE" "return vitalSignPersistencePort.create(candidate)" 's/^(                    return vitalSignPersistencePort\.create\(candidate\)\n)/$1                            .flatMap(created -> vitalSignChangePort.changed(created, ChangeType.CREATED).thenReturn(created))\n/m'
else
  edit "$SERVICE" "responseMapper.toDto(vitalSignPersistencePort.create(candidate))" 's/^            VitalSignResponseDto saved = responseMapper\.toDto\(vitalSignPersistencePort\.create\(candidate\)\);\n/            VitalSign created = vitalSignPersistencePort.create(candidate);\n            vitalSignChangePort.changed(created, ChangeType.CREATED);\n            VitalSignResponseDto saved = responseMapper.toDto(created);\n/m'
fi

# --- the service test: the port is mocked, and called between the write and complete ---------
F=$SERVICE_TEST
edit "$F" "the anyString static import" 's/^(import static org\.mockito\.ArgumentMatchers\.anyString;\n)/$1import static org.mockito.ArgumentMatchers.eq;\n/m'
edit "$F" "the IdempotencyPort import" 's/^(import com\.elioo\.sample\.core\.idempotency\.IdempotencyPort;\n)/$1import com.elioo.sample.core.messaging.ChangeType;\n/m'
edit "$F" "the VitalSignPersistencePort import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.port\.out\.)(VitalSignPersistencePort;\n)/$1VitalSignChangePort;\n$1$2/m'
edit "$F" "the persistence port mock" 's/^(    \@Mock\n    private VitalSignPersistencePort vitalSignPersistencePort;\n)/$1    \@Mock\n    private VitalSignChangePort vitalSignChangePort;\n/m'
edit "$F" "the stored(…) restore" 's/VitalSign\.restore\(RECORD_ID, ownerId,/VitalSign.restore(RECORD_ID, 1L, ownerId,/'
if [ "$STACK" = reactive ]; then
  edit "$F" "stubCompletes()" 's/^(    private void stubCompletes\(\) \{\n)/$1        when(vitalSignChangePort.changed(any(VitalSign.class), eq(ChangeType.CREATED))).thenReturn(Mono.empty());\n/m'
fi
edit "$F" "the claim-to-complete InOrder" 's/InOrder order = inOrder\(idempotencyPort, patientUseCase, vitalSignPersistencePort\);/InOrder order = inOrder(idempotencyPort, patientUseCase, vitalSignPersistencePort, vitalSignChangePort);/'
edit "$F" "the in-order create verification" 's/^(            order\.verify\(vitalSignPersistencePort\)\.create\(any\(VitalSign\.class\)\);\n)/$1            order.verify(vitalSignChangePort).changed(any(VitalSign.class), eq(ChangeType.CREATED));\n/m'
edit "$F" "the replay test's never-complete verification" 's/(void replayReadsTheStoredIdAndWritesNothing\(\) \{.*?\n            verify\(idempotencyPort, never\(\)\)\.complete\(any\(\), anyString\(\), any\(\), anyInt\(\)\);\n)/$1            verify(vitalSignChangePort, never()).changed(any(), any());\n/s'

# --- the other tests that restore a record ---------------------------------------------------
F=$TESTS/domain/VitalSignTest.java
edit "$F" "the toString restore" 's/VitalSign\.restore\(id, OWNER_ID,/VitalSign.restore(id, 1L, OWNER_ID,/'
edit "$F" "the UUIDv7 assertion of create" 's/^(            assertThat\(created\.getId\(\)\.version\(\)\)\.isEqualTo\(7\);\n)/$1            assertThat(created.getVersion()).as("a new record starts at version 1 (P50)").isEqualTo(1L);\n/m'
F=$TESTS/adapter/out/persistence/mapper/VitalSignEntityMapperTest.java
edit "$F" "the round-trip restore" 's/VitalSign\.restore\(id, ownerId,/VitalSign.restore(id, 3L, ownerId,/'
edit "$F" "the id assertion" 's/^(        assertThat\(back\.getId\(\)\)\.isEqualTo\(id\);\n)/$1        assertThat(back.getVersion()).isEqualTo(3L);\n/m'

echo "apply.sh: the $STACK slice publishes its changes"
