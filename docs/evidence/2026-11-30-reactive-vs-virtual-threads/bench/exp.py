import csv, os, signal, subprocess, time, urllib.request
B = os.path.dirname(os.path.abspath(__file__))
J21 = os.environ.get("JAVA21", "java")  # JDK 21 binary
WARMUP, DURATION = 10, 20
EXPS = [
  ("E1 WebClient pool raised to 20,000", "reactive", [], "remote", 1000),
  ("E1 WebClient library default pool", "reactive", ["--bench.default-pool=true"], "remote", 1000),
  ("E2 JDBC virtual threads, pool 5", "mvc", ["--spring.threads.virtual.enabled=true", "--spring.datasource.hikari.maximum-pool-size=5", "--spring.datasource.hikari.minimum-idle=5"], "db", 500),
  ("E2 JDBC virtual threads, pool 20", "mvc", ["--spring.threads.virtual.enabled=true"], "db", 500),
  ("E2 JDBC virtual threads, pool 80", "mvc", ["--spring.threads.virtual.enabled=true", "--spring.datasource.hikari.maximum-pool-size=80", "--spring.datasource.hikari.minimum-idle=80"], "db", 500),
  ("E2 R2DBC WebFlux, pool 5", "reactive", ["--spring.r2dbc.pool.max-size=5", "--spring.r2dbc.pool.initial-size=5"], "db", 500),
  ("E2 R2DBC WebFlux, pool 20", "reactive", [], "db", 500),
  ("E2 R2DBC WebFlux, pool 80", "reactive", ["--spring.r2dbc.pool.max-size=80", "--spring.r2dbc.pool.initial-size=80"], "db", 500),
]
def sh(cmd): return ["bash", "-c", "ulimit -n 60000 && exec " + cmd]
def up(url, s=60):
    end = time.time() + s
    while time.time() < end:
        try: urllib.request.urlopen(url, timeout=2).read(); return True
        except Exception: time.sleep(0.5)
    return False
def cpu(pid):
    t = subprocess.run(["ps","-o","time=","-p",str(pid)],capture_output=True,text=True).stdout.strip()
    v = 0.0
    for p in t.split(":"): v = v*60 + float(p)
    return v
stub = subprocess.Popen(sh(f"{J21} -Xms512m -Xmx512m -jar {B}/stub/build/libs/stub.jar"), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
assert up("http://localhost:9000/delay")
with open(os.path.join(B,"experiments.csv"),"w",newline="") as f:
    w = csv.writer(f); w.writerow(["experiment","workload","concurrency","requests","errors","rps","p50_ms","p90_ms","p99_ms","max_ms","cpu_cores_avg"])
    for name, app, extra, wl, conc in EXPS:
        srv = subprocess.Popen(sh(f"{J21} -Xms1g -Xmx1g -jar {B}/{app}/build/libs/{app}.jar {' '.join(extra)}"), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        assert up("http://localhost:8080/db/1"), name
        gen = subprocess.Popen(sh(f"{J21} -Xmx2g -jar {B}/loadgen/build/libs/loadgen.jar http://localhost:8080/{wl} {conc} {WARMUP} {DURATION}"), stdout=subprocess.PIPE, text=True)
        time.sleep(WARMUP); c0, t0 = cpu(srv.pid), time.time()
        time.sleep(DURATION); c1, t1 = cpu(srv.pid), time.time()
        line = gen.communicate(timeout=180)[0].strip().splitlines()[-1].split(",")
        row = [name, wl, conc] + line + [f"{(c1-c0)/(t1-t0):.2f}"]
        w.writerow(row); f.flush(); print(",".join(map(str,row)), flush=True)
        srv.send_signal(signal.SIGTERM)
        try: srv.wait(20)
        except subprocess.TimeoutExpired: srv.kill()
        time.sleep(3)
stub.send_signal(signal.SIGTERM)
