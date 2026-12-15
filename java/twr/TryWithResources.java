import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Executable proof that try-with-resources closes the resource BEFORE catch runs, and
 * what that means for sending an error response. Every claim is an assert:
 *
 *   javac TryWithResources.java
 *   java -ea TryWithResources
 *
 * Without -ea the JVM skips every assert, so main() refuses to run.
 */
public class TryWithResources {

    static final List<String> log = new ArrayList<>();

    /** A resource that records when it opens and closes, and can fail on close. */
    static class Res implements AutoCloseable {
        final String name;
        final boolean failOnClose;
        boolean closed;

        Res(String name) {
            this(name, false);
        }

        Res(String name, boolean failOnClose) {
            this.name = name;
            this.failOnClose = failOnClose;
            log.add("open " + name);
        }

        @Override
        public void close() throws IOException {
            closed = true;
            log.add("close " + name);
            if (failOnClose) throw new IOException("close failed: " + name);
        }
    }

    /** Stands in for a client socket: writing after close() fails, like the real thing. */
    static class FakeSocket implements AutoCloseable {
        final StringBuilder sent = new StringBuilder();
        boolean closed;

        void send(String response) throws IOException {
            if (closed) throw new IOException("socket closed");
            sent.append(response);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** The "business logic": one path has a bug. */
    static String handle(String path) {
        if (path.equals("/boom")) throw new IllegalStateException("bug in handler");
        return "200 ok";
    }

    /** BROKEN: the error response is sent from the outer catch, after the socket closed. */
    static void serveBroken(FakeSocket sock, String path) {
        try (sock) {
            sock.send(handle(path));
        } catch (Exception e) {
            try {
                sock.send("500 internal error");
            } catch (IOException closed) {
                log.add("500 lost: " + closed.getMessage());
            }
        }
    }

    /** FIXED: decide the response inside the try, then send it once while the socket is open. */
    static void serveFixed(FakeSocket sock, String path) {
        try (sock) {
            String response;
            try {
                response = handle(path);
            } catch (RuntimeException e) {
                response = "500 internal error";
            }
            sock.send(response);
        } catch (IOException clientGone) {
            log.add("client gone");
        }
    }

    /** Pre-Java-7 style: the exception thrown by close() in finally replaces the real one. */
    static void oldStyle() throws IOException {
        Res conn = new Res("conn", true);
        try {
            throw new IllegalStateException("query failed");
        } finally {
            conn.close();
        }
    }

    static void show(String label) {
        System.out.println(label + ": " + String.join(" -> ", log));
    }

    public static void main(String[] args) throws Exception {
        boolean assertsOn = false;
        assert assertsOn = true; // only runs (and sets the flag) under -ea
        if (!assertsOn) {
            throw new IllegalStateException("run with assertions on: java -ea TryWithResources");
        }

        // 1. close() runs before catch, so inside catch the resource is already closed.
        log.clear();
        Res seen = null;
        try (Res a = new Res("a")) {
            seen = a;
            log.add("body throws");
            throw new IllegalStateException("boom");
        } catch (IllegalStateException e) {
            log.add("catch sees closed=" + seen.closed);
        } finally {
            log.add("finally");
        }
        assert log.equals(List.of("open a", "body throws", "close a", "catch sees closed=true",
                "finally")) : log;
        show("1 order");

        // 2. Several resources close in reverse order of declaration.
        log.clear();
        try (Res conn = new Res("conn"); Res stmt = new Res("stmt"); Res rows = new Res("rows")) {
            log.add("body");
        }
        assert log.equals(List.of("open conn", "open stmt", "open rows", "body",
                "close rows", "close stmt", "close conn")) : log;
        show("2 reverse close");

        // 3. If the body AND close() both throw, the body's exception wins and the
        //    close failure rides along as suppressed. Old try/finally loses the original.
        log.clear();
        Exception caught = null;
        try (Res conn = new Res("conn", true)) {
            throw new IllegalStateException("query failed");
        } catch (Exception e) {
            caught = e;
        }
        assert caught.getMessage().equals("query failed");
        assert caught.getSuppressed().length == 1;
        assert caught.getSuppressed()[0].getMessage().equals("close failed: conn");
        System.out.println("3 suppressed: primary='" + caught.getMessage() + "', suppressed='"
                + caught.getSuppressed()[0].getMessage() + "'");

        try {
            oldStyle();
            assert false : "oldStyle must throw";
        } catch (Exception e) {
            assert e.getMessage().equals("close failed: conn") : "old style keeps the close error";
            assert e.getSuppressed().length == 0 : "and the real error is gone";
            System.out.println("3 old try/finally: only '" + e.getMessage()
                    + "' survives, 'query failed' is lost");
        }

        // 4. The bug: sending the 500 from the outer catch writes to a closed socket.
        log.clear();
        FakeSocket broken = new FakeSocket();
        serveBroken(broken, "/boom");
        assert broken.sent.isEmpty() : "the client got nothing";
        assert log.equals(List.of("500 lost: socket closed")) : log;
        System.out.println("4 broken: client received '" + broken.sent + "', " + log.get(0));

        // ...and the fix: decide inside the try, send once.
        log.clear();
        FakeSocket fixed = new FakeSocket();
        serveFixed(fixed, "/boom");
        assert fixed.sent.toString().equals("500 internal error");
        assert fixed.closed && log.isEmpty();
        FakeSocket happy = new FakeSocket();
        serveFixed(happy, "/runs");
        assert happy.sent.toString().equals("200 ok");
        System.out.println("4 fixed: client received '" + fixed.sent + "' (happy path: '"
                + happy.sent + "')");

        // 5. Bonus: Content-Length counts bytes, not chars.
        String body = "{\"note\":\"café über\"}";
        int chars = body.length();
        int bytes = body.getBytes(StandardCharsets.UTF_8).length;
        assert "ü".length() == 1 && "ü".getBytes(StandardCharsets.UTF_8).length == 2;
        assert bytes == chars + 2 : bytes + " vs " + chars;
        System.out.println("5 content-length: " + chars + " chars but " + bytes + " bytes");

        System.out.println("all try-with-resources claims confirmed");
    }
}
