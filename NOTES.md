# Lab 13 notes

## Milestone 1: scan triage

Scan: `mvn compile spotbugs:check` (SpotBugs with FindSecBugs, security findings only), run
Dec 2, 2026 on `1c9f4e3`. 3 findings, `BUILD FAILURE`.

1. **`PATH_TRAVERSAL_IN` at `Receipts.java:46` (via `ServiceMain.java:171` → `:174`): real.** The file name is the decoded URL path of `GET /api/receipts/<file>`, which needs no login, so any client that can reach the service can send `..%2F` and read any file the service process can read.
2. **`PATH_TRAVERSAL_IN` at `Receipts.java:40`: false positive.** Its only caller (`ServiceMain.java:155`) passes a request id the server generates itself (`"wr-"` + 8 hex chars of a random UUID, `WalkupService.java:86`). The directory comes from the operator's `RECEIPT_DIR`, so no request field ever reaches this path.
3. **`PREDICTABLE_RANDOM` at `TrafficRunner.java:53`: false positive.** `java.util.Random` only shuffles names and picks rooms and durations in a load-test client run by hand (`mvn exec:java`). The service never calls it, and it never makes a secret, token, or id. Request ids already come from `UUID.randomUUID()`, which uses `SecureRandom`.

### Trace behind each verdict

- **Finding 1.** Source: `exchange.getRequestURI().getPath()` at `ServiceMain.java:171`.
  `URI.getPath()` decodes `%2F`, so `..%2Fpom.xml` arrives as `../pom.xml`. It goes unchecked
  through `receipts.read(fileName)` at `:174` into `Files.readAllBytes(Paths.get(dir, fileName))`
  at `Receipts.java:46`. `grep` finds no other caller of `read` in `src/main`.
- **Finding 2.** `grep` finds one caller of `Receipts.write` in `src/main`:
  `receipts.write(result.requestId(), ...)` at `ServiceMain.java:155`. `result.requestId()` is the
  `WalkupRequest` id built in `WalkupService.accept` (`:51–52`) from `newRequestId()` (`:86`).
  The request body's `room` and `name` reach only the receipt's contents, never its file name.
  The scanner flags it because it can't follow the value across the `String` parameter. (The
  pattern says "reads", but this line writes. FindSecBugs labels every non-constant `Paths.get`
  the same way.)
- **Finding 3.** `TrafficRunner` is only named as `exec-maven-plugin`'s `mainClass` in
  `pom.xml`. The jar's main class is `ServiceMain`, and nothing in `src/main` calls
  `TrafficRunner`.

## Milestone 2: exploit, fix, verify (finding 1)

The service was built with `mvn -q package` (26 tests pass) at `22dc5dc` and started from the
repo root with `java -jar target/campusreserve-walkup.jar`, so receipts live in `receipts/`.

### Request

```
curl -i 'localhost:8080/api/receipts/..%2Fpom.xml'
```

`curl -v` shows the line actually sent: `GET /api/receipts/..%2Fpom.xml HTTP/1.1`.

### Before the fix (Dec 3, 2026)

```
HTTP/1.1 200 OK
Date: Thu, 03 Dec 2026 14:37:51 GMT
Content-type: text/plain; charset=utf-8
Content-length: 2635

<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
...
```

The receipts route served the project's `pom.xml`, a file outside `receipts/`. The body is
2635 bytes, and `cmp` against `pom.xml` shows it is the whole file, byte for byte (cut here
after five lines).

Context from the same run:

- A real receipt still works. Booking WEH-5202 for Ana returned `202` with
  `"receipt":"wr-87ffa874.txt"`, and `curl -i localhost:8080/api/receipts/wr-87ffa874.txt`
  returned `200` with the receipt text.
- Without the encoding, curl squashes the path. `curl -v 'localhost:8080/api/receipts/../pom.xml'`
  sends `GET /api/pom.xml` and gets `404 {"error":"not found"}` from the catch-all route. That's
  why the attack needs `%2F`.
- Reach goes past the repo. Eight `..%2F` hops then `etc%2Fhosts` returned `200` with 213 bytes,
  the size of `/etc/hosts` (contents not pasted here). Any file the service process can read is
  exposed.

### The fix

`Receipts.read` now resolves the name against the absolute, normalized receipt directory. If the
normalized result's parent isn't that directory, it throws `NoSuchFileException`, before any file
is opened. The handler already maps `IOException` to `404 {"error":"no such receipt"}`, so
`ServiceMain` is unchanged, and a refused name looks the same as a missing one. I left
`Receipts.write` and `TrafficRunner` alone because findings 2 and 3 are false positives.

Tests, written first and run against the old code:

- `ReceiptsTest.readRefusesANameThatClimbsOutOfTheDirectory`: `read("../secret.txt")` must
  throw `IOException`.
- `ReceiptsTest.readRefusesAnAbsolutePath`: `read("<absolute path of secret.txt>")` must throw.
  This one already passes on the old code, because `Paths.get(dir, "/abs")` joins rather than
  replaces. It guards the fix, since `Path.resolve("/abs")` *would* replace.
- `ServiceMainTest.receiptPathCannotLeaveTheReceiptDirectory`: over HTTP,
  `GET /api/receipts/..%2Fsecret.txt` must be 404 and must not contain the secret. The setup now
  puts receipts in `tmp/receipts`, so there is a directory above them to plant `secret.txt` in.

| Run | Result |
|---|---|
| `mvn test` before the fix | 29 run, **2 failures**: `readRefusesANameThatClimbsOutOfTheDirectory` ("Expected java.io.IOException to be thrown, but nothing was thrown") and `receiptPathCannotLeaveTheReceiptDirectory` ("expected: <404> but was: <200>") |
| `mvn package` after the fix | 29 run, **0 failures**, `BUILD SUCCESS` |

### After the fix (Dec 3, 2026)

Rebuilt with `mvn package`, restarted with `java -jar target/campusreserve-walkup.jar`, and sent
the same request (`curl -v` shows the same `GET /api/receipts/..%2Fpom.xml HTTP/1.1` went out):

```
curl -i 'localhost:8080/api/receipts/..%2Fpom.xml'

HTTP/1.1 404 Not Found
Date: Thu, 03 Dec 2026 15:16:05 GMT
Content-type: application/json
Content-length: 27

{"error":"no such receipt"}
```

Same run:

- Eight `..%2F` hops to `etc%2Fhosts`: `404` (was `200`, 213 bytes).
- Absolute path `%2Fetc%2Fhosts`: `404`.
- A new booking (WEH-5202, Ana) returned `"receipt":"wr-7c73c8d2.txt"`, and fetching it returned
  `200` with the receipt text. The receipt `wr-87ffa874.txt` from the pre-fix run also still
  returns `200`. The printer's normal path works.

### What the scan says after the fix

`mvn compile spotbugs:check` now reports **2** findings: finding 2 (`Receipts.java:41`, one line
lower because of the new import) and finding 3. Finding 1 is gone, **but that is not evidence
the fix works.** In a scratch copy I removed the containment check, so `read` was
`Files.readAllBytes(Path.of(dir).toAbsolutePath().normalize().resolve(fileName).normalize())`,
which is still exploitable. The scan *also* reported only those 2 findings. FindSecBugs flags
`Paths.get(String, String...)` but not `Path.resolve`, so the finding disappears when that API
disappears, check or no check. The evidence that the fix works is the failing-then-passing tests
and the 200 → 404 response above.
