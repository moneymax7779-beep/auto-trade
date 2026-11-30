import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { BrowserRouter } from "react-router";
import { App } from "./App";
import "./index.css";
import { watchErrors } from "./errors";
import { watchPresence } from "./presence";

watchErrors();

// Per-user logins (autotrade.auth.mode=oidc): when the sign-in has ended, trading-core answers an API call with 401 and
// X-Autotrade-Sign-In. Reload the page: the page request goes to the Keycloak sign-in and comes back to this page.
// Only that 401 (not one from behind the sign-in), and at most once a minute, so a refusal can never loop. With mode
// none the API never sends it, so this does nothing.
const nativeFetch = window.fetch.bind(window);
let signingIn = false;
window.fetch = async (input, init) => {
  const response = await nativeFetch(input, init);
  // a Telegram day-link session that ended shows its own message (DayPage), not a Keycloak sign-in it may not have
  let dayLink = false;
  try { dayLink = sessionStorage.getItem("autotrade.dayLink") === "1"; } catch { dayLink = false; }
  if (response.status === 401 && response.headers.get("X-Autotrade-Sign-In") && !signingIn && !dayLink) {
    signingIn = true;
    let last = 0;
    try {
      last = Number(sessionStorage.getItem("autotrade.signInReload") ?? 0);
      sessionStorage.setItem("autotrade.signInReload", String(Date.now()));
    } catch {
      last = 0;
    }
    if (Date.now() - last > 60_000) window.location.reload();
  }
  return response;
};

// user activity (23 Nov 2026): this tab's time on screen, once a minute, through the browser's own fetch (a hidden tab's
// beat must not reload it when the sign-in ends)
watchPresence(nativeFetch);

const queryClient = new QueryClient({ defaultOptions: { queries: { staleTime: 5_000, retry: 1 } } });

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </QueryClientProvider>
  </StrictMode>,
);
