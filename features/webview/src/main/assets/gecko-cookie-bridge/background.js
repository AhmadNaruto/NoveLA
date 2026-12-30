const NATIVE_APP = "novelaCookieBridge";
const DEBOUNCE_MS = 300;
const PERIODIC_PUSH_MS = 3000;

let debounceTimer = null;
let inFlight = false;
let pendingReason = null;

async function pushAllCookies(reason) {
  if (inFlight) {
    pendingReason = reason;
    return;
  }
  inFlight = true;
  try {
    const cookies = await browser.cookies.getAll({});
    await browser.runtime.sendNativeMessage(NATIVE_APP, {
      type: "cookies_snapshot",
      reason: reason,
      cookies: cookies
    });
  } catch (err) {
    console.error("[novelaCookieBridge] Failed to push cookies:", err);
  } finally {
    inFlight = false;
    if (pendingReason !== null) {
      const nextReason = pendingReason;
      pendingReason = null;
      pushAllCookies(nextReason);
    }
  }
}

function schedulePush(reason) {
  if (debounceTimer !== null) {
    clearTimeout(debounceTimer);
  }
  debounceTimer = setTimeout(() => {
    debounceTimer = null;
    pushAllCookies(reason);
  }, DEBOUNCE_MS);
}

browser.cookies.onChanged.addListener((changeInfo) => {
  const cookieName = changeInfo && changeInfo.cookie ? changeInfo.cookie.name : "unknown";
  schedulePush("onChanged:" + cookieName);
});

// Forward passive DOM challenge signals from isolated content script (read-only, no page JS bridge).
browser.runtime.onMessage.addListener((msg) => {
  if (!msg || msg.type !== "dom_challenge_probe") {
    return;
  }
  browser.runtime.sendNativeMessage(NATIVE_APP, {
    type: "dom_challenge_probe",
    detected: Boolean(msg.detected),
    markers: Array.isArray(msg.markers) ? msg.markers.slice(0, 8) : [],
    host: typeof msg.host === "string" ? msg.host : ""
  }).catch((err) => {
    console.error("[novelaCookieBridge] Failed to forward dom_challenge_probe:", err);
  });
});

// Initial push when background script initializes
pushAllCookies("startup");

// Periodic fallback push every 3 seconds
setInterval(() => {
  pushAllCookies("periodic");
}, PERIODIC_PUSH_MS);
