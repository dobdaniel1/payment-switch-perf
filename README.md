# payment-switch-perf

[![perf](https://github.com/dobdaniel1/payment-switch-perf/actions/workflows/ci.yml/badge.svg)](https://github.com/dobdaniel1/payment-switch-perf/actions/workflows/ci.yml)
![jmeter](https://img.shields.io/badge/JMeter-5.6.3-d22128)
![java](https://img.shields.io/badge/java-17%2B-orange)

Performance tests for a card payment switch, in Apache JMeter, run by Maven and gated on service level objectives.

The system under test is [payment-switch-simulator](https://github.com/dobdaniel1/payment-switch-simulator), backed by PostgreSQL. One parameterised test plan drives realistic card traffic at a fixed rate, and a JUnit check reads the JMeter dashboard afterwards and fails the build when latency, error rate or throughput miss their targets.

## What it found

The first 3 minute run at 50 transactions per second failed 0.5% of requests, and the error rate climbed steadily through the run. All 82 failures traced back to one defect:

- The switch built each RRN (retrieval reference number) from the hour stamp plus **6 random digits**, in a unique column. With a million possible values per hour, collisions follow the birthday problem: about 39 expected for this run's 8,870 transactions; 37 seen.
- On a collision the code assumed any integrity error meant a duplicate request, found no original, and answered **HTTP 500**. Uvicorn then closed the connection, failing the client's next request too.
- Collisions grow with the square of volume, so at a steady 50 TPS about 1 in 6 transactions would fail by the end of each hour. The 55 unit tests at 99% coverage could not see it.

The fix in the switch now builds RRNs from a PostgreSQL sequence and only treats the terminal and STAN constraint as a duplicate. The first version of the fix used a single counter row that each transaction locked until commit. At 50 TPS it performed the same as the final version, with sessions waiting on the lock in 1% of samples. Under the spike profile they waited in 88% of samples, throughput fell by 10% and the purchase median rose from 303 to 445 ms. A sequence needs no lock, so it replaced the counter row.

A/B on the same machine, 3 minutes at 50 TPS each:

| | Before fix | After fix |
|---|---|---|
| Errors | 75 (0.47%) | 0 |
| Median, all requests | 5 ms | 6 ms |
| p95, all requests | 12 ms | 17 ms |
| Max | 1,783 ms | 844 ms |

## Workload

Each thread is a terminal (`LT100001`, `LT100002`, ...) with its own STAN counter, so every request is a new transaction unless it is meant to be a retry. A purchase that comes back `200` instead of `201` fails, which catches STAN collisions in the test itself.

Every 20 transactions per thread follow a fixed pattern, so the mix is exact rather than random and a short smoke run still covers every flow:

| Share | Flow | Checks |
|---|---|---|
| 60% | Approved purchase, then fetch it | 201, response code 00; fetched status APPROVED |
| 10% | Declined purchase (amount ending in 51) | 201, response code 51 |
| 10% | Refund | 201, response code 00 |
| 15% | Purchase, then reversal | status REVERSED |
| 5% | Purchase, then the terminal retries it | 200, same transaction id, `duplicate: true` |

Cards are public test numbers (Visa, Mastercard including the 2-series, and Verve), so traffic spreads across host-a, host-b and host-d. The rate is set by a Constant Throughput Timer on the start of each transaction, so `tps` means card transactions per second, not HTTP requests (each transaction is about 1.8 requests).

## Profiles

| Profile | Command | Shape | Pass criteria per flow |
|---|---|---|---|
| smoke | `mvn verify` | 1 terminal, 5 TPS, 20 s | 0 errors, p50 25 ms, p95 250 ms, p99 1 s, 90% of target rate |
| load | `mvn verify -Pload` | 20 terminals, 50 TPS, 3 min | same |
| failover | `mvn verify -Pfailover` | load with host-a timing out, so Visa fails over to host-c | same |
| spike | `mvn verify -Pspike` | 100 terminals in 5 s, 150 TPS, 1 min | 0 errors, p50 300 ms, p95 1 s, p99 2 s, 80% of target rate |
| soak | `mvn verify -Psoak` | 10 terminals, 20 TPS, 30 min | same as load |

The median is the sensitive check. p95 and p99 leave room for short stalls on a shared test machine or CI runner, which on this machine pushed the p95 of single 15 second windows to 300 ms while the median stayed at 6 ms.

Any value can be overridden, for example `mvn verify -Pload -Dperf.tps=80 -Dswitch.host=10.0.0.5 -Dswitch.operatorKey=...`. Requests use the switch's operator key, `local-operator-key` by default.

## Results

Apple M1, 8 cores, switch and PostgreSQL in Docker Desktop, one uvicorn worker.

| Profile | Requests | Errors | Achieved rate | p50 | p95 | p99 |
|---|---|---|---|---|---|---|
| smoke | 184 | 0 | 5.2 TPS | 16 ms | 20 ms | 24 ms |
| load | 16,170 | 0 | 49.9 TPS (89.7 req/s) | 6 ms | 8 ms | 77 ms |
| failover | 10,629 | 0 | 49.2 TPS | 6 ms | 10 ms | 687 ms |
| spike | 15,402 | 0 | 142.6 TPS (254.8 req/s) | 179 ms | 488 ms | 627 ms |
| soak | 64,678 | 0 | 20.0 TPS | 11 ms | 14 ms | 71 ms |

Latency is the worst flow in each run. During failover every Visa transaction showed two attempts and was approved by host-c, while Mastercard and Verve traffic stayed on host-b and host-d. Over the 30 minute soak, the purchase median stayed at 10 to 11 ms and p95 at 14 to 15 ms in every 5 minute window, and the API container grew from about 70 to 79 MiB, so there is no sign of drift or leaks.

**Capacity knee:** at about 140 TPS (256 requests per second) the single uvicorn worker saturates and the median rises from 6 ms to about 145 ms, with no errors. The spike profile checks exactly that: slower under a burst is acceptable, failing is not.

## How the gate works

The JMeter Maven plugin downloads JMeter, runs the plan headless and writes the HTML dashboard. Failsafe then runs [`SloIT`](src/test/java/io/github/dobdaniel1/perf/SloIT.java) against the dashboard's `statistics.json`:

- every flow ran at least once
- each flow's error rate is within budget (zero by default)
- each flow's p50, p95 and p99 are within the objectives
- the switch sustained the target transaction rate
- setup and teardown calls did not fail

Old results are deleted at the start of every build, so a stale report can never pass.

## Run locally

Start the switch:

```bash
git clone https://github.com/dobdaniel1/payment-switch-simulator
cd payment-switch-simulator && docker compose up -d --build --wait
```

Run a profile (Java 17+, Maven; JMeter is downloaded by the build):

```bash
mvn verify               # smoke
mvn verify -Pload
```

The report is in `target/jmeter/reports/switch/index.html`. The run resets the switch's data first (`/v1/admin/reset`); pass `-Dswitch.reset=false` against a shared environment.

## Project layout

```
src/test/jmeter/
  switch.jmx       the test plan: setup, card traffic, teardown
  cards.csv        public test cards
src/test/java/
  .../SloIT.java   service level checks on the JMeter dashboard
pom.xml            profiles, load shape and objectives
```

The plan uses only built-in JMeter elements, with no Groovy, so it runs on any JDK that JMeter supports.

## CI

Every push starts the switch with PostgreSQL and runs the smoke profile. The heavier profiles run on demand from the Actions tab, because shared runners are too noisy for strict latency gates. The JMeter dashboard is uploaded as an artifact on every run.

## License

MIT
