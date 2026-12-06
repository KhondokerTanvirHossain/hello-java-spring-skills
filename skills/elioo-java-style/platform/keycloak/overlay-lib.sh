# shellcheck shell=bash
# Shared loader for the Keycloak overlay (apply-overlay.sh) and its conformance check
# (conformance.sh). Sourced, never run.
#
# The sourcing script sets PROG (overlay | conformance) first; die prints "FAIL $PROG: ...".
#
#   load_overlay_env FILE   reads FILE (KEY=value lines, # comments, blank lines); never sources it
#   refuse_prod WHAT        exit 2 unless the test client or token level may run (see below)
#   require_vars VAR...     exit 2 naming the first empty one
#   split_list STRING       one trimmed, non-empty item per line of a comma list
#   lower STRING            the string in lower case
#   audit_console_check     sets AUDIT_CONSOLE (1 when both audit console keys are set, else 0);
#                           exit 2 naming both keys when only one is set
#   test_user_defaults      sets TEST_USERNAME, TEST_ROLE and TEST_CLIENT_ID for the test client
#   die CODE MESSAGE        "FAIL $PROG: MESSAGE" on stdout, exit CODE
#
# Bash 3.2 compatible.

# The keys an overlay.env may hold. Secrets and admin credentials are never among them.
OVERLAY_KEYS="KC_URL KC_REALM KC_ADMIN_REALM SYSTEM_AUDIENCE ROLES GATEWAY_CLIENT_ID GATEWAY_BASE_URL MOBILE_CLIENT_ID MOBILE_REDIRECT_URIS ENVIRONMENT TEST_USERNAME TEST_ROLE TEST_USER_ATTRIBUTES AUDIT_CONSOLE_CLIENT_ID AUDIT_CONSOLE_BASE_URL"

die() {
  local code=$1
  shift
  printf 'FAIL %s: %s\n' "${PROG:-overlay}" "$*"
  exit "$code"
}

# trim_var NAME: strips leading and trailing white space from the variable NAME, in place.
trim_var() {
  local v=${!1}
  v=${v#"${v%%[![:space:]]*}"}
  v=${v%"${v##*[![:space:]]}"}
  printf -v "$1" '%s' "$v"
}

lower() {
  printf '%s\n' "$1" | tr '[:upper:]' '[:lower:]'
}

split_list() {
  local rest=$1, item
  while [ -n "$rest" ]; do
    item=${rest%%,*}
    rest=${rest#*,}
    trim_var item
    [ -n "$item" ] && printf '%s\n' "$item"
  done
  return 0
}

audit_console_check() {
  AUDIT_CONSOLE=0
  if [ -n "${AUDIT_CONSOLE_CLIENT_ID:-}" ] && [ -n "${AUDIT_CONSOLE_BASE_URL:-}" ]; then
    AUDIT_CONSOLE=1
  elif [ -n "${AUDIT_CONSOLE_CLIENT_ID:-}" ] || [ -n "${AUDIT_CONSOLE_BASE_URL:-}" ]; then
    die 2 "AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL go together: set both or neither"
  fi
}

require_vars() {
  local v
  for v in "$@"; do
    [ -n "${!v:-}" ] || die 2 "$v is not set"
  done
}

# ENVIRONMENT as the environment set it, before any file; the file's value, once loaded.
ENVIRONMENT_FROM_ENV=${ENVIRONMENT:-}
ENVIRONMENT_FROM_FILE=""
ENVIRONMENT_FILE=""

# load_overlay_env FILE: sets each allowed key that the environment leaves empty; a non-empty
# environment value wins over the file, and a value that differs prints
# "note: KEY from the environment overrides FILE" (never the value). A refused key exits 2 naming
# the key, never its value. Then KC_ADMIN_REALM defaults to KC_REALM, and ROLES and TEST_ROLE are
# lower-cased.
load_overlay_env() {
  local file=$1 line key value n=0 seen=" "
  ENVIRONMENT_FILE=$file
  if [ ! -f "$file" ] || [ ! -r "$file" ]; then die 2 "$file: no such readable file"; fi
  while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    line=${line%$'\r'}
    trim_var line
    case $line in '' | '#'*) continue ;; esac
    case $line in
      *=*) ;;
      *) die 2 "$file: line $n is not KEY=value" ;;
    esac
    key=${line%%=*}
    value=${line#*=}
    trim_var key
    trim_var value
    case $key in
      '' | [0-9]* | *[!A-Za-z0-9_]*) die 2 "$file: line $n: the key is not a valid name" ;;
    esac
    case $(printf '%s' "$key" | tr '[:lower:]' '[:upper:]') in
      KC_ADMIN_USER | *PASSWORD* | *SECRET*)
        die 2 "$file: key $key is refused: admin credentials and secrets come from the environment, never from a file" ;;
    esac
    case " $OVERLAY_KEYS " in
      *" $key "*) ;;
      *) die 2 "$file: key $key is not an overlay key (allowed: $OVERLAY_KEYS)" ;;
    esac
    case $seen in
      *" $key "*) die 2 "$file: key $key is set twice" ;;
    esac
    seen="$seen$key "
    case $value in
      \"*\") value=${value#\"}; value=${value%\"} ;;
      \'*\') value=${value#\'}; value=${value%\'} ;;
    esac
    [ "$key" != ENVIRONMENT ] || ENVIRONMENT_FROM_FILE=$value
    if [ -z "${!key:-}" ]; then
      printf -v "$key" '%s' "$value"
    elif [ "${!key}" != "$value" ]; then
      printf 'note: %s from the environment overrides %s\n' "$key" "$file"
    fi
  done < "$file"
  KC_ADMIN_REALM=${KC_ADMIN_REALM:-${KC_REALM:-}}
  ROLES=$(lower "${ROLES:-}")
  TEST_ROLE=$(lower "${TEST_ROLE:-}")
}

# refuse_prod WHAT: the test client and the token level make a test user sign in, so they never run
# in prod. Exit 2 before any call when the file's or the environment's ENVIRONMENT is prod (an
# exported ENVIRONMENT=dev does not lift a file's prod), or when both are set and differ.
refuse_prod() {
  local from_env from_file
  from_env=$(lower "$ENVIRONMENT_FROM_ENV")
  from_file=$(lower "$ENVIRONMENT_FROM_FILE")
  trim_var from_env
  trim_var from_file
  if [ "$from_env" = prod ] || [ "$from_file" = prod ]; then
    die 2 "$1 is refused when ENVIRONMENT=prod"
  fi
  if [ -n "$ENVIRONMENT_FROM_ENV" ] && [ -n "$ENVIRONMENT_FROM_FILE" ] \
    && [ "$ENVIRONMENT_FROM_ENV" != "$ENVIRONMENT_FROM_FILE" ]; then
    die 2 "$1 is refused: ENVIRONMENT is '$ENVIRONMENT_FROM_ENV' in the environment but '$ENVIRONMENT_FROM_FILE' in $ENVIRONMENT_FILE; make them agree, or unset one"
  fi
}

# test_user_defaults: the test user and client, the same for the overlay and the conformance check.
# Keycloak keeps usernames in lower case. The test role defaults to the first of ROLES.
test_user_defaults() {
  TEST_USERNAME=$(lower "${TEST_USERNAME:-conformance-user}")
  TEST_ROLE=$(lower "${TEST_ROLE:-$(split_list "${ROLES:-}" | head -n 1)}")
  # shellcheck disable=SC2034 # used by the sourcing scripts
  TEST_CLIENT_ID=$SYSTEM_AUDIENCE-conformance
}
