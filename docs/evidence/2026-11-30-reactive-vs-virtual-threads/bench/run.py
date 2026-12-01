import csv, os, signal, subprocess, sys, time, urllib.request

B = os.path.dirname(os.path.abspath(__file__))
J17 = os.environ.get("JAVA17", "java")  # JDK 17 binary
J21 = os.environ.get("JAVA21", "java")  # JDK 21 binary
HEAP = ["-Xms1g", "-Xmx1g"]
APPROACHES = [
    ("reactive-java17", J17, "reactive", []),
    ("reactive-java21", J21, "reactive", []),
    ("mvc-platform-java21", J21, "mvc", []),
    ("mvc-virtual-java21", J21, "mvc", ["--spring.threads.virtual.enabled=true"]),
    ("mvc-virtual-java21-netty-client", J21, "mvc", ["--spring.threads.virtual.enabled=true", "--bench.client=netty"]),
]
if os.environ.get("REVERSE"):
    APPROACHES.reverse()
SCENARIOS = [("db", c) for c in (50, 500, 2000)] + [("remote", c) for c in (100, 1000, 4000)]
WARMUP, DURATION = int(os.environ.get("WARMUP", 10)), int(os.environ.get("DURATION", 30))
OUT = os.path.join(B, os.environ.get("OUT", "results.csv"))

def sh(cmd):
    return ["bash", "-c", "ulimit -n 60000 && exec " + cmd]

def wait_up(url, seconds=60):
    end = time.time() + seconds
    while time.time() < end:
        try:
            urllib.request.urlopen(url, timeout=2).read()
            return True
        except Exception:
            time.sleep(0.5)
    return False

def cpu_seconds(pid):
    t = subprocess.run(["ps", "-o", "time=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    if not t:
        return None
    parts = t.split(":")
    secs = 0.0
    for p in parts:
        secs = secs * 60 + float(p)
    return secs

def rss_mb(pid):
    r = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return int(r) / 1024 if r else 0

stub = subprocess.Popen(sh(f"{J21} -Xms512m -Xmx512m -jar {B}/stub/build/libs/stub.jar"), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
assert wait_up("http://localhost:9000/delay"), "stub did not start"

new = not os.path.exists(OUT)
with open(OUT, "a", newline="") as f:
    w = csv.writer(f)
    if new:
        w.writerow(["approach", "workload", "concurrency", "requests", "errors", "rps", "p50_ms", "p90_ms", "p99_ms", "max_ms", "cpu_cores_avg", "rss_mb_max"])
    only = sys.argv[1:]
    for name, java, app, extra in APPROACHES:
        if only and name not in only:
            continue
        for workload, conc in SCENARIOS:
            server = subprocess.Popen(sh(f"{java} {' '.join(HEAP)} -jar {B}/{app}/build/libs/{app}.jar {' '.join(extra)}"),
                                      stdout=subprocess.DEVNULL, stderr=open(os.path.join(B, f"{name}.err"), "a"))
            ok = wait_up("http://localhost:8080/db/1")
            if not ok:
                print("server failed", name); server.kill(); continue
            gen = subprocess.Popen(sh(f"{J21} -Xmx2g -jar {B}/loadgen/build/libs/loadgen.jar http://localhost:8080/{workload} {conc} {WARMUP} {DURATION}"),
                                   stdout=subprocess.PIPE, text=True)
            time.sleep(WARMUP)
            c0, t0 = cpu_seconds(server.pid), time.time()
            rss = 0.0
            while time.time() - t0 < DURATION:
                rss = max(rss, rss_mb(server.pid))
                time.sleep(1)
            c1, t1 = cpu_seconds(server.pid), time.time()
            line = gen.communicate(timeout=180)[0].strip().splitlines()[-1]
            req, err, rps, p50, p90, p99, mx = line.split(",")
            cores = (c1 - c0) / (t1 - t0) if c0 is not None and c1 is not None else ""
            row = [name, workload, conc, req, err, rps, p50, p90, p99, mx, f"{cores:.2f}", f"{rss:.0f}"]
            w.writerow(row); f.flush()
            print(",".join(map(str, row)), flush=True)
            server.send_signal(signal.SIGTERM)
            try:
                server.wait(20)
            except subprocess.TimeoutExpired:
                server.kill()
            time.sleep(3)

stub.send_signal(signal.SIGTERM)
