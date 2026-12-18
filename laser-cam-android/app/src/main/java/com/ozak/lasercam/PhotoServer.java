package com.ozak.lasercam;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Minimal LAN HTTP server, one request per connection, served only while the app is in the foreground.
 * GET /v1/photo (new still, image/jpeg), GET /v1/status (JSON) and GET /v1/read (DataMatrix codes at given places, JSON).
 * With a token, every request needs "Authorization: Bearer <token>"; the token is never logged or returned.
 * With token == null the server is open: any device on the same network can take photos (owner decision for the test phase).
 */
final class PhotoServer {
    static final int PORT = 8765;
    interface Source { CameraController.Photo photo() throws Exception; String statusJson(); void onRequest(String line); }

    private final Source source; private final byte[] token;
    private volatile ServerSocket socket; private Thread thread;

    PhotoServer(Source source, String token) { this.source = source; this.token = token == null ? null : ("Bearer " + token).getBytes(StandardCharsets.US_ASCII); }

    void start() throws IOException {
        ServerSocket s = new ServerSocket(); s.setReuseAddress(true); s.bind(new InetSocketAddress(PORT)); socket = s;
        thread = new Thread(() -> { while (!s.isClosed()) { try (Socket c = s.accept()) { handle(c); } catch (IOException ignored) { } } }, "photo-server");
        thread.start();
    }

    void stop() { try { if (socket != null) socket.close(); } catch (IOException ignored) { } socket = null; }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(); int ch;
        while ((ch = in.read()) != -1) { if (ch == '\n') break; if (ch != '\r') b.write(ch); if (b.size() > 8192) throw new IOException("line too long"); }
        if (ch == -1 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    private void handle(Socket c) throws IOException {
        c.setSoTimeout(20000);
        InputStream in = new BufferedInputStream(c.getInputStream()); OutputStream out = c.getOutputStream();
        String request = readLine(in); if (request == null) return;
        String auth = null; String line; int headers = 0;
        while ((line = readLine(in)) != null && !line.isEmpty()) { if (++headers > 100) { send(out, 431, "text/plain", "headers", null); return; } int i = line.indexOf(':'); if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase("Authorization")) auth = line.substring(i + 1).trim(); }
        String[] parts = request.split(" "); String method = parts.length > 0 ? parts[0] : "", path = parts.length > 1 ? parts[1] : "";
        String query = ""; int q = path.indexOf('?'); if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
        boolean ok = token == null || auth != null && MessageDigest.isEqual(auth.getBytes(StandardCharsets.US_ASCII), token);
        source.onRequest(method + " " + path + (ok ? "" : " (unauthorized)") + " from " + c.getInetAddress().getHostAddress());
        if (!ok) { send(out, 401, "application/json", "{\"error\":\"unauthorized\"}", null); return; }
        if (!"GET".equals(method)) { send(out, 405, "application/json", "{\"error\":\"method not allowed\"}", null); return; }
        if ("/v1/status".equals(path)) { send(out, 200, "application/json", source.statusJson(), null); return; }
        if ("/v1/photo".equals(path)) {
            CameraController.Photo p;
            try { p = source.photo(); }
            catch (IllegalStateException e) { send(out, 409, "application/json", "{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}", null); return; }
            catch (Exception e) { send(out, 500, "application/json", "{\"error\":\"" + e.getClass().getSimpleName() + "\"}", null); return; }
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US); f.setTimeZone(TimeZone.getTimeZone("UTC"));
            String extra = "X-Captured-Utc: " + f.format(new Date(p.capturedMillis)) + "\r\nX-Focus-Diopters: " + (p.focusDiopters == null ? "unknown" : String.format(Locale.US, "%.4f", p.focusDiopters)) + "\r\nX-Lens-Id: " + CameraController.CAMERA_ID + "\r\nCache-Control: no-store\r\n";
            sendBytes(out, 200, "image/jpeg", p.jpeg, extra); return;
        }
        if ("/v1/read".equals(path)) { read(out, query); return; }
        send(out, 404, "application/json", "{\"error\":\"not found\"}", null);
    }

    /**
     * GET /v1/read?c=cx,cy,size,angle,modules[&c=...]  (at most 20 codes)
     * One new photo, then each code is read at the given place. Coordinates are pixels of the same
     * 4000x3000 frame that /v1/photo returns; size is the symbol side without quiet zone; angle is in
     * degrees, clockwise in the image (y down); modules is the symbol size, e.g. 16 for 16x16.
     * The given place may be off by up to about 4 px, 12 % in size and 8 degrees.
     */
    private void read(OutputStream out, String query) throws IOException {
        java.util.List<CodeReader.Spec> specs = new java.util.ArrayList<>();
        try {
            for (String pair : query.split("&")) {
                if (!pair.startsWith("c=")) continue;
                String[] f = java.net.URLDecoder.decode(pair.substring(2), "UTF-8").split(",");
                if (f.length != 5) throw new IllegalArgumentException("each c needs cx,cy,size,angle,modules");
                double cx = Double.parseDouble(f[0]), cy = Double.parseDouble(f[1]), size = Double.parseDouble(f[2]), ang = Double.parseDouble(f[3]); int n = Integer.parseInt(f[4].trim());
                if (n < 10 || n > 26 || n % 2 != 0) throw new IllegalArgumentException("modules must be an even number from 10 to 26");
                if (!(size >= 8 && size <= 400) || !(cx >= 0 && cx < CameraController.WIDTH) || !(cy >= 0 && cy < CameraController.HEIGHT) || Double.isNaN(ang)) throw new IllegalArgumentException("place outside the photo");
                specs.add(new CodeReader.Spec(cx, cy, size, ang, n));
            }
            if (specs.isEmpty()) throw new IllegalArgumentException("give at least one c=cx,cy,size,angle,modules");
            if (specs.size() > 20) throw new IllegalArgumentException("at most 20 codes per request");
        } catch (IllegalArgumentException e) { send(out, 400, "application/json", "{\"error\":" + CodeReader.quote(e.getMessage() == null ? "bad request" : e.getMessage()) + "}", null); return; }
        CameraController.Photo p;
        try { p = source.photo(); }
        catch (IllegalStateException e) { send(out, 409, "application/json", "{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}", null); return; }
        catch (Exception e) { send(out, 500, "application/json", "{\"error\":\"" + e.getClass().getSimpleName() + "\"}", null); return; }
        StringBuilder b = new StringBuilder(512);
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US); f.setTimeZone(TimeZone.getTimeZone("UTC"));
        b.append("{\"captured_utc\":\"").append(f.format(new Date(p.capturedMillis))).append("\",\"focus_diopters\":").append(p.focusDiopters == null ? "null" : String.format(Locale.US, "%.4f", p.focusDiopters)).append(",\"codes\":[");
        try {
            android.graphics.BitmapRegionDecoder decoder = android.graphics.BitmapRegionDecoder.newInstance(p.jpeg, 0, p.jpeg.length, false);
            try {
                for (int i = 0; i < specs.size(); i++) {
                    CodeReader.Spec s = specs.get(i);
                    int margin = (int) (s.size * 0.8) + 8, x0 = Math.max(0, (int) (s.cx - s.size / 2 - margin)), y0 = Math.max(0, (int) (s.cy - s.size / 2 - margin));
                    int x1 = Math.min(decoder.getWidth(), (int) (s.cx + s.size / 2 + margin)), y1 = Math.min(decoder.getHeight(), (int) (s.cy + s.size / 2 + margin));
                    android.graphics.Bitmap crop = decoder.decodeRegion(new android.graphics.Rect(x0, y0, x1, y1), null);
                    int w = crop.getWidth(), h = crop.getHeight(); int[] px = new int[w * h]; crop.getPixels(px, 0, w, 0, 0, w, h); crop.recycle();
                    float[] grey = new float[w * h];
                    for (int k = 0; k < px.length; k++) { int c = px[k]; grey[k] = (c >> 16 & 255) * 0.299f + (c >> 8 & 255) * 0.587f + (c & 255) * 0.114f; }
                    if (i > 0) b.append(',');
                    b.append(new CodeReader(grey, w, h, x0, y0).read(s).json(i));
                }
            } finally { decoder.recycle(); }
        } catch (Exception e) { send(out, 500, "application/json", "{\"error\":\"read failed: " + e.getClass().getSimpleName() + "\"}", null); return; }
        b.append("]}");
        send(out, 200, "application/json", b.toString(), "Cache-Control: no-store\r\n");
    }

    private static String reason(int code) { switch (code) { case 200: return "OK"; case 401: return "Unauthorized"; case 404: return "Not Found"; case 400: return "Bad Request"; case 405: return "Method Not Allowed"; case 409: return "Conflict"; case 431: return "Request Header Fields Too Large"; default: return "Error"; } }

    private static void send(OutputStream out, int code, String type, String body, String extra) throws IOException { sendBytes(out, code, type, body.getBytes(StandardCharsets.UTF_8), extra); }

    private static void sendBytes(OutputStream out, int code, String type, byte[] body, String extra) throws IOException {
        String head = "HTTP/1.1 " + code + " " + reason(code) + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n" + (extra == null ? "" : extra) + "\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII)); out.write(body); out.flush();
    }
}
