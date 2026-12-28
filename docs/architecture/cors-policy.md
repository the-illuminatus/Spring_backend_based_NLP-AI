# QueryPilot API — CORS security policy

**Status:** Approved for M2 (decision D5, 2026-12). It is implemented on the M2 branch (`feature/phase3-m2-platform-migration`, Spring Boot 4.2.1). It reproduces the behaviour of Boot 3.2.4, which came from an implicit framework default. It is not a deployment approval. See `phase-3-m2.md`.

## Policy statement

The QueryPilot REST API is a **same-origin API**. It grants **no cross-origin browser access**: no origin, method or header is ever allowed by CORS.

**Rationale:**
- The only browser client is the QueryPilot Angular UI. In development it reaches the API through the Angular dev-server proxy (`/api` → `http://localhost:8080`), so the browser sees a same-origin request.
- A production UI is expected to be served from the same origin as the API, or behind a reverse proxy that makes it so. *(Deployment topology: NOT VERIFIED; there is no deployment configuration in the repository.)*
- Authentication is a bearer JWT in the `Authorization` header. There are no cookies, so CORS is **not** an authorisation control. Authorisation stays with Spring Security on every request.

## Required behaviour

| # | Rule |
|---|---|
| P1 | No response ever contains `Access-Control-Allow-Origin`, `-Allow-Credentials`, `-Allow-Methods`, `-Allow-Headers`, `-Expose-Headers` or `-Max-Age`. |
| P2 | Every response varies on CORS request headers: `Vary: Origin, Access-Control-Request-Method, Access-Control-Request-Headers`. This keeps any cache that ignores `no-store` from mixing responses for different origins. |
| P3 | A **cross-origin preflight** (an `OPTIONS` request with an `Origin` other than the server's own and an `Access-Control-Request-Method`) is rejected with **`403 Invalid CORS request`**. This applies whatever the origin (including `http://localhost:4200`), the requested method (including `TRACE`), the requested headers, the path (public or protected) or the authentication. It is decided before authentication. |
| P4 | A same-origin preflight is answered `200` with an empty body and no `Access-Control-*` headers. |
| P5 | Actual (non-preflight) requests are processed exactly as without an `Origin` header. The browser blocks cross-origin reads because P1 means no `Access-Control-Allow-Origin` is ever sent. |
| P6 | `TRACE` is never permitted through CORS: there is no allow-list at all, and a preflight asking for `TRACE` gets 403. The HTTP `TRACE` method itself is refused before any handler and echoes nothing, and the container's `Allow` header never lists `TRACE`. The refusal status differs by platform: Boot 3.2.4 answers 400 with an empty body, Boot 4.2.1 answers 401 with the JSON error envelope. That difference is finding C-G. It is outside this policy and tracked separately (decision D4). |

The rules are enforced by `CorsPolicyContractTest` (MockMvc) and `CorsAndTraceEmbeddedServerTest` (real embedded Tomcat).

## Mechanism

`SecurityConfig` switches off Spring Security's own CORS support and adds one explicit filter at the position Boot 3.2.4's implicit filter had (immediately after `HeaderWriterFilter`, before authentication):

```java
.cors(cors -> cors.disable())
.addFilterAfter(sameOriginOnlyCorsFilter(), HeaderWriterFilter.class)

static CorsFilter sameOriginOnlyCorsFilter() {
    CorsFilter filter = new CorsFilter(request -> null);   // no CORS mapping for any path
    filter.setCorsProcessor(new SameOriginOnlyCorsProcessor());
    return filter;
}
```

`SameOriginOnlyCorsProcessor` (a `DefaultCorsProcessor` subclass) handles a request for which no configuration exists, which is every request:
- it adds the three `Vary` values to every response (P2);
- a request without an `Origin`, or with the server's own origin, passes unchanged (P4, P5);
- a cross-origin preflight is rejected with Spring's own `rejectRequest`, giving 403 `Invalid CORS request` (P3, P6);
- a cross-origin actual request passes unchanged, with no `Access-Control-*` header (P1, P5).

`CorsFilter` ends every preflight it accepts with an empty 200 (P4). The filter is deliberately **not** a bean, because a `Filter` bean would also be registered with the servlet container and run a second time.

**Why not the simpler options.** These were observed in the M2 remediation spike, by test runs and by reading the bytecode of `DefaultCorsProcessor.processRequest` in spring-web 6.1.5 and 7.1.1. The evidence is kept outside the repository.
- **No CORS configuration at all:** on Boot 4.2.1 there is no `CorsFilter`. There is no `Vary`, and a cross-origin preflight gets 200 (public path) or 401 (protected path) rather than 403.
- **`http.cors(...)` with an empty `UrlBasedCorsConfigurationSource`:** Spring Framework 7.1.1 `DefaultCorsProcessor` returns at once when no configuration matches, before it adds `Vary` and without rejecting preflights. In 6.1.5 the order was: add `Vary`, then reject a preflight that has no configuration. The empty source therefore changes nothing on Spring 7.
- **A non-null empty `CorsConfiguration`:** this would give `Vary` and 403 for preflights, but it would also reject **actual** cross-origin requests with 403, which breaks P5.

The same CORS test classes also pass on an unmodified Boot 3.2.4 copy, with only test-import changes. This shows the mechanism reproduces the 3.2.4 behaviour rather than introducing a new one.

## Changing the policy

Allowing a cross-origin UI later requires replacing `request -> null` with a `UrlBasedCorsConfigurationSource` holding an explicit allow-list. Matched paths then get Spring's standard processing, and the rules above stay in force for everything else. The allow-list must have:
- exact origins, never `*` with credentials;
- methods limited to `GET`, `POST`, `PUT`, `DELETE` and `OPTIONS`, **never `TRACE`**;
- headers limited to `Authorization` and `Content-Type`.

It also requires a project-owner decision, and new contract tests.
