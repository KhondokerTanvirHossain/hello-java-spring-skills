# Violation: the HTTP-client pool left at Reactor Netty's default (GUIDE §9 pool rule).
set -e
P=services/meds/src/main/resources/application.properties
grep -q '^elioo\.http-client\.max-connections=' "$P"
perl -ni -e 'print unless /^elioo\.http-client\.max-connections=/' "$P"
! grep -q '^elioo\.http-client\.max-connections=' "$P"
