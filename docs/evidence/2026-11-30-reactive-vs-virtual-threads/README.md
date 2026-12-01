# Reactive vs virtual threads: benchmark evidence (2026-11-30)

This folder holds the raw data, the benchmark code and the published page behind the decision to
add a servlet stack (Spring MVC on virtual threads, JDBC) beside the reactive stack in the
`elioo-java-style` skill.

## The question

For a service that mostly reads a database and calls other APIs, does WebFlux + R2DBC beat
Spring MVC + JDBC on virtual threads? No public benchmark compares exactly that pair, so one
service was built several ways and measured.

## Machine and method

- Apple M4 (10 cores), 24 GB, macOS. PostgreSQL 17 in Docker with 10,000 rows. Spring Boot 4.1.3.
- Reactive on GraalVM CE 17.0.9 and Oracle GraalVM 21.0.7; MVC on Oracle GraalVM 21.0.7.
- Same database, same connection-pool size (20), same 1 GB heap, same load generator, a fresh JVM
  per scenario, 10 s warm-up, then 30 s measured.
- The load generator, the downstream stub and PostgreSQL ran on the same laptop and compete for
  the same cores. Read the numbers as a comparison between versions, not as absolute capacity.
- **Run 1** (`data/results.csv`): four versions, normal power setting.
- **Run 2** (`data/results-run2.csv`): all five versions in one sitting, in reverse order, **on
  battery with macOS Low Power Mode on**, which caps the CPU. Its absolute numbers are lower.
  **Run 1 and run 2 are never averaged**; each difference is checked in both.
- `data/results-run2-aborted.csv` is an earlier, incomplete attempt at run 2 (11 rows), kept for
  the record and not used in any table. `data/trial.csv` is a short smoke trial (12 rows), also not
  used.

## The approaches and the workloads

| Approach | Stack |
|---|---|
| `reactive-java17` | WebFlux, R2DBC, `WebClient`, Java 17 |
| `reactive-java21` | the same service on Java 21 |
| `mvc-platform-java21` | Spring MVC, JDBC, `RestClient` (JDK `HttpClient`), platform threads |
| `mvc-virtual-java21` | the same with `spring.threads.virtual.enabled=true` |
| `mvc-virtual-java21-netty-client` | virtual threads, but the remote call uses a Reactor Netty client (`bench.client=netty`); run 2 only |

Two workloads:

- **DB read** (`/db`): one primary-key read from PostgreSQL. Concurrency 50, 500, 2,000.
- **100 ms call** (`/remote`): one call to a stub (`stub/`) that answers after 100 ms. Concurrency
  100, 1,000, 4,000.

CPU is the server's average cores used during the measured window; memory is its peak resident size.

## Run 1: normal power setting

### DB read

| Approach | Concurrent | Requests/s | p50 ms | p99 ms | Errors | CPU cores | Peak MB |
|---|---:|---:|---:|---:|---:|---:|---:|
| reactive, Java 17 | 50 | 23,445 | 2.1 | 3.7 | 0 | 2.53 | 900 |
| reactive, Java 17 | 500 | 22,711 | 21.0 | 51.8 | 0 | 2.39 | 900 |
| reactive, Java 17 | 2,000 | 19,503 | 100.5 | 295.4 | 0 | 2.25 | 929 |
| reactive, Java 21 | 50 | 19,884 | 2.4 | 4.4 | 0 | 2.30 | 916 |
| reactive, Java 21 | 500 | 14,342 | 33.9 | 68.5 | 0 | 2.13 | 926 |
| reactive, Java 21 | 2,000 | 13,260 | 145.1 | 399.0 | 0 | 2.17 | 951 |
| MVC, platform threads, Java 21 | 50 | 23,759 | 2.0 | 4.8 | 0 | 1.96 | 901 |
| MVC, platform threads, Java 21 | 500 | 21,784 | 17.6 | 98.0 | 0 | 1.95 | 946 |
| MVC, platform threads, Java 21 | 2,000 | 18,442 | 101.0 | 260.4 | 0 | 1.88 | 998 |
| MVC, virtual threads, Java 21 | 50 | 24,456 | 2.0 | 4.0 | 0 | 2.09 | 907 |
| MVC, virtual threads, Java 21 | 500 | 22,573 | 21.8 | 59.4 | 0 | 2.09 | 1246 |
| MVC, virtual threads, Java 21 | 2,000 | 19,849 | 98.8 | 307.9 | 0 | 2.14 | 1273 |

### 100 ms call

| Approach | Concurrent | Requests/s | p50 ms | p99 ms | Errors | CPU cores | Peak MB |
|---|---:|---:|---:|---:|---:|---:|---:|
| reactive, Java 17 | 100 | 970 | 102.7 | 108.0 | 0 | 0.24 | 880 |
| reactive, Java 17 | 1,000 | 9,822 | 101.4 | 112.4 | 0 | 0.86 | 902 |
| reactive, Java 17 | 4,000 | 23,529 | 155.8 | 366.9 | 0 | 1.87 | 945 |
| reactive, Java 21 | 100 | 960 | 103.7 | 110.2 | 0 | 0.27 | 893 |
| reactive, Java 21 | 1,000 | 9,784 | 101.9 | 108.4 | 0 | 0.83 | 917 |
| reactive, Java 21 | 4,000 | 22,743 | 158.5 | 387.3 | 0 | 1.65 | 922 |
| MVC, platform threads, Java 21 | 100 | 968 | 103.0 | 108.7 | 0 | 0.47 | 899 |
| MVC, platform threads, Java 21 | 1,000 | 1,952 | 513.0 | 542.9 | 0 | 0.75 | 967 |
| MVC, platform threads, Java 21 | 4,000 | 1,936 | 2067.0 | 2087.9 | 0 | 0.77 | 1029 |
| MVC, virtual threads, Java 21 | 100 | 965 | 103.2 | 110.3 | 0 | 0.42 | 906 |
| MVC, virtual threads, Java 21 | 1,000 | 9,791 | 101.2 | 115.7 | 0 | 2.45 | 1305 |
| MVC, virtual threads, Java 21 | 4,000 | 10,512 | 329.8 | 999.5 | 0 | 5.28 | 1361 |

## Run 2: battery and Low Power Mode

### DB read

| Approach | Concurrent | Requests/s | p50 ms | p99 ms | Errors | CPU cores | Peak MB |
|---|---:|---:|---:|---:|---:|---:|---:|
| MVC, virtual threads, Reactor Netty client, Java 21 | 50 | 18,015 | 2.3 | 7.7 | 0 | 1.98 | 877 |
| MVC, virtual threads, Reactor Netty client, Java 21 | 500 | 23,501 | 20.8 | 55.9 | 0 | 2.06 | 1238 |
| MVC, virtual threads, Reactor Netty client, Java 21 | 2,000 | 23,116 | 81.5 | 282.3 | 0 | 2.21 | 1268 |
| MVC, virtual threads, Java 21 | 50 | 24,479 | 2.0 | 3.9 | 0 | 2.11 | 913 |
| MVC, virtual threads, Java 21 | 500 | 21,548 | 22.3 | 61.4 | 0 | 1.95 | 1216 |
| MVC, virtual threads, Java 21 | 2,000 | 17,362 | 108.1 | 406.1 | 0 | 1.95 | 1291 |
| MVC, platform threads, Java 21 | 50 | 22,217 | 2.2 | 5.1 | 0 | 1.97 | 893 |
| MVC, platform threads, Java 21 | 500 | 17,181 | 21.0 | 125.2 | 0 | 1.89 | 919 |
| MVC, platform threads, Java 21 | 2,000 | 8,569 | 187.8 | 780.2 | 0 | 1.02 | 953 |
| reactive, Java 21 | 50 | 22,429 | 2.1 | 4.3 | 0 | 2.34 | 914 |
| reactive, Java 21 | 500 | 17,199 | 28.2 | 68.9 | 0 | 2.09 | 922 |
| reactive, Java 21 | 2,000 | 14,223 | 137.1 | 337.5 | 0 | 2.01 | 942 |
| reactive, Java 17 | 50 | 18,466 | 2.6 | 4.7 | 0 | 2.31 | 894 |
| reactive, Java 17 | 500 | 15,084 | 32.2 | 69.1 | 0 | 2.10 | 901 |
| reactive, Java 17 | 2,000 | 14,452 | 135.8 | 357.2 | 0 | 2.00 | 921 |

### 100 ms call

| Approach | Concurrent | Requests/s | p50 ms | p99 ms | Errors | CPU cores | Peak MB |
|---|---:|---:|---:|---:|---:|---:|---:|
| MVC, virtual threads, Reactor Netty client, Java 21 | 100 | 970 | 102.7 | 110.4 | 0 | 0.26 | 891 |
| MVC, virtual threads, Reactor Netty client, Java 21 | 1,000 | 9,841 | 101.4 | 106.4 | 0 | 1.08 | 1283 |
| MVC, virtual threads, Reactor Netty client, Java 21 | 4,000 | 18,952 | 188.3 | 458.3 | 0 | 2.68 | 1316 |
| MVC, virtual threads, Java 21 | 100 | 957 | 104.0 | 110.9 | 0 | 0.42 | 903 |
| MVC, virtual threads, Java 21 | 1,000 | 9,751 | 101.9 | 115.2 | 0 | 2.19 | 1291 |
| MVC, virtual threads, Java 21 | 4,000 | 11,037 | 320.4 | 946.3 | 0 | 5.21 | 1336 |
| MVC, platform threads, Java 21 | 100 | 965 | 103.0 | 109.3 | 0 | 0.42 | 888 |
| MVC, platform threads, Java 21 | 1,000 | 1,958 | 510.5 | 525.3 | 0 | 0.73 | 962 |
| MVC, platform threads, Java 21 | 4,000 | 1,945 | 2053.6 | 2100.9 | 0 | 0.75 | 1005 |
| reactive, Java 21 | 100 | 971 | 102.7 | 108.5 | 0 | 0.26 | 896 |
| reactive, Java 21 | 1,000 | 9,855 | 101.3 | 106.0 | 0 | 0.82 | 906 |
| reactive, Java 21 | 4,000 | 24,961 | 146.7 | 314.9 | 0 | 1.81 | 928 |
| reactive, Java 17 | 100 | 970 | 102.9 | 107.2 | 0 | 0.28 | 889 |
| reactive, Java 17 | 1,000 | 9,780 | 101.4 | 124.3 | 0 | 0.82 | 902 |
| reactive, Java 17 | 4,000 | 21,565 | 168.5 | 382.5 | 0 | 1.81 | 942 |

## Pool experiments

From `data/experiments.csv` (`bench/exp.py`; 10 s warm-up, 20 s measured, 1 GB heap):

| Experiment | Workload | Concurrent | Requests/s | p50 ms | p99 ms | CPU cores |
|---|---|---:|---:|---:|---:|---:|
| E1 WebClient pool raised to 20,000 | remote | 1,000 | 9,221 | 101.5 | 191.2 | 1.72 |
| E1 WebClient library default pool | remote | 1,000 | 4,926 | 202.4 | 211.7 | 0.81 |
| E2 JDBC virtual threads, pool 5 | db | 500 | 8,919 | 52.9 | 142.0 | 1.96 |
| E2 JDBC virtual threads, pool 20 | db | 500 | 11,905 | 40.9 | 115.3 | 2.14 |
| E2 JDBC virtual threads, pool 80 | db | 500 | 11,551 | 41.2 | 105.4 | 1.84 |
| E2 R2DBC WebFlux, pool 5 | db | 500 | 6,785 | 65.5 | 155.0 | 2.27 |
| E2 R2DBC WebFlux, pool 20 | db | 500 | 9,255 | 50.0 | 145.1 | 2.45 |
| E2 R2DBC WebFlux, pool 80 | db | 500 | 10,356 | 40.3 | 164.9 | 2.72 |

Reading: the library-default `WebClient` connection pool halved throughput on the 100 ms call
(4,926 against 9,221 requests/s at 1,000 concurrent) until it was raised. For database reads, a
pool of 5 cost both stacks throughput; 20 and 80 were close (JDBC 8,919, 11,905 and 11,551;
R2DBC 6,785, 9,255 and 10,356 requests/s for pool 5, 20 and 80).

## JDK client against Reactor Netty client

Both are virtual threads on MVC, from run 2 (same sitting, same power setting):

| Workload | Concurrent | JDK client req/s | JDK client CPU cores | Reactor Netty req/s | Reactor Netty CPU cores |
|---|---:|---:|---:|---:|---:|
| DB read | 50 | 24,479 | 2.11 | 18,015 | 1.98 |
| DB read | 500 | 21,548 | 1.95 | 23,501 | 2.06 |
| DB read | 2,000 | 17,362 | 1.95 | 23,116 | 2.21 |
| 100 ms call | 100 | 957 | 0.42 | 970 | 0.26 |
| 100 ms call | 1,000 | 9,751 | 2.19 | 9,841 | 1.08 |
| 100 ms call | 4,000 | 11,037 | 5.21 | 18,952 | 2.68 |

On the 100 ms call the Reactor Netty client used fewer cores than the JDK `HttpClient` at 1,000
concurrent (1.08 against 2.19) and reached more requests/s at 4,000 (18,952 against 11,037).

**Variance caveat.** Single-run variance on this laptop is about 25 to 30 percent. The DB rows
show it: that workload does not use the HTTP client, yet the two versions differ by 26 to 33
percent (18,015 against 24,479 at 50 concurrent; 23,116 against 17,362 at 2,000). The aborted run
shows the same size of swing for one unchanged version (`mvc-virtual-java21`, DB read at 500:
15,556 in `results-run2-aborted.csv` against 21,548 in `results-run2.csv`). The Netty advantage on
the 100 ms call is therefore a single observation, not a repeated result. The aborted run points
the same way (15,279 requests/s for Netty at 4,000 concurrent) but is incomplete. The CPU
difference at 1,000 concurrent is the larger and steadier signal.

## Conclusions

These are the statements the servlet-stack design rests on (spec section 1).

1. **Database reads:** JDBC on virtual threads was never worse than R2DBC on WebFlux at the same
   pool size and similar CPU, but the margin depends on the reactive build. Ratio of requests/s
   (virtual over reactive) at 50, 500 and 2,000 concurrent:

   | | Run 1 | Run 2 |
   |---|---|---|
   | against reactive Java 21 | 1.23, 1.57, 1.50 | 1.09, 1.25, 1.22 |
   | against reactive Java 17 | 1.04, 0.99, 1.02 (a tie) | 1.33, 1.43, 1.20 |

   Reactive Java 21 was the weaker build in run 1. Reactive Java 17 tied virtual threads in run 1
   and lost to them in run 2.
2. **API calls at normal load:** a tie at 100 and 1,000 concurrent (about 960 to 970 and 9,750 to
   9,855 requests/s in both runs). At 4,000 in flight, reactive kept lower CPU and memory (MVC with
   the JDK client used 2.67 to 3.20 times the CPU and 1.42 to 1.48 times the memory across both runs and both concurrency levels).
3. **Between the viable options, the concurrency model moved the numbers less than other
   choices:** comparing virtual threads with reactive, the HTTP client (JDK against Reactor
   Netty) and the pool sizes (WebClient default pool, JDBC and R2DBC pool sizes) changed results
   more than the model did.
4. **Platform threads are not viable for waiting work:** MVC without virtual threads stalled at
   1,952 requests/s at 1,000 concurrent on the 100 ms call in run 1 (9,791 with virtual threads,
   about 5 times more) and 1,936 at 4,000.
5. **Memory:** reactive stayed near 0.9 GB; virtual threads reached 1.2 to 1.4 GB at high
   concurrency, both with the same 1 GB heap.

## Rerun

Build the four apps with the wrapper in `bench/`, then run the driver:

```bash
cd bench
./gradlew build                       # builds reactive/, mvc/, stub/, loadgen/
export JAVA17=/path/to/jdk17/bin/java JAVA21=/path/to/jdk21/bin/java
python3 run.py                        # all approaches, writes results.csv next to run.py
python3 run.py mvc-virtual-java21     # only the named approaches
python3 exp.py                        # pool experiments, writes experiments.csv
```

`run.py` reads these environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `WARMUP` | 10 | warm-up seconds before measuring |
| `DURATION` | 30 | measured seconds |
| `OUT` | `results.csv` | output file name (appended to) |
| `REVERSE` | unset | when set, run the approaches in reverse order |
| `JAVA17`, `JAVA21` | `java` | JDK binaries for the reactive-java17 and Java 21 runs |

Database setup (the apps read `localhost:5434`, database, user and password all `bench`; the
MVC and reactive `application.properties` carry these):

```bash
docker run -d --name bench-pg -p 5434:5432 \
  -e POSTGRES_DB=bench -e POSTGRES_USER=bench -e POSTGRES_PASSWORD=bench postgres:17-alpine
docker exec -i bench-pg psql -U bench -d bench < bench/db.sql
```

`bench/db.sql` creates the `patient` table and seeds 10,000 rows. It was written from the
original container's schema; the seed reproduces its rows exactly (`Patient N`, birth date
1950-01-01 plus N days). Ports 8080 and 9000 must be free. Run 2 was
`OUT=results-run2.csv REVERSE=1 python3 run.py`.

## Files

- `data/`: the CSVs above.
- `bench/`: the benchmark source (`reactive/`, `mvc/`, `stub/`, `loadgen/`, `run.py`, `exp.py`, `db.sql`).
- `page.html`: the published page that narrates the result.
