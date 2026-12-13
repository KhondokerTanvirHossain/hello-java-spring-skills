#!/usr/bin/env python3
"""Secrets by reference only, in the skill's Kubernetes manifests (AG-N-74 a).

Usage: python3 scripts/k8s-secret-refs.py <dir or file> [...]
  Reads every *.yaml and *.yml under each argument (every document of a file) with PyYAML, so quoted names and flow
  style are read like any other entry, and every *.json with the json module. Exit 0 clean; 1 with one "<file>: <kind>/<name>: <what>" line per failure;
  2 when PyYAML is missing or a file does not parse.

A secret-like name has a part (split at anything not a letter or digit, and at camelCase; digits at a part's ends
dropped) that is PASSWORD, PASS, PASSWD, PWD, SECRET, KEY, TOKEN, CREDENTIAL or JAAS (a JAAS config holds a login and
its password), or a plural of one: DB_PASSWORD, S3_SECRET_KEY, OAUTH2_CLIENT_SECRET, apiKey, gateway-client-secret,
KAFKA_CLUSTERS_0_PROPERTIES_SASL_JAAS_CONFIG. KEYCLOAK_URL and PASSTHROUGH are not.

Rules:
  1. A container env entry (any `env:` list of a workload or a Strimzi template) with a secret-like name takes its value
     from valueFrom.secretKeyRef. A literal value, configMapKeyRef, fieldRef or resourceFieldRef fails.
  2. A ConfigMap entry with a secret-like key and a literal value fails, whatever its number of lines (tls.key holding
     a PEM key fails). A file body, an entry whose key is a file name ending in .yaml, .yml, .json, .properties, .env or
     .conf, is read instead: YAML and JSON by key path, the others by line; a secret-like key in it whose value is a
     literal fails. A value of several lines under any other key that is not secret-like is read line by line, as
     key=value or key: value (pgbouncer.ini, a script). Not literal: an empty value, a ${NAME} or ${NAME:}
     placeholder, or a config provider reference (${secrets:...}, ${file:...}, ${env:...}, ${directory:...}). A
     placeholder with a default, ${NAME:value}, is a literal in disguise and fails. This covers what envFrom loads.
  3. An envFrom configMapRef names a ConfigMap of the same directory, which rule 2 reads; one it cannot find there is
     reported, so a renamed map is not skipped unseen. An envFrom secretRef is fine.
  4. A KafkaConnector's spec.config (and a connector JSON's config: the demos' Connect REST bodies) gives a
     *password*, *secret*, *jaas.config or *hmac.key key a ${secrets:...} or ${file:...} reference.
  5. A CloudNativePG Cluster: every managed role that logs in has passwordSecret.name (or disablePassword: true), and
     bootstrap.initdb with an owner names its secret.

ALLOW lists the secret-like names that hold no secret, each with its reason.
"""
import json
import os
import re
import sys

try:
    import yaml
except ImportError:
    print("PyYAML is not installed: python3 -m pip install pyyaml (the k8s secret-reference check needs it)")
    sys.exit(2)

WORDS = {"password", "pass", "passwd", "pwd", "secret", "key", "token", "credential", "jaas"}
WORDS |= {w + "s" for w in WORDS}

# Secret-like names that hold no secret. Each needs its reason.
ALLOW = {
    # (none today)
}

PROVIDER = re.compile(r"^\$\{(secrets|file|env|directory):[^}]+\}$")
PLACEHOLDER = re.compile(r"^\$\{[A-Za-z0-9_.\-]+:?\}$")
SPLIT = re.compile(r"[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])")
FILE_BODY = (".yaml", ".yml", ".json", ".properties", ".env", ".conf")
CONNECTOR_SECRET = re.compile(r"(password|secret|jaas\.config|hmac\.key)", re.IGNORECASE)


def secret_like(name):
    if not isinstance(name, str) or name in ALLOW:
        return False
    return any(p.strip("0123456789").lower() in WORDS for p in SPLIT.split(name) if p)


def literal(value):
    if value is None or isinstance(value, (dict, list)):
        return False
    v = str(value).strip()
    return v != "" and not PLACEHOLDER.match(v) and not PROVIDER.match(v)


def label(doc):
    meta = doc.get("metadata") or {}
    return f"{doc.get('kind', '?')}/{meta.get('name', '?') if isinstance(meta, dict) else '?'}"


def env_lists(node):
    """Every `env:` list in a document, wherever it sits."""
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "env" and isinstance(v, list):
                yield v
            else:
                yield from env_lists(v)
    elif isinstance(node, list):
        for v in node:
            yield from env_lists(v)


def env_from_maps(node):
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "envFrom" and isinstance(v, list):
                for e in v:
                    if isinstance(e, dict) and isinstance(e.get("configMapRef"), dict):
                        yield e["configMapRef"].get("name")
            else:
                yield from env_from_maps(v)
    elif isinstance(node, list):
        for v in node:
            yield from env_from_maps(v)


def check_env(doc, out):
    for env in env_lists(doc):
        for e in env:
            if not isinstance(e, dict) or not secret_like(e.get("name")):
                continue
            name = e["name"]
            if "value" in e:
                out.append(f"env {name} has a literal value; it must come from valueFrom.secretKeyRef")
            vf = e.get("valueFrom")
            if isinstance(vf, dict):
                others = [k for k in vf if k != "secretKeyRef"]
                if others or not isinstance(vf.get("secretKeyRef"), dict):
                    out.append(f"env {name} takes valueFrom.{others[0] if others else 'secretKeyRef (empty)'};"
                               " a secret comes from valueFrom.secretKeyRef only")
            elif "value" not in e and vf is not None:
                out.append(f"env {name}: valueFrom is not a secretKeyRef")


def walk_yaml(node, path, out, where):
    if isinstance(node, dict):
        for k, v in node.items():
            p = f"{path}.{k}" if path else str(k)
            if secret_like(str(k)) and literal(v):
                out.append(f"{where}: {p} holds a literal; use a ${{...}} placeholder filled from a Secret")
            walk_yaml(v, p, out, where)
    elif isinstance(node, list):
        for i, v in enumerate(node):
            walk_yaml(v, f"{path}[{i}]", out, where)


def check_body(key, body, out):
    where = f"data.{key}"
    if key.endswith((".yaml", ".yml")):
        try:
            for d in yaml.safe_load_all(body):
                walk_yaml(d, "", out, where)
        except yaml.YAMLError as e:
            out.append(f"{where} is not YAML ({str(e).splitlines()[0]})")
        return
    if key.endswith(".json"):
        try:
            walk_yaml(json.loads(body), "", out, where)
        except ValueError:
            pass
        return
    for n, line in enumerate(body.splitlines(), 1):
        s = line.strip()
        if not s or s[0] in "#!":
            continue
        m = re.match(r"^(?:export\s+)?([^=:\s]+)\s*[=:]\s*(.*)$", s)
        if m and secret_like(m.group(1)) and literal(m.group(2).strip().strip("\"'")):
            out.append(f"{where} line {n}: {m.group(1)} holds a literal; use a placeholder filled from a Secret")


def check_configmap(doc, out):
    data = doc.get("data") or {}
    if not isinstance(data, dict):
        return
    for k, v in data.items():
        k = str(k)
        # A key named like a file is read as one. Otherwise a secret-like key with a literal fails, however many lines it
        # holds (a PEM tls.key); any other value of several lines (pgbouncer.ini, a script) is read line by line.
        if isinstance(v, str) and k.endswith(FILE_BODY):
            check_body(k, v, out)
        elif secret_like(k) and literal(v):
            out.append(f"data.{k} holds a literal; a secret goes in a Secret")
        elif isinstance(v, str) and "\n" in v.strip():
            check_body(k, v, out)


def check_connector_config(config, out):
    if not isinstance(config, dict):
        return
    for k, v in config.items():
        if CONNECTOR_SECRET.search(str(k)) and not (isinstance(v, str) and re.match(r"^\$\{(secrets|file):", v.strip())):
            out.append(f"config {k} is not a ${{secrets:...}} or ${{file:...}} reference")


def check_cnpg(doc, out):
    spec = doc.get("spec") or {}
    for role in ((spec.get("managed") or {}).get("roles") or []):
        if not isinstance(role, dict) or not role.get("login"):
            continue
        ps = role.get("passwordSecret")
        if not (isinstance(ps, dict) and ps.get("name")) and role.get("disablePassword") is not True:
            out.append(f"managed role {role.get('name', '?')} logs in without passwordSecret.name")
    initdb = ((spec.get("bootstrap") or {}).get("initdb")) or {}
    if isinstance(initdb, dict) and initdb.get("owner"):
        sec = initdb.get("secret")
        if not (isinstance(sec, dict) and sec.get("name")):
            out.append(f"bootstrap.initdb owner {initdb['owner']} has no secret.name")


def files_of(arg):
    if os.path.isfile(arg):
        yield arg
        return
    for root, dirs, files in os.walk(arg):
        dirs[:] = sorted(d for d in dirs if d not in ("build", ".gradle", "node_modules"))
        for f in sorted(files):
            if f.endswith((".yaml", ".yml", ".json")):
                yield os.path.join(root, f)


def main(argv):
    if not argv:
        print(__doc__.split("\n\n")[1])
        return 2
    failures, broken = [], False
    loaded = []  # (path, doc)
    for arg in argv:
        for path in files_of(arg):
            try:
                # utf-8-sig: a JSON file saved with a byte order mark still parses (it is plain utf-8 otherwise)
                with open(path, encoding="utf-8-sig" if path.endswith(".json") else "utf-8") as fh:
                    if path.endswith(".json"):
                        docs = [json.load(fh)]  # JSON by the json module: YAML refuses valid JSON indented with tabs
                    else:
                        docs = list(yaml.safe_load_all(fh))
                docs = [d for d in docs if isinstance(d, dict)]
            except (yaml.YAMLError, ValueError) as e:
                print(f"{path}: does not parse ({str(e).splitlines()[0]})")
                broken = True
                continue
            loaded += [(path, d) for d in docs]

    configmaps = {}
    for path, d in loaded:
        if d.get("kind") == "ConfigMap":
            configmaps.setdefault(os.path.dirname(path), set()).add((d.get("metadata") or {}).get("name"))

    for path, d in loaded:
        out = []
        kind = d.get("kind")
        check_env(d, out)
        if kind == "ConfigMap":
            check_configmap(d, out)
        for name in env_from_maps(d):
            if name not in configmaps.get(os.path.dirname(path), set()):
                out.append(f"envFrom configMapRef {name} is not a ConfigMap of {os.path.dirname(path)}; its keys are not checked")
        if kind == "KafkaConnector":
            check_connector_config((d.get("spec") or {}).get("config"), out)
        elif kind is None and isinstance(d.get("config"), dict) and "connector.class" in d["config"]:
            check_connector_config(d["config"], out)  # a Connect REST body (the demos' connectors/*.json)
        if kind == "Cluster" and str(d.get("apiVersion", "")).startswith("postgresql.cnpg.io/"):
            check_cnpg(d, out)
        failures += [f"{path}: {label(d)}: {o}" for o in out]

    for f in failures:
        print(f)
    if broken:
        return 2
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
