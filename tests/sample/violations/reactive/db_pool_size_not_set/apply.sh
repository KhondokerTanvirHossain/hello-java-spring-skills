# Violation: the database pool left at r2dbc-pool's default (GUIDE §9 pool rule).
set -e
P=services/meds/src/main/resources/application.properties
grep -q '^spring\.r2dbc\.pool\.max-size=' "$P"
perl -ni -e 'print unless /^spring\.r2dbc\.pool\.max-size=/' "$P"
! grep -q '^spring\.r2dbc\.pool\.max-size=' "$P"
