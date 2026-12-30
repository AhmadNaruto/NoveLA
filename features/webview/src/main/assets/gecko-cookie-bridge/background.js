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

// Initial push when background script initializes
pushAllCookies("startup");

// Periodic fallback push every 3 seconds
setInterval(() => {
  pushAllCookies("periodic");
}, PERIODIC_PUSH_MS);
