# Turns the rendered slice into one that serves tenants (P51, R12): the edits a slice makes to its own files when the
# service takes the tenancy layer. Run by scripts/build-sample.sh --tenancy in build/sample, after the placeholders are
# filled and after tests/sample/messaging/apply.sh and tests/sample/audit/apply.sh (tenancy implies messaging).
#
#   VitalSignEntity, VitalSignViewEntity   name no schema: a tenant table is found through the tenant transaction's
#                                          search_path (ArchUnit tenant_entities_name_no_schema)
#   the slice's and the owner's SQL        name no schema either (the view repository, the owner's adapter, the
#                                          reactive repository's query)
#   the application services               every public method is @Transactional, readOnly for a read, so it runs in
#                                          a tenant transaction (ArchUnit tenant_use_cases_are_transactional):
#                                          VitalSignService, ApplyVitalSignChangeService, and the fixtures'
#                                          PatientService and RoundedReadingService
#   the changesets                         the owner's, the slice's and the view's tables move to db/changelog/tenant/
#                                          without the schema, and db.changelog-tenant.yaml includes them in that
#                                          order (the slice's table refers to the owner's); the layer removed the
#                                          master changelog
#   the slice's integration tests          seed and read through testData, the tests' own connection, which works
#                                          in alpha's schema (TestTenancy), naming no schema (the kit's tables are
#                                          platform's); a direct call of the port or the repository goes through
#                                          inDefaultTenant, in alpha's tenant transaction; the listener's test is
#                                          disabled under tenancy: no record names its tenant yet
#
# Every edit is anchored on the text it changes: a missing anchor exits 1 and names it.
set -u

MAIN=services/meds/src/main/java/com/elioo/sample
SLICE=$MAIN/vitalsign
OWNER=$MAIN/patient
CHANGELOG=services/meds/src/main/resources/db/changelog
IT=services/meds/src/integrationTest/java/com/elioo/sample/integration

missing() { echo "apply.sh: anchor missing: $1 in $2" >&2; exit 1; }

# edit FILE ANCHOR SUBSTITUTION: applies the perl substitution to the whole file, once it is known
# to match; ANCHOR names it when it does not.
edit() {
  local file=$1 anchor=$2 code=$3
  [ -f "$file" ] || missing "$anchor" "$file (no such file)"
  perl -0777 -ne "exit((($code) ? 0 : 1))" "$file" || missing "$anchor" "$file"
  perl -0777 -pi -e "$code" "$file" || missing "$anchor" "$file"
}

# transactional FILE METHOD ANNOTATION: puts ANNOTATION on the public method METHOD, after its @Override, unless it
# already has a @Transactional (the audit layer makes getOwn one: it writes the audit trail).
transactional() {
  local file=$1 method=$2
  [ -f "$file" ] || missing "$method" "$file (no such file)"
  M=$method perl -0777 -ne 'exit(/\@Transactional[^\n]*\n    public [^\n]* \Q$ENV{M}\E\(/ ? 0 : 1)' "$file" && return
  M=$method perl -0777 -ne 'exit(/    \@Override\n    public [^\n]* \Q$ENV{M}\E\(/ ? 0 : 1)' "$file" \
    || missing "$method's @Override" "$file"
  M=$method A=$3 perl -0777 -pi -e 's/(    \@Override\n)(    public [^\n]* \Q$ENV{M}\E\()/$1    $ENV{A}\n$2/' "$file" \
    || missing "$method's @Override" "$file"
}

# needs_transactional_import FILE: the Transactional import, after the Service one, when the file lacks it.
needs_transactional_import() {
  grep -q '^import org\.springframework\.transaction\.annotation\.Transactional;' "$1" && return
  edit "$1" "the Service import" 's/^(import org\.springframework\.stereotype\.Service;\n)/$1import org.springframework.transaction.annotation.Transactional;\n/m'
}

SERVICE=$SLICE/application/service/VitalSignService.java
[ -f "$SERVICE" ] || missing "VitalSignService" "$SERVICE (no such file)"
if grep -q '^import reactor\.core\.publisher\.Mono;' "$SERVICE"; then STACK=reactive; REPO=R2dbc; else STACK=servlet; REPO=Jdbc; fi
grep -q 'VitalSignChangePort' "$SERVICE" || missing "VitalSignChangePort (--tenancy runs after --messaging)" "$SERVICE"

# --- the entities and the slice's SQL name no schema -------------------------------------------------------------
F=$SLICE/adapter/out/persistence/entity/VitalSignEntity.java
edit "$F" "the @Table schema" 's/\@Table\(schema = "meds", name = "vital_sign"\)/\@Table(name = "vital_sign")/'
edit "$F" "the row's Javadoc" 's/ \* The meds\.vital_sign row \(GUIDE §9\)\./ * The vital_sign row, in the tenant'"'"'s schema (GUIDE §9, P51)./'
F=$SLICE/adapter/out/persistence/entity/VitalSignViewEntity.java
edit "$F" "the @Table schema" 's/\@Table\(schema = "meds", name = "vital_sign_view"\)/\@Table(name = "vital_sign_view")/'
edit "$F" "the row's Javadoc" 's/ \* The meds\.vital_sign_view row / * The vital_sign_view row, in the tenant'"'"'s schema, /'
F=$SLICE/adapter/out/persistence/repository/VitalSignView${REPO}Repository.java
edit "$F" "the view query" 's/FROM meds\.vital_sign_view/FROM vital_sign_view/'
F=$SLICE/adapter/out/persistence/repository/VitalSignView${REPO}RepositoryImpl.java
edit "$F" "the TABLE constant" 's/TABLE = "meds\.vital_sign_view";/TABLE = "vital_sign_view";/'
edit "$F" "the class Javadoc's table" 's/ \* meds\.vital_sign_view, / * vital_sign_view, /'
if [ "$STACK" = reactive ]; then
  edit "$SLICE/adapter/out/persistence/repository/VitalSignR2dbcRepository.java" "the slice query" 's/FROM meds\.vital_sign\b/FROM vital_sign/'
fi
edit "$OWNER/adapter/out/persistence/PatientPersistenceAdapter.java" "the owner query" 's/FROM meds\.patient /FROM patient /'

# --- every public method of an application service is @Transactional (R12) -------------------------------------
transactional "$SERVICE" listOwn '@Transactional(readOnly = true)'
transactional "$SERVICE" getOwn '@Transactional(readOnly = true)'
F=$SLICE/application/service/ApplyVitalSignChangeService.java
needs_transactional_import "$F"
transactional "$F" apply '@Transactional'
transactional "$F" removeTombstoned '@Transactional'
F=$OWNER/application/service/PatientService.java
needs_transactional_import "$F"
transactional "$F" findByIdentity '@Transactional(readOnly = true)'
F=$SLICE/application/service/RoundedReadingService.java
needs_transactional_import "$F"
transactional "$F" round '@Transactional(readOnly = true)'

# --- the changesets go to the tenant changelog ------------------------------------------------------------------
[ ! -e "$CHANGELOG/db.changelog-master.yaml" ] || missing "no master changelog (the layer's REMOVES)" "$CHANGELOG"
TENANT=$CHANGELOG/tenant/db.changelog-tenant.yaml
INCLUDES=""
for table in patient vital-sign vital-sign-view; do
  SQL=create-$table-table.sql
  [ -f "$CHANGELOG/$SQL" ] || missing "$SQL" "$CHANGELOG (no such file)"
  mv "$CHANGELOG/$SQL" "$CHANGELOG/tenant/$SQL"
  edit "$CHANGELOG/tenant/$SQL" "the meds. prefix" 's/\bmeds\.(?=patient|vital_sign)//g'
  INCLUDES="$INCLUDES  - include:
      file: db/changelog/tenant/$SQL
"
done
grep -qx 'databaseChangeLog: \[\]' "$TENANT" || missing "the empty databaseChangeLog" "$TENANT"
I=$INCLUDES perl -0777 -pi -e 's/^databaseChangeLog: \[\]\n/databaseChangeLog:\n$ENV{I}/m' "$TENANT" \
  || missing "the empty databaseChangeLog" "$TENANT"

# --- the slice's integration tests -------------------------------------------------------------------------------
# Their rows are seeded and read through testData, the tests' own connection, which works in alpha's schema
# (TestTenancy.testDataSettings): the app login reaches a tenant's tables only inside that tenant's transaction. The
# kit's tables are platform's. A test that calls the port or the repository directly calls it through
# inDefaultTenant, so each call runs in alpha's tenant transaction, as a request's would.
if [ "$STACK" = reactive ]; then CLIENT=databaseClient; else CLIENT=jdbcClient; fi
for name in VitalSignApiIntegrationTest VitalSignPersistenceIntegrationTest VitalSignAuditingIntegrationTest \
    VitalSignOutboxIntegrationTest VitalSignChangeListenerIntegrationTest VitalSignAuditTrailIntegrationTest; do
  F=$IT/vitalsign/$name.java
  [ "$name" = VitalSignAuditTrailIntegrationTest ] && [ ! -f "$F" ] && continue   # only with --audit
  edit "$F" "the test's $CLIENT" "s/\\b$CLIENT\\b/testData/g"
  perl -0777 -pi -e 's/\bmeds\.(outbox_event|idempotency_key)\b/platform.$1/g; s/\bmeds\.(?=patient\b|vital_sign)//g' "$F"
  ! grep -qE '\bmeds\.(patient|vital_sign|outbox_event|idempotency_key)' "$F" || missing "no meds. table left" "$F"
done
for name in VitalSignPersistenceIntegrationTest VitalSignAuditingIntegrationTest; do
  F=$IT/vitalsign/$name.java
  CALLS="        repository = inDefaultTenant(repository, VitalSign${REPO}Repository.class);"
  if [ "$name" = VitalSignPersistenceIntegrationTest ]; then
    CALLS="        port = inDefaultTenant(port, VitalSignPersistencePort.class);
$CALLS"
  fi
  edit "$F" "the repository field" 's/^(    private VitalSign'"$REPO"'Repository repository;\n)/$1\n    \/** Each call runs in the default tenant'"'"'s transaction, as a request'"'"'s would (P51). *\/\n    \@BeforeEach\n    void inTheDefaultTenant() {\n__CALLS__\n    }\n/m'
  C=$CALLS perl -0777 -pi -e 's/__CALLS__/$ENV{C}/' "$F"
done
# A consumer reaches a tenant's schema only in the record's tenant, and the records carry none yet.
F=$IT/vitalsign/VitalSignChangeListenerIntegrationTest.java
edit "$F" "the Test import" 's/^(import org\.junit\.jupiter\.api\.Test;\n)/$1import org.junit.jupiter.api.condition.DisabledIf;\n/m'
edit "$F" "the class's @Import" 's/^(\@Import\(VitalSignChangeListenerIntegrationTest\.TopicsFirst\.class\)\n)/$1\@DisabledIf(value = "com.elioo.sample.integration.TestTenancy#servesTenants",\n        disabledReason = "Under tenancy a consumer works in the record'"'"'s tenant, which no record names yet (P51)")\n/m'
