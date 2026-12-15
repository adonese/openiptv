(() => {
  "use strict";
  // Keycloak's successful device approval page is the phone handoff for both
  // Android TV and the hosted Samsung/web client. Never redirect error pages.
  if (location.pathname !== '/realms/openiptv/device/status' ||
      new URLSearchParams(location.search).has('error')) return;
  const finish = () => {
    if (!document.querySelector('.kcAlertClass, .pf-v5-c-alert, #kc-info-message')) return;
    const base = window.OPENIPTV_ACCOUNT_PUBLIC_URL;
    if (!base) return;
    try {
      const url = new URL(base);
      if (url.protocol !== "https:" || url.username || url.password || url.search || url.hash) return;
      url.pathname = url.pathname.replace(/\/$/, "") + "/portal/providers";
      url.searchParams.set("source", "device");
      location.replace(url.href);
    } catch (_) { /* An incomplete configuration leaves the confirmation page in place. */ }
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', finish, {once: true});
  else finish();
})();
