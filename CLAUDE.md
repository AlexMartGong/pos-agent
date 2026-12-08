# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Role
Senior Java developer for hardware integration on POS systems: HTTP/REST, Serial/USB, network/Ethernet, thermal printers, electronic scales.

## What this is
`pos-agent` is a small local Java agent that bridges the cloud POS (grocery/fruit/butcher shops) and the client's physical hardware. Runs on the same LAN as the React frontend. No web framework — only native `com.sun.net.httpserver` + `java.net.http.HttpClient`.

## Build & Run

```bash
mvn clean package                                  # Fat JAR → target/pos-agent.jar (./mvnw also works)
java -jar target/pos-agent.jar                     # Run agent
java -jar target/pos-agent.jar --test              # Print test page, then exit (-t also works)
java -jar target/pos-agent.jar /path/to/config.properties
./build-installer.sh                               # Linux .deb via jpackage (JDK 14+)
build-installer.bat                                # Windows installer (jpackage); build-service-package.sh/.bat = WinSW bundle
```

Requires **Java 17** (pom `maven.compiler.target=17`). `HttpClient`/`HttpServer` are native Java 11+.
Main class: `com.agent.pos.ApplicationMain`. JAR finalName `pos-agent` (no assembly id).
**No automated tests exist.** `mvn test` verifies nothing. Validate changes by running the jar.

## Architecture (big picture)

Single `HttpServer` on `0.0.0.0:8081` (bind to `0.0.0.0` is required — mobile devices on LAN consume the API). Thread pool of 8. One `HttpServer` shared across all handler classes.

Package layout (domain, not flat):
- `com.agent.pos` — `ApplicationMain` (wiring, lifecycle, shutdown hook, heartbeat scheduler)
- `com.agent.pos.config` — `AppConfig` (immutable, builder, `load(args)` factory), `CorsUtils`
- `com.agent.pos.printer` — `PrintHandler`, `PrintMessageHandler`, `WeeklyReportHandler`, `ESCPOSPrinter`, `PrintResult`
- `com.agent.pos.scale` — `ScaleRestServer`, `TorreyScaleController`, `HealthHandler`
- `com.agent.pos.dto` — `TicketDTO`, `SaleDetailDTO`, `WeeklyReportDTO`, `WeeklyReportDayDTO` (Jackson records, `@JsonIgnoreProperties(ignoreUnknown=true)`)
- `com.agent.pos.network` — `HeartbeatTask` (SaaS self-discovery)

Endpoints (all CORS-wrapped via `CorsUtils`):
- `POST /api/printer/print` → `PrintHandler` → `PrintMessageHandler` → `ESCPOSPrinter`
- `POST /api/printer/print-weekly-report` → `WeeklyReportHandler` → `ESCPOSPrinter.printWeeklyReport()`
- `GET /api/health` → `HealthHandler` (returns `{"status":"UP","stationId":...}`)
- `GET /api/scale/weight`, `GET /api/scale/status`, `POST /api/scale/connect`, `POST /api/scale/disconnect`, `GET /api/scale/ports`, `GET /api/station` → `ScaleRestServer`

## Strict rules

1. **Dependencies allowed:** `com.sun.net.httpserver`, `java.net.http.HttpClient` (Java 11+ native), `jackson-databind` + `jackson-datatype-jsr310`, `slf4j-api`/`slf4j-simple`, `jSerialComm`. **No Spring Boot, no WebSocket libs, no other frameworks.**

2. **ESC/POS formatting (MUST get right):**
   - Ticket width: **exactly 48 chars**.
   - Detail columns: `CANT(5) PRODUCTO(24) PRECIO(8) TOTAL(8)` = 45 + 3 spaces = 48.
   - Product names > 24 chars wrap to continuation lines.
   - Text encoding: sale tickets and test page send `ISO-8859-1` bytes with PC850 charset command (`0x1B 0x74 0x02`). **These don't match:** under PC850, `é`/`á`/`ñ` (0xE9/0xE1/0xF1) print as `Ú`/`ß`/`±`. The weekly report encodes with `Charset.forName("IBM850")` (in `java.base`, survives jlink/jpackage), which prints accents correctly. Moving tickets to IBM850 is a pending one-line change.

3. **Ticket routing:**
   - **Cash register** (`deliveryOrderId == null`): open drawer `0x1B 0x70 0x00 0x19 0xFA`, print header/details/totals, cut + feed `0x1D 0x56 0x42 0x03`.
   - **Delivery** (`deliveryOrderId != null && deliveryAddress != null && !deliveryAddress.isEmpty()`): **no drawer**, `PEDIDO A DOMICILIO` header, customer block (name/phone/discount/address), `Atendio` + `Forma de Pago` fields, `PEDIDO #`.

4. **Configuration precedence:** Env vars > `config.properties` > hardcoded defaults. Loaded by `AppConfig.load(args)`. Key env vars: `HTTP_PORT`, `STATION_ID`, `PRINTER_PATH`, `PRINTER_NAME` (prop `printer.name`, Windows `javax.print` target), `PRINTER_NETWORK_IP`, `PRINTER_PORT`, `SCALE_PORT`, `SCALE_ENABLED`, `SCALE_AUTO_CONNECT`, `SAAS_API_URL`, `AGENT_API_KEY`, `BUSINESS_NAME`/`BUSINESS_ADDRESS`/`BUSINESS_PHONE`.

5. **Printer transport & fallback:**
   - If `printerPath` matches IPv4 regex (each octet 0–255) → direct network mode via `java.net.Socket` to `path:printerPort` (5s connect, 2s for `isAvailable()`).
   - Else → OS mode: Linux raw device file (`/dev/usb/lp*`), Windows `javax.print`.
   - If `printerNetworkIp` is set AND `printerPath` is not an IP: cable is tried first; on `PrinterException`, agent logs `[WARN]` and retries via Ethernet at `networkIp:printerPort`. Applies to every print job (see `send()` below). `isAvailable()` returns true if either path is reachable.
   - When `printerPath` is already an IPv4, no fallback (already on Ethernet).
   - All jobs (`print`, `printTestPage`, `printWeeklyReport`) go through one private `ESCPOSPrinter.send(byte[], description)`; never duplicate the transport branching.

6. **Print endpoint contract:** `POST /api/printer/print` **always returns HTTP 200** with `{ticketId, success, error?}`. `id` is the sale folio: an 8-char hex String (e.g. `"5155558B"`), echoed back as `ticketId`. Empty body → `{ticketId:"-1", success:false, error:"Body vacio"}`. Unhandled exception → `{ticketId:"-1", success:false, error:"Error interno del servidor"}`. Only non-POST gets 405; OPTIONS gets 204.

   **Weekly report** — `POST /api/printer/print-weekly-report` → `WeeklyReportHandler` → `ESCPOSPrinter.printWeeklyReport()`. Same CORS/405/204 rules, **always HTTP 200** with `{success, error?}` (no `ticketId`). Body = `WeeklyReportDTO {startDate, endDate (LocalDate "YYYY-MM-DD"), days: List<WeeklyReportDayDTO {dayName, date, collected}>, totalCollected, totalOnCredit (BigDecimal, sent as 2-decimal strings like "820.00"), totalTickets (int)}`. Errors: `"Body vacio"`, `"JSON invalido: ..."`, `"days es obligatorio"` (null/empty), `"days admite maximo 7 dias"`, `"Monto fuera de rango"` (any amount with scale > 10 or > 12 integer digits — a short `"1e999999999"` would make `%,.2f` OOM the agent), `"Impresora no disponible o desconectada"`, `"Error de impresora: ..."`, `"Error interno del servidor"`. Prints: **no drawer**, centered business name + `RESUMEN SEMANAL` + `Del dd/MM/yyyy al dd/MM/yyyy`, one dot-leader line per day (`Lunes....$820.00`, exactly 48), `TOTAL COBRADO:` (double height + bold, never double width), `Fiados:`, `Tickets:`, `Impreso: dd/MM/yyyy HH:mm`, cut + feed. Money = `String.format(Locale.US, "$%,.2f")`. Caution: an agent older than this endpoint routes it to `PrintHandler` by prefix match (opens the drawer, prints an empty ticket, returns success).

7. **CORS (every endpoint):** `Access-Control-Allow-Origin: *`, `Allow-Methods: GET, POST, OPTIONS`, `Allow-Headers: Content-Type, Authorization, Accept, Origin`. OPTIONS preflight → 204 with `Max-Age: 86400`.

8. **Scale:** `TorreyScaleController` polls via `jSerialComm` (9600 8N1, command `0x57`) every 100ms on daemon thread `scale-polling`. 3 consecutive identical readings = stable. 5 consecutive read errors = auto-disconnect, polling stops. `/api/scale/weight` returns 503 if disabled/disconnected, 500 on read error, 200 on success. Cached readings older than 3s are marked unstable.

9. **Heartbeat (self-discovery + self-update):** `HeartbeatTask` (`com.agent.pos.network`) reports the agent's URL to the SaaS every 5 min so the frontend can discover it dynamically.
   - `PUT {SAAS_API_URL}/agent/stations/{STATION_ID}/url` with body `{"url":"http://{localIp}:{httpPort}","currentVersion":"{ApplicationMain.VERSION}"}` and header `X-Agent-Key: {AGENT_API_KEY}`. `VERSION` is loaded at startup from `com/agent/pos/version.properties`, filtered by Maven from `pom.xml` `<version>` (fallback `0.0.0-dev` if unfiltered/missing; such a build with `STATION_ID` set will be told to self-update).
   - LAN IP resolved via `DatagramSocket` connected to `8.8.8.8:10002` (no real traffic sent) to force the OS routing table to return the real interface IP — avoids `127.0.1.1` that `InetAddress.getLocalHost()` returns on Linux when `/etc/hosts` maps the hostname to loopback. Falls back to `InetAddress.getLocalHost().getHostAddress()` offline.
   - Runs once at startup, then every 5 min via `ScheduledExecutorService` (daemon). 5s connect + 5s request timeout. The shared `HttpClient` is built with `.followRedirects(HttpClient.Redirect.NORMAL)` — required so the self-update download follows GitHub's 302 to the asset CDN (`release-assets.githubusercontent.com`). Without it the empty 302 body is written to the jar (SHA-256 of empty input = `e3b0c4...b855`, never matches). All failures caught and logged — never crashes the agent.
   - If `STATION_ID` is blank/null, heartbeat is **disabled** with a WARN log.
   - **Self-update:** on HTTP 200 the body is parsed into record `AgentUpdateResponse {updateAvailable, downloadUrl, sha256}` (Jackson, ignore-unknown). If `updateAvailable`, a daemon thread `agent-updater` (guarded by `AtomicBoolean`) streams `downloadUrl` → `pos-agent-next.jar` (working dir) via `BodyHandlers.ofFile`, computes SHA-256 (`MessageDigest`), and compares case-insensitively. **Match** → log + `System.exit(1)` (non-zero so WinSW `onfailure restart` fires). **Mismatch/error** → WARN + `Files.deleteIfExists(pos-agent-next.jar)`, old agent stays up. Every step try-caught; never breaks the heartbeat.
   - **Update wrapper:** WinSW `<executable>` is `run-agent.bat` (generated by `build-service-package.{sh,bat}` into the dist). On each start it swaps `pos-agent-next.jar` → `pos-agent.jar` (if present), then runs `java -Xmx256m -jar pos-agent.jar`. `service/pos-printer-agent.xml` uses `<onfailure action="restart" delay="5 sec"/>` + `<resetfailure>10 sec</resetfailure>`. The non-zero exit from a verified update is what triggers WinSW to relaunch the wrapper and apply the swap.
   - **Release pipeline (producer):** `.github/workflows/release.yml` runs on every push to `master` and uses `googleapis/release-please-action@v4` (`release-please-config.json` + `.release-please-manifest.json`). From Conventional Commits (`fix:` → patch, `feat:` → minor, `feat!:`/`BREAKING CHANGE:` → major; `chore:`, `ci:`, `docs:`, `refactor:` alone release nothing) it opens/updates a release PR that bumps `pom.xml`, the manifest and `CHANGELOG.md`. Merging that PR creates the `vX.Y.Z` tag and GitHub Release; the **same job** then checks out the tag, builds with `./mvnw clean package -DskipTests`, fails if `ApplicationMain.VERSION` inside the jar differs from the tag, writes the plain hex of `sha256sum target/pos-agent.jar` → `target/sha256.txt`, and uploads `pos-agent.jar` + `sha256.txt` with `gh release upload --clobber` (a second tag-triggered workflow would never fire: `GITHUB_TOKEN` events don't start workflows). The SaaS hands the jar asset URL back as `downloadUrl` and `sha256.txt` as `sha256` in the heartbeat response; keep both asset names. `pom.xml` is the **only** source of the version: never edit it or create tags by hand. Squash-merge PRs with a conventional title, or make every commit conventional. A jar whose version differs from its tag causes an infinite update loop (happened with `v1.0.1` shipped as `"1.0.0"`). Do not pass `release-type` as an action input (it makes the action ignore the config files). Requires the repo setting "Allow GitHub Actions to create and approve pull requests". **If the build/upload fails after the release exists**, re-running the job does not upload (`release_created` is false): check out the tag, build, generate `sha256.txt` and run `gh release upload <tag> target/pos-agent.jar target/sha256.txt --clobber`.

10. **Cross-platform:** Linux/Ubuntu (raw `/dev/usb/lp*`, `/dev/ttyACM*`), Windows (`javax.print` or WinSW service via `service/`), Ethernet (`java.net.Socket` to port 9100 or custom `printerPort`).

11. **Test mode:** `--test`/`-t` constructs `ESCPOSPrinter`, calls `printTestPage()` (opens drawer, prints `PRINT TEST` + OS/printer-path info, cuts with feed), then exits.

## Sibling docs

- **`AGENTS.md`** — near-duplicate of this file (same architecture, endpoint contract, ESC/POS rules) for non-Claude agents. When you change architecture/contract here, mirror it there (and vice versa) so they don't drift.

## Stale files — do NOT trust

- **`README.md`** — was rewritten in this commit, but historically described a removed WebSocket architecture. If you see WebSocket talk reappear, that's regression.
- **`build-installer.sh`** — was patched here to use the current `pos-agent.jar` + `com.agent.pos.ApplicationMain`. Earlier history referenced dead class `com.pasadita.pos.POSPrinterAgent` and dead JAR `pos-printer-agent.jar`. If `mvn` produces a different JAR name, this script needs an update.
- **`service/pos-printer-agent.xml`** — WinSW service descriptor for Windows. `<executable>` is now `run-agent.bat` (the self-update wrapper), which in turn runs `pos-agent.jar`. Old name lives on in the file name itself; keep in sync if renaming.

## Output expectations

- **Patches over rewrites.** Show the diff or block, not the whole class, unless the change is large.
- **Explain only non-obvious bytes/serial logic.** Don't narrate routine code.
- **Code/comments in Spanish are fine** where the existing codebase uses Spanish (`"Body vacio"`, `PEDIDO A DOMICILIO`, etc.).
