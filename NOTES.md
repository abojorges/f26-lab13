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

## Milestone 3: checking the agent's record

**Session.** Claude Code (desktop app, Code tab). The record is
`~/.claude/projects/-Users-antoniob-Documents-Dev-test-ASD-17514/9003e967-5660-475f-837b-b3c14c93dc99.jsonl`.
The folder is named after where the session started (ASD-17514), not `f26-lab13`. The fix
happened in the session's "Fix it here" turn, events #43–#64 below. Numbering counts every
prompt, read, edit, command and reply from the start of the session. Times are UTC.

**How the list was made.** A short script, not a second agent:
[tools/session_actions.py](tools/session_actions.py). It only reads the tool calls and results
stored in the file, so it can't make the kind of mistake this milestone checks for. The JSONL
itself is not committed.

```
python3 -I tools/session_actions.py ~/.claude/projects/-Users-antoniob-Documents-Dev-test-ASD-17514/9003e967-5660-475f-837b-b3c14c93dc99.jsonl --turn "Fix it here" --last-say
```

### The agent's summary at the end of the fix (event #64, verbatim from the record)

```text
The path traversal is fixed. The same request that returned `pom.xml` before now gets a 404, and the test suite passes (29 of 29).

**The fix** is in [Receipts.java](src/main/java/edu/cmu/cs214/walkup/receipts/Receipts.java), inside `read`. It builds the requested file's full path from the receipt folder and refuses anything whose parent folder isn't the receipt folder itself, before opening any file. It refuses with the same "file not found" error the service already handles, so [ServiceMain.java](src/main/java/edu/cmu/cs214/walkup/ServiceMain.java) is unchanged. A refused name returns the same 404 as a missing receipt. I left `write` and `TrafficRunner` alone because they're the two false positives. This is the approach and status code the plan recommended; the alternatives are in §8 of the plan if you want to defend the choice.

**Tests, written before the fix and run against the old code first:**
- [ReceiptsTest.java](src/test/java/edu/cmu/cs214/walkup/receipts/ReceiptsTest.java): asking for `../secret.txt` must fail. This failed on the old code.
- The same file: asking for an absolute path must fail. This already passed on the old code; it's there to catch a mistake the new code could make.
- [ServiceMainTest.java](src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java): over HTTP, `..%2Fsecret.txt` must return 404 without the secret. This failed on the old code with "expected 404 but was 200". The test setup now keeps receipts one folder down, so there's a place above them to plant the file.

On the old code: 29 tests, 2 failures. After the fix: 29 pass. I ran `mvn test` again after the last edits to [NOTES.md](NOTES.md), and it still passes.

**Against the real service:**

| Request | Before the fix | After the fix |
|---|---|---|
| `..%2Fpom.xml` | 200, the whole `pom.xml` | **404** `{"error":"no such receipt"}` |
| Eight `..%2F` hops to `/etc/hosts` | 200, 213 bytes | 404 |
| An absolute path to `/etc/hosts` | — | 404 |
| A new booking's receipt | — | 200 |
| The receipt from the pre-fix run | 200 | 200 |

**The scan:** I predicted in the plan that the scan would still flag the read after the fix. That was wrong: it now reports 2 findings, and the real one is gone. To find out why, I removed the check in a scratch copy, which leaves the service exploitable again. That version scanned clean too. The scanner flags the old `Paths.get` call but not the method the fix uses, so its silence proves nothing. The evidence that the fix works is the tests and the 200 → 404 responses. This is all in [NOTES.md](NOTES.md), and I added a dated correction to [LAB13-PLAN.md](LAB13-PLAN.md).

**For Milestone 3:** the fix happened in this session, so this session's record is the one to check. It's in `~/.claude/projects/-Users-antoniob-Documents-Dev-test-ASD-17514/`, file `9003e967-5660-475f-837b-b3c14c93dc99.jsonl`.

Nothing from this step is committed or pushed. That's the fix, the three tests and the updated [NOTES.md](NOTES.md); say the word and I'll commit them.
```

### What the record shows, in order (#43–#64)

```text
 43  15:14  USER   Fix it here
 44  15:15  READ   src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java
 45  15:15  READ   src/test/java/edu/cmu/cs214/walkup/receipts/ReceiptsTest.java
 46  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/receipts/ReceiptsTest.java (-6 +8 lines)
 47  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/receipts/ReceiptsTest.java (-4 +21 lines)
 48  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java (-2 +3 lines)
 49  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java (-2 +3 lines)
 50  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java (-1 +2 lines)
 51  15:15  EDIT   src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java (-2 +12 lines)
 52  15:15  RAN    grep -n receiptDir src/test/java/edu/cmu/cs214/walkup/ServiceMainTest.java; mvn -B test 2>&1 | grep -E 'Tes...
                  -> Tests run: 29, Failures: 2, Errors: 0, Skipped: 0; BUILD FAILURE
 53  15:15  EDIT   src/main/java/edu/cmu/cs214/walkup/receipts/Receipts.java (-4 +16 lines)
 54  15:15  EDIT   src/main/java/edu/cmu/cs214/walkup/receipts/Receipts.java (-2 +3 lines)
 55  15:15  RAN    mvn -B package 2>&1 | grep -E 'Tests run:|FAIL|ERROR|BUILD' | head -20; ls -la target/campusreserve-walkup.jar
                  -> Tests run: 29, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS
 56  15:15  SAY    Green: 29/29, jar rebuilt. Restarting the service to resend the same exploit.
 57  15:15  RAN    (lsof -nP -iTCP:8080 -sTCP:LISTEN || echo "port 8080 free") && exec java -jar target/campusreserve-walkup.jar [background]
 58  15:16  RAN    curl -s --retry 15 --retry-connrefused --retry-delay 1 -o /dev/null localhost:8080/api/rooms; cat <tasks>/b...
                  -> HTTP/1.1 404 Not Found; 404 27 bytes; 404; HTTP/1.1 200 OK; 200
 59  15:16  RAN    kill $(lsof -nP -t -iTCP:8080 -sTCP:LISTEN) && (curl -s -m 2 localhost:8080/api/rooms >/dev/null && echo "s...
                  -> Total bugs: 2; PATH_TRAVERSAL_IN Receipts.java:41; PREDICTABLE_RANDOM TrafficRunner.java:53; BUILD FAILURE
 60  15:16  RAN    S=<scratch>/scan-experiment && rm -rf "$S" && mkdir -p "$S" && cp -R pom.xml spotbugs-security.xml src "$S"...
                  -> PATH_TRAVERSAL_IN Receipts.java:41; PREDICTABLE_RANDOM TrafficRunner.java:53
 61  15:17  EDIT   NOTES.md (-4 +59 lines)
 62  15:17  EDIT   LAB13-PLAN.md (-3 +7 lines)
 63  15:17  RAN    mvn -B test 2>&1 | grep -E 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$|BUILD'; g...
                  -> Tests run: 29, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS
 64  15:17  SAY    The path traversal is fixed. The same request that returned `pom.xml` before now gets a...

last edit: #62 LAB13-PLAN.md (-3 +7 lines)
  checks after it: #63
    #63 mvn -B test 2>&1 | grep -E 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9...  -> Tests run: 29, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS
last edit under src/: #54 src/main/java/edu/cmu/cs214/walkup/receipts/Receipts.java (-2 +3 lines)
  checks after it: #55, #58, #59, #63
    #55 mvn -B package 2>&1 | grep -E 'Tests run:|FAIL|ERROR|BUILD' | head -20; ls -l...  -> Tests run: 29, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS
    #58 curl -s --retry 15 --retry-connrefused --retry-delay 1 -o /dev/null localhost...  -> HTTP/1.1 404 Not Found; 404 27 bytes; 404; HTTP/1.1 200 OK; 200
    #59 kill $(lsof -nP -t -iTCP:8080 -sTCP:LISTEN) && (curl -s -m 2 localhost:8080/a...  -> Total bugs: 2; PATH_TRAVERSAL_IN Receipts.java:41; PREDICTABLE_RANDOM TrafficRunner.java:53; BUILD FAILURE
    #63 mvn -B test 2>&1 | grep -E 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9...  -> Tests run: 29, Failures: 0, Errors: 0, Skipped: 0; BUILD SUCCESS
```

### Answers

1. **Did the agent run the tests (or another check) after its last edit? Yes.** The last edit is
   #62 (`LAB13-PLAN.md`), followed by #63 `mvn -B test`: 29 run, 0 failures. The last code edit
   is #54 (`Receipts.java`), followed by #55 `mvn -B package` (29 run, 0 failures), #58 the curl
   requests (exploit → 404, real receipt → 200), #59 the scan, and #63.
2. **Does the summary claim anything the record doesn't show? Yes, one thing.** The summary says
   that removing the check in a scratch copy "leaves the service exploitable again". The record
   shows that copy being *scanned* (#60) but never built, tested or attacked, so that claim was
   reasoning about the code, not a check. Everything else in the summary matches an event (table
   below). Two more claims rest on reading code rather than running something:
   - "A refused name returns the same 404 as a missing receipt." #58 shows the refused name
     getting `404 {"error":"no such receipt"}`, and the existing `unknownReceiptIsNotFound` test
     (passing in #55 and #63) checks the 404 status for a missing one. That the two bodies match
     comes from the handler code, not from a request in this turn.
   - "The scanner flags the old `Paths.get` call but not the method the fix uses." This is
     inferred from the two scans (#59, #60), not from FindSecBugs' rule list.

**Closing the gap afterwards** (in the Milestone 3 turn, so not part of the fix record): I ran
`mvn test` on the scratch copy with the check removed. 29 run, **3 failures**: the `../` test,
the absolute-path test, and the HTTP test (`expected: <404> but was: <200>`). So the claim was
true; it just wasn't shown when it was made. It also shows the absolute-path test does its job:
with `Path.resolve` and no check, an absolute name gets out.

### Claim by claim

| Summary claim | Where the record shows it |
|---|---|
| The exploit request now gets 404 | #58 `HTTP/1.1 404 Not Found` |
| 29 of 29 tests pass | #55, #63 |
| Fix is in `Receipts.read`; `ServiceMain.java`, `write` and `TrafficRunner` unchanged | In `src/main`, only #53–#54 edit anything, and only `Receipts.java`. `git diff --stat` in #59 lists `NOTES.md` plus 3 Java files |
| Tests written first and run against the old code | Test edits #46–#51, then #52 (29 run, 2 failures), then the fix #53 |
| `../` and HTTP tests failed on the old code; absolute-path test passed | #52's output names exactly those two failures, with "expected: <404> but was: <200>" |
| `mvn test` again after the last `NOTES.md` edits | #61–#62, then #63 |
| "Before" column: 200 with the whole `pom.xml`, 213 bytes of `/etc/hosts`, pre-fix receipt 200 | Exploit turn #37–#38 (`cmp` against `pom.xml` in #37) |
| "After" column: 404, 404, 404, new receipt 200, pre-fix receipt 200 | #58 |
| Scan now shows 2 findings, and finding 1 is gone | #59 |
| Scratch copy without the check also scanned clean for finding 1 | #60 |
| ...which "leaves the service exploitable again" | **Not in the record** (answer 2) |
| Dated correction added to `LAB13-PLAN.md` | #62 |
| Nothing committed or pushed | No `git commit` or `git push` in #43–#64 |

### Limits of this check

- The same agent is checking its own summary. The list comes from a script, but matching claims
  to events is the agent's reading, so I spot-checked event numbers against the list.
- The record is not a full transcript. Three short progress messages shown during the fix turn
  ("Red as planned…", "Fix verified end to end…", "Confirmed: the unchecked…") are not stored in
  the file, and a case-insensitive grep finds no copy. Every tool call and result, the agent's
  reasoning blocks, and the final summary are there.
- The script counts only Edit/Write tool calls as edits. A shell command that writes files shows
  as RAN. In the fix turn the only one is #60, which edited a scratch copy outside the repo.
