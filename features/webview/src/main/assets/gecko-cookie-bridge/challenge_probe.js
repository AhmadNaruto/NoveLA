(function () {
  "use strict";

  // Bounded, passive, read-only DOM detector running inside GeckoView's isolated
  // WebExtension content-script world. Web page scripts cannot access this script
  // or `browser.runtime`, and this script never reads cookies, credentials, or
  // form values and never clicks or mutates challenge widgets.
  const MAX_POLLS = 12;
  const POLL_INTERVAL_MS = 750;

  const SELECTORS = [
    { name: "turnstile_iframe", selector: 'iframe[src*="challenges.cloudflare.com"]' },
    { name: "turnstile_response_input", selector: 'input[name="cf-turnstile-response"]' },
    { name: "cf_turnstile_widget", selector: ".cf-turnstile" },
    { name: "cf_challenge_form", selector: "#challenge-form" },
    { name: "cf_challenge_running", selector: "#challenge-running, #cf-challenge-running" },
    { name: "cf_turnstile_wrapper", selector: "#turnstile-wrapper, #challenge-stage" }
  ];

  let pollCount = 0;
  let lastKey = "";
  let timerId = null;

  function inspectDom() {
    const matched = [];
    for (let i = 0; i < SELECTORS.length; i++) {
      const entry = SELECTORS[i];
      if (document.querySelector(entry.selector) !== null) {
        matched.push(entry.name);
      }
    }

    const detected = matched.length > 0;
    const stateKey = (detected ? "1:" : "0:") + matched.join(",");
    if (stateKey !== lastKey) {
      lastKey = stateKey;
      browser.runtime.sendMessage({
        type: "dom_challenge_probe",
        detected: detected,
        markers: matched,
        host: window.location.host || ""
      }).catch(() => {});
    }

    pollCount += 1;
    if (pollCount >= MAX_POLLS) {
      stopPolling();
    }
  }

  function stopPolling() {
    if (timerId !== null) {
      clearInterval(timerId);
      timerId = null;
    }
  }

  inspectDom();
  timerId = setInterval(inspectDom, POLL_INTERVAL_MS);
  window.addEventListener("pagehide", stopPolling, { once: true });
})();
