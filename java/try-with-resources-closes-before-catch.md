# try-with-resources closes the resource *before* `catch` runs

_Learned 2026-12 · BU CX651 Week 14 (building a Java web service from scratch)_

I had a server bug where a handler threw, my `catch` tried to send a `500` back to the
client, and the client got nothing. The `catch` was attached to a `try (socket)`, and by
the time a `catch` or `finally` of a try-with-resources block runs, **the resource has
already been closed**. Every claim below is an `assert` in
[`twr/TryWithResources.java`](twr/TryWithResources.java):

```bash
cd java/twr
javac TryWithResources.java
java -ea TryWithResources     # -ea turns asserts on; without it main() refuses to run
```

## 1. The order is body → close → catch → finally

```java
try (Res a = new Res("a")) {
    throw new IllegalStateException("boom");
} catch (IllegalStateException e) {
    // a.closed is already true here
} finally { ... }
```

```
open a -> body throws -> close a -> catch sees closed=true -> finally
```

The compiler turns `try (R r = ...) { body }` into an inner try that closes `r`, wrapped
by your `catch`/`finally`. So `catch` is about *handling the failure*, never about using
the resource again.

## 2. Several resources close in reverse order

```java
try (Res conn = ...; Res stmt = ...; Res rows = ...) { ... }
// open conn -> open stmt -> open rows -> body -> close rows -> close stmt -> close conn
```

This is exactly the JDBC shape (connection → statement → result set): the thing opened
last depends on the things opened before it, so it's closed first.

## 3. A failing `close()` is suppressed, not lost

If the body throws *and* `close()` throws, the body's exception is the one you catch, and
the close failure is attached to it:

```java
catch (Exception e) {
    e.getMessage();                      // "query failed"
    e.getSuppressed()[0].getMessage();   // "close failed: conn"
}
```

The old pre-Java-7 pattern, `try { ... } finally { conn.close(); }`, gets this backwards:
the exception from `close()` replaces the original one, and "query failed" is gone. That's
the real reason to prefer try-with-resources, beyond saving lines.

## 4. The bug and the fix: decide inside, send once

```java
// BROKEN: by the time catch runs, sock is closed, so the 500 is never sent
try (sock) {
    sock.send(handle(path));
} catch (Exception e) {
    sock.send("500 internal error");          // IOException: socket closed
}

// FIXED: an inner try decides the response; the one send happens while sock is open
try (sock) {
    String response;
    try {
        response = handle(path);
    } catch (RuntimeException e) {
        response = "500 internal error";
    }
    sock.send(response);
} catch (IOException clientGone) {
    // the only thing left to catch out here is the client hanging up
}
```

| | client receives |
|---|---|
| broken, handler throws | nothing (the 500 hit a closed socket) |
| fixed, handler throws | `500 internal error` |
| fixed, happy path | `200 ok` |

The rule I took away: the outer `catch` of a try-with-resources is for problems with the
resource itself. Anything that still needs the resource belongs inside the block.

## Bonus: `Content-Length` counts bytes, not chars

```java
"ü".length()                                   // 1
"ü".getBytes(StandardCharsets.UTF_8).length    // 2
```

`{"note":"café über"}` is 20 chars but 22 bytes. Send `body.length()` as the
`Content-Length` and the client waits for bytes that never come, or cuts the body short.
Encode first and use the byte array's length.

Tests: [`tests/test_try_with_resources.py`](tests/test_try_with_resources.py) compiles the
file and checks the exact event order, the suppressed exception, the broken-vs-fixed
responses and the byte count.
