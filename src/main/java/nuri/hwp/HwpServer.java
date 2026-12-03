package nuri.hwp;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import kr.dogfoot.hwplib.object.HWPFile;
import kr.dogfoot.hwplib.object.bodytext.Section;
import kr.dogfoot.hwplib.object.bodytext.control.Control;
import kr.dogfoot.hwplib.object.bodytext.control.ControlTable;
import kr.dogfoot.hwplib.object.bodytext.control.ControlType;
import kr.dogfoot.hwplib.object.bodytext.control.table.Cell;
import kr.dogfoot.hwplib.object.bodytext.control.table.Row;
import kr.dogfoot.hwplib.object.bodytext.paragraph.Paragraph;
import kr.dogfoot.hwplib.object.bodytext.paragraph.ParagraphList;
import kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPChar;
import kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPCharControlChar;
import kr.dogfoot.hwplib.object.bodytext.paragraph.text.HWPCharNormal;
import kr.dogfoot.hwplib.reader.HWPReader;
import kr.dogfoot.hwplib.writer.HWPWriter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 한글(.hwp) 일지 양식의 표 칸을 읽고 빈 칸을 채워 돌려주는 작은 HTTP 서버.
 *
 * POST /tables  본문: hwp 파일 바이트 → {"tables":[{"index":1,"rows":[[{"id":1,"text":""}]]}]}
 * POST /fill    본문: {"file":"base64","fills":[{"id":1,"text":"..."}]} → 채운 hwp 파일
 */
public final class HwpServer {
    private static final int MAX_BYTES = 6 * 1024 * 1024;
    private static final int MAX_CELLS = 400;
    private static final int MAX_CELL_TEXT = 80;
    private static final Gson GSON = new Gson();
    private static final byte[] SECRET = System.getenv().getOrDefault("HWP_SECRET", "").getBytes(StandardCharsets.UTF_8);

    private HwpServer() {
    }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/health", exchange -> send(exchange, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null));
        server.createContext("/tables", exchange -> handle(exchange, HwpServer::tables));
        server.createContext("/fill", exchange -> handle(exchange, HwpServer::fill));
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();
        System.out.println("hwp-server listening on " + port);
    }

    private interface Handler {
        Reply run(byte[] body) throws Exception;
    }

    private record Reply(String type, byte[] body, Map<String, String> headers) {
    }

    private static final class UserError extends Exception {
        UserError(String message) {
            super(message);
        }
    }

    private static void handle(HttpExchange exchange, Handler handler) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendError(exchange, 405, "POST로 보내 주세요.");
                return;
            }
            if (SECRET.length > 0) {
                String given = exchange.getRequestHeaders().getFirst("X-Hwp-Secret");
                byte[] bytes = given == null ? new byte[0] : given.getBytes(StandardCharsets.UTF_8);
                if (!MessageDigest.isEqual(SECRET, bytes)) {
                    sendError(exchange, 401, "인증되지 않은 요청입니다.");
                    return;
                }
            }
            byte[] body = readBody(exchange.getRequestBody());
            Reply reply = handler.run(body);
            send(exchange, 200, reply.type(), reply.body(), reply.headers());
        } catch (UserError error) {
            sendError(exchange, 400, error.getMessage());
        } catch (Exception error) {
            error.printStackTrace();
            sendError(exchange, 422, "한글 파일을 처리하지 못했습니다. 손상되었거나 배포용·암호 문서인지 확인해 주세요.");
        } finally {
            exchange.close();
        }
    }

    private static byte[] readBody(InputStream input) throws IOException, UserError {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > MAX_BYTES) throw new UserError("파일이 너무 큽니다.");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("error", message);
        send(exchange, status, "application/json", GSON.toJson(json).getBytes(StandardCharsets.UTF_8), null);
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body, Map<String, String> headers) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type.startsWith("application/json") ? "application/json; charset=utf-8" : type);
        if (headers != null) headers.forEach((key, value) -> exchange.getResponseHeaders().set(key, value));
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static HWPFile read(byte[] bytes) throws Exception {
        if (bytes.length == 0) throw new UserError("파일이 비어 있습니다.");
        HWPFile file = HWPReader.fromInputStream(new ByteArrayInputStream(bytes));
        if (file == null) throw new UserError("한글 파일을 읽지 못했습니다.");
        if (file.getFileHeader().hasPassword()) throw new UserError("암호가 걸린 한글 파일은 채울 수 없습니다.");
        return file;
    }

    private static Reply tables(byte[] body) throws Exception {
        Walk walk = new Walk(read(body));
        if (walk.cells.isEmpty()) throw new UserError("채울 수 있는 빈 칸을 찾지 못했습니다. 표로 된 일지 양식인지 확인해 주세요.");
        JsonObject json = new JsonObject();
        json.add("tables", walk.tables);
        return new Reply("application/json", GSON.toJson(json).getBytes(StandardCharsets.UTF_8), null);
    }

    private static Reply fill(byte[] body) throws Exception {
        JsonObject request = GSON.fromJson(new String(body, StandardCharsets.UTF_8), JsonObject.class);
        if (request == null || !request.has("file") || !request.has("fills")) throw new UserError("file과 fills가 필요합니다.");
        byte[] bytes = Base64.getDecoder().decode(request.get("file").getAsString());
        HWPFile file = read(bytes);
        Walk walk = new Walk(file);

        int count = 0;
        for (JsonElement element : request.getAsJsonArray("fills")) {
            JsonObject fill = element.getAsJsonObject();
            Cell cell = walk.cells.get(fill.get("id").getAsInt());
            String text = fill.has("text") ? fill.get("text").getAsString().replace("\r\n", "\n").replace('\r', '\n').strip() : "";
            if (cell == null || text.isEmpty()) continue;
            if (fillCell(cell, text)) count++;
        }
        if (count == 0) throw new UserError("양식에 넣을 칸을 정하지 못했습니다.");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HWPWriter.toStream(file, out);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Filled-Count", String.valueOf(count));
        return new Reply("application/x-hwp", out.toByteArray(), headers);
    }

    private static String paragraphText(Paragraph paragraph) throws Exception {
        if (paragraph.getText() == null) return "";
        String text = paragraph.getNormalString();
        return text == null ? "" : text;
    }

    private static String cellText(Cell cell) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Paragraph paragraph : cell.getParagraphList().getParagraphs()) {
            sb.append(paragraphText(paragraph)).append(' ');
        }
        return sb.toString().replaceAll("[\\s\\u0000-\\u001f]+", " ").strip();
    }

    private static List<ControlTable> tablesIn(Paragraph paragraph) {
        List<ControlTable> found = new ArrayList<>();
        if (paragraph.getControlList() == null) return found;
        for (Control control : paragraph.getControlList()) {
            if (control.getType() == ControlType.Table) found.add((ControlTable) control);
        }
        return found;
    }

    /** 빈 칸 첫 문단에 글자를 넣습니다. 줄 배치 정보는 지워서 한글이 다시 계산하게 합니다. */
    private static boolean fillCell(Cell cell, String text) {
        ParagraphList list = cell.getParagraphList();
        if (list.getParagraphCount() == 0) return false;
        Paragraph paragraph = list.getParagraph(0);
        if (paragraph.getText() == null) paragraph.createText();
        ArrayList<HWPChar> chars = paragraph.getText().getCharList();
        chars.removeIf(ch -> ch.getCode() == 0x0d);

        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            if (index > 0) chars.add(new HWPCharControlChar(0x0a));
            String line = lines[index];
            for (int at = 0; at < line.length(); at++) {
                char ch = line.charAt(at);
                if (ch < 0x20) continue;
                HWPCharNormal normal = new HWPCharNormal();
                normal.setCode((short) ch);
                chars.add(normal);
            }
        }
        HWPCharNormal end = new HWPCharNormal();
        end.setCode((short) 0x0d);
        chars.add(end);

        if (paragraph.getCharShape() == null) {
            paragraph.createCharShape();
            paragraph.getCharShape().addParaCharShape(0, 0);
        }
        paragraph.deleteLineSeg();
        return true;
    }

    /** 문서의 표를 차례로 돌며 빈 칸에 번호를 붙입니다. 같은 파일이면 같은 번호가 나옵니다. */
    private static final class Walk {
        final JsonArray tables = new JsonArray();
        final Map<Integer, Cell> cells = new LinkedHashMap<>();
        private int nextId = 1;

        Walk(HWPFile file) throws Exception {
            for (Section section : file.getBodyText().getSectionList()) {
                for (int index = 0; index < section.getParagraphCount(); index++) {
                    for (ControlTable table : tablesIn(section.getParagraph(index))) table(table);
                }
            }
        }

        private void table(ControlTable table) throws Exception {
            JsonArray rows = new JsonArray();
            List<ControlTable> nested = new ArrayList<>();
            for (Row row : table.getRowList()) {
                JsonArray cellsJson = new JsonArray();
                for (Cell cell : row.getCellList()) {
                    boolean hasNested = false;
                    for (Paragraph paragraph : cell.getParagraphList().getParagraphs()) {
                        List<ControlTable> inner = tablesIn(paragraph);
                        if (!inner.isEmpty()) {
                            hasNested = true;
                            nested.addAll(inner);
                        }
                    }
                    String text = cellText(cell);
                    JsonObject json = new JsonObject();
                    if (text.isEmpty() && !hasNested && cells.size() < MAX_CELLS) {
                        int id = nextId++;
                        cells.put(id, cell);
                        json.addProperty("id", id);
                        json.addProperty("text", "");
                    } else {
                        json.addProperty("text", text.length() > MAX_CELL_TEXT ? text.substring(0, MAX_CELL_TEXT) : text);
                    }
                    cellsJson.add(json);
                }
                if (!cellsJson.isEmpty()) rows.add(cellsJson);
            }
            if (!rows.isEmpty()) {
                JsonObject json = new JsonObject();
                json.addProperty("index", tables.size() + 1);
                json.add("rows", rows);
                tables.add(json);
            }
            for (ControlTable inner : nested) table(inner);
        }
    }
}
