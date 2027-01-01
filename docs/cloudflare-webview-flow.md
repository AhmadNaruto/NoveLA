# Cloudflare WebView / Turnstile Bypass Flow

This document describes how NoveLA handles Cloudflare, Turnstile, and DDoS-Guard challenges consistently across OkHttp and Android `WebView`.

## Module Responsibilities

- **`:core`** (`my.noveldokusha.core.cloudflare`)
  - `CloudflareBypassNotifier` / `CloudflareBypassSignal`: Cross-module event bus (`bypassCompleted`, `bypassFinished`, `abort`, `channel`) so UI features (`reader`, `sourceExplorer`, `globalSourceSearch`) react to bypass completion without depending on `:networking`.
  - `ClearanceSnapshot`: Extracts `cf_clearance` and verifies that a **new/changed** cookie value was issued relative to the pre-solve snapshot.
  - `ChallengeUrlPolicy`: Exempts main-frame navigations and Cloudflare/Turnstile/DDoS-Guard (`/cdn-cgi/`) URLs from subresource filtering, and centralizes `FATAL_MAIN_FRAME_ERROR_CODES` and proxy connection error detection.
  - `BypassStage`: `HEADLESS` -> `MANUAL` -> `COOLDOWN`.
  - `CloudfareVerificationBypassFailedException` / `WebViewCookieManagerInitializationFailedException` (`my.noveldokusha.core.domain`).

- **`:networking`** (`my.noveldokusha.network.interceptors`)
  - `CloudFareVerificationInterceptor`: Detects challenge responses (HTTP 403/429/503 or `cf-mitigated: challenge` / body markers / custom plugin `triggerMarkers`), serializes per-host solves, runs tiered bypass, and validates cookies with `probeIsClear()`.
  - `HostAddressFamilyTracker` & `FamilyAwareDns`: Tracks the active IP family (`IPv4` vs `IPv6`) per host and enforces `NETWORK_IPV4_ONLY` / pinned family consistency across OkHttp and WebView.
  - `WebViewSolveProxyServer` & `WebViewSolveProxyManager`: In-process loopback HTTP/CONNECT proxy (`127.0.0.1:<port>`) activated via `androidx.webkit.ProxyController` when no external system proxy is active. Forces WebView to use the same DNS resolver (`DnsOverHttps` + `FamilyAwareDns`), disables QUIC/HTTP3 during solving, and shares the process routing/VPN exit IP.
  - `UserAgentInterceptor` & `ChromeHeadersInterceptor`: Aligns `User-Agent` (sanitized device WebView Chromium UA, plugin preset, or custom UA; rejecting `; wv`), `sec-ch-ua`, and `sec-fetch-*` headers across OkHttp, headless/manual WebView, and `probeIsClear()`.

- **`:features:webview`** (`my.noveldokusha.webview`)
  - `WebViewActivity`: Interactive manual solver when `isBypassMode = true`. Auto-closes on `ClearanceSnapshot.detectChangedClearance(...)` or `CloudflareBypassSignal.bypassFinished`, handles `ERR_PROXY_CONNECTION_FAILED` fallback to direct load, and aborts early on fatal main-frame errors.

## Tiered Escalation Flow

```text
OkHttp Request
   │
   ▼
CloudFareVerificationInterceptor
   ├─ Cached cf_clearance / resolvedDomains TTL valid?
   │     └─ Yes ─► evictAll() + direct retry with Cookie + UA
   │
   ├─ Level 1: HEADLESS (offscreen WebView, 20s timeout)
   │     ├─ Acquire WebViewSolveProxyManager session (pin IP family + loopback proxy)
   │     ├─ Poll CookieManager every 500ms for changed cf_clearance
   │     └─ Confirm with probeIsClear() ─► Success ─► retry original request
   │
   ├─ Level 2: MANUAL (1 escalation per challenge, configurable timeout 30–120s)
   │     ├─ Launch WebViewActivity (isBypassMode = true, same UA & proxy)
   │     ├─ User solves Turnstile/captcha ─► autoCloseOnClearance() or Done
   │     └─ Confirm with probeIsClear() ─► Success ─► retry original request
   │
   └─ Level 3: COOLDOWN (60s–120s fail-fast without launching WebView)
         └─ Throws CloudfareVerificationBypassFailedException immediately
```

## Key Invariants

1. **Same Exit IP & Family**: WebView solver and OkHttp retries must resolve via the same `AddressFamily` and exit route (`WebViewSolveProxyServer` + `FamilyAwareDns`), falling back cleanly to direct load if `ProxyController` fails or an external proxy/VPN rule is active.
2. **Same Authoritative User-Agent**: OkHttp, `probeBaseClient`, headless `WebView`, and `WebViewActivity` must share the exact same sanitized UA (never `; wv`).
3. **Positive Confirmation Only**: Bypass succeeds only when `cf_clearance` changes from the pre-solve snapshot **and** `probeIsClear()` receives a non-challenge response.
