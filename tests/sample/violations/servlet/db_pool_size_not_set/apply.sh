# Violation: the database pool left at HikariCP's default (GUIDE §9 pool rule).
set -e
P=services/meds/src/main/resources/application.properties
grep -q '^spring\.datasource\.hikari\.maximum-pool-size=' "$P"
perl -ni -e 'print unless /^spring\.datasource\.hikari\.maximum-pool-size=/' "$P"
! grep -q '^spring\.datasource\.hikari\.maximum-pool-size=' "$P"
