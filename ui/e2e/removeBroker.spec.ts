import { expect, type Page, test } from "@playwright/test";

// Remove a broker (user, 7 Dec 2026: "delete the broker details so that some other trading account may or may not use
// it"): one click and a one-click confirm, never a typed word; a broker that cannot go says why instead. Stored API
// answers only: nothing reaches a broker or the server.
const ME = { user: "ravi", admin: false, tenants: [{ id: 7, name: "family-satyatrader", role: "OWNER", mayAct: true,
  manages: true, canStop: true, control: "DAILY_SWITCH" }] };
const broker = (over: Record<string, unknown>) => ({ id: 41, name: "Upstox", broker: "UPSTOX", clientId: "BM6462",
  brokerApp: null, connection: "DISCONNECTED", sessionUntil: null, enabled: true, liveCapable: true, liveEligible: false,
  paperTwinId: 42, allocation: 35000, equityMode: "FIXED", sizeStepPct: 100, strategies: [], liveStrategies: [],
  chosen: false, canRemove: true, removeBlock: null, paper: { net: 0, trades: 0, open: 0 },
  live: { net: 0, trades: 0, open: 0 }, ...over });
const UPSTOX = broker({});
const KOTAK = broker({ id: 51, name: "Ravali Kotak Neo 2", broker: "KOTAK_NEO", clientId: "V502G", paperTwinId: 52,
  connection: "ACTIVE", sessionUntil: "2099-01-01T18:29:00Z", liveEligible: true, chosen: true, allocation: 40000,
  removeBlock: "Ravali Kotak Neo 2 cannot be removed now: LIVE today (switch the day to PAPER first)." });
const today = (brokers: unknown[]) => ({ tenantId: 7, name: "family-satyatrader", control: "DAILY_SWITCH", role: "OWNER",
  day: "2026-12-07", members: [], state: null, brokers, totals: { paperNet: 0, liveNet: 0, paperOpen: 0, liveOpen: 0 },
  lossLimit: { dailyLossLimit: null, liveNetToday: 0, reached: false }, killSwitches: [], support: [], pending: [], events: [],
  canSwitch: true, canStop: true, canManage: true, platformAdmin: false });
const APPS = { apps: [], canManage: true, register: {
  ZERODHA: { redirectUrl: null, staticIps: [], liveCapable: true }, UPSTOX: { redirectUrl: null, staticIps: [], liveCapable: true },
  KOTAK_NEO: { redirectUrl: null, staticIps: [], liveCapable: true }, GROWW: { redirectUrl: null, staticIps: [], liveCapable: false } } };

async function mock(page: Page) {
  const state = { brokers: [UPSTOX, KOTAK] as { id: number }[], posts: [] as { url: string; body: unknown }[] };
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      state.posts.push({ url: p, body: req.postDataJSON() });
      if (p === "/api/execution/accounts/41/remove") {
        state.brokers = state.brokers.filter((b) => b.id !== 41);
        return route.fulfill(json({ id: 41, removed: true, how: "DETACHED" }));
      }
      return route.fulfill(json({}));
    }
    if (p === "/api/me") return route.fulfill(json({ mode: "oidc", user: "ravi", operator: false, logout: true }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/workspaces/7/today") return route.fulfill(json(today(state.brokers)));
    if (p === "/api/execution/workspaces/7/broker-apps") return route.fulfill(json(APPS));
    if (p.endsWith("/egress")) return route.fulfill(json({ state: "NONE" }));
    return route.fulfill(json([]));
  });
  return state;
}

const row = (page: Page, id: number) => page.locator(`[data-broker="${id}"]`);

test("a broker is removed with a one-click confirm; one LIVE today says why it cannot go", async ({ page }) => {
  const state = await mock(page);
  await page.goto("/brokers");
  const kotak = row(page, 51);
  const upstox = row(page, 41);
  await expect(upstox).toBeVisible();

  // LIVE today: the reason, no way to confirm
  await kotak.getByRole("button", { name: "Remove" }).click();
  await expect(kotak.getByRole("alert")).toContainText("LIVE today");
  await expect(kotak.getByRole("button", { name: "Yes, remove" })).toHaveCount(0);
  await kotak.getByRole("button", { name: "Cancel" }).click();
  await expect(kotak.getByRole("alert")).toHaveCount(0);

  // the unused Upstox: one click, then one click to confirm; nothing typed
  await upstox.getByRole("button", { name: "Remove" }).click();
  await expect(upstox.getByRole("alert")).toContainText("Upstox BM6462");
  await expect(upstox.getByRole("alert")).toContainText("Anything it traded stays on the Accounts page");
  await expect(upstox.getByRole("alert").locator("input")).toHaveCount(0);   // no typed confirm
  await upstox.getByRole("button", { name: "Yes, remove" }).click();
  await expect(page.getByText("Upstox removed")).toBeVisible();
  await expect(upstox).toHaveCount(0);
  await expect(kotak).toBeVisible();
  expect(state.posts.filter((x) => x.url.endsWith("/remove"))).toEqual([{ url: "/api/execution/accounts/41/remove", body: {} }]);
});
