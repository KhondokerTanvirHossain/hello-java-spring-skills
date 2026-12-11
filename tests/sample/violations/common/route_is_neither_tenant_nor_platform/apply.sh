# Violation (P51, R4): the tenant routes name only the doctor routes, and the slice's routes sit under
# patient: they are neither tenant routes nor platform routes. Set in the integration tests' profile file,
# because the layer's tenancy.properties (imported) outranks application.properties.
set -e
P=services/meds/src/integrationTest/resources/application-integration.properties
grep -q '^elioo\.tenancy\.tenant-routes=' "$P"
perl -pi -e 's|^elioo\.tenancy\.tenant-routes=.*|elioo.tenancy.tenant-routes=/api/v1/meds/doctor/**|' "$P"
grep -qxF 'elioo.tenancy.tenant-routes=/api/v1/meds/doctor/**' "$P"
