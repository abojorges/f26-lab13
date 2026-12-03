package edu.cmu.cs214.walkup;

import com.sun.net.httpserver.HttpServer;

import edu.cmu.cs214.walkup.platform.PlatformClient;
import edu.cmu.cs214.walkup.receipts.Receipts;
import edu.cmu.cs214.walkup.service.WalkupService;
import edu.cmu.cs214.walkup.store.InMemoryWalkupStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServiceMainTest {

    /** Receipts go in {@code tmp/receipts}, leaving room above them for a file they must not reach. */
    @TempDir
    Path tmp;

    private HttpServer server;
    private HttpClient client;

    @BeforeEach
    void startOnEphemeralPort() throws IOException {
        WalkupService service = new WalkupService(
                InMemoryWalkupStore.withLobbyRooms(), new PlatformClient(null));
        server = ServiceMain.start(
                0, service, new Receipts(tmp.resolve("receipts").toString()));
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stopServer() {
        ServiceMain.stop(server);
    }

    @Test
    void roomsListsRoomsWithCapacities() throws Exception {
        HttpResponse<String> response = get("/api/rooms");

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"id\":\"WEH-5202\""), response.body());
        assertTrue(response.body().contains("\"capacity\":120"), response.body());
    }

    @Test
    void firstWalkupIsAcceptedAndBooked() throws Exception {
        HttpResponse<String> response = walkup("GHC-4401", "Ana", 45);

        assertEquals(202, response.statusCode());
        assertTrue(response.body().contains("\"disposition\":\"booked\""), response.body());
        assertTrue(response.body().contains("\"requestId\":\"wr-"), response.body());
        assertTrue(response.body().contains("\"room\":\"GHC-4401\""), response.body());
    }

    @Test
    void secondWalkupForTheSameRoomIsAcceptedAndWaitlisted() throws Exception {
        walkup("GHC-4401", "Ana", 45);

        HttpResponse<String> response = walkup("GHC-4401", "Bo", 45);

        assertEquals(202, response.statusCode());
        assertTrue(response.body().contains("\"disposition\":\"waitlisted\""), response.body());
        assertTrue(response.body().contains("\"requestId\":\"wr-"), response.body());
    }

    @Test
    void bothOutcomesShareOneStatusCode() throws Exception {
        HttpResponse<String> first = walkup("POS-146", "Ana", 30);
        HttpResponse<String> second = walkup("POS-146", "Bo", 30);

        assertEquals(first.statusCode(), second.statusCode());
        assertEquals(202, first.statusCode());
    }

    @Test
    void bookingGetsAReceiptThePrinterCanFetch() throws Exception {
        HttpResponse<String> response = walkup("GHC-4401", "Ana", 45);
        String receipt = field(response.body(), "receipt");

        HttpResponse<String> printed = get("/api/receipts/" + receipt);

        assertEquals(200, printed.statusCode());
        assertTrue(printed.body().contains("Ana"), printed.body());
        assertTrue(printed.body().contains("Gates 4401"), printed.body());
    }

    @Test
    void waitlistedWalkupGetsNoReceipt() throws Exception {
        walkup("GHC-4401", "Ana", 45);

        HttpResponse<String> response = walkup("GHC-4401", "Bo", 45);

        assertFalse(response.body().contains("\"receipt\""), response.body());
    }

    @Test
    void unknownReceiptIsNotFound() throws Exception {
        assertEquals(404, get("/api/receipts/wr-00000000.txt").statusCode());
    }

    @Test
    void receiptPathCannotLeaveTheReceiptDirectory() throws Exception {
        Files.writeString(tmp.resolve("secret.txt"), "not a receipt");

        HttpResponse<String> response = get("/api/receipts/..%2Fsecret.txt");

        assertEquals(404, response.statusCode());
        assertFalse(response.body().contains("not a receipt"), response.body());
    }

    @Test
    void walkupForAnUnknownRoomIsNotFound() throws Exception {
        assertEquals(404, walkup("WEH-9999", "Ana", 30).statusCode());
    }

    @Test
    void walkupWithoutANameIsRejected() throws Exception {
        assertEquals(400, post("/api/walkup", "{\"room\":\"GHC-4401\"}").statusCode());
    }

    @Test
    void walkupWithAnImpossibleDurationIsRejected() throws Exception {
        assertEquals(400, walkup("GHC-4401", "Ana", 0).statusCode());
        assertEquals(400, walkup("GHC-4401", "Ana", 10_000).statusCode());
    }

    @Test
    void unknownPathIsNotFound() throws Exception {
        assertEquals(404, get("/api/nope").statusCode());
    }

    @Test
    void wrongMethodIsNotAllowed() throws Exception {
        assertEquals(405, post("/api/rooms", "{}").statusCode());
        assertEquals(405, get("/api/walkup").statusCode());
    }

    @Test
    void portDefaultsWhenEnvironmentValueIsMissingOrEmpty() {
        assertEquals(ServiceMain.DEFAULT_PORT, ServiceMain.readPort(null));
        assertEquals(ServiceMain.DEFAULT_PORT, ServiceMain.readPort(""));
        assertEquals(9090, ServiceMain.readPort("9090"));
    }

    private HttpResponse<String> walkup(String roomId, String name, int minutes) throws Exception {
        return post("/api/walkup", "{\"room\":\"" + roomId + "\",\"name\":\"" + name
                + "\",\"minutes\":" + minutes + "}");
    }

    private static String field(String body, String name) {
        return Json.stringField(body, name).orElseThrow(
                () -> new AssertionError("no " + name + " in " + body));
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + server.getAddress().getPort() + path);
    }
}
