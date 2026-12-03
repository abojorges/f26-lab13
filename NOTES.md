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
