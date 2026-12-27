# Transport deadline hardening

The endpoint timeout is reused as a bounded operation budget, not a claim that
`Socket.setSoTimeout` also limits writes. No wire format or security trust policy changes.

- **DNS:** a process-shared executor permits at most two running lookups and two queued
  lookups. The adapter waits only for its remaining deadline; canceled queued requests
  are purged. Native `InetAddress` may ignore interruption. At worst two resolver threads
  can remain stuck, after which new lookups fail/reject within the bounded strategy.
  It does not create a fresh unbounded resolver pool on every reconnect. Only the first
  resolved address is attempted; multi-address/Happy Eyeballs connection racing is absent.
- **TCP/TLS setup:** the socket is published before resolution/connect/handshake so
  cancellation can close that exact socket. A shared watchdog covers total setup;
  socket operations receive the remaining timeout, never zero (which would mean infinite).
  TLS still uses platform trust, HTTPS endpoint identification and hostname SNI where
  applicable. Cleanup no longer overwrites the original TLS security exception.
- **Framing:** one monotonic deadline spans the started TCP length prefix and body.
  Legacy lines have the same total-duration bound after their first byte. Partial reads
  cannot keep a frame alive indefinitely by arriving just before the inactivity timeout.
  Empty idle reads remain interruptible and allowed; frame and UTF-8 validation remain.
- **Writes:** TCP and UDP writes register a watchdog that closes only the captured
  connection's socket. A process-shared daemon scheduler and 128-registration semaphore
  bound timer resources. Atomic cancellation revokes an unfired task and canceled timers
  are removed. An expired write is an ambiguous-delivery failure, never a replay request.
- **Sessions:** SessionManager's existing transaction timer bounds HELLO/PROBE/START or
  HELLO/PROBE/RESUME. The runtime additionally bounds retries and the recovery outage.

Timers depend on JVM/OS scheduling and socket-close behavior; they are not hard real-time
guarantees. A blocked custom callback/factory or pathological platform TLS/socket close
cannot be forcibly made safe by Java thread interruption. The global watchdog is one
shared daemon and DNS workers time out when idle; these are not per-runtime thread leaks.

The watchdog token winner closes the old socket, never a newer connection. Bytes may
already have reached the peer when cancellation or timeout is reported. There is no
transport guarantee of exactly-once delivery or automatic application rollback.

`DeadlineChecks` exercises local frame/line trickle, a bounded negative DNS lookup,
blocked socket writing, canceled/stale watchdog ownership and held TLS handshake.
The negative DNS test is not proof of killing a stuck operating-system resolver.
`AdapterLifecycleChecks`, `TlsChecks` and `SecurityLifecycleChecks` remain regression gates.

Primary references: [Java 8 Socket contract](https://docs.oracle.com/javase/8/docs/api/java/net/Socket.html),
[Android network callbacks](https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback),
[Android network state](https://developer.android.com/develop/connectivity/network-ops/reading-network-state).
The code is compiled against Java 8 APIs and Android minSdk 28.
