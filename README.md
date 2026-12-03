# Lab 13 Starter: campusreserve-walkup

`campusreserve-walkup` is the CampusReserve service behind the lobby kiosks. Your team
maintains it, as you did the refunds service in Lab 12.

Someone walks up to a kiosk and asks to use a room right away for some number of minutes. If
the room is free over that window they get it. If it is already held, they go on that
room's waitlist. A booking also gets a receipt, which the printer next to the kiosk
fetches from the service.
Everything else is kept in memory.

## Build and test

```
mvn test
```

Everything should pass. If the build itself fails, see `SETUP.md`.

## Run it

```
mvn -q package
java -jar target/campusreserve-walkup.jar
```

It prints one line when it comes up:

```
campusreserve-walkup listening on 8080
```

Set `PORT` to listen somewhere else. Stop it with Ctrl-C.

## The API

`GET /api/rooms` lists the rooms the lobby can hand out.

```
curl localhost:8080/api/rooms
```

`POST /api/walkup` takes a walk-up. The body is a JSON object with `room` (a room id from
the catalog), `name` (who is asking), and an optional
`minutes` (how long they want it). `minutes` defaults to 60.

```
curl -X POST localhost:8080/api/walkup \
  -H 'Content-Type: application/json' \
  -d '{"room":"WEH-5202","name":"Ana","minutes":45}'
```

The reply is `202 Accepted` with the request id. The body's `disposition` field is
`booked` when the room was free and `waitlisted` when it was already held. A booking's
reply also has the receipt's file name in `receipt`.

`GET /api/receipts/<file>` returns a receipt to the printer.

```
curl localhost:8080/api/receipts/wr-1a2b3c4d.txt
```

Receipts are files in `receipts/` (or wherever `RECEIPT_DIR` points), which the service
creates when it starts.

## Where things are

- `src/main/java/edu/cmu/cs214/walkup/domain/`: `Room`, `WalkupRequest`, `Booking`,
  `WaitlistEntry`
- `src/main/java/edu/cmu/cs214/walkup/store/`: the in-memory store and the room catalog
- `src/main/java/edu/cmu/cs214/walkup/service/`: `WalkupService`, the book-or-waitlist
  decision, and the `WalkupResult` it returns
- `src/main/java/edu/cmu/cs214/walkup/receipts/`: receipt files
- `src/main/java/edu/cmu/cs214/walkup/platform/`: the client that passes bookings on to
  the rest of CampusReserve
- `src/main/java/edu/cmu/cs214/walkup/ServiceMain.java`: routes and the JSON on the wire
- `src/main/java/edu/cmu/cs214/walkup/traffic/`: the traffic runner (sends a batch of
  kiosk walk-ups)
- `src/test/java/edu/cmu/cs214/walkup/`: the tests
- `spotbugs-security.xml`: limits the security scan to security findings
- Setup and the scan: `SETUP.md`

See the Lab 13 handout on the course page for the milestones you show a TA.

## Tools used

Claude Code (desktop app, Code tab, v2.1.334) with Claude Opus 5.5 (`claude-opus-5-5`).
