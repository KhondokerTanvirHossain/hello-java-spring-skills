#!/usr/bin/env python3
"""Holds the demos' copies of kit files to the kit (R3-N-51).

Usage (from anywhere):
  python3 scripts/sync-demo-copies.py --check   report every drift and exit 1 if there is one (check-skill.sh runs this)
  python3 scripts/sync-demo-copies.py           write mode: re-render every drifted or missing copy from the kit, then
                                                report what it cannot write (a "superset" file that lost kit lines, a
                                                stale allowlist entry) and exit 1 if anything is left

Write mode only ever writes a rendered kit file over its demo copy, or creates a missing one; running it twice changes
nothing the second time. It never deletes a demo file.

The mapping, per demo (demo/ is the reactive stack, demo-servlet/ the servlet stack) and per service under services/:
  - kit/<common|stack>/<layer/>src/<set>/<rest> is copied to services/<svc>/src/<set>/<rest>, with the placeholders filled
    (below). <layer/> is empty for the base kit, or messaging/, tenancy/, analytics/ (and analytics/tenancy/ when the
    service has tenancy too) for a layer the service carries (SERVICES).
  - The demos run their integration tests twice: integrationTest without tenancy, tenancyIntegrationTest with it. A kit
    src/integrationTest file may sit in either suite (or both): in tenancyIntegrationTest it is held to the tenancy
    layer's version when there is one (the files tenancy/REPLACES names), in integrationTest to the base kit's. A missing
    file of the tenancy layer goes to tenancyIntegrationTest when the service has that suite.
  - The files outside src/ (ROOT_FILES): the build's shared files under gradle/ and config/, the CI workflow, the
    Dockerfile, the compose file, the root build, and each service's build.gradle (from the stack's service.build.gradle).
  - Placeholders: {{root}} com.elioo.<svc>, {{rootPath}} com/elioo/<svc>, {{service}} and {{schema}} <svc>,
    {{Application}}, {{role}} and the default {{date}} from SERVICES. A changeset's {{date}} is the one its demo copy
    already carries (the day the service took that changeset), so an applied changeset keeps its id.
  - Identity-only tenancy (SERVICES isolation "rls", R20): the tenancy layer's REPLACES files are not expected, and its
    .properties files are rendered as scripts/build-sample.sh renders them for rls (every "# --- isolation=schema only"
    block dropped, the isolation default set to rls).

ALLOWLIST below names every demo file that differs from the kit on purpose, each with its reason. Modes:
  own       the demo's file is the service's own from the first copy on (the kit seeds it, the service writes it); it is
            not compared.
  superset  the service adds to the kit's file: every line of the rendered kit file must appear in the demo's copy, in
            the same order. Write mode cannot merge these: it reports them, and a person moves the kit's new lines in.
  keys      a .properties file whose comments and values are the service's: every key the rendered kit file sets
            must be set in the demo's copy too. Write mode reports a lost key; a person adds it.
  absent    the demo has no copy of this kit file, on purpose; a missing file not listed here is drift (write mode
            creates it).
An entry that matches nothing is stale and fails the check, so the list cannot outlive the differences it explains.

Both modes also report a kit "FILL:" placeholder left anywhere in a service's sources (R3-N-57), and a demo CI
workflow whose image job misses a service or does not lower-case the image name (AG-N-15, R3-N-9); a person fixes
those.
"""
import argparse
import fnmatch
import os
import re
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
KIT = "skills/elioo-java-style/kit"
DEMOS = {"demo": "reactive", "demo-servlet": "servlet"}

# The layers each demo service carries (kit/README.md "What goes where"), its placeholder values and its tenancy mode.
SERVICES = {
    "appointment": {"Application": "AppointmentApplication", "role": "patient,doctor", "date": "2026-11-30",
                    "layers": ["messaging", "tenancy", "analytics"], "isolation": "schema"},
    "reporting": {"Application": "ReportingApplication", "role": "admin", "date": "2026-12-05",
                  "layers": ["messaging", "tenancy"], "isolation": "schema"},
    "analytics": {"Application": "AnalyticsApplication", "role": "analytics-viewer,analytics-admin",
                  "date": "2026-11-21", "layers": ["messaging", "tenancy"], "isolation": "rls"},
}

# Kit files outside src/: (kit path under kit/, demo path under the demo; {svc} = every service). Rendered for
# appointment, the demos' first service, when a placeholder is involved (only the "own" ones carry one).
ROOT_FILES = [
    ("common/gradle/libs.versions.toml", "gradle/libs.versions.toml"),
    ("common/gradle/spotless.gradle", "gradle/spotless.gradle"),
    ("common/gradle/wrapper/gradle-wrapper.properties", "gradle/wrapper/gradle-wrapper.properties"),
    ("common/gradle/build.gradle", "build.gradle"),
    ("common/gradle/settings.gradle", "settings.gradle"),
    ("common/config/checkstyle/domain-checkstyle.xml", "config/checkstyle/domain-checkstyle.xml"),
    ("common/config/otel/collector.yaml", "config/otel/collector.yaml"),
    ("common/.github/workflows/ci-cd.yml", ".github/workflows/ci-cd.yml"),
    ("common/Dockerfile", "Dockerfile"),
    ("common/messaging/gradle/messaging.gradle", "gradle/messaging.gradle"),
    ("common/tenancy/gradle/tenancy.gradle", "gradle/tenancy.gradle"),
    ("common/analytics/gradle/analytics.gradle", "gradle/analytics.gradle"),
    ("{stack}/gradle/integration-test-suite.gradle", "gradle/integration-test-suite.gradle"),
    ("{stack}/config/checkstyle/checkstyle.xml", "config/checkstyle/checkstyle.xml"),
    ("{stack}/docker-compose.yml", "docker-compose.yml"),
    ("{stack}/gradle/service.build.gradle", "services/{svc}/build.gradle"),
]

# Base-kit integration tests that need the tenancy layer on (a tenant token, tenancy switched on): in a demo service
# with a tenancyIntegrationTest suite a missing one goes there, as appointment's already sit, not to integrationTest.
# The idempotency probes go with them: the tenancy layer's idempotency tests use them, and integrationTest cannot see
# the tenancy suite's classes.
TENANCY_SUITE_FILES = {
    "integrationTest/java/{{rootPath}}/integration/security/CallerTenantIntegrationTest.java",
    "integrationTest/java/{{rootPath}}/integration/security/SubjectRefIntegrationTest.java",
    "integrationTest/java/{{rootPath}}/integration/security/StrictModeIntegrationTest.java",
    "integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeRoute.java",
    "integrationTest/java/{{rootPath}}/integration/idempotency/IdempotencyProbeService.java",
}

IT = "src/*ntegrationTest/java/com/elioo/*/integration"   # either integration suite, any service

# (glob over the repository path, mode, reason). Globs use fnmatch: * also crosses "/". An "absent" entry is matched
# only against a kit file the demo has no copy of, the other modes only against a copy that exists.
ALLOWLIST = [
    # --- the analytics service kind (P52): the kit's tests as scripts/build-sample.sh --analytics-service runs them --
    ("demo*/services/analytics/src/integrationTest/java/com/elioo/analytics/integration/AbstractIntegrationTest.java",
     "own",
     "build-sample.sh --analytics-service's edits: the Postgres init script of the analytics logins, the service as"
     " app_analytics and Liquibase as migrator_analytics, the refresh every 24 h so no test races it"),
    ("demo*/services/analytics/src/integrationTest/java/com/elioo/analytics/integration/TestTenancy.java", "own",
     "build-sample.sh --analytics-service's edit: identity-only tenancy applies the changelog as migrator_analytics"),
    ("demo*/services/analytics/" + IT + "/*", "absent",
     "the analytics service keeps the kit's tests of its HTTP surface, security, flags, telemetry and identity-only"
     " tenancy; the kit's layer probes (base, idempotency, messaging, audit, migrate, schema-per-tenant tenancy) need"
     " the analytics logins patched in and are proven on the rendered analytics service by build-sample.sh"
     " --analytics-service; AnalyticsSchemaIntegrationTest proves its own changelog"),
    # --- the service's own files, seeded by the kit -------------------------------------------------------------
    ("demo*/services/*/src/main/resources/application.properties", "superset",
     "the kit's settings in the kit's order, then the service's own: its schema, its layers' imports and switches"),
    ("demo*/services/*/src/main/resources/application-local.properties", "keys",
     "an IDE run checks a token as the demo's containers do: Keycloak behind the gateway (README, 'Run one service in"
     " the IDE'), not the kit's mock issuer, on a port of its own beside the compose stack"),
    ("demo*/services/*/src/main/resources/messaging.properties", "keys",
     "the service's own copy (GUIDE §16, §17): appointment audits (elioo.audit.enabled=true); reporting only"
     " consumes, so its relay is off; an imported file outranks application.properties, so these live here"),
    ("demo*/services/*/src/main/java/com/elioo/*/core/validation/ErrorCode.java", "superset",
     "the service's domain codes, one block per slice, where the kit says 'Domain codes go here'"),
    ("demo*/services/*/src/main/resources/db/changelog/db.changelog-master.yaml", "superset",
     "the service's changelog: each slice appends its includes (GUIDE §10)"),
    ("demo*/services/*/src/main/resources/db/changelog/platform/db.changelog-platform.yaml", "superset",
     "appointment appends the CDC heartbeat changesets of the analytics layer (P52), as kit/README.md says"),
    ("demo*/services/*/src/main/resources/db/changelog/tenant/db.changelog-tenant.yaml", "own",
     "the service's tenant changelog: the kit seeds an empty list, the slices fill it (GUIDE §18)"),
    ("demo-servlet/services/appointment/src/main/resources/db/changelog/create-schema.sql", "own",
     "the service's schema comment, filled in place of the kit's FILL before the changeset was first applied"),
    ("demo*/services/reporting/src/main/resources/db/changelog/create-schema.sql", "own",
     "the service's schema comment, filled in place of the kit's FILL before the changeset was first applied"),
    ("demo*/services/*/" + IT + "/LiquibaseMigrationTest.java", "own",
     "the kit's FILL line replaced by the service's own tables (R3-N-57)"),
    ("demo*/services/*/" + IT + "/AbstractIntegrationTest.java", "superset",
     "appointment runs every context with messaging on (it audits, and audit needs messaging), in a second"
     " @TestPropertySource; analytics' is own (below)"),
    ("demo*/services/*/src/integrationTest/java/com/elioo/*/integration/TestTenancy.java", "own",
     "integrationTest runs the demo without tenancy, whatever tenancy.properties says: its seam is inert"
     " (identityOnly() is false); the tenancyIntegrationTest suite holds the tenancy layer's TestTenancy"),
    ("demo*/services/*/src/integrationTest/java/com/elioo/*/integration/migrate/MigrateDeployIntegrationTest.java",
     "own",
     "the kit's export refusal test (no tenancy layer, exit 2) is left out: the demo carries the tenancy layer, whose"
     " ExportRunner answers an export run instead; the tenancy suite's TenantExportIntegrationTest covers export"),
    # --- kit tests the slice services do not carry ---------------------------------------------------------------
    ("demo*/services/*/" + IT + "/messaging/*", "absent",
     "the kit's messaging probes (a probe topic, outbox and listener of their own) are proven by build-sample.sh"
     " --messaging; the demo proves the layer on its real topic (appointment's outbox and reporting's listener"
     " tests), and reporting has no outbox at all"),
    ("demo*/services/*/" + IT + "/audit/*", "absent",
     "the kit's audit probe is proven by build-sample.sh --audit; appointment's audit adapter tests prove the trail"
     " on its real events, and reporting audits nothing (it only consumes)"),
    ("demo*/services/*/" + IT + "/idempotency/IdempotencyIntegrationTest.java", "absent",
     "its probe route and service sit in the tenancy suite, where the tenancy layer's idempotency tests use them, and"
     " integrationTest cannot see that suite; build-sample.sh proves it, and appointment's create tests prove the"
     " header on a real route"),
    # --- reporting only consumes -----------------------------------------------------------------------------
    ("demo*/services/reporting/src/main/resources/db/changelog/create-outbox-event-table.sql", "absent",
     "reporting only consumes (GUIDE §16): no outbox_event table, its relay off (messaging.properties); its master"
     " changelog says so"),
    # --- the demo's root: several services in one build (a service's own build.gradle first: * crosses "/") -----
    ("demo*/services/*/build.gradle", "superset",
     "the service adds its layers' builds (messaging, tenancy, analytics) and its own dependencies"),
    ("demo*/build.gradle", "own", "the demo's root build serves three services, not the kit's one"),
    ("demo*/settings.gradle", "own", "the demo's settings include its three services"),
    ("demo*/Dockerfile", "own",
     "one Dockerfile for every service: --build-arg SERVICE picks it (services/<name>, <name>.jar)"),
    ("demo*/docker-compose.yml", "own", "the demo's whole platform behind the gateway (README), not one service"),
    ("demo*/config/checkstyle/checkstyle.xml", "own",
     "the inline fully-qualified type rule names the three services' root packages, not one"),
    ("demo*/.github/workflows/ci-cd.yml", "own",
     "the image job builds and pushes one image per service (--build-arg SERVICE), not the default service alone"
     " (AG-N-15); the image name is lower-cased as in the kit (R3-N-9)"),
]

SCHEMA_ONLY_START = re.compile(r"^# --- isolation=schema only")
SCHEMA_ONLY_END = "# --- end isolation=schema only"


def read(path):
    with open(os.path.join(REPO, path), "rb") as handle:
        return handle.read()


def git_files(prefix):
    """Every file under prefix, from the work tree (a file write mode just created counts), build output skipped."""
    out = []
    top = os.path.join(REPO, prefix)
    for root, dirs, files in os.walk(top):
        dirs[:] = sorted(d for d in dirs if d not in ("build", ".gradle", "bin", "out"))
        for name in sorted(files):
            if name == ".DS_Store":
                continue
            out.append(os.path.relpath(os.path.join(root, name), REPO))
    return out


def list_lines(path):
    return {line.strip() for line in open(os.path.join(REPO, path), encoding="utf-8")
            if line.strip() and not line.startswith("#")}


def values(svc):
    pkg = svc.replace("-", "")
    conf = SERVICES[svc]
    return {"{{rootPath}}": "com/elioo/" + pkg, "{{root}}": "com.elioo." + pkg, "{{service}}": svc,
            "{{schema}}": svc, "{{Application}}": conf["Application"], "{{role}}": conf["role"]}


def render_path(path, svc):
    for key, value in values(svc).items():
        path = path.replace(key, value)
    return path


def render(body, svc, demo_copy=None, rls=False):
    text = body.decode("utf-8")
    date = SERVICES[svc]["date"]
    if demo_copy is not None and "{{date}}" in text:
        found = re.search(r"--changeset elioo:(\d{4}-\d{2}-\d{2})-", demo_copy.decode("utf-8", "replace"))
        if found:
            date = found.group(1)
    text = text.replace("{{date}}", date)
    for key, value in values(svc).items():
        text = text.replace(key, value)
    if rls:
        text = rls_properties(text)
    return text.encode("utf-8")


def rls_properties(text):
    """What build-sample.sh's lay_tenancy_layer does to a tenancy .properties file for isolation=rls."""
    out, blank, skip = [], [], False
    for line in text.splitlines(keepends=True):
        if SCHEMA_ONLY_START.match(line):
            skip, blank = True, []
        if skip:
            if line.rstrip("\n") == SCHEMA_ONLY_END:
                skip = False
            continue
        if not line.strip():
            blank.append(line)
            continue
        out.extend(blank)
        blank = []
        out.append(line)
    text = "".join(out)
    return text.replace("elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:schema}\n",
                        "elioo.tenancy.isolation=${ELIOO_TENANCY_ISOLATION:rls}\n")


def property_keys(body):
    """The keys a .properties file sets (comments, blank lines and continuation lines aside)."""
    keys, continued = set(), False
    for line in body.decode("utf-8").splitlines():
        stripped = line.strip()
        if continued:
            continued = stripped.endswith("\\")
            continue
        continued = stripped.endswith("\\")
        if not stripped or stripped[0] in "#!":
            continue
        keys.add(re.split(r"\s*[=:]", stripped, maxsplit=1)[0])
    return keys


def is_subsequence(kit_lines, demo_lines):
    """The first kit line (1-based) not found in order in the demo's lines, or 0 when every one is."""
    at = 0
    for number, line in enumerate(kit_lines, start=1):
        try:
            at = demo_lines.index(line, at) + 1
        except ValueError:
            return number
    return 0


class Sync:
    def __init__(self, write):
        self.write = write
        self.problems = []
        self.written = []
        self.used = set()

    def allowed(self, path, exists):
        """The mode of the first entry matching path: an "absent" entry only for a missing copy, the others only for
        one that exists."""
        for index, (pattern, mode, _reason) in enumerate(ALLOWLIST):
            if (mode == "absent") == exists:
                continue
            if fnmatch.fnmatchcase(path, pattern):
                self.used.add(index)
                return mode
        return None

    def compare(self, dest, kit_path, rendered):
        """One kit file against its demo copy (dest exists)."""
        mode = self.allowed(dest, True)
        if mode == "own":
            return
        actual = read(dest)
        if mode == "superset":
            kit_lines = rendered.decode("utf-8").splitlines()
            missing = is_subsequence(kit_lines, actual.decode("utf-8").splitlines())
            if missing:
                self.problems.append(f"SUPERSET {dest}: line {missing} of the rendered kit file is missing or out of "
                                     f"order: {kit_lines[missing - 1].strip()!r} (kit {kit_path}; merge it by hand)")
            return
        if mode == "keys":
            lost = sorted(property_keys(rendered) - property_keys(actual))
            if lost:
                self.problems.append(f"KEYS {dest} does not set {', '.join(lost)} (kit {kit_path}; add them by hand)")
            return
        if actual != rendered:
            self.fix(dest, kit_path, rendered, "DRIFT")

    def missing(self, dest, kit_path, rendered):
        if self.allowed(dest, False) == "absent":
            return
        self.fix(dest, kit_path, rendered, "MISSING")

    def fix(self, dest, kit_path, rendered, what):
        if not self.write:
            self.problems.append(f"{what} {dest} (kit {kit_path})")
            return
        full = os.path.join(REPO, dest)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "wb") as handle:
            handle.write(rendered)
        self.written.append(f"wrote {dest} (kit {kit_path})")

    def service(self, demo, stack, svc):
        conf = SERVICES[svc]
        rls = conf["isolation"] == "rls"
        replaces = list_lines(f"{KIT}/common/tenancy/REPLACES")
        svc_dir = f"{demo}/services/{svc}"
        has_tenancy_suite = os.path.isdir(os.path.join(REPO, svc_dir, "src/tenancyIntegrationTest"))
        roots = [("", "base")]
        for layer in conf["layers"]:
            roots.append((layer + "/", layer))
        if "analytics" in conf["layers"] and "tenancy" in conf["layers"] and not rls:
            roots.append(("analytics/tenancy/", "tenancy"))  # what needs both layers runs with tenancy
        # key: rendered "<set>/<rest>" -> {layer kind: kit path}
        index = {}
        for prefix, kind in roots:
            for lay in ("common", stack):
                top = f"{KIT}/{lay}/{prefix}src/"
                for kit_path in git_files(top):
                    rel = kit_path[len(top):]
                    if kind == "base" and rel.startswith(("messaging/", "tenancy/", "analytics/")):
                        continue
                    if kind == "tenancy" and prefix == "tenancy/" and rls and "src/" + rel in replaces:
                        continue
                    key = render_path(rel, svc)
                    index.setdefault(key, {})
                    slot = "tenancy" if kind == "tenancy" else "other"
                    if slot in index[key]:
                        self.problems.append(f"KIT two kit files map to {svc_dir}/src/{key}: "
                                             f"{index[key][slot]} and {kit_path}")
                    index[key][slot] = kit_path

        def source(key, suite):
            candidates = index[key]
            first = "tenancy" if suite == "tenancyIntegrationTest" else "other"
            return candidates.get(first) or candidates.get("tenancy" if first == "other" else "other")

        seen = set()
        for dest in git_files(f"{svc_dir}/src"):
            rel = dest[len(svc_dir) + len("/src/"):]
            suite, _, rest = rel.partition("/")
            key = ("integrationTest/" + rest) if suite == "tenancyIntegrationTest" else rel
            if key not in index:
                continue
            seen.add(key)
            kit_path = source(key, suite)
            rendered = render(read(kit_path), svc, read(dest), rls and self.tenancy_props(kit_path))
            self.compare(dest, kit_path, rendered)
        for key in sorted(set(index) - seen):
            candidates = index[key]
            suite = key.split("/", 1)[0]
            raw = next(iter(candidates.values()))
            raw_key = suite + "/" + raw.split("/src/" + suite + "/", 1)[1] if "/src/" + suite + "/" in raw else ""
            if suite == "integrationTest" and has_tenancy_suite and ("tenancy" in candidates
                                                                     or raw_key in TENANCY_SUITE_FILES):
                dest = f"{svc_dir}/src/tenancyIntegrationTest/{key.split('/', 1)[1]}"
                kit_path = candidates.get("tenancy") or candidates["other"]
            else:
                dest = f"{svc_dir}/src/{key}"
                kit_path = source(key, suite)
            self.missing(dest, kit_path, render(read(kit_path), svc, None, rls and self.tenancy_props(kit_path)))

    @staticmethod
    def tenancy_props(kit_path):
        return "/tenancy/src/" in kit_path and kit_path.endswith(".properties")

    def root_files(self, demo, stack, services):
        for kit_rel, demo_rel in ROOT_FILES:
            kit_path = f"{KIT}/{kit_rel.format(stack=stack)}"
            if not os.path.isfile(os.path.join(REPO, kit_path)):
                self.problems.append(f"KIT {kit_path} is gone: update ROOT_FILES in scripts/sync-demo-copies.py")
                continue
            for svc in (services if "{svc}" in demo_rel else ["appointment"]):
                dest = f"{demo}/{demo_rel.format(svc=svc)}"
                rendered = render(read(kit_path), svc)
                if os.path.isfile(os.path.join(REPO, dest)):
                    self.compare(dest, kit_path, rendered)
                else:
                    self.missing(dest, kit_path, rendered)

    def ci_images(self, demo, services):
        """The demo's CI workflow is its own (ALLOWLIST), so nothing above compares it: hold it to what it must do
        (AG-N-15, R3-N-9). The image job's matrix names every service, each image is built with --build-arg SERVICE,
        and the image name is lower-cased (a registry refuses upper case; github.repository keeps the owner's)."""
        path = f"{demo}/.github/workflows/ci-cd.yml"
        if not os.path.exists(os.path.join(REPO, path)):
            self.problems.append(f"CI {path} is missing")
            return
        text = read(path).decode("utf-8")
        found = re.search(r"^\s+service:\s*\[([^\]]*)\]", text, re.MULTILINE)
        listed = {name.strip() for name in found.group(1).split(",")} if found else set()
        for svc in services:
            if svc not in listed:
                self.problems.append(f"CI {path}: the image job's matrix (service: [...]) does not build {svc}")
        if '--build-arg SERVICE="$SERVICE"' not in text:
            self.problems.append(f"CI {path}: the image is not built with --build-arg SERVICE=\"$SERVICE\"")
        if "${GITHUB_REPOSITORY,,}" not in text or "${{ github.repository }}" in text:
            self.problems.append(f"CI {path}: the image name must use ${{GITHUB_REPOSITORY,,}} (lower case), not github.repository")

    def placeholders(self, demo, svc):
        """A kit "FILL:" placeholder left in a service's sources (R3-N-57). The one stated exception: the kit's
        create-schema.sql, an applied changeset that is never edited, when a later comment-schema.sql (included in the
        master changelog) replaces its placeholder comment. Write mode cannot fill these: a person writes the text."""
        base = f"{demo}/services/{svc}/src"
        master = f"{base}/main/resources/db/changelog/db.changelog-master.yaml"
        replaced = os.path.exists(os.path.join(REPO, master)) and "db/changelog/comment-schema.sql" in read(master).decode()
        for path in git_files(base):
            if replaced and path.endswith("/db/changelog/create-schema.sql"):
                continue
            try:
                text = read(path).decode("utf-8")
            except UnicodeDecodeError:
                continue
            for number, line in enumerate(text.splitlines(), 1):
                if "FILL:" in line:
                    self.problems.append(f"FILL {path}:{number}: the kit's placeholder is still there; write the real text")

    def run(self):
        for demo, stack in DEMOS.items():
            # A service is a Gradle subproject: services/build (Gradle's own output after a build) is not one.
            present = sorted(d for d in os.listdir(os.path.join(REPO, demo, "services"))
                             if os.path.isfile(os.path.join(REPO, demo, "services", d, "build.gradle")))
            unknown = [svc for svc in present if svc not in SERVICES]
            for svc in unknown:
                self.problems.append(f"SERVICE {demo}/services/{svc} is not in SERVICES of scripts/sync-demo-copies.py")
            known = [svc for svc in present if svc in SERVICES]
            for svc in known:
                self.service(demo, stack, svc)
            self.root_files(demo, stack, known)
            for svc in known:
                self.placeholders(demo, svc)
            self.ci_images(demo, present)
        for index, (pattern, mode, _reason) in enumerate(ALLOWLIST):
            if index not in self.used:
                self.problems.append(f"STALE allowlist entry ({mode}) {pattern}: it matches no demo copy of a kit file")
        for line in self.written:
            print(line)
        for line in self.problems:
            print(line)
        return 1 if self.problems else 0


def main():
    parser = argparse.ArgumentParser(description="Hold the demos' copies of kit files to the kit (R3-N-51).")
    parser.add_argument("--check", action="store_true", help="report drift and exit 1 on any; write nothing")
    args = parser.parse_args()
    for pattern, mode, reason in ALLOWLIST:
        if mode not in ("own", "superset", "keys", "absent") or not reason.strip():
            print(f"ALLOWLIST bad entry {pattern}: mode must be own, superset, keys or absent, with a reason")
            return 2
    return Sync(write=not args.check).run()


if __name__ == "__main__":
    sys.exit(main())
