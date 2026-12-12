# Turns the rendered published slice into an audited one (templates/README.md "Audit", GUIDE §17,
# accepted: P46): the edits a slice makes to its own files when it starts recording an audit trail.
# Run by scripts/build-sample.sh --audit in build/sample, after the placeholders are filled and after
# tests/sample/messaging/apply.sh (audit rides the outbox, so --audit implies --messaging).
#
#   VitalSignService     create calls VitalSignAuditPort.changed(null, view, CREATED) after the persistence
#                        write; getOwn is @Transactional and calls viewed(view, "VIEW_RECORD") once the
#                        record was found
#   the service test     mocks the port, spies the view mapper (@Spy, the real mapper), and gains the four
#                        audit tests
#   the outbox test      reads only its own topic: the audit events share the outbox table
#   the integration base runs with elioo.messaging.enabled=true and the relay off: audit refuses to
#                        start without messaging
#   messaging.properties  elioo.audit.enabled=true (the service's copy of the kit file; see the end)
#
# Every edit is anchored on the text it changes: a missing anchor exits 1 and names it.
set -u

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
MAIN=services/meds/src/main/java/com/elioo/sample
SLICE=$MAIN/vitalsign
TESTS=services/meds/src/test/java/com/elioo/sample/vitalsign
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

SERVICE=$SLICE/application/service/VitalSignService.java
SERVICE_TEST=$TESTS/application/service/VitalSignServiceTest.java
[ -f "$SERVICE" ] || missing "VitalSignService" "$SERVICE (no such file)"
if grep -q '^import reactor\.core\.publisher\.Mono;' "$SERVICE"; then STACK=reactive; else STACK=servlet; fi
grep -q 'VitalSignChangePort' "$SERVICE" || missing "VitalSignChangePort (--audit runs after --messaging)" "$SERVICE"

# --- the service ---------------------------------------------------------------------------------
F=$SERVICE
edit "$F" "the Claim import" 's/^(import com\.elioo\.sample\.core\.idempotency\.Claim;\n)/import com.elioo.sample.core.audit.AuditAction;\n$1/m'
edit "$F" "the VitalSignResponseMapper import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.mapper\.VitalSignResponseMapper;\n)/import com.elioo.sample.vitalsign.application.mapper.VitalSignAuditViewMapper;\n$1/m'
edit "$F" "the VitalSignChangePort import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.port\.out\.VitalSignChangePort;\n)/import com.elioo.sample.vitalsign.application.port.out.VitalSignAuditPort;\n$1/m'
edit "$F" "the change port field" 's/^(    private final VitalSignChangePort vitalSignChangePort;\n)/$1    private final VitalSignAuditPort vitalSignAuditPort;\n    private final VitalSignAuditViewMapper auditViewMapper;\n/m'
edit "$F" "the logging paragraph of the class Javadoc" 's/^( \* <p>Logs follow GUIDE §7)/ * <p>The audit trail (GUIDE §17, accepted: P46): a created record is audited as {\@code CREATED} after the\n * write, and {\@code getOwn}, a sensitive read, once the record was found, both through\n * {\@link VitalSignAuditPort} in the same transaction, so the trail and the change commit together.\n *\n$1/m'
if [ "$STACK" = reactive ]; then
  edit "$F" "the CREATED change publication" 's/^(                            \.flatMap\(created -> vitalSignChangePort\.changed\(created, ChangeType\.CREATED\)\.thenReturn\(created\)\)\n)/$1                            .flatMap(created -> vitalSignAuditPort\n                                    .changed(null, auditViewMapper.toView(created), AuditAction.CREATED)\n                                    .thenReturn(created))\n/m'
  edit "$F" "getOwn's \@Override" 's/(    \@Override\n)(    public Mono<VitalSignResponseDto> getOwn\()/$1    \@Transactional\n$2/'
  edit "$F" "getOwn's not-found branch and mapping" 's/^(                        \}\)\)\)\n)(                \.map\(responseMapper::toDto\)\n                \.doOnSuccess\(found -> log\.debug\("Read vitalSign: )/$1                \/\/ a sensitive read; drop this call and \@Transactional when the read is not sensitive\n                .flatMap(found -> vitalSignAuditPort.viewed(auditViewMapper.toView(found), "VIEW_RECORD").thenReturn(found))\n$2/m'
else
  edit "$F" "the CREATED change publication" 's/^(            vitalSignChangePort\.changed\(created, ChangeType\.CREATED\);\n)/$1            vitalSignAuditPort.changed(null, auditViewMapper.toView(created), AuditAction.CREATED);\n/m'
  edit "$F" "getOwn's \@Override" 's/(    \@Override\n)(    public VitalSignResponseDto getOwn\()/$1    \@Transactional\n$2/'
  edit "$F" "getOwn's read and mapping" 's/            VitalSignResponseDto found = (vitalSignPersistencePort\.findLiveByIdAndPatientId\(id, patient\.id\(\)\))\n                    \.map\(responseMapper::toDto\)\n(                    \.orElseThrow\(\(\) -> \{\n[^\n]*\n[^\n]*\n                    \}\);\n)(            log\.debug\("Read vitalSign: id=\{\}", found\.)id\(\)\);\n            return found;\n/            VitalSign found = $1\n$2            \/\/ a sensitive read; drop this call and \@Transactional when the read is not sensitive\n            vitalSignAuditPort.viewed(auditViewMapper.toView(found), "VIEW_RECORD");\n${3}getId());\n            return responseMapper.toDto(found);\n/'
fi

# --- the service test: the port is mocked, and the four audit tests are added ----------------------
F=$SERVICE_TEST
edit "$F" "the isNull-less static imports" 's/^(import static org\.mockito\.ArgumentMatchers\.eq;\n)/$1import static org.mockito.ArgumentMatchers.isNull;\n/m'
edit "$F" "the Mockito.verify static import" 's/^(import static org\.mockito\.Mockito\.verify;\n)/$1import static org.mockito.Mockito.verifyNoInteractions;\n/m'
edit "$F" "the AuditAction import" 's/^(import com\.elioo\.sample\.core\.idempotency\.Claim;\n)/import com.elioo.sample.core.audit.AuditAction;\n$1/m'
edit "$F" "the VitalSignResponseMapper import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.mapper\.VitalSignResponseMapper;\n)/import com.elioo.sample.vitalsign.application.mapper.VitalSignAuditViewMapper;\n$1/m'
edit "$F" "the VitalSignChangePort import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.port\.out\.VitalSignChangePort;\n)/import com.elioo.sample.vitalsign.application.port.out.VitalSignAuditPort;\n$1/m'
edit "$F" "the VitalSignPersistencePort import" 's/^(import com\.elioo\.sample\.vitalsign\.application\.port\.out\.VitalSignPersistencePort;\n)/$1import com.elioo.sample.vitalsign.application.port.out.dto.VitalSignAuditView;\n/m'
edit "$F" "the change port mock" 's/^(    \@Mock\n    private VitalSignChangePort vitalSignChangePort;\n)/$1    \@Mock\n    private VitalSignAuditPort vitalSignAuditPort;\n    \@Spy\n    private VitalSignAuditViewMapper auditViewMapper = Mappers.getMapper(VitalSignAuditViewMapper.class);\n/m'
if [ "$STACK" = reactive ]; then
  edit "$F" "the Mockito.inOrder static import" 's/^(import static org\.mockito\.Mockito\.inOrder;\n)/$1import static org.mockito.Mockito.lenient;\n/m'
  edit "$F" "the DisplayName import" 's/^(import org\.junit\.jupiter\.api\.DisplayName;\n)/import org.junit.jupiter.api.BeforeEach;\n$1/m'
  edit "$F" "the service under test" 's/^(    \@InjectMocks\n    private VitalSignService service;\n)/$1\n    \/** A mocked reactive port answers nothing by itself: the audit calls complete, as the real adapter does. *\/\n    \@BeforeEach\n    void auditPortAccepts() {\n        lenient().when(vitalSignAuditPort.changed(any(), any(), any())).thenReturn(Mono.empty());\n        lenient().when(vitalSignAuditPort.viewed(any(), anyString())).thenReturn(Mono.empty());\n    }\n/m'
fi
SNIPPET=$HERE/$STACK-service-test.snippet
[ -f "$SNIPPET" ] || missing "$STACK-service-test.snippet" "$HERE"
SNIPPET_FILE=$SNIPPET perl -0777 -pi -e 'BEGIN { open(my $s, "<", $ENV{SNIPPET_FILE}) or die "no snippet"; local $/; $snip = <$s>; } $ok = s/\n\}\s*\z/\n$snip}\n/; END { exit($ok ? 0 : 1) }' "$F" \
  || missing "the end of the test class" "$F"

# --- the outbox test reads its own topic: the audit events share the table -------------------------
F=$IT/vitalsign/VitalSignOutboxIntegrationTest.java
edit "$F" "the outbox query" 's/(FROM meds\.outbox_event) ORDER BY seq/$1 WHERE topic = '"'"'meds.vitalsign.v1'"'"' ORDER BY seq/'

# --- audit refuses to start without messaging: every integration context runs with it on -------------
F=$IT/AbstractIntegrationTest.java
edit "$F" "the base's TestPropertySource" 's/^(    "management\.otlp\.metrics\.export\.enabled=false")\n\}\)/$1,\n    "elioo.messaging.enabled=true",\n    "elioo.messaging.relay.enabled=false"\n})/m'

# --- the kit's one test of a service with messaging off cannot run in an audited service -------------
F=$IT/messaging/RepublishIntegrationTest.java
edit "$F" "the Disabled import" 's/^(import org\.junit\.jupiter\.api\.DisplayName;\n)/import org.junit.jupiter.api.Disabled;\n$1/m'
edit "$F" "the messaging-off nested test" 's/^(    \@DisplayName\("with elioo\.messaging\.enabled off"\)\n)/    \@Disabled("an audited service refuses to start with messaging off (P46)")\n$1/m'

# --- the switch ----------------------------------------------------------------------------------------
# In messaging.properties, the service's own copy: that file is imported by application.properties and an
# imported file outranks the one that imports it, so a line appended to application.properties would be ignored.
edit services/meds/src/main/resources/messaging.properties "elioo.audit.enabled=false" 's/^elioo\.audit\.enabled=false$/elioo.audit.enabled=true/m'

echo "apply.sh: the $STACK slice records its audit trail"
