# Violation (P51, R4): the integration tests' profile file declares tenant routes and a platform route for
# the public segment; without them /api/** makes the public routes tenant routes, and no platform route exists.
set -e
P=services/meds/src/integrationTest/resources/application-integration.properties
grep -q '^elioo\.tenancy\.platform-routes=' "$P"
perl -ni -e 'print unless /^elioo\.tenancy\.(tenant|platform)-routes=/' "$P"
! grep -qE '^elioo\.tenancy\.(tenant|platform)-routes=' "$P"
